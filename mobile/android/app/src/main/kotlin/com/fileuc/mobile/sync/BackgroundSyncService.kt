package com.fileuc.mobile.sync

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.fileuc.mobile.discovery.NsdScanner
import com.fileuc.mobile.network.LanNetworkMonitor
import com.fileuc.mobile.network.LanNetworkState
import com.fileuc.mobile.network.LanStatus
import com.fileuc.mobile.notifications.NotifyHelper
import com.fileuc.mobile.security.DeviceStore
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Isolated `:sync` process service that is the sole owner of [SyncSessionManager] WebSockets.
 * Runs as a Wi-Fi-scoped foreground service when background sync is enabled (surviving UI Recents
 * swipes when the ROM only kills UI tasks), or as a bound-only service while the UI is open.
 */
class BackgroundSyncService : Service() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val syncManager by lazy { SyncSessionManager(applicationContext) }
    private val clients = CopyOnWriteArraySet<Messenger>()

    @Volatile
    private var boundClientCount = 0
    private var active = false
    private var startedInForeground = false
    private var monitor: LanNetworkMonitor? = null
    private var nsdScanner: NsdScanner? = null
    private var lanState = LanNetworkState()
    private var discoveredAddrs: Map<String, String> = emptyMap()
    private var lastNotificationText: String? = null
    private var stopBurstRunnable: Runnable? = null

    private fun hasNoClients(): Boolean = clients.isEmpty() && boundClientCount <= 0

    private val pcsStoreListener: () -> Unit = {
        mainHandler.post {
            val store = DeviceStore(this@BackgroundSyncService)
            val pcs = store.getPairedPcs()
            syncManager.syncWithPairedPcs(pcs, discoveredAddrs)
            if (pcs.isEmpty() || !store.isBackgroundSyncEnabled()) {
                dropForegroundIfNeeded()
                if (hasNoClients()) stopForegroundAndExit()
            } else {
                refreshForegroundNotification()
            }
        }
    }

    private val syncListener = object : SyncSessionManager.Listener {
        override fun onSyncUpdated() {
            broadcastOnlineIds()
            refreshForegroundNotification()
        }

        override fun onPcUnpairedRemotely(pcId: String, pcName: String) {
            broadcastToClients(MSG_PC_UNPAIRED, Bundle().apply {
                putString(KEY_PC_ID, pcId)
                putString(KEY_PC_NAME, pcName)
            })
            val store = DeviceStore(this@BackgroundSyncService)
            val pcs = store.getPairedPcs()
            if (pcs.isEmpty() || !store.isBackgroundSyncEnabled()) {
                dropForegroundIfNeeded()
                if (hasNoClients()) stopForegroundAndExit()
            } else {
                refreshForegroundNotification()
            }
        }
    }

    private val incomingHandler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            when (msg.what) {
                MSG_REGISTER_CLIENT -> {
                    msg.replyTo?.let { client ->
                        clients.add(client)
                        sendOnlineIdsTo(client)
                        sendDiscoveredAddrsTo(client)
                    }
                }
                MSG_UNREGISTER_CLIENT -> {
                    msg.replyTo?.let { clients.remove(it) }
                }
                MSG_SYNC_PCS -> {
                    val keys = msg.data.getStringArrayList(KEY_ADDR_KEYS)
                    val vals = msg.data.getStringArrayList(KEY_ADDR_VALS)
                    if (keys != null && vals != null && keys.size == vals.size) {
                        val merged = HashMap(discoveredAddrs)
                        for (i in keys.indices) {
                            val ep = vals[i]
                            if (ep.isNotBlank()) merged[keys[i]] = ep
                        }
                        discoveredAddrs = merged
                    }
                    syncActivePcs()
                }
                MSG_WAKE_WORKERS -> {
                    val targetId = msg.data.getString(KEY_PC_ID)
                    if (lanState.status == LanStatus.WIFI_READY) {
                        triggerNsdBurst()
                    }
                    syncManager.wakeOfflineWorkers(targetId)
                }
                MSG_DISCONNECT_PC -> {
                    val pcId = msg.data.getString(KEY_PC_ID)
                    if (!pcId.isNullOrBlank()) syncManager.disconnect(pcId)
                }
                MSG_APPLY_BG_SETTING -> {
                    val enabled = msg.data.getBoolean(KEY_ENABLED, true)
                    if (!enabled) {
                        dropForegroundIfNeeded()
                        if (hasNoClients()) stopForegroundAndExit()
                    }
                }
            }
        }
    }

    private val serviceMessenger = Messenger(incomingHandler)

    override fun onBind(intent: Intent?): IBinder {
        boundClientCount++
        NotifyHelper.ensureChannels(this)
        ensureActive()
        syncActivePcs()
        return serviceMessenger.binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        boundClientCount = 0
        clients.clear()
        val store = DeviceStore(this)
        if (!startedInForeground || !store.isBackgroundSyncEnabled() || store.getPairedPcs().isEmpty()) {
            stopForegroundAndExit()
        }
        return false
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        NotifyHelper.ensureChannels(this)

        // Promote promptly before potentially calling stopSelf() to satisfy Android 12+ FGS contract.
        promoteForeground(buildStatusText())

        val store = DeviceStore(this)
        if (!store.isBackgroundSyncEnabled() || store.getPairedPcs().isEmpty()) {
            dropForegroundIfNeeded()
            if (hasNoClients()) stopForegroundAndExit()
            return START_NOT_STICKY
        }

        ensureActive()
        if (lanState.status == LanStatus.WIFI_READY || !hasNoClients()) {
            syncActivePcs()
        }

        return START_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android 15 (API 35) dataSync 6h runtime limit: cleanly tear down and stop.
        stopForegroundAndExit()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        val store = DeviceStore(this)
        if (!store.isBackgroundSyncEnabled() || store.getPairedPcs().isEmpty()) {
            return
        }
        if (lanState.status == LanStatus.WIFI_READY) {
            syncActivePcs()
            syncManager.wakeOfflineWorkers()
        }
        refreshForegroundNotification()
    }

    override fun onDestroy() {
        teardown()
        super.onDestroy()
    }

    private fun ensureActive() {
        if (active) return
        active = true
        syncManager.addListener(syncListener)
        DeviceStore.addPcsListener(this, pcsStoreListener)
        startNetworkMonitor()
    }

    private fun promoteForeground(statusText: String) {
        startedInForeground = true
        lastNotificationText = statusText
        val notification = NotifyHelper.buildBackgroundStatusNotification(this, statusText)
        val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgType)
    }

    private fun dropForegroundIfNeeded() {
        startedInForeground = false
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    private fun refreshForegroundNotification() {
        if (!startedInForeground) return
        val nextText = buildStatusText()
        if (nextText == lastNotificationText) return
        lastNotificationText = nextText
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, NotifyHelper.buildBackgroundStatusNotification(this, nextText))
    }

    private fun buildStatusText(): String {
        val pcs = DeviceStore(this).getPairedPcs()
        if (pcs.isEmpty()) return "No paired computers"
        if (lanState.status != LanStatus.WIFI_READY) {
            return if (lanState.status == LanStatus.CELLULAR_ONLY) {
                "Paused off Wi-Fi"
            } else {
                "Waiting for Wi-Fi"
            }
        }
        return if (syncManager.onlinePcIds().isNotEmpty()) {
            "Ready to share files & clipboard"
        } else {
            "Ready on Wi-Fi"
        }
    }

    private fun startNetworkMonitor() {
        var lastEpoch = -1L
        var lastStatus: LanStatus? = null

        val netMonitor = LanNetworkMonitor(this) { next ->
            val prevStatus = lastStatus
            val prevEpoch = lastEpoch
            lanState = next
            lastStatus = next.status
            lastEpoch = next.networkEpoch

            mainHandler.post {
                val store = DeviceStore(this)
                val shouldKeepBg = store.isBackgroundSyncEnabled() && store.getPairedPcs().isNotEmpty()
                if (!shouldKeepBg && hasNoClients()) {
                    stopForegroundAndExit()
                    return@post
                }

                if (next.status == LanStatus.WIFI_READY) {
                    if (prevStatus != LanStatus.WIFI_READY || next.networkEpoch != prevEpoch) {
                        triggerNsdBurst()
                        syncActivePcs()
                        syncManager.wakeOfflineWorkers()
                    }
                } else {
                    stopNsdBurst()
                    if (hasNoClients()) {
                        syncManager.stopAll()
                    }
                }
                refreshForegroundNotification()
            }
        }
        monitor = netMonitor
        netMonitor.start()
    }

    private fun triggerNsdBurst() {
        stopNsdBurst()
        val scanner = NsdScanner(this) { map ->
            if (map != discoveredAddrs) {
                discoveredAddrs = map
                val store = DeviceStore(this)
                for ((pcId, ep) in map) {
                    store.updatePcEndpoint(pcId, ep)
                }
                broadcastDiscoveredAddrs()
                flushPendingUnpairsAsync(store, map)
                if (lanState.status == LanStatus.WIFI_READY || !hasNoClients()) {
                    syncActivePcs()
                }
            }
        }
        nsdScanner = scanner
        scanner.start()

        val stopTask = Runnable { stopNsdBurst() }
        stopBurstRunnable = stopTask
        mainHandler.postDelayed(stopTask, NSD_BURST_MS)
    }

    private fun flushPendingUnpairsAsync(store: DeviceStore, discovered: Map<String, String>) {
        val pending = store.getPendingUnpairs()
        if (pending.isEmpty()) return
        Thread({
            for (item in pending) {
                val liveEp = discovered[item.pcId] ?: item.endpoint
                if (liveEp.isBlank()) continue
                try {
                    uniffi.fileuc_mobile_core.unpairFromPc(liveEp, item.certFp, item.deviceToken)
                    store.removePendingUnpair(item.pcId)
                } catch (_: uniffi.fileuc_mobile_core.MobileCoreException.Auth) {
                    store.removePendingUnpair(item.pcId)
                } catch (_: Exception) {
                }
            }
        }, "fileuc-pending-unpairs").start()
    }

    private fun stopNsdBurst() {
        stopBurstRunnable?.let { mainHandler.removeCallbacks(it) }
        stopBurstRunnable = null
        nsdScanner?.stop()
        nsdScanner = null
    }

    private fun syncActivePcs() {
        val store = DeviceStore(this)
        val pcs = store.getPairedPcs()
        if (pcs.isEmpty() || (!store.isBackgroundSyncEnabled() && hasNoClients())) {
            syncManager.stopAll()
            return
        }
        if (lanState.status != LanStatus.WIFI_READY && hasNoClients()) {
            return
        }
        syncManager.syncWithPairedPcs(pcs, discoveredAddrs)
    }

    private fun stopForegroundAndExit() {
        dropForegroundIfNeeded()
        teardown()
        stopSelf()
    }

    private fun teardown() {
        if (!active) return
        active = false
        syncManager.removeListener(syncListener)
        DeviceStore.removePcsListener(this, pcsStoreListener)
        stopNsdBurst()
        monitor?.stop()
        monitor = null
        syncManager.stopAll()
    }

    private fun broadcastOnlineIds() {
        val payload = Bundle().apply {
            putStringArrayList(KEY_ONLINE_IDS, ArrayList(syncManager.onlinePcIds()))
        }
        broadcastToClients(MSG_SYNC_UPDATED, payload)
    }

    private fun sendOnlineIdsTo(client: Messenger) {
        val payload = Bundle().apply {
            putStringArrayList(KEY_ONLINE_IDS, ArrayList(syncManager.onlinePcIds()))
        }
        val msg = Message.obtain(null, MSG_SYNC_UPDATED).apply { data = payload }
        runCatching { client.send(msg) }.onFailure { clients.remove(client) }
    }

    private fun buildDiscoveredBundle(): Bundle {
        val keys = ArrayList<String>(discoveredAddrs.size)
        val vals = ArrayList<String>(discoveredAddrs.size)
        for ((k, v) in discoveredAddrs) {
            keys.add(k)
            vals.add(v)
        }
        return Bundle().apply {
            putStringArrayList(KEY_ADDR_KEYS, keys)
            putStringArrayList(KEY_ADDR_VALS, vals)
        }
    }

    private fun broadcastDiscoveredAddrs() {
        broadcastToClients(MSG_NSD_UPDATED, buildDiscoveredBundle())
    }

    private fun sendDiscoveredAddrsTo(client: Messenger) {
        val msg = Message.obtain(null, MSG_NSD_UPDATED).apply { data = buildDiscoveredBundle() }
        runCatching { client.send(msg) }.onFailure { clients.remove(client) }
    }

    private fun broadcastToClients(what: Int, data: Bundle) {
        for (client in clients) {
            val msg = Message.obtain(null, what).apply { this.data = Bundle(data) }
            runCatching { client.send(msg) }.onFailure { clients.remove(client) }
        }
    }

    companion object {
        private const val NOTIFICATION_ID = 9401
        private const val NSD_BURST_MS = 12_000L

        const val MSG_REGISTER_CLIENT = 1
        const val MSG_UNREGISTER_CLIENT = 2
        const val MSG_SYNC_PCS = 3
        const val MSG_WAKE_WORKERS = 4
        const val MSG_DISCONNECT_PC = 5
        const val MSG_APPLY_BG_SETTING = 6
        const val MSG_SYNC_UPDATED = 10
        const val MSG_PC_UNPAIRED = 11
        const val MSG_NSD_UPDATED = 12

        const val KEY_ONLINE_IDS = "onlineIds"
        const val KEY_PC_ID = "pcId"
        const val KEY_PC_NAME = "pcName"
        const val KEY_ENABLED = "enabled"
        const val KEY_ADDR_KEYS = "addrKeys"
        const val KEY_ADDR_VALS = "addrVals"

        /**
         * Ensures BackgroundSyncService runs in foreground iff the user enabled background sync
         * and at least one PC is paired; otherwise cancels background foreground execution.
         */
        fun syncState(context: Context) {
            val appCtx = context.applicationContext
            val store = DeviceStore(appCtx)
            if (store.isBackgroundSyncEnabled() && store.getPairedPcs().isNotEmpty()) {
                runCatching {
                    ContextCompat.startForegroundService(
                        appCtx,
                        Intent(appCtx, BackgroundSyncService::class.java)
                    )
                }
            } else {
                stop(appCtx)
            }
        }

        /** Stops BackgroundSyncService cleanly without triggering foreground-start timeouts. */
        fun stop(context: Context) {
            val appCtx = context.applicationContext
            runCatching {
                appCtx.stopService(Intent(appCtx, BackgroundSyncService::class.java))
            }
        }
    }
}
