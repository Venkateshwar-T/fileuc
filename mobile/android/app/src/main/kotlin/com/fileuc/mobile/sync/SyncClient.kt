package com.fileuc.mobile.sync

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import com.fileuc.mobile.security.StoredPc
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicReference

/**
 * UI-process client communicating with [BackgroundSyncService] running in `:sync`
 * via two-way [Messenger] IPC so only one process owns PC WebSockets.
 */
class SyncClient(private val appContext: Context) {
    interface Listener {
        fun onSyncUpdated() {}
        fun onPcUnpairedRemotely(pcId: String, pcName: String) {}
        fun onDiscoveredAddrsUpdated(addrs: Map<String, String>) {}
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<Listener>()
    private val onlineIdsRef = AtomicReference<Set<String>>(emptySet())
    private val discoveredAddrsRef = AtomicReference<Map<String, String>>(emptyMap())
    private var bindRefs = 0
    private var isBound = false

    @Volatile
    private var serviceMessenger: Messenger? = null
    @Volatile
    private var pendingSyncAddrs: Map<String, String>? = null
    @Volatile
    private var pendingWakeRequested = false
    @Volatile
    private var pendingWakeTargetId: String? = null
    @Volatile
    private var pendingBgEnabled: Boolean? = null
    private val pendingDisconnectIds = CopyOnWriteArraySet<String>()

    private val incomingHandler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            when (msg.what) {
                BackgroundSyncService.MSG_SYNC_UPDATED -> {
                    val list = msg.data.getStringArrayList(BackgroundSyncService.KEY_ONLINE_IDS).orEmpty()
                    onlineIdsRef.set(HashSet(list))
                    listeners.forEach { it.onSyncUpdated() }
                }
                BackgroundSyncService.MSG_PC_UNPAIRED -> {
                    val pcId = msg.data.getString(BackgroundSyncService.KEY_PC_ID).orEmpty()
                    val pcName = msg.data.getString(BackgroundSyncService.KEY_PC_NAME).orEmpty()
                    onlineIdsRef.set(onlineIdsRef.get() - pcId)
                    listeners.forEach { it.onPcUnpairedRemotely(pcId, pcName) }
                }
                BackgroundSyncService.MSG_NSD_UPDATED -> {
                    val keys = msg.data.getStringArrayList(BackgroundSyncService.KEY_ADDR_KEYS).orEmpty()
                    val vals = msg.data.getStringArrayList(BackgroundSyncService.KEY_ADDR_VALS).orEmpty()
                    val map = HashMap<String, String>(keys.size)
                    val limit = minOf(keys.size, vals.size)
                    for (i in 0 until limit) {
                        if (vals[i].isNotBlank()) map[keys[i]] = vals[i]
                    }
                    discoveredAddrsRef.set(map)
                    listeners.forEach { it.onDiscoveredAddrsUpdated(map) }
                }
            }
        }
    }

    private val clientMessenger = Messenger(incomingHandler)

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val remote = Messenger(service)
            serviceMessenger = remote
            sendToService(BackgroundSyncService.MSG_REGISTER_CLIENT)
            pendingBgEnabled?.let { enabled ->
                pendingBgEnabled = null
                applyBackgroundSetting(enabled)
            }
            if (pendingDisconnectIds.isNotEmpty()) {
                val copy = pendingDisconnectIds.toList()
                pendingDisconnectIds.clear()
                copy.forEach { disconnect(it) }
            }
            pendingSyncAddrs?.let { addrs ->
                pendingSyncAddrs = null
                dispatchSyncPcs(addrs)
            }
            if (pendingWakeRequested) {
                val target = pendingWakeTargetId
                pendingWakeRequested = false
                pendingWakeTargetId = null
                wakeOfflineWorkers(target)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceMessenger = null
            onlineIdsRef.set(emptySet())
            listeners.forEach { it.onSyncUpdated() }
        }
    }

    fun acquireBind() {
        mainHandler.post {
            bindRefs++
            if (!isBound) {
                val intent = Intent(appContext, BackgroundSyncService::class.java)
                isBound = runCatching {
                    appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
                }.getOrDefault(false)
            }
        }
    }

    fun releaseBind() {
        mainHandler.post {
            bindRefs = (bindRefs - 1).coerceAtLeast(0)
            if (bindRefs == 0 && isBound) {
                sendToService(BackgroundSyncService.MSG_UNREGISTER_CLIENT)
                runCatching { appContext.unbindService(connection) }
                isBound = false
                serviceMessenger = null
            }
        }
    }

    fun addListener(listener: Listener) {
        listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun onlinePcIds(): Set<String> = onlineIdsRef.get()

    fun discoveredAddrs(): Map<String, String> = discoveredAddrsRef.get()

    fun syncWithPairedPcs(pcs: List<StoredPc>, discoveredAddrs: Map<String, String>) {
        if (serviceMessenger == null) {
            pendingSyncAddrs = HashMap(discoveredAddrs)
            return
        }
        dispatchSyncPcs(discoveredAddrs)
    }

    fun wakeOfflineWorkers(targetPcId: String? = null) {
        if (serviceMessenger == null) {
            pendingWakeRequested = true
            pendingWakeTargetId = targetPcId
            return
        }
        val data = Bundle().apply {
            if (targetPcId != null) putString(BackgroundSyncService.KEY_PC_ID, targetPcId)
        }
        sendToService(BackgroundSyncService.MSG_WAKE_WORKERS, data)
    }

    fun disconnect(pcId: String) {
        onlineIdsRef.set(onlineIdsRef.get() - pcId)
        if (serviceMessenger == null) {
            pendingDisconnectIds.add(pcId)
            return
        }
        val data = Bundle().apply { putString(BackgroundSyncService.KEY_PC_ID, pcId) }
        sendToService(BackgroundSyncService.MSG_DISCONNECT_PC, data)
    }

    fun applyBackgroundSetting(enabled: Boolean) {
        if (serviceMessenger == null) {
            pendingBgEnabled = enabled
            return
        }
        val data = Bundle().apply { putBoolean(BackgroundSyncService.KEY_ENABLED, enabled) }
        sendToService(BackgroundSyncService.MSG_APPLY_BG_SETTING, data)
    }

    private fun dispatchSyncPcs(discoveredAddrs: Map<String, String>) {
        val keys = ArrayList<String>(discoveredAddrs.size)
        val vals = ArrayList<String>(discoveredAddrs.size)
        for ((k, v) in discoveredAddrs) {
            keys.add(k)
            vals.add(v)
        }
        val data = Bundle().apply {
            putStringArrayList(BackgroundSyncService.KEY_ADDR_KEYS, keys)
            putStringArrayList(BackgroundSyncService.KEY_ADDR_VALS, vals)
        }
        sendToService(BackgroundSyncService.MSG_SYNC_PCS, data)
    }

    private fun sendToService(what: Int, data: Bundle? = null) {
        val remote = serviceMessenger ?: return
        val msg = Message.obtain(null, what).apply {
            replyTo = clientMessenger
            if (data != null) this.data = data
        }
        runCatching { remote.send(msg) }
    }
}
