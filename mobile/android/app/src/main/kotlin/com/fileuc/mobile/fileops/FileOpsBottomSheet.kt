package com.fileuc.mobile.fileops

import android.content.Context
import android.net.Uri
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.fileuc.mobile.ConversionWorker
import com.fileuc.mobile.DownloadsFolderModalSheet
import com.fileuc.mobile.FileUCApp
import com.fileuc.mobile.R
import com.fileuc.mobile.enqueueUriUpload
import com.fileuc.mobile.launchShareChooser
import com.fileuc.mobile.network.InternetDropzoneClient
import com.fileuc.mobile.network.LanNetworkState
import com.fileuc.mobile.notifications.NotifyHelper
import com.fileuc.mobile.security.DeviceStore
import com.fileuc.mobile.sync.rememberPcSyncState
import com.fileuc.mobile.ui.FileUCEmerald
import com.fileuc.mobile.ui.FileUCViolet
import com.fileuc.mobile.ui.QrScannerPanel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.fileuc_mobile_core.ScannedQrAction
import uniffi.fileuc_mobile_core.notifyReceiveDropzoneConnected
import uniffi.fileuc_mobile_core.parseScannedQr
import java.util.UUID

sealed interface FileOpsSheetState {
    data class ConfigureParams(
        val op: FileOpDef,
        val inputUris: List<Uri>,
        val inputDisplayNames: List<String>
    ) : FileOpsSheetState

    data class RunningOrDone(
        val op: FileOpDef,
        val workId: UUID
    ) : FileOpsSheetState
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FileOpsBottomSheet(
    state: FileOpsSheetState,
    lanState: LanNetworkState,
    onStateChange: (FileOpsSheetState) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        when (state) {
            is FileOpsSheetState.ConfigureParams -> {
                ConfigureOpParamsContent(
                    op = state.op,
                    inputUris = state.inputUris,
                    inputNames = state.inputDisplayNames,
                    onStart = { workId ->
                        onStateChange(FileOpsSheetState.RunningOrDone(state.op, workId))
                    },
                    onCancel = onDismiss
                )
            }
            is FileOpsSheetState.RunningOrDone -> {
                RunningOrDoneContent(
                    op = state.op,
                    workId = state.workId,
                    lanState = lanState,
                    onDismiss = onDismiss
                )
            }
        }
    }
}

@Composable
private fun ConfigureOpParamsContent(
    op: FileOpDef,
    inputUris: List<Uri>,
    inputNames: List<String>,
    onStart: (UUID) -> Unit,
    onCancel: () -> Unit
) {
    val context = LocalContext.current
    var password by remember(op.id) { mutableStateOf("") }
    var targetValue by remember(op.id) { mutableStateOf("500") }
    var targetUnitMb by remember(op.id) { mutableStateOf(false) }
    var resizeW by remember(op.id) { mutableStateOf("1280") }
    var resizeH by remember(op.id) { mutableStateOf("720") }
    var renameBase by remember(op.id) { mutableStateOf("File") }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = op.label,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "${inputUris.size} file(s) selected" +
                (inputNames.firstOrNull()?.let { " • $it" } ?: ""),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )

        when (op.paramRequirement) {
            OpParamRequirement.LOCK_PASSWORD, OpParamRequirement.UNLOCK_PASSWORD -> {
                val promptLabel = if (op.paramRequirement == OpParamRequirement.LOCK_PASSWORD) {
                    "Enter password to encrypt PDF"
                } else {
                    "Enter current PDF password"
                }
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it; errorMsg = null },
                    label = { Text(promptLabel) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            OpParamRequirement.REDUCE_TARGET_BYTES -> {
                Text(
                    "Target file size",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf(
                        "50 KB" to ("50" to false),
                        "200 KB" to ("200" to false),
                        "500 KB" to ("500" to false),
                        "1 MB" to ("1" to true),
                        "2 MB" to ("2" to true),
                        "5 MB" to ("5" to true)
                    ).forEach { (chipText, pair) ->
                        val selected = targetValue == pair.first && targetUnitMb == pair.second
                        FilterChip(
                            selected = selected,
                            onClick = {
                                targetValue = pair.first
                                targetUnitMb = pair.second
                                errorMsg = null
                            },
                            label = { Text(chipText) }
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = targetValue,
                        onValueChange = { targetValue = it.filter(Char::isDigit); errorMsg = null },
                        label = { Text("Size") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                    SingleChoiceSegmentedButtonRow {
                        SegmentedButton(
                            selected = !targetUnitMb,
                            onClick = { targetUnitMb = false },
                            shape = SegmentedButtonDefaults.itemShape(0, 2)
                        ) { Text("KB") }
                        SegmentedButton(
                            selected = targetUnitMb,
                            onClick = { targetUnitMb = true },
                            shape = SegmentedButtonDefaults.itemShape(1, 2)
                        ) { Text("MB") }
                    }
                }
            }
            OpParamRequirement.RESIZE_DIMENSIONS -> {
                Text(
                    "Target resolution (px)",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf(
                        "1920x1080" to ("1920" to "1080"),
                        "1280x720" to ("1280" to "720"),
                        "800x600" to ("800" to "600"),
                        "512x512" to ("512" to "512")
                    ).forEach { (label, dims) ->
                        FilterChip(
                            selected = resizeW == dims.first && resizeH == dims.second,
                            onClick = { resizeW = dims.first; resizeH = dims.second; errorMsg = null },
                            label = { Text(label) }
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedTextField(
                        value = resizeW,
                        onValueChange = { resizeW = it.filter(Char::isDigit); errorMsg = null },
                        label = { Text("Width") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = resizeH,
                        onValueChange = { resizeH = it.filter(Char::isDigit); errorMsg = null },
                        label = { Text("Height") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                }
            }
            OpParamRequirement.RENAME_BASE -> {
                OutlinedTextField(
                    value = renameBase,
                    onValueChange = { renameBase = it; errorMsg = null },
                    label = { Text("Base filename") },
                    placeholder = { Text("e.g. Photo") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            OpParamRequirement.NONE -> Unit
        }

        if (!errorMsg.isNullOrBlank()) {
            Text(
                text = errorMsg!!,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedButton(
                onClick = onCancel,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text("Cancel")
            }
            Button(
                onClick = {
                    val pw = if (op.paramRequirement == OpParamRequirement.LOCK_PASSWORD ||
                        op.paramRequirement == OpParamRequirement.UNLOCK_PASSWORD
                    ) {
                        if (password.isBlank()) {
                            errorMsg = "Password cannot be empty"
                            return@Button
                        }
                        password
                    } else null

                    val targetBytes = if (op.paramRequirement == OpParamRequirement.REDUCE_TARGET_BYTES) {
                        val num = targetValue.toLongOrNull()?.coerceAtLeast(1L)
                        if (num == null) {
                            errorMsg = "Enter a valid positive target size"
                            return@Button
                        }
                        if (targetUnitMb) num * 1024L * 1024L else num * 1024L
                    } else null

                    val (rw, rh) = if (op.paramRequirement == OpParamRequirement.RESIZE_DIMENSIONS) {
                        val w = resizeW.toIntOrNull()?.takeIf { it > 0 }
                        val h = resizeH.toIntOrNull()?.takeIf { it > 0 }
                        if (w == null || h == null) {
                            errorMsg = "Enter valid positive width and height"
                            return@Button
                        }
                        w to h
                    } else null to null

                    val base = if (op.paramRequirement == OpParamRequirement.RENAME_BASE) {
                        renameBase.trim().ifBlank {
                            errorMsg = "Enter a base filename"
                            return@Button
                        }
                    } else null

                    val id = ConversionWorker.enqueueConversionWork(
                        context = context,
                        actionId = op.id,
                        actionLabel = op.label,
                        uris = inputUris,
                        password = pw,
                        targetBytes = targetBytes,
                        resizeWidth = rw,
                        resizeHeight = rh,
                        renameBase = base
                    )
                    if (id == null) {
                        errorMsg = "Could not schedule operation"
                    } else {
                        onStart(id)
                    }
                },
                modifier = Modifier.weight(1.4f),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = FileUCViolet)
            ) {
                Text("Start ${op.shortChipLabel}", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Spacer(Modifier.height(6.dp))
    }
}

@Composable
private fun RunningOrDoneContent(
    op: FileOpDef,
    workId: UUID,
    lanState: LanNetworkState,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val workFlow = remember(workId) {
        WorkManager.getInstance(context).getWorkInfoByIdFlow(workId)
    }
    val workInfo by workFlow.collectAsState(initial = null)
    val state = workInfo?.state

    val phaseKey = when (state) {
        WorkInfo.State.SUCCEEDED -> 1
        WorkInfo.State.FAILED, WorkInfo.State.CANCELLED -> 2
        else -> 0
    }

    AnimatedContent(
        targetState = phaseKey,
        label = "fileops_sheet_phase"
    ) { phase ->
        when (phase) {
            0 -> {
                val pct = workInfo?.progress?.getInt(ConversionWorker.PROGRESS_PERCENT, 0) ?: 0
                val currentItem = workInfo?.progress?.getString(ConversionWorker.PROGRESS_ITEM) ?: "Preparing..."
                val eta = workInfo?.progress?.getString(ConversionWorker.PROGRESS_ETA) ?: "Starting..."
                ConversionProgressHudContent(
                    op = op,
                    percent = pct,
                    currentItem = currentItem,
                    eta = eta,
                    onStopProcess = {
                        WorkManager.getInstance(context).cancelWorkById(workId)
                    }
                )
            }
            1 -> {
                val out = workInfo!!.outputData
                val outUris = out.getStringArray(ConversionWorker.OUT_URIS).orEmpty().map { Uri.parse(it) }
                val outNames = out.getStringArray(ConversionWorker.OUT_NAMES).orEmpty().toList()
                val outMimes = out.getStringArray(ConversionWorker.OUT_MIMES).orEmpty().toList()
                val locationLabel = out.getString(ConversionWorker.OUT_LOCATION) ?: "Downloads/FileUC"
                val totalBytes = out.getLong(ConversionWorker.OUT_TOTAL_BYTES, 0L)
                ConversionCompletedContent(
                    op = op,
                    outUris = outUris,
                    outNames = outNames,
                    outMimes = outMimes,
                    locationLabel = locationLabel,
                    totalBytes = totalBytes,
                    lanState = lanState,
                    onDismiss = onDismiss
                )
            }
            else -> {
                val errMsg = workInfo?.outputData?.getString(ConversionWorker.KEY_ERROR_MSG)
                    ?: if (state == WorkInfo.State.CANCELLED) "Operation was cancelled." else "${op.label} failed."
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = if (state == WorkInfo.State.CANCELLED) "Cancelled" else "Operation Failed",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.error
                    )
                    Text(
                        text = errMsg,
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Button(
                        onClick = onDismiss,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = FileUCViolet)
                    ) {
                        Text("Close")
                    }
                }
            }
        }
    }
}

@Composable
private fun ConversionProgressHudContent(
    op: FileOpDef,
    percent: Int,
    currentItem: String,
    eta: String,
    onStopProcess: () -> Unit
) {
    val animatedPct by animateFloatAsState(
        targetValue = (percent.coerceIn(0, 100) / 100f),
        animationSpec = tween(durationMillis = 280, easing = FastOutSlowInEasing),
        label = "hud_ring_pct"
    )
    val trackColor = MaterialTheme.colorScheme.surfaceVariant
    val accent = FileUCViolet

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 24.dp, vertical = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = op.label,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold
        )

        Box(
            modifier = Modifier.size(148.dp),
            contentAlignment = Alignment.Center
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val strokePx = 11.dp.toPx()
                val inset = strokePx / 2f
                val arcSize = Size(size.width - strokePx, size.height - strokePx)
                drawArc(
                    color = trackColor,
                    startAngle = 0f,
                    sweepAngle = 360f,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = arcSize,
                    style = Stroke(width = strokePx, cap = StrokeCap.Round)
                )
                val sweep = (animatedPct * 360f).coerceAtLeast(if (percent == 0) 24f else 0f)
                drawArc(
                    color = accent,
                    startAngle = -90f,
                    sweepAngle = sweep,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = arcSize,
                    style = Stroke(width = strokePx, cap = StrokeCap.Round)
                )
            }
            Column(
                modifier = Modifier.padding(horizontal = 18.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "${percent.coerceIn(0, 100)}%",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false
                )
                Text(
                    text = eta,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        Text(
            text = currentItem,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = MaterialTheme.colorScheme.onSurface
        )

        Text(
            text = "You can safely close the sheet and process will continue in background",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )

        TextButton(
            onClick = onStopProcess,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Stop Process", color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun ConversionCompletedContent(
    op: FileOpDef,
    outUris: List<Uri>,
    outNames: List<String>,
    outMimes: List<String>,
    locationLabel: String,
    totalBytes: Long,
    lanState: LanNetworkState,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember(context) { DeviceStore(context) }
    val syncManager = remember { (context.applicationContext as FileUCApp).syncClient }
    val pcSyncState = rememberPcSyncState(context, store, syncManager)
    val pairedPcs = pcSyncState.pairedPcs
    val onlineIds = pcSyncState.onlineIds
    val discoveredAddrs = pcSyncState.discoveredAddrs

    var scanningQr by remember { mutableStateOf(false) }
    var showFolderSheet by remember { mutableStateOf(false) }
    var cardStates by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var qrError by remember { mutableStateOf<String?>(null) }
    var qrSentLabel by remember { mutableStateOf<String?>(null) }

    fun handleOpenClicked() {
        showFolderSheet = true
    }

    if (showFolderSheet) {
        DownloadsFolderModalSheet(onDismiss = { showFolderSheet = false })
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Success HUD header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clip(CircleShape)
                    .background(FileUCEmerald.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "✓",
                    color = FileUCEmerald,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "${op.label} Complete",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                val sizeLabel = if (totalBytes > 0L) " • ${NotifyHelper.formatBytes(totalBytes)}" else ""
                Text(
                    text = "${outNames.size} file(s)$sizeLabel",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // Saved path badge
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .clickable { handleOpenClicked() },
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = RoundedCornerShape(12.dp)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    painter = painterResource(id = R.drawable.ic_received_folder),
                    contentDescription = null,
                    tint = FileUCViolet,
                    modifier = Modifier.size(18.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Saved to $locationLabel",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = outNames.joinToString(", "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        // Primary actions: Open & Native Share
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Button(
                onClick = { handleOpenClicked() },
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = FileUCViolet)
            ) {
                Text("Open")
            }
            OutlinedButton(
                onClick = { launchShareChooser(context, outUris, outMimes) },
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text("Share")
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        // Connected Paired PCs quick send + Send via QR
        if (scanningQr) {
            QrScannerPanel(
                instruction = "Scan a FileUC Receive QR code on any PC to send converted file(s)",
                onQrScanned = { raw ->
                    scanningQr = false
                    scope.launch {
                        try {
                            val parsed = parseScannedQr(raw.trim())
                            if (parsed is ScannedQrAction.ReceiveDropzone) {
                                withContext(Dispatchers.IO) {
                                    if (parsed.isInternet) {
                                        InternetDropzoneClient.notifyConnected(parsed.qrUrl)
                                    } else {
                                        notifyReceiveDropzoneConnected(parsed.qrUrl)
                                    }
                                }
                                enqueueUriUpload(context, outUris, "QR Receiver", dropzone = parsed)
                                qrSentLabel = "Sending ${outUris.size} converted file(s) via QR"
                                qrError = null
                            } else {
                                qrError = "Scan a FileUC Receive QR code from PC to send."
                            }
                        } catch (e: Exception) {
                            qrError = e.message ?: "Invalid QR code"
                        }
                    }
                },
                onCancel = { scanningQr = false }
            )
        } else {
            Text(
                text = "QUICK SEND TO PAIRED PC",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (pairedPcs.isEmpty()) {
                Text(
                    text = "No paired PCs connected yet. Use Send via QR to transfer to any PC.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                val sortedPcs = remember(pairedPcs, onlineIds) {
                    pairedPcs.sortedByDescending { onlineIds.contains(it.pcId) }
                }
                for (pc in sortedPcs) {
                    val isOnline = onlineIds.contains(pc.pcId)
                    val ep = discoveredAddrs[pc.pcId] ?: pc.endpoint
                    val statusText = cardStates[pc.pcId] ?: if (isOnline) "Connected • Tap to Send" else "Tap to Send"
                    val dotColor = if (isOnline) FileUCEmerald else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)

                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = outUris.isNotEmpty()) {
                                cardStates = cardStates + (pc.pcId to "Sending...")
                                scope.launch {
                                    val work = enqueueUriUpload(
                                        context = context,
                                        uris = outUris,
                                        label = pc.pcName,
                                        pc = pc.copy(endpoint = ep),
                                        showToast = false
                                    )
                                    if (work == null) {
                                        cardStates = cardStates + (pc.pcId to "Send failed • Tap to retry")
                                    } else {
                                        val doneInfo = WorkManager.getInstance(context)
                                            .getWorkInfoByIdFlow(work)
                                            .first { info -> info != null && info.state.isFinished }
                                        cardStates = if (doneInfo?.state == WorkInfo.State.SUCCEEDED) {
                                            cardStates + (pc.pcId to "Sent ${outUris.size} file(s) ✓")
                                        } else {
                                            cardStates + (pc.pcId to "Transfer failed • Tap to retry")
                                        }
                                    }
                                }
                            },
                        shape = RoundedCornerShape(14.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Icon(
                                painter = painterResource(id = R.drawable.ic_desktop),
                                contentDescription = null,
                                tint = if (isOnline) FileUCViolet else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = pc.pcName,
                                    style = MaterialTheme.typography.titleSmall,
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
                                        color = if (isOnline) FileUCEmerald else MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (!qrSentLabel.isNullOrBlank()) {
                Text(
                    text = qrSentLabel!!,
                    color = FileUCEmerald,
                    style = MaterialTheme.typography.bodySmall
                )
            }
            if (!qrError.isNullOrBlank()) {
                Text(
                    text = qrError!!,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = { qrError = null; scanningQr = true },
                    modifier = Modifier.weight(1.4f),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("Send via QR")
                }
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.weight(0.8f)
                ) {
                    Text("Done")
                }
            }
        }
    }
}
