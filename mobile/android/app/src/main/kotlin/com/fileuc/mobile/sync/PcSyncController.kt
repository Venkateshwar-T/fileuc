package com.fileuc.mobile.sync

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.fileuc.mobile.DirectShareUpdater
import com.fileuc.mobile.network.InternetDropzoneClient
import com.fileuc.mobile.network.LanNetworkMonitor
import com.fileuc.mobile.network.LanNetworkState
import com.fileuc.mobile.network.LanReachability
import com.fileuc.mobile.network.ProbeResult
import com.fileuc.mobile.security.DeviceStore
import com.fileuc.mobile.security.StoredPc
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Shared Compose connection & reachability state holder across MainActivity, QuickPanelActivity,
 * and ShareActivity. Consolidates:
 * - Async DeviceStore loading + pcsUri change observation
 * - `:sync` WebSocket presence + NSD endpoint updates (without duplicate UI NsdScanners)
 * - OS network monitoring + DoH cache invalidation on network switches
 * - Batch LAN reachability probing (skipping PCs already online via WebSocket)
 */
class PcSyncState(
    private val syncManager: SyncClient,
    private val onRequestProbe: () -> Unit
) {
    var pairedPcs by mutableStateOf<List<StoredPc>>(emptyList())
        internal set
    var pcsLoaded by mutableStateOf(false)
        internal set
    var discoveredAddrs by mutableStateOf<Map<String, String>>(emptyMap())
        internal set
    var onlineIds by mutableStateOf<Set<String>>(emptySet())
        internal set
    var lanState by mutableStateOf(LanNetworkState())
        internal set
    var checkingPcIds by mutableStateOf<Set<String>>(emptySet())
        internal set
    var pcFailureHints by mutableStateOf<Map<String, String>>(emptyMap())
        internal set

    fun updatePairedPcsLocal(next: List<StoredPc>) {
        pairedPcs = next
        pcsLoaded = true
    }

    fun markOnlineLocal(pcId: String) {
        onlineIds = onlineIds + pcId
        pcFailureHints = pcFailureHints - pcId
    }

    fun requestDiscoveryAndProbe(targetPcId: String? = null) {
        syncManager.wakeOfflineWorkers(targetPcId)
        onRequestProbe()
    }
}

fun readPhoneClipboard(context: Context): String {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    val clip = cm.primaryClip ?: return ""
    if (clip.itemCount <= 0) return ""
    return clip.getItemAt(0).coerceToText(context)?.toString().orEmpty()
}

@Composable
fun rememberPcSyncState(
    context: Context,
    store: DeviceStore,
    syncManager: SyncClient,
    onRemoteUnpair: ((pcId: String, pcName: String) -> Unit)? = null,
    onNetworkEpochChanged: (() -> Unit)? = null,
    onStatusMessage: ((String) -> Unit)? = null
): PcSyncState {
    val scope = rememberCoroutineScope()
    var probeTrigger by remember { mutableIntStateOf(0) }
    val state = remember(syncManager) {
        PcSyncState(syncManager = syncManager) { probeTrigger++ }.apply {
            DeviceStore.getCachedPcsOrNull()?.let { cached ->
                pairedPcs = cached
                pcsLoaded = true
            }
            onlineIds = syncManager.onlinePcIds()
            discoveredAddrs = syncManager.discoveredAddrs()
        }
    }

    LaunchedEffect(Unit) {
        val loaded = withContext(Dispatchers.IO) { store.getPairedPcs() }
        state.pairedPcs = loaded
        state.pcsLoaded = true
    }

    DisposableEffect(syncManager) {
        val listener = object : SyncClient.Listener {
            override fun onSyncUpdated() {
                state.onlineIds = syncManager.onlinePcIds()
                scope.launch(Dispatchers.IO) {
                    val fresh = store.getPairedPcs()
                    withContext(Dispatchers.Main) {
                        if (fresh != state.pairedPcs) state.pairedPcs = fresh
                    }
                }
            }

            override fun onDiscoveredAddrsUpdated(addrs: Map<String, String>) {
                if (addrs != state.discoveredAddrs) {
                    state.discoveredAddrs = addrs
                }
            }

            override fun onPcUnpairedRemotely(pcId: String, pcName: String) {
                state.onlineIds = syncManager.onlinePcIds()
                scope.launch(Dispatchers.IO) {
                    val fresh = store.getPairedPcs()
                    withContext(Dispatchers.Main) {
                        state.pairedPcs = fresh
                        onRemoteUnpair?.invoke(pcId, pcName)
                    }
                }
            }
        }
        syncManager.addListener(listener)
        onDispose { syncManager.removeListener(listener) }
    }

    DisposableEffect(context) {
        val pcsObserver: () -> Unit = {
            scope.launch(Dispatchers.IO) {
                val fresh = store.getPairedPcs()
                withContext(Dispatchers.Main) {
                    if (fresh != state.pairedPcs) {
                        state.pairedPcs = fresh
                        state.pcsLoaded = true
                    }
                }
            }
        }
        DeviceStore.addPcsListener(context, pcsObserver)
        onDispose { DeviceStore.removePcsListener(context, pcsObserver) }
    }

    DisposableEffect(context) {
        val monitor = LanNetworkMonitor(context) { next ->
            val prevEpoch = state.lanState.networkEpoch
            state.lanState = next
            if (next.networkEpoch != prevEpoch) {
                InternetDropzoneClient.invalidateDohCache()
                onNetworkEpochChanged?.invoke()
                syncManager.wakeOfflineWorkers()
            }
        }
        monitor.start()
        onDispose { monitor.stop() }
    }

    LaunchedEffect(
        state.pairedPcs,
        state.pcsLoaded,
        state.discoveredAddrs,
        state.lanState.status,
        state.lanState.networkEpoch,
        probeTrigger
    ) {
        if (!state.pcsLoaded) return@LaunchedEffect
        val snapshotPcs = state.pairedPcs
        syncManager.syncWithPairedPcs(snapshotPcs, state.discoveredAddrs)
        if (snapshotPcs.isEmpty()) {
            state.checkingPcIds = emptySet()
            state.pcFailureHints = emptyMap()
            state.onlineIds = emptySet()
            return@LaunchedEffect
        }

        val currentOnline = syncManager.onlinePcIds()
        val offlinePcs = snapshotPcs.filterNot { currentOnline.contains(it.pcId) }
        if (offlinePcs.isEmpty()) {
            state.checkingPcIds = emptySet()
            state.pcFailureHints = emptyMap()
            state.onlineIds = currentOnline
            return@LaunchedEffect
        }

        state.checkingPcIds = offlinePcs.map { it.pcId }.toSet()
        val credsList = offlinePcs.map { pc ->
            Triple(
                pc.pcId,
                pc.pcName,
                Triple(state.discoveredAddrs[pc.pcId] ?: pc.endpoint, pc.certFp, pc.deviceToken)
            )
        }
        val results = withContext(Dispatchers.IO) {
            LanReachability.probeBatch(credsList, state.lanState)
        }

        val reachable = mutableSetOf<String>().apply { addAll(syncManager.onlinePcIds()) }
        val nextHints = mutableMapOf<String, String>()
        var revokedName: String? = null
        val toRevoke = mutableListOf<StoredPc>()

        for (pc in offlinePcs) {
            when (val res = results[pc.pcId]) {
                is ProbeResult.Reachable -> reachable.add(pc.pcId)
                is ProbeResult.AuthRevoked -> {
                    syncManager.disconnect(pc.pcId)
                    toRevoke.add(pc)
                    revokedName = pc.pcName
                }
                is ProbeResult.Unreachable -> {
                    if (!reachable.contains(pc.pcId)) {
                        nextHints[pc.pcId] = res.issue.shortHint
                    }
                }
                null -> Unit
            }
        }

        if (toRevoke.isNotEmpty()) {
            val refreshed = withContext(Dispatchers.IO) {
                toRevoke.forEach { store.removePairedPc(it.pcId) }
                store.getPairedPcs().also { list ->
                    DirectShareUpdater.refresh(context, list)
                }
            }
            state.pairedPcs = refreshed
        }

        state.checkingPcIds = emptySet()
        state.pcFailureHints = nextHints
        state.onlineIds = reachable
        if (revokedName != null) {
            onStatusMessage?.invoke("$revokedName unpaired this phone.")
        }
    }

    return state
}
