package com.fileuc.mobile

import android.content.Intent
import android.content.res.Configuration
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fileuc.mobile.fileops.FileOpDef
import com.fileuc.mobile.fileops.FileOpsBottomSheet
import com.fileuc.mobile.fileops.FileOpsCatalog
import com.fileuc.mobile.fileops.FileOpsSheetState
import com.fileuc.mobile.fileops.OpParamRequirement
import com.fileuc.mobile.fileops.OpTitleWithArrow
import com.fileuc.mobile.fileops.RecentOpsStore
import com.fileuc.mobile.network.LanNetworkState
import com.fileuc.mobile.network.LanStatus
import com.fileuc.mobile.sync.BackgroundSyncService
import com.fileuc.mobile.ui.FileUCTheme
import com.fileuc.mobile.ui.ThemeStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.fileuc_mobile_core.detectMobileActions

/**
 * Translucent bottom-sheet receiver for Android Share Sheet file operations:
 * - Launched via "Convert with FileUC" (`ShareOpsActivity`) for any shared file(s), showing
 *   context-filtered operations sorted by most-recently-used first.
 * - Launched via curated MIME-filtered `<activity-alias>` targets (`To PNG`, `Split PDF`, etc.)
 *   to jump straight into parameter entry or immediate background conversion + HUD sheet.
 */
class ShareOpsActivity : ComponentActivity() {
    private var systemUiModeState by mutableIntStateOf(0)
    private var activeIntentState by mutableStateOf<Intent?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        val initialMode = ThemeStore.getMode(this)
        systemUiModeState = resources.configuration.uiMode
        val initialDark = ThemeStore.resolveIsDark(systemUiModeState, initialMode)
        super.onCreate(savedInstanceState)
        ThemeStore.applyWindowBars(window, initialDark, translucent = true)
        activeIntentState = intent

        val initialUris = extractSharedUrisFromIntent(intent)
        if (initialUris.isEmpty()) {
            Toast.makeText(this, "No file selected for operation", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        setContent {
            val currentIntent = activeIntentState ?: intent
            val sharedUris = remember(currentIntent) { extractSharedUrisFromIntent(currentIntent) }
            val presetComponent = remember(currentIntent) { currentIntent.component?.className }
            val mode = ThemeStore.getMode(this@ShareOpsActivity)
            val isDark = ThemeStore.resolveIsDark(systemUiModeState, mode)
            LaunchedEffect(isDark) {
                ThemeStore.applyWindowBars(window, isDark, translucent = true)
            }
            FileUCTheme(darkTheme = isDark) {
                key(currentIntent) {
                    ShareOpsContentHost(
                        uris = sharedUris,
                        componentClassName = presetComponent,
                        onDone = { finish() }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (extractSharedUrisFromIntent(intent).isEmpty()) {
            Toast.makeText(this, "No file selected for operation", Toast.LENGTH_SHORT).show()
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
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ShareOpsContentHost(
    uris: List<Uri>,
    componentClassName: String?,
    onDone: () -> Unit
) {
    val context = LocalContext.current
    val lanState = remember { LanNetworkState(status = LanStatus.CHECKING, hasVpn = false) }

    var fileNames by remember(uris) { mutableStateOf<List<String>>(emptyList()) }
    var sortedOps by remember(uris) { mutableStateOf<List<FileOpDef>>(emptyList()) }
    var activeSheetState by remember(uris, componentClassName) {
        mutableStateOf<FileOpsSheetState?>(null)
    }
    var loaded by remember(uris, componentClassName) { mutableStateOf(false) }

    LaunchedEffect(uris, componentClassName) {
        val (names, pdfLocked) = withContext(Dispatchers.IO) {
            val resolvedNames = uris.map { TransferWorker.resolveMeta(context, it).first }
            val lockedFlags = uris.mapIndexed { idx, uri ->
                val name = resolvedNames.getOrNull(idx).orEmpty()
                if (!name.endsWith(".pdf", ignoreCase = true)) {
                    false
                } else {
                    runCatching {
                        context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                            PdfRenderer(pfd).close()
                        }
                        false
                    }.getOrElse { it is SecurityException }
                }
            }
            resolvedNames to lockedFlags
        }
        fileNames = names

        val detectedIds = withContext(Dispatchers.Default) {
            detectMobileActions(names, pdfLocked)
        }

        val presetActionId = resolvePresetActionId(componentClassName, names)
        if (presetActionId != null &&
            (detectedIds.contains(presetActionId) || presetActionId == "create_zip" || presetActionId == "reduce_size")
        ) {
            val op = FileOpsCatalog.findById(presetActionId)
            if (op != null) {
                if (op.paramRequirement != OpParamRequirement.NONE) {
                    activeSheetState = FileOpsSheetState.ConfigureParams(op, uris, names)
                } else {
                    val workId = ConversionWorker.enqueueConversionWork(
                        context = context,
                        actionId = op.id,
                        actionLabel = op.label,
                        uris = uris
                    )
                    if (workId == null) {
                        Toast.makeText(context, "Could not start ${op.label}", Toast.LENGTH_SHORT).show()
                        onDone()
                        return@LaunchedEffect
                    }
                    activeSheetState = FileOpsSheetState.RunningOrDone(op, workId)
                }
                loaded = true
                return@LaunchedEffect
            }
        }

        val recentIds = RecentOpsStore.getRecentOpIds(context)
        val orderedIds = FileOpsCatalog.sortActionIdsByMru(detectedIds, recentIds)
        sortedOps = orderedIds.mapNotNull { FileOpsCatalog.findById(it) }
        loaded = true
    }

    val currentSheet = activeSheetState
    if (currentSheet != null) {
        FileOpsBottomSheet(
            state = currentSheet,
            lanState = lanState,
            onStateChange = { activeSheetState = it },
            onDismiss = onDone
        )
        return
    }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDone,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            val summaryText = if (fileNames.isEmpty()) {
                "${uris.size} file(s) selected"
            } else if (fileNames.size == 1) {
                fileNames.first()
            } else {
                "${fileNames.size} files (${fileNames.first()}, ...)"
            }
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
                        text = "Convert with FileUC",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = summaryText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            if (!loaded) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            } else if (sortedOps.isEmpty()) {
                Text(
                    text = "No matching operations found for this selection.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                val rows = sortedOps.chunked(2)
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (pair in rows) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            pair.forEach { op ->
                                Card(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(14.dp))
                                        .clickable {
                                            if (op.paramRequirement != OpParamRequirement.NONE) {
                                                activeSheetState = FileOpsSheetState.ConfigureParams(op, uris, fileNames)
                                            } else {
                                                val workId = ConversionWorker.enqueueConversionWork(
                                                    context = context,
                                                    actionId = op.id,
                                                    actionLabel = op.label,
                                                    uris = uris
                                                )
                                                if (workId == null) {
                                                    Toast.makeText(context, "Could not start ${op.label}", Toast.LENGTH_SHORT).show()
                                                } else {
                                                    activeSheetState = FileOpsSheetState.RunningOrDone(op, workId)
                                                }
                                            }
                                        },
                                    shape = RoundedCornerShape(14.dp),
                                    colors = CardDefaults.cardColors(
                                        containerColor = MaterialTheme.colorScheme.surfaceVariant
                                    )
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 13.dp)
                                    ) {
                                        OpTitleWithArrow(label = op.shortChipLabel)
                                    }
                                }
                            }
                            if (pair.size == 1) {
                                Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
        }
    }
}

internal fun resolvePresetActionId(componentClassName: String?, fileNames: List<String>): String? {
    val shortName = componentClassName?.substringAfterLast('.') ?: return null
    val exts = fileNames.map { it.substringAfterLast('.', "").lowercase() }
    val firstExt = exts.firstOrNull().orEmpty()

    return when (shortName) {
        "ShareOpToPngAlias" -> "to_png"
        "ShareOpToJpgAlias" -> "to_jpg"
        "ShareOpToWebpAlias" -> "to_webp"
        "ShareOpToPdfAlias" -> when (firstExt) {
            "doc", "docx" -> "doc_to_pdf"
            "ppt", "pptx" -> "pptx_to_pdf"
            "xls", "xlsx" -> "excel_to_pdf"
            "md", "markdown" -> "md_to_pdf"
            "txt" -> "txt_to_pdf"
            "html", "htm" -> "html_to_pdf"
            else -> "to_pdf"
        }
        "ShareOpResizeAlias" -> "resize"
        "ShareOpStripExifAlias" -> "strip_metadata"
        "ShareOpSplitPdfAlias" -> "split_pdf"
        "ShareOpMergePdfAlias" -> "merge_pdf"
        "ShareOpPdfToImagesAlias" -> "pdf_to_images"
        "ShareOpPdfToDocxAlias" -> "pdf_to_docx"
        "ShareOpCompressPdfAlias" -> "compress_pdf"
        "ShareOpLockPdfAlias" -> "lock_pdf"
        "ShareOpCompressAlias" -> "reduce_size"
        "ShareOpCompressVideoAlias" -> "compress_video"
        "ShareOpVideoToGifAlias" -> "video_to_gif"
        "ShareOpVideoToAudioAlias" -> "video_to_m4a"
        "ShareOpToM4aAlias" -> "to_aac"
        "ShareOpToWavAlias" -> "to_wav"
        "ShareOpToZipAlias" -> "create_zip"
        "ShareOpExtractAlias" -> "extract_archive"
        "ShareOpDocxToPdfAlias" -> "doc_to_pdf"
        "ShareOpPptxToPdfAlias" -> "pptx_to_pdf"
        "ShareOpExcelToPdfAlias" -> "excel_to_pdf"
        else -> null
    }
}
