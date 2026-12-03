package com.fileuc.mobile.fileops

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.fileuc.mobile.ConversionWorker
import com.fileuc.mobile.R
import com.fileuc.mobile.TransferWorker
import com.fileuc.mobile.network.LanNetworkState
import com.fileuc.mobile.ui.FileUCViolet
import java.util.UUID

@Composable
fun FileOperationsTabContent(
    lanState: LanNetworkState,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var pendingOp by remember { mutableStateOf<FileOpDef?>(null) }
    var sheetState by remember { mutableStateOf<FileOpsSheetState?>(null) }
    var searchQuery by remember { mutableStateOf("") }
    var lastWorkPair by remember { mutableStateOf<Pair<FileOpDef, UUID>?>(null) }

    val activeWorkFlow = remember(lastWorkPair?.second) {
        lastWorkPair?.second?.let { id ->
            WorkManager.getInstance(context).getWorkInfoByIdFlow(id)
        }
    }
    val activeWorkInfo = activeWorkFlow?.collectAsState(initial = null)?.value

    fun handlePickedUris(op: FileOpDef, uris: List<Uri>) {
        if (uris.isEmpty()) return
        if (op.paramRequirement != OpParamRequirement.NONE) {
            val names = uris.map { TransferWorker.resolveMeta(context, it).first }
            sheetState = FileOpsSheetState.ConfigureParams(op, uris, names)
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
                lastWorkPair = op to workId
                sheetState = FileOpsSheetState.RunningOrDone(op, workId)
            }
        }
    }

    val multiDocLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        val op = pendingOp
        pendingOp = null
        if (op != null && uris.isNotEmpty()) {
            handlePickedUris(op, uris)
        }
    }

    val singleDocLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        val op = pendingOp
        pendingOp = null
        if (op != null && uri != null) {
            handlePickedUris(op, listOf(uri))
        }
    }

    fun launchPickerForOp(op: FileOpDef) {
        pendingOp = op
        if (op.allowMultiple) {
            multiDocLauncher.launch(op.pickerMimeTypes)
        } else {
            singleDocLauncher.launch(op.pickerMimeTypes)
        }
    }

    val q = searchQuery.trim().lowercase()
    val categories = remember {
        listOf(
            FileOpsCategory.IMAGES,
            FileOpsCategory.VIDEOS,
            FileOpsCategory.AUDIO,
            FileOpsCategory.PDF,
            FileOpsCategory.OFFICE_DATA,
            FileOpsCategory.TEXT_MARKDOWN,
            FileOpsCategory.ARCHIVES_FILES
        )
    }

    Box(modifier = modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .padding(horizontal = 18.dp),
            contentPadding = PaddingValues(top = 14.dp, bottom = 100.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item(key = "file_ops_header") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "File Operations",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold
                    )

                    // Native Share Sheet info card
                    Card(
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = FileUCViolet.copy(alpha = 0.11f)
                        )
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(26.dp)
                                        .clip(CircleShape)
                                        .background(FileUCViolet.copy(alpha = 0.20f)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        painter = painterResource(id = R.drawable.ic_file_ops),
                                        contentDescription = null,
                                        tint = FileUCViolet,
                                        modifier = Modifier.size(15.dp)
                                    )
                                }
                                Text(
                                    text = "Quick Tip",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                            Text(
                                text = "You can perform these operations directly from any app by tapping Android's Share button and choosing 'Convert with FileUC' or a direct action like To PNG, Split PDF, or Compress.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        placeholder = {
                            Text(
                                "Search file operations...",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    )

                    val runningPair = lastWorkPair
                    if (runningPair != null && activeWorkInfo != null && !activeWorkInfo.state.isFinished) {
                        val pct = activeWorkInfo.progress.getInt(ConversionWorker.PROGRESS_PERCENT, 0)
                        val eta = activeWorkInfo.progress.getString(ConversionWorker.PROGRESS_ETA) ?: "Processing..."
                        Card(
                            onClick = {
                                sheetState = FileOpsSheetState.RunningOrDone(runningPair.first, runningPair.second)
                            },
                            shape = RoundedCornerShape(14.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceVariant
                            )
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                CircularProgressIndicator(
                                    progress = { (pct.coerceIn(0, 100) / 100f).coerceAtLeast(0.08f) },
                                    modifier = Modifier.size(22.dp),
                                    strokeWidth = 2.6.dp,
                                    color = FileUCViolet
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "${runningPair.first.label} • $pct%",
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "$eta • Tap to view progress",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }

            for (cat in categories) {
                val ops = FileOpsCatalog.opsForCategory(cat).filter { op ->
                    q.isEmpty() ||
                        op.label.lowercase().contains(q) ||
                        op.shortChipLabel.lowercase().contains(q) ||
                        op.description.lowercase().contains(q) ||
                        op.searchKeywords.lowercase().contains(q)
                }
                if (ops.isEmpty()) continue

                item(key = "cat_${cat.name}") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(modifier = Modifier.padding(top = 4.dp)) {
                            Text(
                                text = cat.title,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = cat.subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        val rows = ops.chunked(2)
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            for (pair in rows) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    pair.forEach { op ->
                                        FileOpActionCard(
                                            op = op,
                                            modifier = Modifier.weight(1f),
                                            onClick = { launchPickerForOp(op) }
                                        )
                                    }
                                    if (pair.size == 1) {
                                        Spacer(modifier = Modifier.weight(1f))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        val currentSheet = sheetState
        if (currentSheet != null) {
            FileOpsBottomSheet(
                state = currentSheet,
                lanState = lanState,
                onStateChange = { updated ->
                    sheetState = updated
                    if (updated is FileOpsSheetState.RunningOrDone) {
                        lastWorkPair = updated.op to updated.workId
                    }
                },
                onDismiss = { sheetState = null }
            )
        }
    }
}

@Composable
private fun FileOpActionCard(
    op: FileOpDef,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Card(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 13.dp, vertical = 14.dp),
            contentAlignment = Alignment.CenterStart
        ) {
            OpTitleWithArrow(label = op.shortChipLabel)
        }
    }
}

@Composable
internal fun OpTitleWithArrow(
    label: String,
    modifier: Modifier = Modifier
) {
    val parts = remember(label) { label.split(" → ", limit = 2) }
    if (parts.size == 2) {
        Row(
            modifier = modifier,
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Text(
                text = parts[0],
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Icon(
                painter = painterResource(id = R.drawable.ic_arrow_forward),
                contentDescription = "to",
                tint = FileUCViolet,
                modifier = Modifier.size(14.dp)
            )
            Text(
                text = parts[1],
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    } else {
        Text(
            text = label,
            modifier = modifier,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
