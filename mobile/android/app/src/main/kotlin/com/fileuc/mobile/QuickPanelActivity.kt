package com.fileuc.mobile

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.fileuc.mobile.network.InternetDropzoneClient
import com.fileuc.mobile.network.LanReachability
import com.fileuc.mobile.network.LanStatus
import com.fileuc.mobile.network.ProbeResult
import com.fileuc.mobile.security.DeviceStore
import com.fileuc.mobile.security.StoredPc
import com.fileuc.mobile.sync.BackgroundSyncService
import com.fileuc.mobile.sync.readPhoneClipboard
import com.fileuc.mobile.sync.rememberPcSyncState
import com.fileuc.mobile.ui.FileUCEmerald
import com.fileuc.mobile.ui.FileUCTheme
import com.fileuc.mobile.ui.FileUCViolet
import com.fileuc.mobile.ui.NativeReceivePortalView
import com.fileuc.mobile.ui.NativeSharePortalView
import com.fileuc.mobile.ui.QrScannerPanel
import com.fileuc.mobile.ui.ThemeStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.fileuc_mobile_core.MobileCoreException
import uniffi.fileuc_mobile_core.ScannedQrAction
import uniffi.fileuc_mobile_core.TransferTarget
import uniffi.fileuc_mobile_core.notifyReceiveDropzoneConnected
import uniffi.fileuc_mobile_core.parseScannedQr
import uniffi.fileuc_mobile_core.sendTextMessage

/**
 * Quick Actions Bottom Sheet launched from the Quick Settings tile or the persistent
 * status notification so users can forward copied text, send files, or scan Share/Receive QRs
 * without opening the full dashboard.
 */
class QuickPanelActivity : ComponentActivity() {
    private var systemUiModeState by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        val initialMode = ThemeStore.getMode(this)
        systemUiModeState = resources.configuration.uiMode
        val initialDark = ThemeStore.resolveIsDark(systemUiModeState, initialMode)
        super.onCreate(savedInstanceState)
        ThemeStore.applyWindowBars(window, initialDark, translucent = true)

        setContent {
            val mode = ThemeStore.getMode(this@QuickPanelActivity)
            val isDark = ThemeStore.resolveIsDark(systemUiModeState, mode)
            LaunchedEffect(isDark) {
                ThemeStore.applyWindowBars(window, isDark, translucent = true)
            }
            FileUCTheme(darkTheme = isDark) {
                QuickPanelSheetContent(onDismiss = { finish() })
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        systemUiModeState = newConfig.uiMode
    }

    override fun onStart() {
        super.onStart()
        (applicationContext as FileUCApp).onUiStarted()
        BackgroundSyncService.syncState(this)
    }

    override fun onStop() {
        (applicationContext as FileUCApp).onUiStopped()
        super.onStop()
    }
}

private sealed interface QuickSheetRoute {
    data object Hub : QuickSheetRoute
    data object Scanner : QuickSheetRoute
    data class ReceivePortal(val dropzone: ScannedQrAction.ReceiveDropzone) : QuickSheetRoute
    data class SharePortal(
        val portal: ScannedQrAction.SharePortal,
        val info: InternetDropzoneClient.SharePortalInfo
    ) : QuickSheetRoute
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun QuickPanelSheetContent(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { DeviceStore(context) }
    val syncManager = remember { (context.applicationContext as FileUCApp).syncClient }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var route by remember { mutableStateOf<QuickSheetRoute>(QuickSheetRoute.Hub) }

    var selectedPcIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var hasUserToggledSelection by remember { mutableStateOf(false) }

    var probingPcId by remember { mutableStateOf<String?>(null) }
    var loadingQrInfo by remember { mutableStateOf(false) }
    var statusBanner by remember { mutableStateOf<Pair<Boolean, String>?>(null) } // isError to msg
    var clipSentDone by remember { mutableStateOf(false) }

    var pendingPickMode by remember { mutableStateOf<String?>(null) } // "single:<pcId>", "multi", or "portal"
    var activePortalReceive by remember { mutableStateOf<ScannedQrAction.ReceiveDropzone?>(null) }
    var receiveFileLabel by remember { mutableStateOf<String?>(null) }

    val pcState = rememberPcSyncState(
        context = context,
        store = store,
        syncManager = syncManager,
        onRemoteUnpair = { _, pcName ->
            statusBanner = true to "$pcName unpaired this phone."
        },
        onStatusMessage = { msg -> statusBanner = true to msg }
    )
    val pairedPcs = pcState.pairedPcs
    val pcsLoaded = pcState.pcsLoaded
    val discoveredAddrs = pcState.discoveredAddrs
    val onlineIds = pcState.onlineIds
    val lanState = pcState.lanState
    val checkingPcIds = pcState.checkingPcIds
    val pcFailureHints = remember { mutableStateMapOf<String, String>() }
    LaunchedEffect(pcState.pcFailureHints) {
        pcFailureHints.clear()
        pcFailureHints.putAll(pcState.pcFailureHints)
    }

    LaunchedEffect(clipSentDone) {
        if (clipSentDone) {
            delay(1800L)
            clipSentDone = false
        }
    }

    LaunchedEffect(receiveFileLabel) {
        if (receiveFileLabel == "Sent!") {
            delay(1800L)
            receiveFileLabel = null
        }
    }

    LaunchedEffect(Unit) {
        selectedPcIds = withContext(Dispatchers.IO) { store.getSelectedPcIds() }
    }

    val connectedPcs = remember(pairedPcs, onlineIds) {
        pairedPcs.filter { onlineIds.contains(it.pcId) }
    }

    LaunchedEffect(pairedPcs, onlineIds, pcsLoaded) {
        if (!pcsLoaded) return@LaunchedEffect
        val validIds = pairedPcs.map { it.pcId }.toSet()
        val pruned = selectedPcIds.intersect(validIds)
        val resolved = if (pairedPcs.size > 1 && connectedPcs.isNotEmpty()) {
            val hasConnectedSelection = pruned.any { id -> connectedPcs.any { it.pcId == id } }
            if (!hasConnectedSelection && !hasUserToggledSelection) {
                pruned + connectedPcs.first().pcId
            } else {
                pruned
            }
        } else {
            pruned
        }
        if (resolved != selectedPcIds) {
            selectedPcIds = resolved
            withContext(Dispatchers.IO) { store.setSelectedPcIds(resolved) }
        }
    }

    LaunchedEffect(route) {
        if (route is QuickSheetRoute.Scanner) {
            runCatching { sheetState.expand() }
        }
    }

    val filePickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        val mode = pendingPickMode
        pendingPickMode = null
        if (uris.isEmpty() || mode == null) return@rememberLauncherForActivityResult

        for (uri in uris) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }

        if (mode == "portal") {
            val dz = activePortalReceive ?: return@rememberLauncherForActivityResult
            if (!dz.isInternet && (lanState.status == LanStatus.CELLULAR_ONLY || lanState.status == LanStatus.OFFLINE)) {
                statusBanner = true to LanReachability.diagnoseNetworkError(
                    pcName = "QR Receiver",
                    rawError = "",
                    lanState = lanState,
                    isInternetTarget = false,
                    isLocalQrTarget = true
                ).detailMessage
                return@rememberLauncherForActivityResult
            }
            val workId = enqueueUriUpload(
                context = context,
                uris = uris,
                label = "QR Receiver",
                dropzone = dz,
                showToast = false,
                suppressErrorNotification = true
            )
            if (workId != null) {
                statusBanner = null
                receiveFileLabel = "Uploading ${uris.size} ${if (uris.size == 1) "file" else "files"}..."
                scope.launch {
                    val info = WorkManager.getInstance(context)
                        .getWorkInfoByIdFlow(workId)
                        .first { it != null && it.state.isFinished }
                    if (info?.state == WorkInfo.State.SUCCEEDED) {
                        receiveFileLabel = "Sent!"
                    } else {
                        receiveFileLabel = null
                        val err = info?.outputData?.getString(TransferWorker.KEY_ERROR_MSG)
                            ?.takeIf { it.isNotBlank() }
                            ?: "Upload failed. Check connection and try again."
                        statusBanner = true to err
                    }
                }
            }
            return@rememberLauncherForActivityResult
        }

        val targets = if (mode.startsWith("single:")) {
            val id = mode.removePrefix("single:")
            pairedPcs.filter { it.pcId == id }
        } else {
            pairedPcs.filter { onlineIds.contains(it.pcId) && selectedPcIds.contains(it.pcId) }
        }
        if (targets.isEmpty()) {
            statusBanner = true to "Select at least one connected PC first"
            return@rememberLauncherForActivityResult
        }
        for (pc in targets) {
            val ep = discoveredAddrs[pc.pcId] ?: pc.endpoint
            enqueueUriUpload(
                context,
                uris,
                pc.pcName,
                pc = pc.copy(endpoint = ep),
                showToast = targets.size == 1
            )
        }
        if (targets.size > 1) {
            Toast.makeText(context, "Sending to ${targets.size} PCs...", Toast.LENGTH_SHORT).show()
        }
        onDismiss()
    }

    fun sendCopiedClipboardToTargets(targets: List<StoredPc>) {
        statusBanner = null
        val clip = readPhoneClipboard(context).trim()
        if (clip.isEmpty()) {
            statusBanner = true to "Phone clipboard is empty"
            return
        }
        if (targets.isEmpty()) {
            statusBanner = true to "Select at least one connected PC first"
            return
        }
        val offlineSingle = targets.singleOrNull()?.takeIf { !onlineIds.contains(it.pcId) }
        if (offlineSingle != null &&
            (lanState.status == LanStatus.CELLULAR_ONLY || lanState.status == LanStatus.OFFLINE)
        ) {
            statusBanner = true to LanReachability.diagnoseNetworkError(offlineSingle.pcName, "", lanState).detailMessage
            return
        }
        scope.launch {
            if (offlineSingle != null) {
                probingPcId = offlineSingle.pcId
                val ep = discoveredAddrs[offlineSingle.pcId] ?: offlineSingle.endpoint
                val probe = withContext(Dispatchers.IO) {
                    LanReachability.probePairedPc(offlineSingle.pcName, ep, offlineSingle.certFp, offlineSingle.deviceToken, lanState)
                }
                probingPcId = null
                when (probe) {
                    is ProbeResult.Reachable -> {
                        pcState.markOnlineLocal(offlineSingle.pcId)
                        pcFailureHints.remove(offlineSingle.pcId)
                    }
                    is ProbeResult.AuthRevoked -> {
                        syncManager.disconnect(offlineSingle.pcId)
                        val updated = withContext(Dispatchers.IO) {
                            store.removePairedPc(offlineSingle.pcId)
                            store.getPairedPcs().also { DirectShareUpdater.refresh(context, it) }
                        }
                        pcState.updatePairedPcsLocal(updated)
                        statusBanner = true to "${offlineSingle.pcName} unpaired this phone."
                        return@launch
                    }
                    is ProbeResult.Unreachable -> {
                        pcFailureHints[offlineSingle.pcId] = probe.issue.shortHint
                        statusBanner = true to probe.issue.detailMessage
                        return@launch
                    }
                }
            }

            var okCount = 0
            var lastErr: Throwable? = null
            var failedName: String? = null
            for (pc in targets) {
                val ep = discoveredAddrs[pc.pcId] ?: pc.endpoint
                val res = withContext(Dispatchers.IO) {
                    runCatching {
                        sendTextMessage(TransferTarget.PairedPc(ep, pc.certFp, pc.deviceToken), clip)
                    }
                }
                if (res.isSuccess) {
                    okCount++
                } else {
                    lastErr = res.exceptionOrNull()
                    failedName = pc.pcName
                    if (lastErr is MobileCoreException.Auth) {
                        syncManager.disconnect(pc.pcId)
                        val updated = withContext(Dispatchers.IO) {
                            store.removePairedPc(pc.pcId)
                            store.getPairedPcs().also { DirectShareUpdater.refresh(context, it) }
                        }
                        pcState.updatePairedPcsLocal(updated)
                    }
                }
            }

            if (okCount > 0) {
                val isUrl = clip.startsWith("http://", ignoreCase = true) ||
                    clip.startsWith("https://", ignoreCase = true)
                withContext(Dispatchers.IO) {
                    store.addHistory(
                        title = if (isUrl) "Link pushed" else "Clipboard pushed",
                        detail = clip.take(64),
                        isOutgoing = true,
                        actionType = if (isUrl) DeviceStore.ACTION_OPEN_URL else DeviceStore.ACTION_COPY_TEXT,
                        actionTarget = clip
                    )
                }
                clipSentDone = true
            } else {
                statusBanner = true to (lastErr?.let { friendlyMobileError(it, failedName, lanState) }
                    ?: "Failed to send clipboard")
            }
        }
    }

    ModalBottomSheet(
        sheetState = sheetState,
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Sheet Header (Back button when inside scanner/portal; QR icon button on Hub)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Image(
                    painter = painterResource(id = R.drawable.ic_bottom_sheet_logo),
                    contentDescription = "FileUC Logo",
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(10.dp))
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = when (route) {
                            QuickSheetRoute.Hub -> "FileUC"
                            QuickSheetRoute.Scanner -> "Scan QR Code"
                            is QuickSheetRoute.ReceivePortal -> "Send to PC"
                            is QuickSheetRoute.SharePortal -> "Shared from PC"
                        },
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = when (route) {
                            QuickSheetRoute.Hub -> "Quick Actions"
                            QuickSheetRoute.Scanner -> "Scan PC Share or Receive QR"
                            is QuickSheetRoute.ReceivePortal -> "PC Dropzone Portal"
                            is QuickSheetRoute.SharePortal -> "PC Share Portal"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                if (route == QuickSheetRoute.Hub) {
                    FilledTonalIconButton(
                        onClick = {
                            statusBanner = null
                            receiveFileLabel = null
                            route = QuickSheetRoute.Scanner
                        },
                        colors = IconButtonDefaults.filledTonalIconButtonColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant,
                            contentColor = MaterialTheme.colorScheme.onSurface
                        )
                    ) {
                        Icon(
                            painter = painterResource(id = R.drawable.ic_qr_scan),
                            contentDescription = "Scan Share or Receive QR",
                            modifier = Modifier.size(20.dp)
                        )
                    }
                } else if (route !is QuickSheetRoute.Scanner) {
                    TextButton(
                        onClick = {
                            statusBanner = null
                            receiveFileLabel = null
                            route = QuickSheetRoute.Hub
                        }
                    ) {
                        Text("Back", maxLines = 1, softWrap = false)
                    }
                }
            }

            if (loadingQrInfo) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = FileUCViolet)
                    Text("Connecting to PC portal...", style = MaterialTheme.typography.bodyMedium)
                }
            }

            statusBanner?.let { (isError, msg) ->
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = if (isError) MaterialTheme.colorScheme.errorContainer else FileUCEmerald.copy(alpha = 0.14f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = msg,
                            color = if (isError) MaterialTheme.colorScheme.onErrorContainer else FileUCEmerald,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(
                            onClick = { statusBanner = null },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Text("Dismiss", maxLines = 1, softWrap = false)
                        }
                    }
                }
            }

            when (val activeRoute = route) {
                QuickSheetRoute.Scanner -> {
                    QrScannerPanel(
                        instruction = "Point camera at a FileUC Share or Receive QR on PC",
                        cancelLabel = "Back",
                        onQrScanned = { raw ->
                            val trimmed = raw.trim()
                            if (isAppDownloadQr(trimmed)) {
                                route = QuickSheetRoute.Hub
                                statusBanner = true to "That's the app download QR, not a Share or Receive QR."
                                return@QrScannerPanel
                            }
                            loadingQrInfo = true
                            scope.launch {
                                try {
                                    when (val action = withContext(Dispatchers.IO) { parseScannedQr(trimmed) }) {
                                        is ScannedQrAction.ReceiveDropzone -> {
                                            if (!action.isInternet &&
                                                (lanState.status == LanStatus.CELLULAR_ONLY || lanState.status == LanStatus.OFFLINE)
                                            ) {
                                                route = QuickSheetRoute.Hub
                                                statusBanner = true to LanReachability.diagnoseNetworkError(
                                                    pcName = "QR Receiver",
                                                    rawError = "",
                                                    lanState = lanState,
                                                    isInternetTarget = false,
                                                    isLocalQrTarget = true
                                                ).detailMessage
                                                return@launch
                                            }
                                            withContext(Dispatchers.IO) {
                                                if (action.isInternet) {
                                                    InternetDropzoneClient.notifyConnected(action.qrUrl)
                                                } else {
                                                    notifyReceiveDropzoneConnected(action.qrUrl)
                                                }
                                            }
                                            activePortalReceive = action
                                            receiveFileLabel = null
                                            route = QuickSheetRoute.ReceivePortal(action)
                                        }
                                        is ScannedQrAction.SharePortal -> {
                                            if (!action.isInternet &&
                                                (lanState.status == LanStatus.CELLULAR_ONLY || lanState.status == LanStatus.OFFLINE)
                                            ) {
                                                route = QuickSheetRoute.Hub
                                                statusBanner = true to LanReachability.diagnoseNetworkError(
                                                    pcName = "QR Receiver",
                                                    rawError = "",
                                                    lanState = lanState,
                                                    isInternetTarget = false,
                                                    isLocalQrTarget = true
                                                ).detailMessage
                                                return@launch
                                            }
                                            val info = withContext(Dispatchers.IO) {
                                                InternetDropzoneClient.fetchShareInfo(
                                                    infoUrl = action.infoUrl,
                                                    baseUrl = action.baseUrl,
                                                    fallbackNotifyUrl = action.notifyUrl
                                                )
                                            }
                                            route = QuickSheetRoute.SharePortal(action, info)
                                        }
                                        is ScannedQrAction.PairPc -> {
                                            route = QuickSheetRoute.Hub
                                            statusBanner = true to "Open the FileUC app and tap '+ Pair PC' to pair a computer."
                                        }
                                    }
                                } catch (e: Exception) {
                                    route = QuickSheetRoute.Hub
                                    val isInet = trimmed.startsWith("https://", ignoreCase = true)
                                    statusBanner = true to friendlyMobileError(
                                        e,
                                        "PC",
                                        lanState,
                                        isInternetTarget = isInet,
                                        isLocalQrTarget = !isInet
                                    )
                                } finally {
                                    loadingQrInfo = false
                                }
                            }
                        },
                        onCancel = { route = QuickSheetRoute.Hub }
                    )
                }

                is QuickSheetRoute.ReceivePortal -> {
                    NativeReceivePortalView(
                        dropzone = activeRoute.dropzone,
                        lanState = lanState,
                        fileActionLabel = receiveFileLabel,
                        errorMessage = null,
                        onReadClipboard = { readPhoneClipboard(context) },
                        onPickFiles = {
                            statusBanner = null
                            activePortalReceive = activeRoute.dropzone
                            pendingPickMode = "portal"
                            filePickerLauncher.launch(arrayOf("*/*"))
                        },
                        onError = { err -> statusBanner = err?.let { true to it } }
                    )
                }

                is QuickSheetRoute.SharePortal -> {
                    NativeSharePortalView(
                        context = context,
                        info = activeRoute.info,
                        isInternet = activeRoute.portal.isInternet,
                        lanState = lanState,
                        store = store
                    )
                }

                QuickSheetRoute.Hub -> {
                    if (!pcsLoaded) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = FileUCViolet)
                            Text("Loading paired PCs...", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    } else if (pairedPcs.isEmpty()) {
                        Card(
                            shape = RoundedCornerShape(16.dp),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                        ) {
                            Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                                Text("No paired PCs yet", fontWeight = FontWeight.SemiBold)
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    "Open FileUC once to pair your PC, or tap the QR icon above to send or receive.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    } else if (pairedPcs.size == 1) {
                        val pc = pairedPcs[0]
                        val ep = discoveredAddrs[pc.pcId] ?: pc.endpoint
                        val isOnline = onlineIds.contains(pc.pcId)
                        val isProbing = probingPcId == pc.pcId
                        val isChecking = !isOnline && !isProbing && checkingPcIds.contains(pc.pcId)
                        val hint = pcFailureHints[pc.pcId]
                        val subtitle = when {
                            isProbing -> "Connecting to ${pc.pcName}..."
                            isOnline -> "Click to Send Files"
                            isChecking -> "Checking connection..."
                            !hint.isNullOrBlank() -> "$hint • Tap to retry"
                            else -> "Offline or different Wi-Fi • Tap to retry"
                        }

                        QuickPcRowCard(
                            pcName = pc.pcName,
                            subtitle = subtitle,
                            isOnline = isOnline,
                            isBusy = isProbing,
                            showTick = false,
                            isSelected = false,
                            onClick = {
                                statusBanner = null
                                if (isOnline) {
                                    pendingPickMode = "single:${pc.pcId}"
                                    filePickerLauncher.launch(arrayOf("*/*"))
                                    return@QuickPcRowCard
                                }
                                if (lanState.status == LanStatus.CELLULAR_ONLY || lanState.status == LanStatus.OFFLINE) {
                                    val issue = LanReachability.diagnoseNetworkError(pc.pcName, "", lanState)
                                    pcFailureHints[pc.pcId] = issue.shortHint
                                    statusBanner = true to issue.detailMessage
                                    return@QuickPcRowCard
                                }
                                probingPcId = pc.pcId
                                scope.launch {
                                    try {
                                        pcState.requestDiscoveryAndProbe(pc.pcId)
                                        val liveEp = discoveredAddrs[pc.pcId] ?: ep
                                        when (
                                            val probe = withContext(Dispatchers.IO) {
                                                LanReachability.probePairedPc(pc.pcName, liveEp, pc.certFp, pc.deviceToken, lanState)
                                            }
                                        ) {
                                            is ProbeResult.Reachable -> {
                                                pcState.markOnlineLocal(pc.pcId)
                                                pcFailureHints.remove(pc.pcId)
                                                pendingPickMode = "single:${pc.pcId}"
                                                filePickerLauncher.launch(arrayOf("*/*"))
                                            }
                                            is ProbeResult.AuthRevoked -> {
                                                syncManager.disconnect(pc.pcId)
                                                val updated = withContext(Dispatchers.IO) {
                                                    store.removePairedPc(pc.pcId)
                                                    store.getPairedPcs().also { DirectShareUpdater.refresh(context, it) }
                                                }
                                                pcState.updatePairedPcsLocal(updated)
                                                statusBanner = true to "${pc.pcName} unpaired this phone."
                                            }
                                            is ProbeResult.Unreachable -> {
                                                pcFailureHints[pc.pcId] = probe.issue.shortHint
                                                statusBanner = true to probe.issue.detailMessage
                                            }
                                        }
                                    } finally {
                                        probingPcId = null
                                    }
                                }
                            }
                        )

                        Button(
                            onClick = { sendCopiedClipboardToTargets(listOf(pc)) },
                            enabled = probingPcId == null,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
                            shape = RoundedCornerShape(14.dp),
                            elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = FileUCViolet)
                        ) {
                            Text(
                                text = if (clipSentDone) "Sent!" else "Send Copied Text",
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    } else {
                        for (pc in pairedPcs) {
                            val ep = discoveredAddrs[pc.pcId] ?: pc.endpoint
                            val isOnline = onlineIds.contains(pc.pcId)
                            val isProbing = probingPcId == pc.pcId
                            val isChecking = !isOnline && !isProbing && checkingPcIds.contains(pc.pcId)
                            val isSelected = isOnline && selectedPcIds.contains(pc.pcId)
                            val hint = pcFailureHints[pc.pcId]
                            val subtitle = when {
                                isProbing -> "Connecting to ${pc.pcName}..."
                                isOnline && isSelected -> "Selected"
                                isOnline -> "Click to Select"
                                isChecking -> "Checking connection..."
                                !hint.isNullOrBlank() -> "$hint • Tap to retry"
                                else -> "Offline or different Wi-Fi • Tap to retry"
                            }

                            QuickPcRowCard(
                                pcName = pc.pcName,
                                subtitle = subtitle,
                                isOnline = isOnline,
                                isBusy = isProbing,
                                showTick = isOnline,
                                isSelected = isSelected,
                                onClick = {
                                    statusBanner = null
                                    if (isOnline) {
                                        hasUserToggledSelection = true
                                        val next = if (selectedPcIds.contains(pc.pcId)) {
                                            selectedPcIds - pc.pcId
                                        } else {
                                            selectedPcIds + pc.pcId
                                        }
                                        selectedPcIds = next
                                        scope.launch(Dispatchers.IO) { store.setSelectedPcIds(next) }
                                        return@QuickPcRowCard
                                    }
                                    if (lanState.status == LanStatus.CELLULAR_ONLY || lanState.status == LanStatus.OFFLINE) {
                                        val issue = LanReachability.diagnoseNetworkError(pc.pcName, "", lanState)
                                        pcFailureHints[pc.pcId] = issue.shortHint
                                        statusBanner = true to issue.detailMessage
                                        return@QuickPcRowCard
                                    }
                                    probingPcId = pc.pcId
                                    scope.launch {
                                        try {
                                            pcState.requestDiscoveryAndProbe(pc.pcId)
                                            val liveEp = discoveredAddrs[pc.pcId] ?: ep
                                            when (
                                                val probe = withContext(Dispatchers.IO) {
                                                    LanReachability.probePairedPc(pc.pcName, liveEp, pc.certFp, pc.deviceToken, lanState)
                                                }
                                            ) {
                                                is ProbeResult.Reachable -> {
                                                    pcState.markOnlineLocal(pc.pcId)
                                                    pcFailureHints.remove(pc.pcId)
                                                }
                                                is ProbeResult.AuthRevoked -> {
                                                    syncManager.disconnect(pc.pcId)
                                                    val updated = withContext(Dispatchers.IO) {
                                                        store.removePairedPc(pc.pcId)
                                                        store.getPairedPcs().also { DirectShareUpdater.refresh(context, it) }
                                                    }
                                                    pcState.updatePairedPcsLocal(updated)
                                                    statusBanner = true to "${pc.pcName} unpaired this phone."
                                                }
                                                is ProbeResult.Unreachable -> {
                                                    pcFailureHints[pc.pcId] = probe.issue.shortHint
                                                    statusBanner = true to probe.issue.detailMessage
                                                }
                                            }
                                        } finally {
                                            probingPcId = null
                                        }
                                    }
                                }
                            )
                        }

                        val activeSelected = pairedPcs.filter { onlineIds.contains(it.pcId) && selectedPcIds.contains(it.pcId) }
                        Button(
                            onClick = {
                                statusBanner = null
                                if (activeSelected.isEmpty()) {
                                    statusBanner = true to "Select at least one connected PC above"
                                    return@Button
                                }
                                pendingPickMode = "multi"
                                filePickerLauncher.launch(arrayOf("*/*"))
                            },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
                            shape = RoundedCornerShape(14.dp),
                            elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = FileUCViolet)
                        ) {
                            Text("Select Files to Send", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }

                        OutlinedButton(
                            onClick = { sendCopiedClipboardToTargets(activeSelected) },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Text(
                                text = if (clipSentDone) "Sent!" else "Send Copied Text",
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun QuickPcRowCard(
    pcName: String,
    subtitle: String,
    isOnline: Boolean,
    isBusy: Boolean,
    showTick: Boolean,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    val dotColor = when {
        isOnline -> FileUCEmerald
        isBusy -> FileUCViolet
        else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(enabled = !isBusy, onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                painter = painterResource(id = R.drawable.ic_desktop),
                contentDescription = "PC",
                tint = if (isOnline) FileUCViolet else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(22.dp)
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    pcName,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(dotColor)
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isOnline) FileUCEmerald else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (isBusy) {
                Spacer(Modifier.width(8.dp))
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = FileUCViolet)
            } else if (showTick) {
                Spacer(Modifier.width(10.dp))
                Box(
                    modifier = Modifier
                        .size(24.dp)
                        .clip(CircleShape)
                        .background(if (isSelected) FileUCViolet else Color.Transparent)
                        .border(
                            width = 1.5.dp,
                            color = if (isSelected) FileUCViolet else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                            shape = CircleShape
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    if (isSelected) {
                        Icon(
                            painter = painterResource(id = R.drawable.ic_check),
                            contentDescription = "Selected",
                            tint = Color.White,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                }
            }
        }
    }
}
