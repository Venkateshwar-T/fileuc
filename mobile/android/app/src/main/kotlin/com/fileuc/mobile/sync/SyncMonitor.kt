package com.fileuc.mobile.sync

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.fileuc.mobile.DirectFileDownloader
import com.fileuc.mobile.DirectShareUpdater
import com.fileuc.mobile.notifications.NotifyHelper
import com.fileuc.mobile.security.DeviceStore
import com.fileuc.mobile.security.StoredPc
import uniffi.fileuc_mobile_core.IncomingPushEvent
import uniffi.fileuc_mobile_core.MobileCoreException
import uniffi.fileuc_mobile_core.SyncEventListener
import uniffi.fileuc_mobile_core.connectPcEventStream
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * App-scoped WebSocket sync supervisor with exponential backoff reconnection,
 * main-thread listener callbacks, and authoritative remote unpair handling.
 */
class SyncSessionManager(private val appContext: Context) {
    interface Listener {
        fun onSyncUpdated() {}
        fun onPcUnpairedRemotely(pcId: String, pcName: String) {}
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val activeWorkers = ConcurrentHashMap<String, WorkerEntry>()
    private val connectedEntries = ConcurrentHashMap<String, WorkerEntry>()
    private val listeners = CopyOnWriteArraySet<Listener>()
    private val downloadExecutor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "fileuc-auto-dl").apply { isDaemon = true }
    }
    private val seenOffers = Collections.synchronizedSet(LinkedHashSet<String>())

    private data class WorkerEntry(
        val pc: StoredPc,
        val stopFlag: AtomicBoolean,
        val wakeRequested: AtomicBoolean = AtomicBoolean(false),
        val wakeLock: Any = Any()
    )

    fun addListener(listener: Listener) {
        listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun syncWithPairedPcs(pcs: List<StoredPc>, discoveredAddrs: Map<String, String>) {
        val targetMap = pcs.associateBy { it.pcId }

        // Stop workers for removed PCs
        for (existingId in activeWorkers.keys.toList()) {
            if (!targetMap.containsKey(existingId)) {
                disconnect(existingId)
            }
        }

        // Start or refresh workers when endpoint changed
        for (pc in pcs) {
            val resolvedEndpoint = discoveredAddrs[pc.pcId]?.takeIf { it.isNotBlank() } ?: pc.endpoint
            val resolvedPc = pc.copy(endpoint = resolvedEndpoint)
            val existing = activeWorkers[pc.pcId]
            if (existing != null) {
                if (existing.pc.endpoint == resolvedEndpoint &&
                    existing.pc.deviceToken == resolvedPc.deviceToken
                ) {
                    continue
                }
                existing.stopFlag.set(true)
                @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
                synchronized(existing.wakeLock) {
                    (existing.wakeLock as Object).notifyAll()
                }
                activeWorkers.remove(pc.pcId)
            }
            startWorker(resolvedPc)
        }
    }

    private fun startWorker(pc: StoredPc) {
        val stopFlag = AtomicBoolean(false)
        val entry = WorkerEntry(pc, stopFlag)
        if (activeWorkers.putIfAbsent(pc.pcId, entry) != null) return

        Thread({
            var backoffMs = 1000L
            while (!stopFlag.get()) {
                val store = DeviceStore(appContext)
                val stillPaired = store.getPairedPcs().any { it.pcId == pc.pcId }
                if (!stillPaired) break

                val latestPc = store.getPairedPcs().firstOrNull { it.pcId == pc.pcId } ?: break
                val endpoint = if (pc.endpoint.isNotBlank()) pc.endpoint else latestPc.endpoint
                val pcName = latestPc.pcName
                var disconnectedByAuth = false

                try {
                    connectPcEventStream(
                        endpoint = endpoint,
                        certFp = latestPc.certFp,
                        deviceToken = latestPc.deviceToken,
                        listener = object : SyncEventListener {
                            override fun onEvent(event: IncomingPushEvent) {
                                when (event) {
                                    is IncomingPushEvent.Connected -> {
                                        backoffMs = 1000L
                                        if (!stopFlag.get() && activeWorkers[pc.pcId] === entry) {
                                            connectedEntries[pc.pcId] = entry
                                            notifyUpdated()
                                        }
                                    }
                                    is IncomingPushEvent.Clipboard -> {
                                        store.addHistory(
                                            if (event.isLink) "Link from $pcName" else "Clipboard from $pcName",
                                            event.text.take(64),
                                            isOutgoing = false,
                                            actionType = if (event.isLink) {
                                                DeviceStore.ACTION_OPEN_URL
                                            } else {
                                                DeviceStore.ACTION_COPY_TEXT
                                            },
                                            actionTarget = event.text
                                        )
                                        NotifyHelper.postIncomingClipboard(
                                            appContext,
                                            pcName,
                                            event.text,
                                            event.isLink
                                        )
                                        notifyUpdated()
                                    }
                                    is IncomingPushEvent.FileOffer -> {
                                        val offerKey = "${pc.pcId}|${event.offerId}|${event.downloadPath}"
                                        val shouldStart = synchronized(seenOffers) {
                                            if (seenOffers.size > 200) {
                                                val it = seenOffers.iterator()
                                                if (it.hasNext()) {
                                                    it.next()
                                                    it.remove()
                                                }
                                            }
                                            seenOffers.add(offerKey)
                                        }
                                        if (shouldStart) {
                                            val resolvedEp = endpoint
                                            downloadExecutor.execute {
                                                DirectFileDownloader.downloadAndSave(
                                                    appContext = appContext,
                                                    pcId = pc.pcId,
                                                    rawName = event.fileName,
                                                    downloadPath = event.downloadPath,
                                                    liveEndpointOverride = resolvedEp
                                                )
                                            }
                                        }
                                    }
                                    is IncomingPushEvent.Unpaired -> {
                                        disconnectedByAuth = true
                                        stopFlag.set(true)
                                        val currentToken = store.getPairedPcs().firstOrNull { it.pcId == pc.pcId }?.deviceToken
                                        if (activeWorkers[pc.pcId] === entry && currentToken == latestPc.deviceToken) {
                                            handleRemoteUnpair(pc.pcId, pcName)
                                        }
                                    }
                                }
                            }

                            override fun shouldStop(): Boolean = stopFlag.get()
                        }
                    )
                } catch (_: MobileCoreException.Auth) {
                    disconnectedByAuth = true
                    stopFlag.set(true)
                    val currentToken = store.getPairedPcs().firstOrNull { it.pcId == pc.pcId }?.deviceToken
                    if (activeWorkers[pc.pcId] === entry && currentToken == latestPc.deviceToken) {
                        handleRemoteUnpair(pc.pcId, pcName)
                    }
                } catch (_: Exception) {
                } finally {
                    if (connectedEntries.remove(pc.pcId, entry)) {
                        notifyUpdated()
                    }
                }

                if (stopFlag.get() || disconnectedByAuth) break

                if (entry.wakeRequested.compareAndSet(true, false)) {
                    backoffMs = 1000L
                    continue
                }

                @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
                synchronized(entry.wakeLock) {
                    if (!stopFlag.get() && !entry.wakeRequested.compareAndSet(true, false)) {
                        runCatching { (entry.wakeLock as Object).wait(backoffMs) }
                    }
                }
                if (entry.wakeRequested.compareAndSet(true, false)) {
                    backoffMs = 1000L
                } else {
                    backoffMs = (backoffMs * 2).coerceAtMost(60_000L)
                }
            }

            activeWorkers.remove(pc.pcId, entry)
            connectedEntries.remove(pc.pcId, entry)
            notifyUpdated()
        }, "fileuc-ws-${pc.pcId.take(6)}").start()
    }

    private fun handleRemoteUnpair(pcId: String, pcName: String) {
        val store = DeviceStore(appContext)
        store.removePairedPc(pcId)
        DirectShareUpdater.refresh(appContext, store.getPairedPcs())
        mainHandler.post {
            listeners.forEach { it.onPcUnpairedRemotely(pcId, pcName) }
        }
    }

    private fun notifyUpdated() {
        mainHandler.post {
            listeners.forEach { it.onSyncUpdated() }
        }
    }

    fun wakeOfflineWorkers(targetPcId: String? = null) {
        for ((pcId, entry) in activeWorkers) {
            if (targetPcId != null && pcId != targetPcId) continue
            if (!connectedEntries.containsKey(pcId)) {
                entry.wakeRequested.set(true)
                @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
                synchronized(entry.wakeLock) {
                    (entry.wakeLock as Object).notifyAll()
                }
            }
        }
    }

    fun disconnect(pcId: String) {
        activeWorkers.remove(pcId)?.let { entry ->
            entry.stopFlag.set(true)
            @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
            synchronized(entry.wakeLock) {
                (entry.wakeLock as Object).notifyAll()
            }
        }
        if (connectedEntries.remove(pcId) != null) {
            notifyUpdated()
        }
    }

    fun onlinePcIds(): Set<String> = HashSet(connectedEntries.keys)

    fun stopAll() {
        activeWorkers.values.forEach { entry ->
            entry.stopFlag.set(true)
            @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
            synchronized(entry.wakeLock) {
                (entry.wakeLock as Object).notifyAll()
            }
        }
        activeWorkers.clear()
        connectedEntries.clear()
    }
}
