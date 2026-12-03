package com.fileuc.mobile.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fileuc.mobile.R
import com.fileuc.mobile.friendlyMobileError
import com.fileuc.mobile.network.InternetDropzoneClient
import com.fileuc.mobile.network.LanNetworkState
import com.fileuc.mobile.notifications.NotifyHelper
import com.fileuc.mobile.security.DeviceStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.fileuc_mobile_core.ScannedQrAction
import uniffi.fileuc_mobile_core.TransferTarget
import uniffi.fileuc_mobile_core.sendTextMessage

@Composable
fun NativeReceivePortalView(
    dropzone: ScannedQrAction.ReceiveDropzone,
    lanState: LanNetworkState,
    fileActionLabel: String?, // null = idle, e.g. "Uploading..." or "Sent!"
    errorMessage: String?,
    onReadClipboard: () -> String,
    onPickFiles: () -> Unit,
    onError: (String?) -> Unit
) {
    val scope = rememberCoroutineScope()
    var sendingClipboard by remember { mutableStateOf(false) }
    var clipSentFeedback by remember { mutableStateOf(false) }

    LaunchedEffect(clipSentFeedback) {
        if (clipSentFeedback) {
            delay(1800L)
            clipSentFeedback = false
        }
    }

    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(FileUCViolet.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    painter = painterResource(id = R.drawable.ic_files),
                    contentDescription = null,
                    tint = FileUCViolet,
                    modifier = Modifier.size(26.dp)
                )
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Send to PC", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text(
                    if (dropzone.isInternet) "Connected over Internet link" else "Connected on local Wi-Fi",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Button(
                onClick = onPickFiles,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                shape = RoundedCornerShape(14.dp),
                elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp),
                colors = ButtonDefaults.buttonColors(containerColor = FileUCViolet)
            ) {
                Text(
                    text = fileActionLabel ?: "Select Files / Photos",
                    maxLines = 1,
                    softWrap = false
                )
            }

            OutlinedButton(
                onClick = {
                    if (sendingClipboard) return@OutlinedButton
                    onError(null)
                    val clip = onReadClipboard().trim()
                    if (clip.isEmpty()) {
                        onError("Phone clipboard is empty")
                        return@OutlinedButton
                    }
                    sendingClipboard = true
                    scope.launch {
                        val res = withContext(Dispatchers.IO) {
                            runCatching {
                                if (dropzone.isInternet) {
                                    InternetDropzoneClient.sendText(dropzone.textUrl, clip)
                                } else {
                                    sendTextMessage(
                                        TransferTarget.QrDropzone(dropzone.uploadUrl, dropzone.textUrl),
                                        clip
                                    )
                                }
                            }
                        }
                        sendingClipboard = false
                        if (res.isSuccess) {
                            clipSentFeedback = true
                        } else {
                            val err = res.exceptionOrNull()
                            onError(
                                err?.let {
                                    friendlyMobileError(
                                        it,
                                        "PC",
                                        lanState,
                                        isInternetTarget = dropzone.isInternet,
                                        isLocalQrTarget = !dropzone.isInternet
                                    )
                                } ?: "Failed to send text"
                            )
                        }
                    }
                },
                enabled = !sendingClipboard,
                modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
                shape = RoundedCornerShape(14.dp)
            ) {
                Text(
                    text = when {
                        sendingClipboard -> "Sending..."
                        clipSentFeedback -> "Sent!"
                        else -> "Send Copied Text"
                    },
                    maxLines = 1,
                    softWrap = false
                )
            }

            errorMessage?.let { err ->
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = err,
                        modifier = Modifier.padding(10.dp),
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                }
            }
        }
    }
}

@Composable
fun NativeSharePortalView(
    context: Context,
    info: InternetDropzoneClient.SharePortalInfo,
    isInternet: Boolean,
    lanState: LanNetworkState,
    store: DeviceStore,
    onHistoryAdded: () -> Unit = {}
) {
    val scope = rememberCoroutineScope()
    var downloading by remember { mutableStateOf(false) }
    var progressPct by remember { mutableIntStateOf(0) }
    var downloadedFeedback by remember { mutableStateOf(false) }
    var copiedFeedback by remember { mutableStateOf(false) }
    var errorBanner by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(copiedFeedback) {
        if (copiedFeedback) {
            delay(1800L)
            copiedFeedback = false
        }
    }

    LaunchedEffect(downloadedFeedback) {
        if (downloadedFeedback) {
            delay(2200L)
            downloadedFeedback = false
        }
    }

    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(FileUCViolet.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    painter = painterResource(id = if (info.kind == "text") R.drawable.ic_edit else R.drawable.ic_files),
                    contentDescription = null,
                    tint = FileUCViolet,
                    modifier = Modifier.size(26.dp)
                )
            }

            Text(
                text = info.title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )

            if (info.kind == "file") {
                Text(
                    text = NotifyHelper.formatBytes(info.sizeBytes),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (downloading) {
                    LinearProgressIndicator(
                        progress = { (progressPct / 100f).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                        color = FileUCViolet
                    )
                }

                Button(
                    onClick = {
                        if (downloading) return@Button
                        downloading = true
                        downloadedFeedback = false
                        progressPct = 0
                        errorBanner = null
                        scope.launch {
                            try {
                                val res = withContext(Dispatchers.IO) {
                                    InternetDropzoneClient.downloadShareFile(
                                        context = context,
                                        downloadUrl = info.downloadUrl,
                                        rawFileName = info.title,
                                        notifyUrl = info.notifyUrl,
                                        onProgress = { pct -> progressPct = pct }
                                    )
                                }
                                store.addHistory(
                                    title = "Received from QR Share",
                                    detail = "${res.fileName} • Saved to ${res.locationLabel}",
                                    isOutgoing = false,
                                    fileNames = listOf(res.fileName),
                                    actionType = DeviceStore.ACTION_OPEN_FILE,
                                    actionTarget = res.savedTarget,
                                    mimeType = res.mimeType
                                )
                                onHistoryAdded()
                                downloadedFeedback = true
                            } catch (e: Exception) {
                                errorBanner = friendlyMobileError(e, "PC", lanState, isInternetTarget = isInternet)
                            } finally {
                                downloading = false
                            }
                        }
                    },
                    enabled = !downloading,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    shape = RoundedCornerShape(14.dp),
                    elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = FileUCViolet)
                ) {
                    Text(
                        text = when {
                            downloading -> "Downloading ($progressPct%)..."
                            downloadedFeedback -> "Downloaded!"
                            else -> "Download File"
                        },
                        maxLines = 1,
                        softWrap = false
                    )
                }
            } else {
                val charCount = info.text.length
                Text(
                    text = if (info.isLink) "$charCount chars • Ready to Copy Link" else "$charCount chars • Clipboard Preview",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surface,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 60.dp, max = 200.dp)
                ) {
                    Text(
                        text = info.text,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier
                            .verticalScroll(rememberScrollState())
                            .padding(14.dp)
                    )
                }

                Button(
                    onClick = {
                        errorBanner = null
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("FileUC", info.text))
                        scope.launch(Dispatchers.IO) { InternetDropzoneClient.postShareNotify(info.notifyUrl) }
                        store.addHistory(
                            title = if (info.isLink) "Link received via QR" else "Clipboard received via QR",
                            detail = info.text.take(64),
                            isOutgoing = false,
                            actionType = if (info.isLink) DeviceStore.ACTION_OPEN_URL else DeviceStore.ACTION_COPY_TEXT,
                            actionTarget = info.text
                        )
                        onHistoryAdded()
                        copiedFeedback = true
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    shape = RoundedCornerShape(14.dp),
                    elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = FileUCViolet)
                ) {
                    Text(
                        text = when {
                            copiedFeedback -> "Copied!"
                            info.isLink -> "Copy Link"
                            else -> "Copy Text"
                        },
                        maxLines = 1,
                        softWrap = false
                    )
                }

                val trimmed = info.text.trim()
                if (info.isLink && (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true))) {
                    OutlinedButton(
                        onClick = {
                            runCatching {
                                context.startActivity(
                                    Intent(Intent.ACTION_VIEW, Uri.parse(trimmed)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Text("Open Link", maxLines = 1, softWrap = false)
                    }
                }
            }

            errorBanner?.let { msg ->
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = msg,
                        modifier = Modifier.padding(10.dp),
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                }
            }
        }
    }
}
