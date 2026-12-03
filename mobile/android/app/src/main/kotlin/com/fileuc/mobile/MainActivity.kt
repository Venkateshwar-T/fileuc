package com.fileuc.mobile

import android.Manifest
import android.app.DownloadManager
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.work.Data
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.fileuc.mobile.network.InternetDropzoneClient
import com.fileuc.mobile.network.LanNetworkState
import com.fileuc.mobile.network.LanReachability
import com.fileuc.mobile.network.LanStatus
import com.fileuc.mobile.network.ProbeResult
import com.fileuc.mobile.notifications.NotifyHelper
import com.fileuc.mobile.security.DeviceStore
import com.fileuc.mobile.security.StoredPc
import com.fileuc.mobile.security.TransferHistoryItem
import com.fileuc.mobile.sync.BackgroundSyncService
import com.fileuc.mobile.sync.SyncClient
import com.fileuc.mobile.sync.readPhoneClipboard
import com.fileuc.mobile.sync.rememberPcSyncState
import com.fileuc.mobile.ui.AppThemeMode
import com.fileuc.mobile.ui.FileUCEmerald
import com.fileuc.mobile.ui.FileUCTheme
import com.fileuc.mobile.ui.FileUCViolet
import com.fileuc.mobile.ui.NativeSharePortalView
import com.fileuc.mobile.ui.QrScannerPanel
import com.fileuc.mobile.ui.ThemeStore
import org.json.JSONArray
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.fileuc_mobile_core.MobileCoreException
import uniffi.fileuc_mobile_core.ScannedQrAction
import uniffi.fileuc_mobile_core.TransferTarget
import uniffi.fileuc_mobile_core.notifyReceiveDropzoneConnected
import uniffi.fileuc_mobile_core.pairWithPc
import uniffi.fileuc_mobile_core.parseScannedQr
import uniffi.fileuc_mobile_core.sendTextMessage
import uniffi.fileuc_mobile_core.unpairFromPc
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

/** Non-state holder so bounds/focus reads inside pointerInput never trigger Compose recomposition. */
private class InputFocusTracker {
    var bounds: Rect = Rect.Zero
    var focused: Boolean = false
}

private data class UnreachablePromptState(
    val pcName: String,
    val message: String,
    val showWifiSettings: Boolean
)

class MainActivity : ComponentActivity() {
    private var systemUiModeState by mutableIntStateOf(0)
    private var themeModeState by mutableStateOf(AppThemeMode.SYSTEM)

    override fun onCreate(savedInstanceState: Bundle?) {
        val initialMode = ThemeStore.getMode(this)
        systemUiModeState = resources.configuration.uiMode
        themeModeState = initialMode
        val initialDark = ThemeStore.resolveIsDark(systemUiModeState, initialMode)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            setTheme(if (initialDark) R.style.Theme_FileUC_Splash_Dark else R.style.Theme_FileUC_Splash_Light)
        }
        installSplashScreen()
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ThemeStore.applyWindowBars(window, initialDark)
        handleIncomingDownloadIntent(intent)

        val appCtx = applicationContext
        Thread({
            runCatching {
                DirectShareUpdater.refresh(appCtx, DeviceStore(appCtx).getPairedPcs())
            }
        }, "fileuc-direct-share-init").start()

        setContent {
            val isDark = ThemeStore.resolveIsDark(systemUiModeState, themeModeState)
            LaunchedEffect(isDark) {
                ThemeStore.applyWindowBars(window, isDark)
            }
            FileUCTheme(darkTheme = isDark) {
                MainDashboardScreen(
                    syncManager = (applicationContext as FileUCApp).syncClient,
                    themeMode = themeModeState,
                    onThemeModeChange = { nextMode ->
                        ThemeStore.setMode(this@MainActivity, nextMode)
                        themeModeState = nextMode
                    }
                )
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        systemUiModeState = newConfig.uiMode
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingDownloadIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        (applicationContext as FileUCApp).onUiStarted()
        BackgroundSyncService.syncState(this)
    }

    override fun onStop() {
        ThemeStore.flushPlatformNightMode(this)
        (applicationContext as FileUCApp).onUiStopped()
        super.onStop()
    }

    private fun handleIncomingDownloadIntent(intent: Intent?) {
        if (intent?.action != DownloadWorker.ACTION_START_DOWNLOAD) return
        val notifId = intent.getIntExtra(ClipboardActionActivity.EXTRA_NOTIF_ID, -1)
        if (notifId != -1) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(notifId)
        }
        val pcId = intent.getStringExtra(DownloadWorker.KEY_PC_ID) ?: return
        val fileName = intent.getStringExtra(DownloadWorker.KEY_FILE_NAME) ?: "received_file"
        val fileSize = intent.getLongExtra(DownloadWorker.KEY_FILE_SIZE, 0L)
        val downloadPath = intent.getStringExtra(DownloadWorker.KEY_DOWNLOAD_PATH) ?: return
        // Consume action so configuration changes do not re-enqueue the download.
        intent.action = null

        val data = Data.Builder()
            .putString(DownloadWorker.KEY_PC_ID, pcId)
            .putString(DownloadWorker.KEY_FILE_NAME, fileName)
            .putLong(DownloadWorker.KEY_FILE_SIZE, fileSize)
            .putString(DownloadWorker.KEY_DOWNLOAD_PATH, downloadPath)
            .build()

        val req = OneTimeWorkRequestBuilder<DownloadWorker>()
            .setInputData(data)
            .build()
        WorkManager.getInstance(this).enqueue(req)
        Toast.makeText(this, "Downloading $fileName...", Toast.LENGTH_SHORT).show()
    }
}

private enum class AppDashboardTab {
    HOME,
    FILE_OPS,
    HISTORY,
    SETTINGS
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainDashboardScreen(
    syncManager: SyncClient,
    themeMode: AppThemeMode,
    onThemeModeChange: (AppThemeMode) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { DeviceStore(context) }
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val textToolbar = LocalTextToolbar.current
    val view = LocalView.current
    val touchSlop = LocalViewConfiguration.current.touchSlop
    val imm = remember(context) {
        context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
    }

    val neutralFocus = remember { FocusRequester() }
    val inputTracker = remember { InputFocusTracker() }
    var collapseSelectionSignal by remember { mutableIntStateOf(0) }

    var selectedPcIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var hasUserToggledSelection by remember { mutableStateOf(false) }
    var history by remember { mutableStateOf<List<TransferHistoryItem>>(emptyList()) }
    var vpnBannerDismissed by remember { mutableStateOf(false) }
    var probingAction by remember { mutableStateOf(false) }
    var unreachablePrompt by remember { mutableStateOf<UnreachablePromptState?>(null) }
    var showPairingScanner by remember { mutableStateOf(false) }
    var showDropzoneScanner by remember { mutableStateOf(false) }
    var scannedDropzone by remember { mutableStateOf<ScannedQrAction.ReceiveDropzone?>(null) }
    var pendingDropzonePick by remember { mutableStateOf<ScannedQrAction.ReceiveDropzone?>(null) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var activeTab by remember { mutableStateOf(AppDashboardTab.HOME) }
    var loadingSharePortal by remember { mutableStateOf(false) }
    var activeSharePortal by remember {
        mutableStateOf<Pair<ScannedQrAction.SharePortal, InternetDropzoneClient.SharePortalInfo>?>(null)
    }
    var activeHistoryFiles by remember { mutableStateOf<Pair<String, List<HistoryFileEntry>>?>(null) }
    var bgSyncEnabled by remember { mutableStateOf(true) }
    var statusNotifHidden by remember { mutableStateOf(false) }
    var renamingPc by remember { mutableStateOf<StoredPc?>(null) }
    var renameDraft by remember { mutableStateOf("") }
    val lifecycleOwner = LocalLifecycleOwner.current
    val listState = rememberLazyListState()

    val pcState = rememberPcSyncState(
        context = context,
        store = store,
        syncManager = syncManager,
        onRemoteUnpair = { _, pcName ->
            statusMessage = "$pcName unpaired this phone."
        },
        onNetworkEpochChanged = { vpnBannerDismissed = false },
        onStatusMessage = { msg -> statusMessage = msg }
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

    LaunchedEffect(Unit) {
        val (sel, hist, bg, hidden) = withContext(Dispatchers.IO) {
            listOf(
                store.getSelectedPcIds(),
                store.getHistory(),
                store.isBackgroundSyncEnabled(),
                NotifyHelper.isBackgroundChannelHidden(context)
            )
        }
        @Suppress("UNCHECKED_CAST")
        selectedPcIds = sel as Set<String>
        @Suppress("UNCHECKED_CAST")
        history = hist as List<TransferHistoryItem>
        bgSyncEnabled = bg as Boolean
        statusNotifHidden = hidden as Boolean
    }

    val connectedPcs = remember(pairedPcs, onlineIds) {
        pairedPcs.filter { onlineIds.contains(it.pcId) }
    }

    LaunchedEffect(pairedPcs, onlineIds, pcsLoaded) {
        if (!pcsLoaded) return@LaunchedEffect
        val validIds = pairedPcs.map { it.pcId }.toSet()
        val pruned = selectedPcIds.intersect(validIds)
        val resolved = if (connectedPcs.size > 1) {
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

    LaunchedEffect(showPairingScanner, showDropzoneScanner) {
        if (showPairingScanner || showDropzoneScanner) {
            listState.animateScrollToItem(0)
        }
    }

    fun openWifiSettings() {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    fun dismissInputFocus() {
        if (!inputTracker.focused) return
        runCatching { textToolbar.hide() }
        runCatching { neutralFocus.requestFocus() }
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
        imm.hideSoftInputFromWindow(view.windowToken, 0)
        collapseSelectionSignal++
    }

    val runtimePermsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {}

    LaunchedEffect(Unit) {
        runCatching { neutralFocus.requestFocus() }
        imm.hideSoftInputFromWindow(view.windowToken, 0)
        val missingPerms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            missingPerms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            missingPerms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        if (missingPerms.isNotEmpty()) {
            runtimePermsLauncher.launch(missingPerms.toTypedArray())
        }
    }

    LaunchedEffect(statusMessage) {
        if (statusMessage != null) {
            delay(4000)
            statusMessage = null
        }
    }

    fun unpairPcNow(target: StoredPc) {
        val ep = discoveredAddrs[target.pcId] ?: target.endpoint
        syncManager.disconnect(target.pcId)
        scope.launch(Dispatchers.IO) {
            store.removePairedPc(target.pcId)
            val freshPcs = store.getPairedPcs()
            val freshSel = store.getSelectedPcIds()
            DirectShareUpdater.refresh(context, freshPcs)
            val pendingTarget = target.copy(endpoint = ep)
            store.enqueuePendingUnpair(pendingTarget)
            withContext(Dispatchers.Main) {
                pcState.updatePairedPcsLocal(freshPcs)
                selectedPcIds = freshSel
                BackgroundSyncService.syncState(context)
                statusMessage = "Unpaired ${target.pcName}"
            }
            try {
                unpairFromPc(ep, target.certFp, target.deviceToken)
                store.removePendingUnpair(target.pcId)
            } catch (_: MobileCoreException.Auth) {
                store.removePendingUnpair(target.pcId)
            } catch (_: Exception) {
            }
        }
    }

    val filePickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        val qrTarget = pendingDropzonePick
        pendingDropzonePick = null
        if (uris.isEmpty()) return@rememberLauncherForActivityResult

        for (uri in uris) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }

        if (qrTarget != null) {
            enqueueUriUpload(context, uris, "QR Receiver", dropzone = qrTarget)
            history = store.getHistory()
            return@rememberLauncherForActivityResult
        }

        val connectedNow = pairedPcs.filter { onlineIds.contains(it.pcId) }
        val targetPcs = when {
            connectedNow.size > 1 -> connectedNow.filter { selectedPcIds.contains(it.pcId) }
            connectedNow.size == 1 -> connectedNow
            else -> emptyList()
        }
        val dz = scannedDropzone
        when {
            targetPcs.isNotEmpty() -> {
                for (pc in targetPcs) {
                    val resolvedEp = discoveredAddrs[pc.pcId] ?: pc.endpoint
                    enqueueUriUpload(
                        context,
                        uris,
                        pc.pcName,
                        pc = pc.copy(endpoint = resolvedEp),
                        showToast = targetPcs.size == 1
                    )
                }
                if (targetPcs.size > 1) {
                    Toast.makeText(context, "Sending to ${targetPcs.size} PCs...", Toast.LENGTH_SHORT).show()
                }
                history = store.getHistory()
            }
            connectedNow.size > 1 -> statusMessage = "Select at least one PC with a tick mark first"
            dz != null -> {
                enqueueUriUpload(context, uris, "QR Receiver", dropzone = dz)
                history = store.getHistory()
            }
            pairedPcs.isNotEmpty() -> {
                val fallbackPc = pairedPcs.first()
                val resolvedEp = discoveredAddrs[fallbackPc.pcId] ?: fallbackPc.endpoint
                enqueueUriUpload(context, uris, fallbackPc.pcName, pc = fallbackPc.copy(endpoint = resolvedEp))
                history = store.getHistory()
            }
            else -> statusMessage = "Pair a PC or scan a Receive QR first"
        }
    }

    DisposableEffect(Unit) {
        val listener = {
            scope.launch(Dispatchers.IO) {
                val latest = store.getHistory()
                withContext(Dispatchers.Main) {
                    if (latest != history) {
                        history = latest
                        val newest = latest.firstOrNull()
                        if (newest != null &&
                            !newest.isOutgoing &&
                            System.currentTimeMillis() - newest.timestampMs < 15_000L
                        ) {
                            statusMessage = "${newest.title}: ${newest.detail}"
                        }
                    }
                }
            }
            Unit
        }
        DeviceStore.addHistoryListener(context, listener)
        onDispose { DeviceStore.removeHistoryListener(context, listener) }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                BackgroundSyncService.syncState(context)
                pcState.requestDiscoveryAndProbe()
                scope.launch(Dispatchers.IO) {
                    val freshPcs = store.getPairedPcs()
                    val freshHistory = store.getHistory()
                    val freshBg = store.isBackgroundSyncEnabled()
                    val freshHidden = NotifyHelper.isBackgroundChannelHidden(context)
                    withContext(Dispatchers.Main) {
                        if (freshPcs != pairedPcs) pcState.updatePairedPcsLocal(freshPcs)
                        if (freshHistory != history) history = freshHistory
                        bgSyncEnabled = freshBg
                        statusNotifHidden = freshHidden
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    unreachablePrompt?.let { prompt ->
        PcUnreachableDialog(
            state = prompt,
            onDismiss = { unreachablePrompt = null },
            onRetry = {
                unreachablePrompt = null
                pcState.requestDiscoveryAndProbe()
            },
            onScanQr = {
                unreachablePrompt = null
                statusMessage = null
                showPairingScanner = false
                showDropzoneScanner = true
            },
            onOpenWifiSettings = {
                unreachablePrompt = null
                openWifiSettings()
            }
        )
    }

    activeSharePortal?.let { (portal, info) ->
        val shareSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            sheetState = shareSheetState,
            onDismissRequest = { activeSharePortal = null },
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
                NativeSharePortalView(
                    context = context,
                    info = info,
                    isInternet = portal.isInternet,
                    lanState = lanState,
                    store = store,
                    onHistoryAdded = { history = store.getHistory() }
                )
                Spacer(Modifier.height(8.dp))
            }
        }
    }

    activeHistoryFiles?.let { (title, files) ->
        AlertDialog(
            onDismissRequest = { activeHistoryFiles = null },
            title = {
                Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (entry in files) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable {
                                    if (!openSingleFileTarget(context, entry.target, entry.mime, isOutgoing = true)) {
                                        Toast.makeText(
                                            context,
                                            "Access to ${entry.name} is no longer available",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(
                                    painter = painterResource(id = R.drawable.ic_files),
                                    contentDescription = null,
                                    tint = FileUCViolet,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = entry.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { activeHistoryFiles = null }) {
                    Text("Close")
                }
            }
        )
    }

    renamingPc?.let { target ->
        AlertDialog(
            onDismissRequest = { renamingPc = null },
            title = { Text("Rename Computer", maxLines = 1, overflow = TextOverflow.Ellipsis) },
            text = {
                OutlinedTextField(
                    value = renameDraft,
                    onValueChange = { if (it.length <= 40) renameDraft = it },
                    singleLine = true,
                    label = { Text("Device name") },
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val cleaned = renameDraft.trim()
                        if (cleaned.isNotEmpty() && cleaned != target.pcName) {
                            scope.launch(Dispatchers.IO) {
                                store.renamePairedPc(target.pcId, cleaned)
                                val updated = store.getPairedPcs()
                                DirectShareUpdater.refresh(context, updated)
                                withContext(Dispatchers.Main) {
                                    pcState.updatePairedPcsLocal(updated)
                                }
                            }
                        }
                        renamingPc = null
                    }
                ) {
                    Text("Save")
                }
            },
            dismissButton = {
                TextButton(onClick = { renamingPc = null }) {
                    Text("Cancel")
                }
            }
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    val downPos = down.position
                    if (inputTracker.bounds.contains(downPos) || !inputTracker.focused) {
                        return@awaitEachGesture
                    }
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed || (change.position - downPos).getDistance() > touchSlop) {
                            dismissInputFocus()
                            break
                        }
                    }
                }
            }
    ) {
        Box(
            modifier = Modifier
                .size(1.dp)
                .focusRequester(neutralFocus)
                .focusable()
        )

        fun launchSelectFiles() {
            dismissInputFocus()
            if (pairedPcs.isEmpty() && scannedDropzone == null) {
                statusMessage = "Pair a PC or scan a Receive QR first"
                return
            }
            if (probingAction) return

            val connectedNow = pairedPcs.filter { onlineIds.contains(it.pcId) }
            if (connectedNow.size > 1 && selectedPcIds.none { id -> connectedNow.any { it.pcId == id } }) {
                statusMessage = "Select at least one PC with a tick mark first"
                return
            }
            if (connectedNow.isNotEmpty() || scannedDropzone != null) {
                pendingDropzonePick = null
                filePickerLauncher.launch(arrayOf("*/*"))
                return
            }

            if (lanState.status == LanStatus.CELLULAR_ONLY || lanState.status == LanStatus.OFFLINE) {
                val targetName = pairedPcs.firstOrNull()?.pcName ?: "your PC"
                val msg = if (lanState.status == LanStatus.CELLULAR_ONLY) {
                    "You're on mobile data — connect to the same Wi-Fi as $targetName, or tap Scan QR to send over Internet."
                } else {
                    "No Wi-Fi connection — connect to Wi-Fi to reach $targetName, or tap Scan QR."
                }
                unreachablePrompt = UnreachablePromptState(
                    pcName = "$targetName unreachable",
                    message = msg,
                    showWifiSettings = true
                )
                return
            }

            probingAction = true
            scope.launch {
                try {
                    pcState.requestDiscoveryAndProbe()
                    val credsList = pairedPcs.map { p ->
                        Triple(p.pcId, p.pcName, Triple(discoveredAddrs[p.pcId] ?: p.endpoint, p.certFp, p.deviceToken))
                    }
                    val results = withContext(Dispatchers.IO) {
                        LanReachability.probeBatch(credsList, lanState)
                    }
                    var anyReachable = false
                    var firstIssue: String? = null
                    val revokedPcs = mutableListOf<StoredPc>()
                    for (p in pairedPcs) {
                        when (val r = results[p.pcId]) {
                            is ProbeResult.Reachable -> {
                                anyReachable = true
                                pcState.markOnlineLocal(p.pcId)
                                pcFailureHints.remove(p.pcId)
                            }
                            is ProbeResult.AuthRevoked -> {
                                syncManager.disconnect(p.pcId)
                                revokedPcs.add(p)
                            }
                            is ProbeResult.Unreachable -> {
                                if (!onlineIds.contains(p.pcId)) {
                                    pcFailureHints[p.pcId] = r.issue.shortHint
                                    if (firstIssue == null) firstIssue = r.issue.detailMessage
                                }
                            }
                            null -> Unit
                        }
                    }
                    val freshPcs = if (revokedPcs.isNotEmpty()) {
                        withContext(Dispatchers.IO) {
                            revokedPcs.forEach { store.removePairedPc(it.pcId) }
                            store.getPairedPcs().also { DirectShareUpdater.refresh(context, it) }
                        }.also { pcState.updatePairedPcsLocal(it) }
                    } else {
                        pairedPcs
                    }

                    if (anyReachable || freshPcs.any { onlineIds.contains(it.pcId) }) {
                        pendingDropzonePick = null
                        filePickerLauncher.launch(arrayOf("*/*"))
                    } else {
                        val firstName = freshPcs.firstOrNull()?.pcName ?: "PC"
                        unreachablePrompt = UnreachablePromptState(
                            pcName = "$firstName is offline",
                            message = firstIssue ?: "$firstName is off, asleep, or on a different Wi-Fi.",
                            showWifiSettings = lanState.status != LanStatus.WIFI_READY
                        )
                    }
                } finally {
                    probingAction = false
                }
            }
        }

        Scaffold(
            topBar = {
                if (activeTab == AppDashboardTab.HOME) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .statusBarsPadding()
                            .padding(horizontal = 20.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Image(
                            painter = painterResource(id = R.drawable.ic_bottom_sheet_logo),
                            contentDescription = "FileUC",
                            modifier = Modifier
                                .size(40.dp)
                                .clip(RoundedCornerShape(10.dp))
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "FileUC",
                                style = MaterialTheme.typography.headlineSmall,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "Universal File Utility",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            },
            bottomBar = {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    tonalElevation = 0.dp
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .height(52.dp)
                            .padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val tabs = remember {
                            listOf(
                                Triple(AppDashboardTab.HOME, R.drawable.ic_home, "Home"),
                                Triple(AppDashboardTab.FILE_OPS, R.drawable.ic_file_ops, "File Operations"),
                                Triple(AppDashboardTab.HISTORY, R.drawable.ic_history, "History"),
                                Triple(AppDashboardTab.SETTINGS, R.drawable.ic_settings, "Settings")
                            )
                        }
                        for ((tab, iconRes, desc) in tabs) {
                            val selected = activeTab == tab
                            val interactionSource = remember(tab) { MutableInteractionSource() }
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                                    .clickable(
                                        interactionSource = interactionSource,
                                        indication = null
                                    ) {
                                        dismissInputFocus()
                                        if (tab == AppDashboardTab.HISTORY) {
                                            scope.launch(Dispatchers.IO) {
                                                val h = store.getHistory()
                                                withContext(Dispatchers.Main) { history = h }
                                            }
                                        } else if (tab == AppDashboardTab.SETTINGS) {
                                            scope.launch(Dispatchers.IO) {
                                                val bg = store.isBackgroundSyncEnabled()
                                                val hid = NotifyHelper.isBackgroundChannelHidden(context)
                                                withContext(Dispatchers.Main) {
                                                    bgSyncEnabled = bg
                                                    statusNotifHidden = hid
                                                }
                                            }
                                        }
                                        activeTab = tab
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                Box(
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .background(if (selected) FileUCViolet.copy(alpha = 0.16f) else Color.Transparent)
                                        .padding(horizontal = 16.dp, vertical = 5.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        painter = painterResource(id = iconRes),
                                        contentDescription = desc,
                                        tint = if (selected) FileUCViolet else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(22.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        ) { padding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .consumeWindowInsets(padding)
                    .imePadding()
            ) {
                when (activeTab) {
                    AppDashboardTab.HOME -> {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(
                                start = 16.dp,
                                end = 16.dp,
                                bottom = 76.dp
                            ),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                    item(key = "qr_scanner") {
                        AnimatedVisibility(
                            visible = showPairingScanner || showDropzoneScanner,
                            enter = expandVertically(animationSpec = tween(240)) + fadeIn(animationSpec = tween(200)),
                            exit = shrinkVertically(animationSpec = tween(200)) + fadeOut(animationSpec = tween(160))
                        ) {
                            Card(shape = RoundedCornerShape(18.dp)) {
                                Column(modifier = Modifier.padding(16.dp)) {
                                    QrScannerPanel(
                                        instruction = if (showPairingScanner) {
                                            "Scan the Pairing QR in Windows FileUC Settings"
                                        } else {
                                            "Scan a FileUC Share or Receive QR code from any PC"
                                        },
                                        onQrScanned = { raw ->
                                            val expectPairing = showPairingScanner
                                            showPairingScanner = false
                                            showDropzoneScanner = false
                                            loadingSharePortal = !expectPairing
                                            scope.launch {
                                                try {
                                                    handleScannedQr(
                                                        raw = raw,
                                                        expectPairing = expectPairing,
                                                        store = store,
                                                        lanState = lanState,
                                                        onPaired = { newList ->
                                                            pcState.updatePairedPcsLocal(newList)
                                                            DirectShareUpdater.refresh(context, newList)
                                                            syncManager.syncWithPairedPcs(newList, discoveredAddrs)
                                                            BackgroundSyncService.syncState(context)
                                                            statusMessage = "Paired successfully!"
                                                        },
                                                        onDropzone = { dz ->
                                                            scannedDropzone = dz
                                                            pendingDropzonePick = dz
                                                            filePickerLauncher.launch(arrayOf("*/*"))
                                                        },
                                                        onSharePortal = { pair ->
                                                            activeSharePortal = pair
                                                        },
                                                        onError = { err -> statusMessage = err }
                                                    )
                                                } finally {
                                                    loadingSharePortal = false
                                                }
                                            }
                                        },
                                        onCancel = {
                                            showPairingScanner = false
                                            showDropzoneScanner = false
                                        }
                                    )
                                }
                            }
                        }
                    }

                    if (loadingSharePortal) {
                        item(key = "loading_portal") {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = FileUCViolet
                                )
                                Text(
                                    "Connecting to PC portal...",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    item(key = "paired_header") {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            EnvironmentWarningBanner(
                                lanState = lanState,
                                hasOnlinePc = pairedPcs.any { onlineIds.contains(it.pcId) },
                                hasPairedPcs = pairedPcs.isNotEmpty(),
                                vpnBannerDismissed = vpnBannerDismissed,
                                onDismissVpn = { vpnBannerDismissed = true },
                                onOpenWifiSettings = ::openWifiSettings
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    "PAIRED COMPUTERS",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    text = "(${pairedPcs.size}/3)",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    if (pairedPcs.isEmpty()) {
                        item(key = "paired_empty") {
                            Card(shape = RoundedCornerShape(18.dp)) {
                                Column(modifier = Modifier.padding(16.dp)) {
                                    Text("No paired PCs yet", fontWeight = FontWeight.SemiBold)
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        "Tap '+ Pair PC' below to scan your desktop FileUC QR once, or tap Scan QR.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    } else {
                        val showSelectionTick = connectedPcs.size > 1
                        items(pairedPcs, key = { it.pcId }) { pc ->
                            val isOnline = onlineIds.contains(pc.pcId)
                            val isChecking = !isOnline && checkingPcIds.contains(pc.pcId)
                            val hint = pcFailureHints[pc.pcId]
                            val isSelected = selectedPcIds.contains(pc.pcId)
                            PairedPcCard(
                                pc = pc,
                                isOnline = isOnline,
                                isChecking = isChecking,
                                failureHint = hint,
                                showSelectionTick = showSelectionTick && isOnline,
                                isSelected = isSelected,
                                onToggleSelect = {
                                    dismissInputFocus()
                                    if (showSelectionTick && isOnline) {
                                        hasUserToggledSelection = true
                                        val next = if (selectedPcIds.contains(pc.pcId)) {
                                            selectedPcIds - pc.pcId
                                        } else {
                                            selectedPcIds + pc.pcId
                                        }
                                        selectedPcIds = next
                                        scope.launch(Dispatchers.IO) { store.setSelectedPcIds(next) }
                                    }
                                },
                                onRetry = {
                                    dismissInputFocus()
                                    pcState.requestDiscoveryAndProbe(pc.pcId)
                                },
                                onRename = {
                                    dismissInputFocus()
                                    renameDraft = pc.pcName
                                    renamingPc = pc
                                },
                                onUnpair = {
                                    dismissInputFocus()
                                    unpairPcNow(pc)
                                }
                            )
                        }
                    }

                    item(key = "quick_send_header") {
                        Spacer(Modifier.height(2.dp))
                        Text(
                            "QUICK SEND TO PC",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    item(key = "quick_send_actions") {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Button(
                                onClick = { launchSelectFiles() },
                                enabled = !probingAction,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp),
                                shape = RoundedCornerShape(14.dp),
                                elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp, 0.dp, 0.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = FileUCViolet,
                                    contentColor = Color.White
                                )
                            ) {
                                if (probingAction) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                        color = Color.White
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        "Checking...",
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                } else {
                                    Icon(
                                        painter = painterResource(id = R.drawable.ic_files),
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        "Send Files",
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            OutlinedButton(
                                onClick = {
                                    dismissInputFocus()
                                    statusMessage = null
                                    showPairingScanner = false
                                    showDropzoneScanner = true
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp),
                                shape = RoundedCornerShape(14.dp)
                            ) {
                                Icon(
                                    painter = painterResource(id = R.drawable.ic_qr_scan),
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    "Scan QR",
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }

                    // Isolated Clipboard Card composable so keystrokes never recompose the surrounding dashboard
                    item(key = "clipboard_card") {
                        ClipboardInputCard(
                            inputTracker = inputTracker,
                            collapseSelectionSignal = collapseSelectionSignal,
                            onDismissFocus = ::dismissInputFocus,
                            onReadClipboard = { readPhoneClipboard(context) },
                            onEmptyClipboard = { statusMessage = "Phone clipboard is empty" },
                            onSendText = { msg, onSentSuccess ->
                                val connectedNow = pairedPcs.filter { onlineIds.contains(it.pcId) }
                                val dz = scannedDropzone
                                val targetPcs = when {
                                    connectedNow.size > 1 -> connectedNow.filter { selectedPcIds.contains(it.pcId) }
                                    connectedNow.size == 1 -> connectedNow
                                    dz == null -> listOfNotNull(pairedPcs.firstOrNull())
                                    else -> emptyList()
                                }
                                if (connectedNow.size > 1 && targetPcs.isEmpty()) {
                                    statusMessage = "Select at least one PC with a tick mark first"
                                    return@ClipboardInputCard
                                }
                                if (targetPcs.isEmpty() && dz == null) {
                                    statusMessage = "Pair a PC or scan a Receive QR first"
                                    return@ClipboardInputCard
                                }

                                val isUrl = msg.startsWith("http://", ignoreCase = true) ||
                                    msg.startsWith("https://", ignoreCase = true)

                                if (targetPcs.isEmpty() && dz != null) {
                                    scope.launch {
                                        val res = withContext(Dispatchers.IO) {
                                            runCatching {
                                                if (dz.isInternet) {
                                                    InternetDropzoneClient.sendText(dz.textUrl, msg)
                                                } else {
                                                    sendTextMessage(TransferTarget.QrDropzone(dz.uploadUrl, dz.textUrl), msg)
                                                }
                                            }
                                        }
                                        if (res.isSuccess) {
                                            onSentSuccess()
                                            val updatedHist = withContext(Dispatchers.IO) {
                                                store.addHistory(
                                                    title = if (isUrl) "Link pushed" else "Clipboard pushed",
                                                    detail = msg.take(64),
                                                    isOutgoing = true,
                                                    actionType = if (isUrl) DeviceStore.ACTION_OPEN_URL else DeviceStore.ACTION_COPY_TEXT,
                                                    actionTarget = msg
                                                )
                                                store.getHistory()
                                            }
                                            history = updatedHist
                                            statusMessage = "Copied to PC clipboard!"
                                        } else {
                                            val err = res.exceptionOrNull()
                                            statusMessage = err?.let {
                                                friendlyMobileError(it, "QR Receiver", lanState, isInternetTarget = dz.isInternet)
                                            } ?: "Failed to send text"
                                        }
                                    }
                                    return@ClipboardInputCard
                                }

                                val offlineSinglePc = targetPcs.singleOrNull()?.takeIf { !onlineIds.contains(it.pcId) }
                                if (offlineSinglePc != null &&
                                    (lanState.status == LanStatus.CELLULAR_ONLY || lanState.status == LanStatus.OFFLINE)
                                ) {
                                    statusMessage = LanReachability.diagnoseNetworkError(offlineSinglePc.pcName, "", lanState).detailMessage
                                    return@ClipboardInputCard
                                }

                                scope.launch {
                                    if (offlineSinglePc != null) {
                                        val ep = discoveredAddrs[offlineSinglePc.pcId] ?: offlineSinglePc.endpoint
                                        val probe = withContext(Dispatchers.IO) {
                                            LanReachability.probePairedPc(offlineSinglePc.pcName, ep, offlineSinglePc.certFp, offlineSinglePc.deviceToken, lanState)
                                        }
                                        when (probe) {
                                            is ProbeResult.Reachable -> {
                                                pcState.markOnlineLocal(offlineSinglePc.pcId)
                                                pcFailureHints.remove(offlineSinglePc.pcId)
                                            }
                                            is ProbeResult.AuthRevoked -> {
                                                syncManager.disconnect(offlineSinglePc.pcId)
                                                val updated = withContext(Dispatchers.IO) {
                                                    store.removePairedPc(offlineSinglePc.pcId)
                                                    store.getPairedPcs().also { DirectShareUpdater.refresh(context, it) }
                                                }
                                                pcState.updatePairedPcsLocal(updated)
                                                statusMessage = "${offlineSinglePc.pcName} unpaired this phone."
                                                return@launch
                                            }
                                            is ProbeResult.Unreachable -> {
                                                pcFailureHints[offlineSinglePc.pcId] = probe.issue.shortHint
                                                statusMessage = probe.issue.detailMessage
                                                return@launch
                                            }
                                        }
                                    }

                                    var successCount = 0
                                    var lastError: Throwable? = null
                                    var failedPcName: String? = null
                                    for (pc in targetPcs) {
                                        val resolvedEp = discoveredAddrs[pc.pcId] ?: pc.endpoint
                                        val res = withContext(Dispatchers.IO) {
                                            runCatching {
                                                sendTextMessage(
                                                    TransferTarget.PairedPc(resolvedEp, pc.certFp, pc.deviceToken),
                                                    msg
                                                )
                                            }
                                        }
                                        if (res.isSuccess) {
                                            successCount++
                                        } else {
                                            val err = res.exceptionOrNull()
                                            lastError = err
                                            failedPcName = pc.pcName
                                            if (err is MobileCoreException.Auth) {
                                                syncManager.disconnect(pc.pcId)
                                                val updated = withContext(Dispatchers.IO) {
                                                    store.removePairedPc(pc.pcId)
                                                    store.getPairedPcs().also { DirectShareUpdater.refresh(context, it) }
                                                }
                                                pcState.updatePairedPcsLocal(updated)
                                            }
                                        }
                                    }

                                    if (successCount > 0) {
                                        onSentSuccess()
                                        val updatedHist = withContext(Dispatchers.IO) {
                                            store.addHistory(
                                                title = if (isUrl) "Link pushed" else "Clipboard pushed",
                                                detail = msg.take(64),
                                                isOutgoing = true,
                                                actionType = if (isUrl) DeviceStore.ACTION_OPEN_URL else DeviceStore.ACTION_COPY_TEXT,
                                                actionTarget = msg
                                            )
                                            store.getHistory()
                                        }
                                        history = updatedHist
                                        statusMessage = if (targetPcs.size > 1 && successCount < targetPcs.size) {
                                            "Sent to $successCount of ${targetPcs.size} PCs"
                                        } else {
                                            "Copied to PC clipboard!"
                                        }
                                    } else {
                                        statusMessage = lastError?.let { friendlyMobileError(it, failedPcName, lanState) } ?: "Failed to send text"
                                    }
                                }
                            }
                        )
                    }

                    item(key = "received_folder_card") {
                        Spacer(Modifier.height(2.dp))
                        ReceivedFolderCard(
                            onOpenFolder = {
                                dismissInputFocus()
                                openDownloadsFolder(context)
                            }
                        )
                    }
                        }
                    }

                    AppDashboardTab.FILE_OPS -> {
                        FileOperationsTabContent()
                    }

                    AppDashboardTab.HISTORY -> {
                        HistoryTabContent(
                            history = history,
                            onOpenItem = { h ->
                                dismissInputFocus()
                                openHistoryItem(context, h) { title, files ->
                                    activeHistoryFiles = title to files
                                }
                            },
                            onDeleteItem = { h ->
                                dismissInputFocus()
                                store.removeHistoryItem(h.id)
                                history = store.getHistory()
                            },
                            onClearAll = {
                                dismissInputFocus()
                                store.clearHistory()
                                history = emptyList()
                            }
                        )
                    }

                    AppDashboardTab.SETTINGS -> {
                        SettingsTabContent(
                            themeMode = themeMode,
                            onSelectThemeMode = onThemeModeChange,
                            bgSyncEnabled = bgSyncEnabled,
                            statusNotifHidden = statusNotifHidden,
                            onToggleBgSync = { enabled ->
                                store.setBackgroundSyncEnabled(enabled)
                                bgSyncEnabled = enabled
                                syncManager.applyBackgroundSetting(enabled)
                                BackgroundSyncService.syncState(context)
                                if (enabled) {
                                    syncManager.syncWithPairedPcs(pairedPcs, discoveredAddrs)
                                }
                            },
                            onOpenStatusNotificationSetting = {
                                NotifyHelper.openBackgroundChannelSettings(context)
                            },
                            onOpenAppNotifications = {
                                val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                                        putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                                    }
                                } else {
                                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                        data = Uri.fromParts("package", context.packageName, null)
                                    }
                                }
                                runCatching { context.startActivity(intent) }
                            }
                        )
                    }
                }

                if (activeTab == AppDashboardTab.HOME &&
                    pairedPcs.size < 3 &&
                    !showPairingScanner &&
                    !showDropzoneScanner
                ) {
                    Surface(
                        onClick = {
                            dismissInputFocus()
                            statusMessage = null
                            showDropzoneScanner = false
                            showPairingScanner = true
                        },
                        shape = CircleShape,
                        color = FileUCViolet,
                        contentColor = Color.White,
                        shadowElevation = 2.dp,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(end = 16.dp, bottom = 14.dp)
                            .zIndex(1f)
                    ) {
                        Row(
                            modifier = Modifier
                                .height(42.dp)
                                .padding(horizontal = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Icon(
                                painter = painterResource(id = R.drawable.ic_add),
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = "Pair PC",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }

                FloatingStatusBanner(
                    statusMessage = statusMessage,
                    onDismiss = { statusMessage = null },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .zIndex(10f)
                        .padding(start = 16.dp, end = 16.dp, bottom = 12.dp)
                )
            }
        }
    }
}

@Composable
private fun ClipboardInputCard(
    inputTracker: InputFocusTracker,
    collapseSelectionSignal: Int,
    onDismissFocus: () -> Unit,
    onReadClipboard: () -> String,
    onEmptyClipboard: () -> Unit,
    onSendText: (String, () -> Unit) -> Unit
) {
    var quickNoteValue by remember { mutableStateOf(TextFieldValue("")) }
    var errorVisible by remember { mutableStateOf(false) }
    var lastErrorText by remember { mutableStateOf("Type or paste text before sending") }

    LaunchedEffect(collapseSelectionSignal) {
        if (collapseSelectionSignal > 0 && !quickNoteValue.selection.collapsed) {
            quickNoteValue = quickNoteValue.copy(
                selection = TextRange(quickNoteValue.text.length)
            )
        }
    }

    LaunchedEffect(errorVisible) {
        if (errorVisible) {
            delay(2500)
            errorVisible = false
        }
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = quickNoteValue,
            onValueChange = {
                quickNoteValue = it
                if (errorVisible && it.text.isNotBlank()) {
                    errorVisible = false
                }
            },
            isError = errorVisible,
            label = { Text("Quick link or note to PC clipboard") },
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier
                .fillMaxWidth()
                .onGloballyPositioned { inputTracker.bounds = it.boundsInRoot() }
                .onFocusChanged { inputTracker.focused = it.isFocused },
            minLines = 2,
            maxLines = 8
        )

        AnimatedVisibility(
            visible = errorVisible,
            enter = fadeIn(animationSpec = tween(150)) + expandVertically(animationSpec = tween(150)),
            exit = fadeOut(animationSpec = tween(150)) + shrinkVertically(animationSpec = tween(150))
        ) {
            Text(
                text = lastErrorText,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(start = 4.dp, top = 6.dp)
            )
        }

        Spacer(Modifier.height(10.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            OutlinedButton(
                onClick = {
                    onDismissFocus()
                    val clip = onReadClipboard()
                    if (clip.isNotBlank()) {
                        quickNoteValue = TextFieldValue(
                            text = clip,
                            selection = TextRange(clip.length)
                        )
                        errorVisible = false
                    } else {
                        onEmptyClipboard()
                    }
                },
                modifier = Modifier.weight(1f).height(44.dp),
                shape = RoundedCornerShape(12.dp),
                contentPadding = PaddingValues(horizontal = 12.dp)
            ) {
                Text("Paste", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
            }
            Button(
                onClick = {
                    onDismissFocus()
                    val msg = quickNoteValue.text.trim()
                    if (msg.isEmpty()) {
                        lastErrorText = "Type or paste text before sending"
                        errorVisible = true
                        return@Button
                    }
                    errorVisible = false
                    onSendText(msg) {
                        quickNoteValue = TextFieldValue("")
                    }
                },
                modifier = Modifier.weight(1f).height(44.dp),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = FileUCViolet),
                contentPadding = PaddingValues(horizontal = 12.dp)
            ) {
                Text("Send", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun FloatingStatusBanner(
    statusMessage: String?,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    var displayed by remember { mutableStateOf("") }
    LaunchedEffect(statusMessage) {
        if (statusMessage != null) {
            displayed = statusMessage
        }
    }

    AnimatedVisibility(
        visible = statusMessage != null,
        enter = slideInVertically(animationSpec = tween(180), initialOffsetY = { it / 2 }) + fadeIn(tween(180)),
        exit = slideOutVertically(animationSpec = tween(180), targetOffsetY = { it / 2 }) + fadeOut(tween(180)),
        modifier = modifier
    ) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            tonalElevation = 6.dp,
            shadowElevation = 8.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = displayed,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium
                )
                TextButton(
                    onClick = onDismiss,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Text("Dismiss")
                }
            }
        }
    }
}

@Composable
private fun SwipeRevealDeleteHistoryCard(
    item: TransferHistoryItem,
    onClick: () -> Unit,
    onDelete: () -> Unit
) {
    var revealed by remember(item.id) { mutableStateOf(false) }
    var dragAccumulator by remember(item.id) { mutableFloatStateOf(0f) }
    val offsetX by animateDpAsState(
        targetValue = if (revealed) (-76).dp else 0.dp,
        label = "historySwipeOffset"
    )

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
    ) {
        Box(
            modifier = Modifier
                .matchParentSize()
                .graphicsLayer {
                    alpha = ((-offsetX.value) / 18f).coerceIn(0f, 1f)
                },
            contentAlignment = Alignment.CenterEnd
        ) {
            Box(
                modifier = Modifier
                    .width(68.dp)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xFFDC2626))
                    .clickable(enabled = revealed) { onDelete() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    painter = painterResource(id = R.drawable.ic_delete),
                    contentDescription = "Delete activity",
                    tint = Color.White,
                    modifier = Modifier.size(22.dp)
                )
            }
        }

        Card(
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier
                .fillMaxWidth()
                .offset { IntOffset(offsetX.toPx().roundToInt(), 0) }
                .pointerInput(item.id) {
                    detectHorizontalDragGestures(
                        onDragStart = { dragAccumulator = 0f },
                        onHorizontalDrag = { _, dragAmount ->
                            dragAccumulator += dragAmount
                            if (dragAccumulator < -40f && !revealed) {
                                revealed = true
                            } else if (dragAccumulator > 40f && revealed) {
                                revealed = false
                            }
                        }
                    )
                }
                .clickable {
                    if (revealed) {
                        revealed = false
                    } else {
                        onClick()
                    }
                }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp)
            ) {
                Text(
                    item.title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(2.dp))
                AdaptiveSingleLineDetail(item = item)
            }
        }
    }
}

@Composable
private fun AdaptiveSingleLineDetail(item: TransferHistoryItem) {
    val detailStyle = MaterialTheme.typography.bodySmall
    val detailColor = MaterialTheme.colorScheme.onSurfaceVariant

    if (item.fileNames.size <= 1) {
        val text = item.detail.ifBlank { item.fileNames.firstOrNull().orEmpty() }
        Text(
            text = text,
            style = detailStyle,
            color = detailColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        return
    }

    val measurer = rememberTextMeasurer()
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val maxWidthPx = constraints.maxWidth
        val names = item.fileNames
        val n = names.size

        val fittedText = remember(item.id, maxWidthPx, names) {
            val full = names.joinToString(", ")
            if (measurer.measure(full, style = detailStyle, maxLines = 1, constraints = Constraints(maxWidth = Int.MAX_VALUE)).size.width <= maxWidthPx) {
                full
            } else {
                var chosen: String? = null
                for (k in (n - 1) downTo 1) {
                    val rem = n - k
                    val suffix = if (rem == 1) "and 1 other file" else "and other $rem files"
                    val candidate = "${names.take(k).joinToString(", ")} $suffix"
                    if (measurer.measure(candidate, style = detailStyle, maxLines = 1, constraints = Constraints(maxWidth = Int.MAX_VALUE)).size.width <= maxWidthPx) {
                        chosen = candidate
                        break
                    }
                }
                chosen
            }
        }

        if (fittedText != null) {
            Text(
                text = fittedText,
                style = detailStyle,
                color = detailColor,
                maxLines = 1,
                softWrap = false
            )
        } else {
            val rem = n - 1
            val suffix = if (rem == 1) " and 1 other file" else " and other $rem files"
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = names[0],
                    style = detailStyle,
                    color = detailColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                Text(
                    text = suffix,
                    style = detailStyle,
                    color = detailColor,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }
}

@Composable
private fun EnvironmentWarningBanner(
    lanState: LanNetworkState,
    hasOnlinePc: Boolean,
    hasPairedPcs: Boolean,
    vpnBannerDismissed: Boolean,
    onDismissVpn: () -> Unit,
    onOpenWifiSettings: () -> Unit
) {
    val showCellular = hasPairedPcs && !hasOnlinePc && lanState.status == LanStatus.CELLULAR_ONLY
    val showOffline = hasPairedPcs && !hasOnlinePc && lanState.status == LanStatus.OFFLINE
    val showVpn = hasPairedPcs && !hasOnlinePc && !showCellular && !showOffline && lanState.hasVpn && !vpnBannerDismissed

    val bannerData = when {
        showCellular -> Triple(
            "On mobile data",
            "Connect to the same Wi-Fi as your PC, or use Scan QR for Internet transfer.",
            true
        )
        showOffline -> Triple(
            "No Wi-Fi connection",
            "Turn on Wi-Fi to reach your paired PCs, or use Scan QR.",
            true
        )
        showVpn -> Triple(
            "VPN is active",
            "Some VPNs block local Wi-Fi transfers. Pause VPN or exclude FileUC if sending fails.",
            false
        )
        else -> null
    }

    var rendered by remember { mutableStateOf(bannerData) }
    LaunchedEffect(bannerData) {
        if (bannerData != null) rendered = bannerData
    }

    AnimatedVisibility(
        visible = bannerData != null,
        enter = expandVertically(tween(200)) + fadeIn(tween(200)),
        exit = shrinkVertically(tween(180)) + fadeOut(tween(180))
    ) {
        val current = rendered ?: return@AnimatedVisibility
        val accent = Color(0xFFD97706)
        Card(
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = accent.copy(alpha = 0.12f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(accent)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = current.first,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = accent
                    )
                    Text(
                        text = current.second,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (current.third) {
                    TextButton(
                        onClick = onOpenWifiSettings,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text("Wi-Fi", maxLines = 1, softWrap = false)
                    }
                } else {
                    TextButton(
                        onClick = onDismissVpn,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Text("Dismiss", maxLines = 1, softWrap = false)
                    }
                }
            }
        }
    }
}

@Composable
private fun PairedPcCard(
    pc: StoredPc,
    isOnline: Boolean,
    isChecking: Boolean,
    failureHint: String?,
    showSelectionTick: Boolean,
    isSelected: Boolean,
    onToggleSelect: () -> Unit,
    onRetry: () -> Unit,
    onRename: () -> Unit,
    onUnpair: () -> Unit
) {
    var revealed by remember(pc.pcId) { mutableStateOf(false) }
    var dragAccumulator by remember(pc.pcId) { mutableFloatStateOf(0f) }
    val offsetX by animateDpAsState(
        targetValue = if (revealed) (-132).dp else 0.dp,
        label = "pcSwipeOffset"
    )

    val dotColor = when {
        isOnline -> FileUCEmerald
        isChecking -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
        else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
    }
    val statusText = when {
        isOnline -> "Connected"
        isChecking -> "Checking connection..."
        !failureHint.isNullOrBlank() -> failureHint
        else -> "Offline or different Wi-Fi"
    }
    val statusColor = if (isOnline) {
        FileUCEmerald
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
    ) {
        Box(
            modifier = Modifier
                .matchParentSize()
                .graphicsLayer {
                    alpha = ((-offsetX.value) / 24f).coerceIn(0f, 1f)
                },
            contentAlignment = Alignment.CenterEnd
        ) {
            Row(
                modifier = Modifier.fillMaxHeight(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .width(56.dp)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(14.dp))
                        .background(FileUCViolet)
                        .clickable(enabled = revealed) {
                            revealed = false
                            onRename()
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        painter = painterResource(id = R.drawable.ic_edit),
                        contentDescription = "Rename PC",
                        tint = Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Box(
                    modifier = Modifier
                        .width(56.dp)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xFFDC2626))
                        .clickable(enabled = revealed) {
                            revealed = false
                            onUnpair()
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        painter = painterResource(id = R.drawable.ic_delete),
                        contentDescription = "Unpair PC",
                        tint = Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }

        Card(
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .fillMaxWidth()
                .offset { IntOffset(offsetX.toPx().roundToInt(), 0) }
                .pointerInput(pc.pcId) {
                    detectHorizontalDragGestures(
                        onDragStart = { dragAccumulator = 0f },
                        onHorizontalDrag = { _, dragAmount ->
                            dragAccumulator += dragAmount
                            if (dragAccumulator < -40f && !revealed) {
                                revealed = true
                            } else if (dragAccumulator > 40f && revealed) {
                                revealed = false
                            }
                        }
                    )
                }
                .clip(RoundedCornerShape(16.dp))
                .clickable(enabled = revealed || showSelectionTick) {
                    if (revealed) {
                        revealed = false
                    } else if (showSelectionTick) {
                        onToggleSelect()
                    }
                }
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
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
                        text = pc.pcName,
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
                            text = statusText,
                            style = MaterialTheme.typography.bodySmall,
                            color = statusColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                if (!isOnline && !isChecking) {
                    TextButton(
                        onClick = onRetry,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text("Retry", maxLines = 1, softWrap = false)
                    }
                } else if (showSelectionTick) {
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
                                contentDescription = "Selected target",
                                tint = Color.White,
                                modifier = Modifier.size(15.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PcUnreachableDialog(
    state: UnreachablePromptState,
    onDismiss: () -> Unit,
    onRetry: () -> Unit,
    onScanQr: () -> Unit,
    onOpenWifiSettings: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(state.pcName, maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
        text = {
            Text(
                text = state.message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onScanQr) {
                    Text("Scan QR")
                }
                if (state.showWifiSettings) {
                    Button(onClick = onOpenWifiSettings) {
                        Text("Wi-Fi Settings")
                    }
                } else {
                    Button(onClick = onRetry) {
                        Text("Retry")
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

private suspend fun handleScannedQr(
    raw: String,
    expectPairing: Boolean,
    store: DeviceStore,
    lanState: LanNetworkState,
    onPaired: (List<StoredPc>) -> Unit,
    onDropzone: (ScannedQrAction.ReceiveDropzone) -> Unit,
    onSharePortal: (Pair<ScannedQrAction.SharePortal, InternetDropzoneClient.SharePortalInfo>) -> Unit,
    onError: (String) -> Unit
) {
    val trimmed = raw.trim()
    val isInet = trimmed.startsWith("https://", ignoreCase = true)
    try {
        if (isAppDownloadQr(trimmed)) {
            onError(
                if (expectPairing) {
                    "That's the FileUC Mobile download QR. Use 'Pair Phone' in desktop Preferences to pair."
                } else {
                    "That's the FileUC Mobile download QR, not a Send/Receive QR."
                }
            )
            return
        }
        when (val action = withContext(Dispatchers.IO) { parseScannedQr(trimmed) }) {
            is ScannedQrAction.PairPc -> {
                if (!expectPairing) {
                    onError("That's a Pairing QR code. Tap '+ Pair PC' to pair a computer.")
                    return
                }
                val creds = withContext(Dispatchers.IO) {
                    pairWithPc(raw, store.getOrCreateMobileId(), store.getDeviceName())
                }
                store.savePairedPc(
                    StoredPc(
                        pcId = creds.pcId,
                        pcName = creds.pcName,
                        endpoint = creds.endpoint,
                        certFp = creds.certFp,
                        deviceToken = creds.deviceToken,
                        pairedAtUnix = System.currentTimeMillis() / 1000L
                    )
                )
                onPaired(store.getPairedPcs())
            }
            is ScannedQrAction.ReceiveDropzone -> {
                if (expectPairing) {
                    onError("That's a Receive QR code. Tap Scan QR under Quick Send to send files.")
                    return
                }
                if (!action.isInternet && (lanState.status == LanStatus.CELLULAR_ONLY || lanState.status == LanStatus.OFFLINE)) {
                    onError(
                        LanReachability.diagnoseNetworkError(
                            pcName = "QR Receiver",
                            rawError = "",
                            lanState = lanState,
                            isInternetTarget = false,
                            isLocalQrTarget = true
                        ).detailMessage
                    )
                    return
                }
                withContext(Dispatchers.IO) {
                    if (action.isInternet) {
                        InternetDropzoneClient.notifyConnected(action.qrUrl)
                    } else {
                        notifyReceiveDropzoneConnected(action.qrUrl)
                    }
                }
                onDropzone(action)
            }
            is ScannedQrAction.SharePortal -> {
                if (expectPairing) {
                    onError("That's a Share QR code. Tap Scan QR under Quick Send to receive or copy it.")
                    return
                }
                if (!action.isInternet && (lanState.status == LanStatus.CELLULAR_ONLY || lanState.status == LanStatus.OFFLINE)) {
                    onError(
                        LanReachability.diagnoseNetworkError(
                            pcName = "QR Receiver",
                            rawError = "",
                            lanState = lanState,
                            isInternetTarget = false,
                            isLocalQrTarget = true
                        ).detailMessage
                    )
                    return
                }
                val info = withContext(Dispatchers.IO) {
                    InternetDropzoneClient.fetchShareInfo(
                        infoUrl = action.infoUrl,
                        baseUrl = action.baseUrl,
                        fallbackNotifyUrl = action.notifyUrl
                    )
                }
                onSharePortal(action to info)
            }
        }
    } catch (e: Exception) {
        onError(friendlyMobileError(e, "PC", lanState, isInternetTarget = isInet, isLocalQrTarget = !isInet && !expectPairing))
    }
}

fun isAppDownloadQr(raw: String): Boolean {
    val trimmed = raw.trim()
    val lower = trimmed.lowercase()
    if (!(lower.startsWith("http://") || lower.startsWith("https://"))) return false
    val path = runCatching { android.net.Uri.parse(trimmed).path?.lowercase().orEmpty() }.getOrDefault("")
    return path == "/app" || path.startsWith("/app/") || path.endsWith(".apk")
}

fun friendlyMobileError(
    t: Throwable,
    pcName: String? = null,
    lanState: LanNetworkState? = null,
    isInternetTarget: Boolean = false,
    isLocalQrTarget: Boolean = false
): String = LanReachability.diagnoseThrowable(
    pcName = pcName,
    t = t,
    lanState = lanState ?: LanNetworkState(status = LanStatus.WIFI_READY),
    isInternetTarget = isInternetTarget,
    isLocalQrTarget = isLocalQrTarget
).detailMessage

fun enqueueUriUpload(
    context: Context,
    uris: List<Uri>,
    label: String,
    pc: StoredPc? = null,
    dropzone: ScannedQrAction.ReceiveDropzone? = null,
    showToast: Boolean = true,
    suppressErrorNotification: Boolean = false
): UUID? {
    if (uris.isEmpty() || (pc == null && dropzone == null)) {
        return null
    }
    val batchId = UUID.randomUUID().toString()
    val builder = Data.Builder()
        .putString(TransferWorker.KEY_BATCH_ID, batchId)
        .putStringArray(TransferWorker.KEY_URIS, uris.map { it.toString() }.toTypedArray())
        .putString(TransferWorker.KEY_TARGET_LABEL, label)
        .putBoolean(TransferWorker.KEY_SUPPRESS_ERROR_NOTIF, suppressErrorNotification)

    if (pc != null) {
        builder
            .putString(TransferWorker.KEY_TARGET_MODE, TransferWorker.MODE_PAIRED)
            .putString(TransferWorker.KEY_PC_ID, pc.pcId)
            .putString(TransferWorker.KEY_ENDPOINT, pc.endpoint)
            .putString(TransferWorker.KEY_CERT_FP, pc.certFp)
            .putString(TransferWorker.KEY_DEVICE_TOKEN, pc.deviceToken)
    } else if (dropzone != null) {
        builder
            .putString(TransferWorker.KEY_TARGET_MODE, TransferWorker.MODE_QR)
            .putString(TransferWorker.KEY_UPLOAD_URL, dropzone.uploadUrl)
            .putString(TransferWorker.KEY_TEXT_URL, dropzone.textUrl)
    }

    val preopened = uris.mapNotNull { uri ->
        val meta = TransferWorker.resolveMeta(context, uri)
        val pfd = runCatching { context.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
        pfd?.let { PreopenedFile(it, meta.first, meta.second, meta.third) }
    }
    if (preopened.isNotEmpty()) {
        PendingUploadRegistry.put(batchId, preopened)
    }

    val req = OneTimeWorkRequestBuilder<TransferWorker>()
        .setInputData(builder.build())
        .build()

    runCatching {
        WorkManager.getInstance(context).enqueue(req)
    }.onFailure {
        PendingUploadRegistry.remove(batchId)
        return null
    }
    if (showToast) {
        Toast.makeText(context, "Sending to $label...", Toast.LENGTH_SHORT).show()
    }
    return req.id
}

@Composable
private fun FileOperationsTabContent() {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                painter = painterResource(id = R.drawable.ic_file_ops),
                contentDescription = null,
                tint = FileUCViolet,
                modifier = Modifier.size(44.dp)
            )
            Text(
                text = "File Operations",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = "Under development",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
private fun HistoryTabContent(
    history: List<TransferHistoryItem>,
    onOpenItem: (TransferHistoryItem) -> Unit,
    onDeleteItem: (TransferHistoryItem) -> Unit,
    onClearAll: () -> Unit
) {
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(history.size) {
        nowMs = System.currentTimeMillis()
        while (true) {
            delay(10_000L)
            nowMs = System.currentTimeMillis()
        }
    }

    val grouped = remember(history, nowMs) {
        val zone = ZoneId.systemDefault()
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        val out = ArrayList<Pair<String, List<TransferHistoryItem>>>()
        var currentLabel: String? = null
        var currentList = ArrayList<TransferHistoryItem>()
        for (item in history) {
            val label = formatHistoryTimeBucket(item.timestampMs, nowMs, today, zone)
            if (label != currentLabel) {
                if (currentLabel != null && currentList.isNotEmpty()) {
                    out.add(currentLabel to currentList)
                }
                currentLabel = label
                currentList = ArrayList()
            }
            currentList.add(item)
        }
        if (currentLabel != null && currentList.isNotEmpty()) {
            out.add(currentLabel to currentList)
        }
        out
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item(key = "full_history_top") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "ACTIVITY HISTORY",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (history.isNotEmpty()) {
                    Text(
                        text = "Clear All",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onClearAll() }
                            .padding(horizontal = 8.dp, vertical = 2.dp)
                    )
                }
            }
        }

        if (history.isEmpty()) {
            item(key = "full_history_empty") {
                Card(shape = RoundedCornerShape(16.dp)) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(18.dp)
                    ) {
                        Text(
                            "No activity recorded yet",
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "Files sent, clipboard pushes, and downloads from desktop Share QRs will appear here.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        } else {
            for ((sectionIndex, section) in grouped.withIndex()) {
                val (label, itemsInGroup) = section
                val stableId = itemsInGroup.firstOrNull()?.id ?: sectionIndex.toString()
                item(key = "history_divider_${sectionIndex}_$stableId") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = if (sectionIndex == 0) 2.dp else 8.dp, bottom = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        HorizontalDivider(
                            modifier = Modifier.weight(1f),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
                        )
                    }
                }
                items(itemsInGroup, key = { it.id }) { h ->
                    SwipeRevealDeleteHistoryCard(
                        item = h,
                        onClick = { onOpenItem(h) },
                        onDelete = { onDeleteItem(h) }
                    )
                }
            }
        }
    }
}

private val HISTORY_WEEKDAY_FORMAT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("EEEE", Locale.ENGLISH)
private val HISTORY_DATE_FORMAT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("d MMM, yyyy", Locale.ENGLISH)

private fun formatHistoryTimeBucket(
    timestampMs: Long,
    nowMs: Long,
    today: LocalDate,
    zone: ZoneId
): String {
    val zoned = Instant.ofEpochMilli(timestampMs).atZone(zone)
    val itemDate = zoned.toLocalDate()
    val daysAgo = ChronoUnit.DAYS.between(itemDate, today).toInt()
    if (daysAgo <= 0) {
        val diffSec = ((nowMs - timestampMs).coerceAtLeast(0L)) / 1000L
        return when {
            diffSec < 5L -> "Just now"
            diffSec < 60L -> "$diffSec second${if (diffSec == 1L) "" else "s"} ago"
            diffSec < 3600L -> {
                val mins = diffSec / 60L
                "$mins minute${if (mins == 1L) "" else "s"} ago"
            }
            else -> {
                val hours = (diffSec / 3600L).coerceAtLeast(1L)
                "$hours hour${if (hours == 1L) "" else "s"} ago"
            }
        }
    }
    return when {
        daysAgo == 1 -> "Yesterday"
        daysAgo in 2..6 -> HISTORY_WEEKDAY_FORMAT.format(zoned)
        else -> HISTORY_DATE_FORMAT.format(zoned)
    }
}

@Composable
private fun SettingsTabContent(
    themeMode: AppThemeMode,
    onSelectThemeMode: (AppThemeMode) -> Unit,
    bgSyncEnabled: Boolean,
    statusNotifHidden: Boolean,
    onToggleBgSync: (Boolean) -> Unit,
    onOpenStatusNotificationSetting: () -> Unit,
    onOpenAppNotifications: () -> Unit
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item(key = "settings_header") {
            Text(
                "APP SETTINGS",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        item(key = "settings_appearance") {
            Card(shape = RoundedCornerShape(18.dp)) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        "Appearance",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    ThemeModeSegment(
                        selected = themeMode,
                        onSelect = onSelectThemeMode
                    )
                }
            }
        }

        item(key = "settings_sync_notifications") {
            Card(shape = RoundedCornerShape(18.dp)) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "Keep Sync Alive in Background",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                "Stay reachable on Wi-Fi when closed. Zero cellular drain.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = bgSyncEnabled,
                            onCheckedChange = onToggleBgSync
                        )
                    }

                    HorizontalDivider()

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { onOpenStatusNotificationSetting() }
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "Hide Persistent Status Card",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                "Hides only the drawer status card; sync and alerts stay active.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Text(
                            text = if (statusNotifHidden) "Hidden" else "Visible",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (statusNotifHidden) {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            } else {
                                FileUCViolet
                            },
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant)
                                .padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }

                    HorizontalDivider()

                    TextButton(
                        onClick = onOpenAppNotifications,
                        contentPadding = PaddingValues(0.dp)
                    ) {
                        Text("Open Android Notification Settings")
                    }
                }
            }
        }
    }
}

@Composable
private fun ThemeModeSegment(
    selected: AppThemeMode,
    onSelect: (AppThemeMode) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        for (option in AppThemeMode.entries) {
            val isSelected = option == selected
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (isSelected) MaterialTheme.colorScheme.primary else Color.Transparent)
                    .clickable { onSelect(option) }
                    .padding(vertical = 8.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = option.label,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (isSelected) {
                        MaterialTheme.colorScheme.onPrimary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }
}

private data class HistoryFileEntry(
    val name: String,
    val target: String,
    val mime: String
)

private fun parseHistoryFileEntries(item: TransferHistoryItem): List<HistoryFileEntry> {
    val raw = item.actionTarget.trim()
    if (raw.startsWith("[")) {
        val parsed = runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { idx ->
                val o = arr.optJSONObject(idx) ?: return@mapNotNull null
                val uri = o.optString("uri").trim()
                if (uri.isEmpty()) return@mapNotNull null
                HistoryFileEntry(
                    name = o.optString("name", "File ${idx + 1}").ifBlank { "File ${idx + 1}" },
                    target = uri,
                    mime = o.optString("mime", "")
                )
            }
        }.getOrDefault(emptyList())
        if (parsed.isNotEmpty()) return parsed
    }
    return emptyList()
}

private fun openDownloadsFolder(context: Context) {
    val fileUcFolderUri = runCatching {
        DocumentsContract.buildDocumentUri(
            "com.android.externalstorage.documents",
            "primary:Download/FileUC"
        )
    }.getOrNull()

    val openedFolder = if (fileUcFolderUri != null) {
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(fileUcFolderUri, "vnd.android.document/directory")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            )
        }.isSuccess
    } else {
        false
    }

    val opened = openedFolder || runCatching {
        context.startActivity(
            Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }.isSuccess
    if (!opened) {
        Toast.makeText(context, "Open your Downloads/FileUC folder to view files", Toast.LENGTH_SHORT).show()
    }
}

@Composable
private fun ReceivedFolderCard(onOpenFolder: () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            "RECEIVED FILES",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(6.dp))
        Card(
            onClick = onOpenFolder,
            shape = RoundedCornerShape(16.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(FileUCViolet.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        painter = painterResource(id = R.drawable.ic_files),
                        contentDescription = null,
                        tint = FileUCViolet,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Downloads / FileUC",
                        style = MaterialTheme.typography.bodyMedium,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "Files from PC auto-save here • Tap to open",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Text(
                    text = "Open",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = FileUCViolet
                )
            }
        }
    }
}

private fun openSingleFileTarget(
    context: Context,
    rawTarget: String,
    mimeType: String,
    isOutgoing: Boolean
): Boolean {
    val target = rawTarget.trim()
    val contentUri = when {
        target.startsWith("content://") -> Uri.parse(target)
        target.startsWith("file://") -> {
            val f = Uri.parse(target).path?.let { File(it) }
            if (f != null && f.exists()) {
                runCatching {
                    FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f)
                }.getOrNull()
            } else null
        }
        target.isNotEmpty() -> {
            val f = File(target)
            if (f.exists()) {
                runCatching {
                    FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f)
                }.getOrNull()
            } else null
        }
        else -> null
    } ?: return false

    val mime = mimeType.ifBlank { "*/*" }
    val viewIntent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(contentUri, mime)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    val launched = runCatching { context.startActivity(viewIntent) }.isSuccess ||
        runCatching {
            context.startActivity(
                Intent.createChooser(viewIntent, "Open with")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }.isSuccess
    if (!launched && !isOutgoing) {
        openDownloadsFolder(context)
    }
    return launched
}

private fun openHistoryItem(
    context: Context,
    item: TransferHistoryItem,
    onShowMultiFiles: (String, List<HistoryFileEntry>) -> Unit = { _, _ -> }
) {
    fun copyText(value: String) {
        val cleaned = value.trim()
        if (cleaned.isEmpty()) return
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("FileUC", cleaned))
        Toast.makeText(context, "Copied to clipboard", Toast.LENGTH_SHORT).show()
    }

    when (item.actionType) {
        DeviceStore.ACTION_COPY_TEXT -> copyText(item.actionTarget.ifBlank { item.detail })
        DeviceStore.ACTION_OPEN_URL -> {
            val rawUrl = item.actionTarget.ifBlank { item.detail }.trim()
            val parsedUri = runCatching { Uri.parse(rawUrl) }.getOrNull()
            val scheme = parsedUri?.scheme?.lowercase()
            val opened = if (parsedUri != null && (scheme == "http" || scheme == "https")) {
                runCatching {
                    context.startActivity(
                        Intent(Intent.ACTION_VIEW, parsedUri)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }.isSuccess
            } else {
                false
            }
            if (!opened) copyText(rawUrl)
        }
        DeviceStore.ACTION_OPEN_FILES -> {
            val entries = parseHistoryFileEntries(item)
            if (entries.size == 1) {
                if (!openSingleFileTarget(context, entries[0].target, entries[0].mime, item.isOutgoing) && !item.isOutgoing) {
                    openDownloadsFolder(context)
                }
            } else if (entries.isNotEmpty()) {
                onShowMultiFiles(item.title, entries)
            } else if (!item.isOutgoing) {
                openDownloadsFolder(context)
            } else {
                Toast.makeText(context, "Files from this transfer are no longer accessible", Toast.LENGTH_SHORT).show()
            }
        }
        DeviceStore.ACTION_OPEN_FILE -> {
            if (!openSingleFileTarget(context, item.actionTarget, item.mimeType, item.isOutgoing)) {
                if (!item.isOutgoing) {
                    openDownloadsFolder(context)
                } else {
                    Toast.makeText(context, "File access is no longer available", Toast.LENGTH_SHORT).show()
                }
            }
        }
        DeviceStore.ACTION_OPEN_DOWNLOADS -> openDownloadsFolder(context)
        else -> {
            val fallback = item.actionTarget.ifBlank { item.detail }.trim()
            if (fallback.startsWith("http://", ignoreCase = true) ||
                fallback.startsWith("https://", ignoreCase = true)
            ) {
                val opened = runCatching {
                    context.startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse(fallback))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }.isSuccess
                if (!opened) copyText(fallback)
            } else if (item.title.contains("Received", ignoreCase = true) && item.fileNames.isNotEmpty()) {
                openDownloadsFolder(context)
            } else if (item.fileNames.isNotEmpty() || item.title.startsWith("Sent ", ignoreCase = true)) {
                Toast.makeText(context, "Files from this older transfer aren't linked", Toast.LENGTH_SHORT).show()
            } else if (item.title.contains("failed", ignoreCase = true) || item.title.contains("rejected", ignoreCase = true)) {
                Toast.makeText(context, fallback.ifEmpty { item.title }, Toast.LENGTH_SHORT).show()
            } else if (fallback.isNotEmpty()) {
                copyText(fallback)
            }
        }
    }
}
