package com.fileuc.mobile

import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.fileuc.mobile.fileops.DocxWebViewPdfRenderer
import com.fileuc.mobile.fileops.FileOpsCatalog
import com.fileuc.mobile.fileops.MobileMediaAndPdfBridge
import com.fileuc.mobile.fileops.RecentOpsStore
import com.fileuc.mobile.notifications.NotifyHelper
import com.fileuc.mobile.security.DeviceStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import uniffi.fileuc_mobile_core.ConversionProgressCallback
import uniffi.fileuc_mobile_core.MobileConversionOptions
import uniffi.fileuc_mobile_core.MobileCoreException
import uniffi.fileuc_mobile_core.docxToHtmlFile
import uniffi.fileuc_mobile_core.runMobileConversion
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

class ConversionWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val label = inputData.getString(KEY_ACTION_LABEL) ?: "File Operation"
        return createForegroundInfo(DEFAULT_NOTIF_ID, label, "Preparing files...", 0)
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val batchId = inputData.getString(KEY_BATCH_ID).orEmpty()
        val actionId = inputData.getString(KEY_ACTION_ID).orEmpty()
        val actionLabel = inputData.getString(KEY_ACTION_LABEL)
            ?: FileOpsCatalog.findById(actionId)?.label
            ?: "File Operation"
        val urisRaw = inputData.getStringArray(KEY_URIS).orEmpty()
        val password = inputData.getString(KEY_PASSWORD)?.takeIf { it.isNotEmpty() }
        val targetBytes = inputData.getLong(KEY_TARGET_BYTES, -1L).takeIf { it > 0L }?.toULong()
        val resizeW = inputData.getInt(KEY_RESIZE_WIDTH, -1).takeIf { it > 0 }?.toUInt()
        val resizeH = inputData.getInt(KEY_RESIZE_HEIGHT, -1).takeIf { it > 0 }?.toUInt()
        val renameBase = inputData.getString(KEY_RENAME_BASE)?.takeIf { it.isNotBlank() }

        val notifId = NotifyHelper.nextDownloadNotifId()
        val cancelPi = WorkManager.getInstance(applicationContext).createCancelPendingIntent(this@ConversionWorker.id)
        val startMs = System.currentTimeMillis()
        val lastUiEmitMs = AtomicLong(0L)

        var preopened = if (batchId.isNotEmpty()) PendingUploadRegistry.take(batchId) else null
        fun closePreopened() {
            preopened?.forEach { runCatching { it.pfd.close() } }
            preopened = null
        }

        if (actionId.isBlank() || (urisRaw.isEmpty() && preopened.isNullOrEmpty())) {
            closePreopened()
            return@withContext failWith("No files provided for $actionLabel")
        }

        val workRoot = File(applicationContext.cacheDir, "fileops_work_${UUID.randomUUID()}")
        val stageDir = File(workRoot, "in").apply { mkdirs() }
        val preDecodeDir = File(workRoot, "decoded").apply { mkdirs() }
        val rawOutDir = File(workRoot, "out").apply { mkdirs() }

        fun reportProgress(percent: Int, item: String, force: Boolean = false) {
            val clamped = percent.coerceIn(0, 100)
            val now = System.currentTimeMillis()
            val prev = lastUiEmitMs.get()
            if (!force && clamped < 100 && (now - prev) < 180L) return
            lastUiEmitMs.set(now)

            val elapsedMs = now - startMs
            val etaText = if (clamped in 5..98 && elapsedMs >= 650L) {
                val remainingSec = ((elapsedMs * (100 - clamped)) / clamped) / 1000L
                FileOpsCatalog.formatEtaSeconds(remainingSec.coerceAtLeast(1L))
            } else if (clamped >= 99) {
                "Saving..."
            } else {
                "Starting..."
            }
            val notifDetail = if (clamped > 0) "$clamped% • $etaText" else "Starting..."
            setProgressAsync(
                workDataOf(
                    PROGRESS_PERCENT to clamped,
                    PROGRESS_ITEM to item,
                    PROGRESS_ETA to etaText
                )
            )
            runCatching {
                NotifyHelper.postOperationProgress(
                    context = applicationContext,
                    id = notifId,
                    title = actionLabel,
                    detail = notifDetail,
                    percent = clamped,
                    cancelIntent = cancelPi
                )
            }
        }

        try {
            setForeground(createForegroundInfo(notifId, actionLabel, "Preparing files...", 0))
        } catch (_: Throwable) {
            NotifyHelper.postOperationProgress(
                context = applicationContext,
                id = notifId,
                title = actionLabel,
                detail = "Preparing files...",
                percent = 0,
                cancelIntent = cancelPi
            )
        }

        RecentOpsStore.recordUsage(applicationContext, actionId)

        try {
            val stagedInputs = ArrayList<File>()
            val filesSnapshot = preopened
            if (!filesSnapshot.isNullOrEmpty()) {
                for ((idx, pf) in filesSnapshot.withIndex()) {
                    if (isStopped) throw InterruptedException("Cancelled")
                    val safeName = uniqueStageName(stageDir, DownloadStorageHelper.sanitizeFileName(pf.fileName))
                    val dst = File(stageDir, safeName)
                    ParcelFileDescriptor.AutoCloseInputStream(pf.pfd).use { input ->
                        dst.outputStream().use { out -> input.copyTo(out, 64 * 1024) }
                    }
                    stagedInputs.add(dst)
                    reportProgress(((idx + 1) * 10) / filesSnapshot.size.coerceAtLeast(1), pf.fileName)
                }
                preopened = null
            } else {
                for ((idx, rawUri) in urisRaw.withIndex()) {
                    if (isStopped) throw InterruptedException("Cancelled")
                    val uri = Uri.parse(rawUri)
                    val meta = TransferWorker.resolveMeta(applicationContext, uri)
                    val safeName = uniqueStageName(stageDir, DownloadStorageHelper.sanitizeFileName(meta.first))
                    val dst = File(stageDir, safeName)
                    val inputStream = if (uri.scheme.equals("file", ignoreCase = true)) {
                        uri.path?.let { File(it).inputStream() }
                    } else {
                        applicationContext.contentResolver.openInputStream(uri)
                    } ?: throw IllegalStateException("Cannot read ${meta.first}")
                    inputStream.use { input ->
                        dst.outputStream().use { out -> input.copyTo(out, 64 * 1024) }
                    }
                    stagedInputs.add(dst)
                    reportProgress(((idx + 1) * 10) / urisRaw.size.coerceAtLeast(1), meta.first)
                }
            }

            if (stagedInputs.isEmpty()) {
                return@withContext failWith("No readable files selected")
            }

            val outputFiles = ArrayList<File>()
            var isMultiDir = false
            var folderName = ""

            when (actionId) {
                "pdf_to_images" -> {
                    val (pages, folder) = MobileMediaAndPdfBridge.renderPdfToImages(
                        inputs = stagedInputs,
                        outputDir = rawOutDir,
                        onProgress = { pct, label -> reportProgress(10 + (pct * 80) / 100, label) },
                        isCancelled = { isStopped }
                    )
                    outputFiles.addAll(pages)
                    isMultiDir = pages.size > 1
                    folderName = folder
                }
                "compress_video" -> {
                    val total = stagedInputs.size.coerceAtLeast(1)
                    stagedInputs.forEachIndexed { idx, file ->
                        val out = MobileMediaAndPdfBridge.compressVideoNative(
                            inputVideo = file,
                            outputDir = rawOutDir,
                            onProgress = { pct, label ->
                                val agg = 10 + (((idx * 100 + pct) * 80) / (total * 100))
                                reportProgress(agg, label)
                            },
                            isCancelled = { isStopped }
                        )
                        outputFiles.add(out)
                    }
                    isMultiDir = outputFiles.size > 1
                    if (isMultiDir) folderName = "compressed_videos"
                }
                "video_to_gif" -> {
                    val out = MobileMediaAndPdfBridge.videoToGifNative(
                        inputVideo = stagedInputs.first(),
                        outputDir = rawOutDir,
                        onProgress = { pct, label -> reportProgress(10 + (pct * 80) / 100, label) },
                        isCancelled = { isStopped }
                    )
                    outputFiles.add(out)
                }
                "video_to_m4a", "to_aac" -> {
                    val total = stagedInputs.size.coerceAtLeast(1)
                    stagedInputs.forEachIndexed { idx, file ->
                        val out = MobileMediaAndPdfBridge.extractAudioToM4aNative(
                            inputFile = file,
                            outputDir = rawOutDir,
                            onProgress = { pct, label ->
                                val agg = 10 + (((idx * 100 + pct) * 80) / (total * 100))
                                reportProgress(agg, label)
                            },
                            isCancelled = { isStopped }
                        )
                        outputFiles.add(out)
                    }
                    isMultiDir = outputFiles.size > 1
                    if (isMultiDir) folderName = "audio_m4a"
                }
                "doc_to_pdf" -> {
                    val total = stagedInputs.size.coerceAtLeast(1)
                    stagedInputs.forEachIndexed { idx, file ->
                        if (isStopped) throw InterruptedException("Cancelled")
                        reportProgress(10 + (idx * 80) / total, "Converting ${file.name}")
                        val dstPdf = File(rawOutDir, "${file.nameWithoutExtension}.pdf")
                        val usedWebView = if (file.extension.equals("docx", ignoreCase = true)) {
                            val htmlTmp = File(workRoot, "docx_${idx}.html")
                            val htmlOk = runCatching {
                                docxToHtmlFile(file.absolutePath, htmlTmp.absolutePath)
                                true
                            }.getOrDefault(false)
                            if (htmlOk && htmlTmp.exists()) {
                                DocxWebViewPdfRenderer.renderHtmlFileToPdf(
                                    context = applicationContext,
                                    htmlFile = htmlTmp,
                                    outputPdf = dstPdf
                                )
                            } else {
                                false
                            }
                        } else {
                            false
                        }
                        if (usedWebView && dstPdf.exists() && dstPdf.length() > 0L) {
                            outputFiles.add(dstPdf)
                        } else {
                            // Seamless fallback for legacy `.doc` or stripped WebView ROMs
                            val res = runMobileConversion(
                                actionId = "doc_to_pdf",
                                inputPaths = listOf(file.absolutePath),
                                outputDir = rawOutDir.absolutePath,
                                options = MobileConversionOptions(null, null, null, null, null),
                                callback = object : ConversionProgressCallback {
                                    override fun onProgress(percent: UByte, currentItem: String) {}
                                    override fun isCancelled(): Boolean = isStopped
                                }
                            )
                            res.outputPaths.map { File(it) }.filter { it.exists() }.let(outputFiles::addAll)
                        }
                        reportProgress(10 + (((idx + 1) * 80) / total), file.name)
                    }
                    isMultiDir = outputFiles.size > 1
                    if (isMultiDir) folderName = "converted_pdfs"
                }
                "to_wav" -> {
                    val total = stagedInputs.size.coerceAtLeast(1)
                    stagedInputs.forEachIndexed { idx, file ->
                        val out = MobileMediaAndPdfBridge.decodeAudioToWavNative(
                            inputFile = file,
                            outputDir = rawOutDir,
                            onProgress = { pct, label ->
                                val agg = 10 + (((idx * 100 + pct) * 80) / (total * 100))
                                reportProgress(agg, label)
                            },
                            isCancelled = { isStopped }
                        )
                        outputFiles.add(out)
                    }
                    isMultiDir = outputFiles.size > 1
                    if (isMultiDir) folderName = "audio_wav"
                }
                else -> {
                    val normalizedInputs = MobileMediaAndPdfBridge.preDecodeModernImagesIfNeeded(stagedInputs, preDecodeDir)
                    val res = runMobileConversion(
                        actionId = actionId,
                        inputPaths = normalizedInputs.map { it.absolutePath },
                        outputDir = rawOutDir.absolutePath,
                        options = MobileConversionOptions(
                            password = password,
                            targetBytes = targetBytes,
                            resizeWidth = resizeW,
                            resizeHeight = resizeH,
                            renameBase = renameBase
                        ),
                        callback = object : ConversionProgressCallback {
                            override fun onProgress(percent: UByte, currentItem: String) {
                                reportProgress(10 + (percent.toInt() * 75) / 100, currentItem)
                            }
                            override fun isCancelled(): Boolean = isStopped
                        }
                    )
                    isMultiDir = res.isMultiDir
                    folderName = res.folderName

                    val produced = res.outputPaths.map { File(it) }.filter { it.exists() }.toMutableList()
                    // Stage-2 raster fallback if PDF reduce_size could not hit targetBytes losslessly
                    if (actionId == "reduce_size" && targetBytes != null) {
                        val tbLong = targetBytes.toLong()
                        for (i in produced.indices) {
                            val outF = produced[i]
                            if (outF.extension.equals("pdf", ignoreCase = true) && outF.length() > tbLong) {
                                val srcPdf = normalizedInputs.getOrNull(i) ?: outF
                                val fallbackDir = File(workRoot, "raster_fallback_$i").apply { mkdirs() }
                                val smaller = MobileMediaAndPdfBridge.rasterReducePdfFallback(
                                    inputPdf = srcPdf,
                                    targetBytes = tbLong,
                                    workDir = fallbackDir,
                                    outputDir = rawOutDir,
                                    onProgress = { pct, lbl -> reportProgress(85 + (pct * 10) / 100, lbl) },
                                    isCancelled = { isStopped }
                                )
                                if (smaller.exists() && smaller.length() < outF.length()) {
                                    produced[i] = smaller
                                }
                            }
                        }
                    }
                    outputFiles.addAll(produced)
                }
            }

            if (outputFiles.isEmpty()) {
                return@withContext failWith("$actionLabel produced no output files")
            }

            reportProgress(95, "Saving ${outputFiles.size} file(s)...", force = true)
            val subfolder = if (isMultiDir && folderName.isNotBlank()) folderName else null
            val savedEntries = outputFiles.map { file ->
                DownloadStorageHelper.saveConvertedOutputToDownloads(
                    context = applicationContext,
                    srcFile = file,
                    subfolder = subfolder
                )
            }

            val locationLabel = savedEntries.first().locationLabel
            val outUris = savedEntries.map { (it.shareableUri ?: it.uri).toString() }.toTypedArray()
            val outNames = savedEntries.map { it.fileName }.toTypedArray()
            val outMimes = savedEntries.map { it.mimeType }.toTypedArray()
            val totalOutBytes = savedEntries.sumOf { it.sizeBytes }

            val summaryDetail = if (savedEntries.size == 1) {
                "${savedEntries.first().fileName} • $locationLabel"
            } else {
                "${savedEntries.size} files saved • $locationLabel"
            }

            val shareUris = savedEntries.mapNotNull { it.shareableUri ?: it.uri.takeIf { u -> u.scheme == "content" } }
            val folderIntent = buildDownloadsFolderIntent()

            val (histActionType, histActionTarget) = when {
                savedEntries.size == 1 -> DeviceStore.ACTION_OPEN_FILE to (savedEntries.first().shareableUri ?: savedEntries.first().uri).toString()
                savedEntries.size > 1 -> {
                    val arr = JSONArray()
                    savedEntries.forEach { entry ->
                        arr.put((entry.shareableUri ?: entry.uri).toString())
                    }
                    DeviceStore.ACTION_OPEN_FILES to arr.toString()
                }
                else -> "" to ""
            }

            DeviceStore(applicationContext).addHistory(
                title = "$actionLabel (${savedEntries.size})",
                detail = summaryDetail,
                isOutgoing = false,
                fileNames = savedEntries.map { it.fileName },
                actionType = histActionType,
                actionTarget = histActionTarget,
                mimeType = savedEntries.first().mimeType
            )

            reportProgress(100, "Done", force = true)
            NotifyHelper.postTransferComplete(
                context = applicationContext,
                id = notifId + 1,
                title = "$actionLabel Complete",
                detail = summaryDetail,
                viewUri = savedEntries.first().shareableUri ?: savedEntries.first().uri,
                mimeType = if (savedEntries.size == 1) savedEntries.first().mimeType else "*/*",
                cancelProgressId = notifId,
                shareUris = shareUris,
                openIntentOverride = folderIntent
            )

            Result.success(
                workDataOf(
                    OUT_ACTION_ID to actionId,
                    OUT_ACTION_LABEL to actionLabel,
                    OUT_URIS to outUris,
                    OUT_NAMES to outNames,
                    OUT_MIMES to outMimes,
                    OUT_LOCATION to locationLabel,
                    OUT_TOTAL_BYTES to totalOutBytes
                )
            )
        } catch (e: CancellationException) {
            closePreopened()
            throw e
        } catch (e: InterruptedException) {
            closePreopened()
            Result.failure()
        } catch (e: MobileCoreException.Cancelled) {
            closePreopened()
            Result.failure()
        } catch (e: Exception) {
            closePreopened()
            val msg = e.message?.takeIf { it.isNotBlank() } ?: "$actionLabel failed"
            NotifyHelper.postTransferComplete(
                context = applicationContext,
                id = notifId + 1,
                title = "$actionLabel Failed",
                detail = msg,
                cancelProgressId = notifId
            )
            failWith(msg)
        } finally {
            closePreopened()
            runCatching { workRoot.deleteRecursively() }
        }
    }

    private fun buildDownloadsFolderIntent(): Intent {
        return Intent(applicationContext, MainActivity::class.java).apply {
            action = ACTION_OPEN_DOWNLOADS_SHEET
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
    }

    private fun uniqueStageName(dir: File, raw: String): String {
        var candidate = File(dir, raw)
        if (!candidate.exists()) return raw
        val dot = raw.lastIndexOf('.')
        val stem = if (dot > 0) raw.substring(0, dot) else raw
        val ext = if (dot > 0) raw.substring(dot) else ""
        for (i in 2..999) {
            val name = "${stem}_$i$ext"
            candidate = File(dir, name)
            if (!candidate.exists()) return name
        }
        return "${UUID.randomUUID()}_$raw"
    }

    private fun failWith(msg: String): Result =
        Result.failure(workDataOf(KEY_ERROR_MSG to msg))

    private fun createForegroundInfo(id: Int, title: String, detail: String, progress: Int): ForegroundInfo {
        NotifyHelper.ensureChannels(applicationContext)
        val cancelIntent = WorkManager.getInstance(applicationContext).createCancelPendingIntent(this.id)
        val notif = NotificationCompat.Builder(applicationContext, NotifyHelper.CHANNEL_TRANSFERS)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle(title)
            .setContentText(detail)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, progress, progress == 0)
            .addAction(0, "Cancel", cancelIntent)
            .build()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(id, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(id, notif)
        }
    }

    companion object {
        private const val DEFAULT_NOTIF_ID = 6001
        const val KEY_BATCH_ID = "batch_id"
        const val KEY_ACTION_ID = "action_id"
        const val KEY_ACTION_LABEL = "action_label"
        const val KEY_URIS = "uris"
        const val KEY_PASSWORD = "password"
        const val KEY_TARGET_BYTES = "target_bytes"
        const val KEY_RESIZE_WIDTH = "resize_width"
        const val KEY_RESIZE_HEIGHT = "resize_height"
        const val KEY_RENAME_BASE = "rename_base"
        const val KEY_ERROR_MSG = "error_msg"

        const val PROGRESS_PERCENT = "progress_percent"
        const val PROGRESS_ITEM = "progress_item"
        const val PROGRESS_ETA = "progress_eta"

        const val OUT_ACTION_ID = "out_action_id"
        const val OUT_ACTION_LABEL = "out_action_label"
        const val OUT_URIS = "out_uris"
        const val OUT_NAMES = "out_names"
        const val OUT_MIMES = "out_mimes"
        const val OUT_LOCATION = "out_location"
        const val OUT_TOTAL_BYTES = "out_total_bytes"

        fun enqueueConversionWork(
            context: Context,
            actionId: String,
            actionLabel: String,
            uris: List<Uri>,
            password: String? = null,
            targetBytes: Long? = null,
            resizeWidth: Int? = null,
            resizeHeight: Int? = null,
            renameBase: String? = null
        ): UUID? {
            if (uris.isEmpty() || actionId.isBlank()) return null
            val batchId = UUID.randomUUID().toString()
            val preopened = uris.mapNotNull { uri ->
                val meta = TransferWorker.resolveMeta(context, uri)
                val pfd = runCatching { context.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
                pfd?.let { PreopenedFile(it, meta.first, meta.second, meta.third) }
            }
            if (preopened.isNotEmpty()) {
                PendingUploadRegistry.put(batchId, preopened)
            }

            val data = Data.Builder()
                .putString(KEY_BATCH_ID, batchId)
                .putString(KEY_ACTION_ID, actionId)
                .putString(KEY_ACTION_LABEL, actionLabel)
                .putStringArray(KEY_URIS, uris.map { it.toString() }.toTypedArray())
                .apply {
                    if (!password.isNullOrEmpty()) putString(KEY_PASSWORD, password)
                    if (targetBytes != null && targetBytes > 0L) putLong(KEY_TARGET_BYTES, targetBytes)
                    if (resizeWidth != null && resizeWidth > 0) putInt(KEY_RESIZE_WIDTH, resizeWidth)
                    if (resizeHeight != null && resizeHeight > 0) putInt(KEY_RESIZE_HEIGHT, resizeHeight)
                    if (!renameBase.isNullOrBlank()) putString(KEY_RENAME_BASE, renameBase.trim())
                }
                .build()

            val req = OneTimeWorkRequestBuilder<ConversionWorker>()
                .setInputData(data)
                .build()

            return runCatching {
                WorkManager.getInstance(context).enqueue(req)
                req.id
            }.getOrElse {
                PendingUploadRegistry.remove(batchId)
                null
            }
        }
    }
}
