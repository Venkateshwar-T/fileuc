package com.fileuc.mobile

import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.fileuc.mobile.network.InternetDropzoneClient
import com.fileuc.mobile.network.LanReachability
import com.fileuc.mobile.network.LanStatus
import com.fileuc.mobile.network.ProbeResult
import com.fileuc.mobile.notifications.NotifyHelper
import com.fileuc.mobile.security.DeviceStore
import com.fileuc.mobile.security.StoredPc
import com.fileuc.mobile.sync.BackgroundSyncService
import com.fileuc.mobile.sync.rememberPcSyncState
import com.fileuc.mobile.ui.FileUCEmerald
import com.fileuc.mobile.ui.FileUCTheme
import com.fileuc.mobile.ui.FileUCViolet
import com.fileuc.mobile.ui.QrScannerPanel
import com.fileuc.mobile.ui.ThemeStore
import kotlinx.coroutines.Dispatchers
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
 * Translucent bottom-sheet receiver for Android ACTION_SEND / ACTION_SEND_MULTIPLE.
 * Pops cleanly over any third-party app without launching the full FileUC dashboard.
 */
class ShareActivity : ComponentActivity() {
    private var systemUiModeState by mutableIntStateOf(0)
    private var activeIntentState by mutableStateOf<Intent?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        val initialMode = ThemeStore.getMode(this)
        systemUiModeState = resources.configuration.uiMode
        val initialDark = ThemeStore.resolveIsDark(systemUiModeState, initialMode)
        super.onCreate(savedInstanceState)
        ThemeStore.applyWindowBars(window, initialDark, translucent = true)
        activeIntentState = intent

        if (!handleIncomingIntent(intent)) {
            finish()
            return
        }

        setContent {
            val currentIntent = activeIntentState ?: intent
            val sharedUris = remember(currentIntent) { extractSharedUris(currentIntent) }
            val sharedText = remember(currentIntent) {
                currentIntent.getStringExtra(Intent.EXTRA_TEXT)?.trim()?.takeIf { it.isNotEmpty() }
            }
            val directPcId = remember(currentIntent) { resolveDirectPcId(currentIntent) }
            val mode = ThemeStore.getMode(this@ShareActivity)
            val isDark = ThemeStore.resolveIsDark(systemUiModeState, mode)
            LaunchedEffect(isDark) {
                ThemeStore.applyWindowBars(window, isDark, translucent = true)
            }
            FileUCTheme(darkTheme = isDark) {
                key(currentIntent) {
                    ShareBottomSheetContent(
                        uris = sharedUris,
                        sharedText = sharedText,
                        directPcId = directPcId,
                        onDone = { finish() }
                    )
                }
            }
        }
    }

    private fun resolveDirectPcId(intent: Intent): String? {
        intent.getStringExtra(DirectShareUpdater.EXTRA_DIRECT_PC_ID)
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }
        val shortcutId = intent.getStringExtra(ShortcutManagerCompat.EXTRA_SHORTCUT_ID)
            ?: intent.getStringExtra(Intent.EXTRA_SHORTCUT_ID)
        return shortcutId?.removePrefix("pc_")?.takeIf { it.isNotBlank() }
    }

    private fun handleIncomingIntent(intent: Intent): Boolean {
        val initialUris = extractSharedUris(intent)
        val initialText = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()?.takeIf { it.isNotEmpty() }
        val initialDirectPcId = resolveDirectPcId(intent)

        if (initialUris.isEmpty() && initialText == null) {
            Toast.makeText(this, "Nothing shareable selected", Toast.LENGTH_SHORT).show()
            return false
        }

        if (!initialDirectPcId.isNullOrBlank() && initialUris.isNotEmpty()) {
            val targetPc = DeviceStore(this).getPairedPcs().firstOrNull { it.pcId == initialDirectPcId }
            if (targetPc != null) {
                enqueueUriUpload(this, initialUris, targetPc.pcName, pc = targetPc)
                return false
            }
        }
        return true
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!handleIncomingIntent(intent)) {
            finish()
            return
        }
        activeIntentState = intent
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

    @Suppress("DEPRECATION")
    private fun extractSharedUris(intent: Intent?): List<Uri> =
        extractSharedUrisFromIntent(intent)
}

@Suppress("DEPRECATION")
internal fun extractSharedUrisFromIntent(intent: Intent?): List<Uri> {
    if (intent == null) return emptyList()
    val fromExtra = when (intent.action) {
        Intent.ACTION_SEND -> {
            val u = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
            listOfNotNull(u)
        }
        Intent.ACTION_SEND_MULTIPLE -> {
            val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
            }
            list?.filterNotNull().orEmpty()
        }
        else -> emptyList()
    }
    if (fromExtra.isNotEmpty()) return fromExtra

    val clip = intent.clipData ?: return emptyList()
    val fromClip = ArrayList<Uri>(clip.itemCount)
    for (i in 0 until clip.itemCount) {
        clip.getItemAt(i)?.uri?.let { fromClip.add(it) }
    }
    return fromClip
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ShareBottomSheetContent(
    uris: List<Uri>,
    sharedText: String?,
    directPcId: String?,
    onDone: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { DeviceStore(context) }
    val syncManager = remember { (context.applicationContext as FileUCApp).syncClient }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var connectingPcId by remember { mutableStateOf<String?>(null) }
    var cardSendStates by remember { mutableStateOf<Map<String, SheetCardSendState>>(emptyMap()) }
    var keepOpenMultiDevice by remember { mutableStateOf(false) }
    var scanningQr by remember { mutableStateOf(false) }
    var statusError by remember { mutableStateOf<String?>(null) }

    val pcState = rememberPcSyncState(
        context = context,
        store = store,
        syncManager = syncManager,
        onRemoteUnpair = { _, pcName ->
            statusError = "$pcName unpaired this phone."
        },
        onStatusMessage = { msg -> statusError = msg }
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

    val connectedCount = pairedPcs.count { onlineIds.contains(it.pcId) }
    LaunchedEffect(connectedCount) {
        if (connectedCount > 1) {
            keepOpenMultiDevice = true
        }
    }

    var totalMetaText by remember(uris, sharedText) {
        mutableStateOf(
            if (uris.isNotEmpty()) {
                val unit = if (uris.size == 1) "file" else "files"
                "Sending ${uris.size} $unit"
            } else {
                "Sending text (${sharedText?.length ?: 0} chars)"
            }
        )
    }

    // Resolve file sizes asynchronously on IO thread so Frame 1 draws immediately
    LaunchedEffect(uris) {
        if (uris.isNotEmpty()) {
            val totalSize = withContext(Dispatchers.IO) {
                uris.sumOf { TransferWorker.resolveMeta(context, it).third }
            }
            if (totalSize > 0) {
                val unit = if (uris.size == 1) "file" else "files"
                totalMetaText = "Sending ${uris.size} $unit • ${NotifyHelper.formatBytes(totalSize)}"
            }
        }
    }

    LaunchedEffect(scanningQr) {
        if (scanningQr) {
            runCatching { sheetState.expand() }
        }
    }

    // Handle Direct Share pinned text target asynchronously if launched for text
    LaunchedEffect(pairedPcs, discoveredAddrs, directPcId, sharedText) {
        if (directPcId.isNullOrBlank() || uris.isNotEmpty() || sharedText == null) return@LaunchedEffect
        val pc = pairedPcs.firstOrNull { it.pcId == directPcId } ?: return@LaunchedEffect
        val ep = discoveredAddrs[pc.pcId] ?: pc.endpoint
        runCatching {
            withContext(Dispatchers.IO) {
                sendTextMessage(TransferTarget.PairedPc(ep, pc.certFp, pc.deviceToken), sharedText)
            }
        }.onSuccess {
            Toast.makeText(context, "Copied to ${pc.pcName} clipboard", Toast.LENGTH_SHORT).show()
            onDone()
        }.onFailure { err ->
            statusError = err.message ?: "Failed to send text to ${pc.pcName}"
        }
    }

    ModalBottomSheet(
        sheetState = sheetState,
        onDismissRequest = onDone,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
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
                    Text("Send to PC", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Text(totalMetaText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            val showEnvStrip = !scanningQr &&
                pairedPcs.isNotEmpty() &&
                onlineIds.isEmpty() &&
                (lanState.status == LanStatus.CELLULAR_ONLY || lanState.status == LanStatus.OFFLINE || lanState.hasVpn)
            AnimatedVisibility(
                visible = showEnvStrip,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut()
            ) {
                val accent = Color(0xFFD97706)
                val envText = when {
                    lanState.status == LanStatus.CELLULAR_ONLY -> "You're on mobile data — switch to Wi-Fi or use Scan QR to Send."
                    lanState.status == LanStatus.OFFLINE -> "Wi-Fi is off — turn on Wi-Fi or use Scan QR to Send."
                    else -> "VPN is active — local Wi-Fi transfer may be blocked."
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(accent.copy(alpha = 0.12f))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(accent)
                    )
                    Text(
                        text = envText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )
                    if (lanState.status != LanStatus.WIFI_READY) {
                        TextButton(
                            onClick = {
                                runCatching {
                                    context.startActivity(
                                        Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Text("Wi-Fi", maxLines = 1, softWrap = false)
                        }
                    }
                }
            }

            statusError?.let { err ->
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = err,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(
                            onClick = { statusError = null },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Text("Dismiss", maxLines = 1, softWrap = false)
                        }
                    }
                }
            }

            if (scanningQr) {
                var loadingQr by remember { mutableStateOf(false) }
                QrScannerPanel(
                    instruction = "Scan 'Receive from Phone' QR on target PC",
                    isLoading = loadingQr,
                    loadingText = "Connecting to PC portal...",
                    onQrScanned = { raw ->
                        val trimmed = raw.trim()
                        if (isAppDownloadQr(trimmed)) {
                            scanningQr = false
                            statusError = "That's the FileUC Mobile download QR, not a Send/Receive QR."
                            return@QrScannerPanel
                        }
                        loadingQr = true
                        scope.launch {
                            try {
                                when (val parsed = withContext(Dispatchers.IO) { parseScannedQr(trimmed) }) {
                                    is ScannedQrAction.ReceiveDropzone -> {
                                        if (!parsed.isInternet &&
                                            (lanState.status == LanStatus.CELLULAR_ONLY || lanState.status == LanStatus.OFFLINE)
                                        ) {
                                            loadingQr = false
                                            scanningQr = false
                                            statusError = LanReachability.diagnoseNetworkError(
                                                pcName = "QR Receiver",
                                                rawError = "",
                                                lanState = lanState,
                                                isInternetTarget = false,
                                                isLocalQrTarget = true
                                            ).detailMessage
                                            return@launch
                                        }
                                        withContext(Dispatchers.IO) {
                                            if (parsed.isInternet) {
                                                InternetDropzoneClient.notifyConnected(parsed.qrUrl)
                                            } else {
                                                notifyReceiveDropzoneConnected(parsed.qrUrl)
                                            }
                                        }
                                        if (uris.isNotEmpty()) {
                                            enqueueUriUpload(context, uris, "QR Receiver", dropzone = parsed)
                                        } else if (sharedText != null) {
                                            withContext(Dispatchers.IO) {
                                                if (parsed.isInternet) {
                                                    InternetDropzoneClient.sendText(parsed.textUrl, sharedText)
                                                } else {
                                                    sendTextMessage(
                                                        TransferTarget.QrDropzone(parsed.uploadUrl, parsed.textUrl),
                                                        sharedText
                                                    )
                                                }
                                            }
                                            Toast.makeText(context, "Sent text to PC!", Toast.LENGTH_SHORT).show()
                                        }
                                        loadingQr = false
                                        scanningQr = false
                                        onDone()
                                    }
                                    is ScannedQrAction.PairPc -> {
                                        loadingQr = false
                                        scanningQr = false
                                        statusError = "That's a Pairing QR code. Open FileUC and tap '+ Pair PC' to pair a computer."
                                    }
                                    is ScannedQrAction.SharePortal -> {
                                        loadingQr = false
                                        scanningQr = false
                                        statusError = "That's a PC Share QR code. Use Quick Panel (notification/tile) QR icon to download or copy it."
                                    }
                                }
                            } catch (e: Exception) {
                                loadingQr = false
                                scanningQr = false
                                val isInet = trimmed.startsWith("https://", ignoreCase = true)
                                statusError = friendlyMobileError(
                                    e,
                                    "PC",
                                    lanState,
                                    isInternetTarget = isInet,
                                    isLocalQrTarget = !isInet
                                )
                            }
                        }
                    },
                    onCancel = { scanningQr = false }
                )
            } else {
                if (!pcsLoaded && pairedPcs.isEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = FileUCViolet)
                        Text("Loading paired PCs...", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                } else if (pairedPcs.isEmpty()) {
                    Text(
                        text = "No paired PCs connected yet. Use Scan QR to Send to transfer to any PC.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                for (pc in pairedPcs) {
                    val ep = discoveredAddrs[pc.pcId] ?: pc.endpoint
                    val isOnline = onlineIds.contains(pc.pcId)
                    val isConnecting = connectingPcId == pc.pcId
                    val isChecking = !isOnline && !isConnecting && checkingPcIds.contains(pc.pcId)
                    val cardState = cardSendStates[pc.pcId] ?: SheetCardSendState.Idle
                    val hint = pcFailureHints[pc.pcId]

                    val subtitle = when {
                        cardState is SheetCardSendState.Sending -> "Sending..."
                        cardState is SheetCardSendState.Sent -> cardState.label
                        isConnecting -> "Connecting to ${pc.pcName}..."
                        isOnline -> "Click to Send"
                        isChecking -> "Checking connection..."
                        !hint.isNullOrBlank() -> "$hint • Tap to retry"
                        else -> "Offline or different Wi-Fi • Tap to retry"
                    }
                    val dotColor = when {
                        cardState is SheetCardSendState.Sent -> FileUCEmerald
                        cardState is SheetCardSendState.Sending -> FileUCViolet
                        isOnline -> FileUCEmerald
                        isConnecting -> FileUCViolet
                        else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
                    }

                    suspend fun dispatchSendToPc(resolvedEndpoint: String) {
                        if (uris.isNotEmpty()) {
                            if (!keepOpenMultiDevice) {
                                enqueueUriUpload(context, uris, pc.pcName, pc = pc.copy(endpoint = resolvedEndpoint))
                                onDone()
                                return
                            }
                            cardSendStates = cardSendStates + (pc.pcId to SheetCardSendState.Sending)
                            val workId = enqueueUriUpload(
                                context,
                                uris,
                                pc.pcName,
                                pc = pc.copy(endpoint = resolvedEndpoint),
                                showToast = false
                            )
                            if (workId == null) {
                                cardSendStates = cardSendStates - pc.pcId
                                statusError = "Could not start send to ${pc.pcName}"
                                return
                            }
                            val finished = WorkManager.getInstance(context)
                                .getWorkInfoByIdFlow(workId)
                                .first { info -> info != null && info.state.isFinished }
                            if (finished?.state == WorkInfo.State.SUCCEEDED) {
                                val unit = if (uris.size == 1) "file" else "files"
                                cardSendStates = cardSendStates + (
                                    pc.pcId to SheetCardSendState.Sent("Sent ${uris.size} $unit")
                                )
                            } else {
                                cardSendStates = cardSendStates - pc.pcId
                                statusError = "Failed to send to ${pc.pcName}"
                            }
                        } else if (sharedText != null) {
                            if (keepOpenMultiDevice) {
                                cardSendStates = cardSendStates + (pc.pcId to SheetCardSendState.Sending)
                            }
                            val res = withContext(Dispatchers.IO) {
                                runCatching {
                                    sendTextMessage(
                                        TransferTarget.PairedPc(resolvedEndpoint, pc.certFp, pc.deviceToken),
                                        sharedText
                                    )
                                }
                            }
                            if (res.isSuccess) {
                                val isUrl = sharedText.startsWith("http://", ignoreCase = true) ||
                                    sharedText.startsWith("https://", ignoreCase = true)
                                withContext(Dispatchers.IO) {
                                    store.addHistory(
                                        title = "Sent text to ${pc.pcName}",
                                        detail = sharedText.take(64),
                                        isOutgoing = true,
                                        actionType = if (isUrl) DeviceStore.ACTION_OPEN_URL else DeviceStore.ACTION_COPY_TEXT,
                                        actionTarget = sharedText
                                    )
                                }
                                if (!keepOpenMultiDevice) {
                                    Toast.makeText(context, "Copied to ${pc.pcName} clipboard", Toast.LENGTH_SHORT).show()
                                    onDone()
                                } else {
                                    cardSendStates = cardSendStates + (pc.pcId to SheetCardSendState.Sent("Sent to clipboard"))
                                }
                            } else {
                                cardSendStates = cardSendStates - pc.pcId
                                val err = res.exceptionOrNull()
                                if (err is MobileCoreException.Auth) {
                                    syncManager.disconnect(pc.pcId)
                                    val updated = withContext(Dispatchers.IO) {
                                        store.removePairedPc(pc.pcId)
                                        store.getPairedPcs().also { DirectShareUpdater.refresh(context, it) }
                                    }
                                    pcState.updatePairedPcsLocal(updated)
                                }
                                statusError = err?.let { friendlyMobileError(it, pc.pcName, lanState) } ?: "${pc.pcName} unreachable on Wi-Fi"
                            }
                        }
                    }

                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = connectingPcId == null && cardState !is SheetCardSendState.Sending) {
                                statusError = null
                                if (isOnline) {
                                    scope.launch { dispatchSendToPc(ep) }
                                    return@clickable
                                }

                                if (lanState.status == LanStatus.CELLULAR_ONLY || lanState.status == LanStatus.OFFLINE) {
                                    val issue = LanReachability.diagnoseNetworkError(pc.pcName, "", lanState)
                                    pcFailureHints[pc.pcId] = issue.shortHint
                                    statusError = issue.detailMessage
                                    return@clickable
                                }

                                connectingPcId = pc.pcId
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
                                                dispatchSendToPc(liveEp)
                                            }
                                            is ProbeResult.AuthRevoked -> {
                                                syncManager.disconnect(pc.pcId)
                                                val updated = withContext(Dispatchers.IO) {
                                                    store.removePairedPc(pc.pcId)
                                                    store.getPairedPcs().also { DirectShareUpdater.refresh(context, it) }
                                                }
                                                pcState.updatePairedPcsLocal(updated)
                                                statusError = "${pc.pcName} unpaired this phone."
                                            }
                                            is ProbeResult.Unreachable -> {
                                                pcFailureHints[pc.pcId] = probe.issue.shortHint
                                                statusError = probe.issue.detailMessage
                                            }
                                        }
                                    } finally {
                                        connectingPcId = null
                                    }
                                }
                            },
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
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
                                    pc.pcName,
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
                            if (isConnecting || cardState is SheetCardSendState.Sending) {
                                Spacer(Modifier.width(8.dp))
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = FileUCViolet
                                )
                            }
                        }
                    }
                }

                Button(
                    onClick = {
                        statusError = null
                        scanningQr = true
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = FileUCViolet)
                ) {
                    Text(
                        "Scan QR to Send",
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(Modifier.height(10.dp))
        }
    }
}

private sealed interface SheetCardSendState {
    data object Idle : SheetCardSendState
    data object Sending : SheetCardSendState
    data class Sent(val label: String) : SheetCardSendState
}
