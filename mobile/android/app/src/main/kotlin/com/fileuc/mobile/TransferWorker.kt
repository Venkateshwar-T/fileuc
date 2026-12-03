package com.fileuc.mobile

import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.fileuc.mobile.network.InternetDropzoneClient
import com.fileuc.mobile.network.LanNetworkMonitor
import com.fileuc.mobile.network.LanReachability
import com.fileuc.mobile.network.ProbeResult
import com.fileuc.mobile.notifications.NotifyHelper
import com.fileuc.mobile.security.DeviceStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.fileuc_mobile_core.FdFileDescriptor
import uniffi.fileuc_mobile_core.MobileCoreException
import uniffi.fileuc_mobile_core.TransferProgressCallback
import uniffi.fileuc_mobile_core.TransferTarget
import uniffi.fileuc_mobile_core.sendFilesFromFds
import java.util.concurrent.ConcurrentHashMap

data class PreopenedFile(
    val pfd: ParcelFileDescriptor,
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long
)

object PendingUploadRegistry {
    private const val STALE_MS = 5 * 60 * 1000L

    private data class Entry(
        val files: List<PreopenedFile>,
        val createdMs: Long = System.currentTimeMillis()
    )

    private val map = ConcurrentHashMap<String, Entry>()

    fun put(batchId: String, files: List<PreopenedFile>) {
        sweepExpired()
        map[batchId] = Entry(files)
    }

    fun take(batchId: String): List<PreopenedFile>? {
        sweepExpired()
        return map.remove(batchId)?.files
    }

    fun remove(batchId: String) {
        map.remove(batchId)?.files?.forEach { runCatching { it.pfd.close() } }
    }

    private fun sweepExpired() {
        val now = System.currentTimeMillis()
        val iter = map.entries.iterator()
        while (iter.hasNext()) {
            val e = iter.next()
            if (now - e.value.createdMs > STALE_MS) {
                iter.remove()
                e.value.files.forEach { runCatching { it.pfd.close() } }
            }
        }
    }
}

class TransferWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val label = inputData.getString(KEY_TARGET_LABEL) ?: "PC"
        return createForegroundInfo(DEFAULT_NOTIF_ID, "Sending to $label...", 0)
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val batchId = inputData.getString(KEY_BATCH_ID).orEmpty()
        val urisRaw = inputData.getStringArray(KEY_URIS).orEmpty()
        val mode = inputData.getString(KEY_TARGET_MODE).orEmpty()
        val label = inputData.getString(KEY_TARGET_LABEL) ?: "PC"
        val store = DeviceStore(applicationContext)

        val notifId = NotifyHelper.nextUploadNotifId()
        runCatching { setForeground(createForegroundInfo(notifId, "Sending to $label...", 0)) }

        val preopened = PendingUploadRegistry.take(batchId)
        val pfdsToClose = mutableListOf<ParcelFileDescriptor>()
        preopened?.forEach { pfdsToClose.add(it.pfd) }
        val lanState = LanNetworkMonitor.snapshot(applicationContext)
        val uploadUrl = inputData.getString(KEY_UPLOAD_URL).orEmpty()
        val isInternetQr = mode == MODE_QR && InternetDropzoneClient.isInternetUrl(uploadUrl)
        val isLocalQr = mode == MODE_QR && !isInternetQr
        val suppressErrorNotif = inputData.getBoolean(KEY_SUPPRESS_ERROR_NOTIF, false)

        fun closePendingPfds() {
            pfdsToClose.forEach { runCatching { it.close() } }
            pfdsToClose.clear()
        }

        fun failWith(msg: String): Result =
            Result.failure(Data.Builder().putString(KEY_ERROR_MSG, msg).build())

        try {
            if (mode == MODE_PAIRED) {
                val endpoint = inputData.getString(KEY_ENDPOINT).orEmpty()
                val fp = inputData.getString(KEY_CERT_FP).orEmpty()
                val token = inputData.getString(KEY_DEVICE_TOKEN).orEmpty()
                when (val probe = LanReachability.probePairedPc(label, endpoint, fp, token, lanState)) {
                    is ProbeResult.Reachable -> Unit
                    is ProbeResult.AuthRevoked -> {
                        closePendingPfds()
                        val pcId = inputData.getString(KEY_PC_ID)
                        if (!pcId.isNullOrBlank()) {
                            store.removePairedPc(pcId)
                            (applicationContext as? FileUCApp)?.syncClient?.disconnect(pcId)
                            DirectShareUpdater.refresh(applicationContext, store.getPairedPcs())
                        }
                        store.addHistory("Transfer Rejected", "PC unpaired or QR expired", isOutgoing = true)
                        runCatching {
                            NotifyHelper.postTransferComplete(
                                applicationContext,
                                notifId + 1,
                                "Transfer Failed",
                                probe.message
                            )
                        }
                        return@withContext Result.failure()
                    }
                    is ProbeResult.Unreachable -> {
                        closePendingPfds()
                        val msg = probe.issue.detailMessage
                        store.addHistory("Send failed ($label)", msg.take(64), isOutgoing = true)
                        if (!suppressErrorNotif) {
                            runCatching {
                                NotifyHelper.postTransferComplete(
                                    applicationContext,
                                    notifId + 1,
                                    "Transfer Failed",
                                    msg
                                )
                            }
                        }
                        return@withContext failWith(msg)
                    }
                }
            }

            val openedItems: List<PreopenedFile> = if (!preopened.isNullOrEmpty()) {
                preopened
            } else {
                urisRaw.mapNotNull { u ->
                    val uri = Uri.parse(u)
                    val meta = resolveMeta(applicationContext, uri)
                    val pfd = applicationContext.contentResolver.openFileDescriptor(uri, "r") ?: return@mapNotNull null
                    pfdsToClose.add(pfd)
                    PreopenedFile(pfd, meta.first, meta.second, meta.third)
                }
            }

            if (openedItems.isEmpty()) {
                closePendingPfds()
                store.addHistory("Send failed ($label)", "Could not open selected files", isOutgoing = true)
                if (!suppressErrorNotif) {
                    runCatching {
                        NotifyHelper.postTransferComplete(applicationContext, notifId + 1, "Send failed", "Could not read selected files")
                    }
                }
                return@withContext failWith("Could not read selected files")
            }

            val sentNames = openedItems.map { it.fileName }
            var lastNotifPct = -1
            val progressCallback = object : TransferProgressCallback {
                override fun onProgress(bytesSent: ULong, totalBytes: ULong, percent: UByte) {
                    val pctInt = percent.toInt().coerceIn(0, 100)
                    if (pctInt >= lastNotifPct + 5 || pctInt == 100) {
                        lastNotifPct = pctInt
                        runCatching {
                            setForegroundAsync(createForegroundInfo(notifId, "Sending to $label ($pctInt%)", pctInt))
                        }
                    }
                }

                override fun isCancelled(): Boolean = isStopped
            }

            val count: UInt = if (isInternetQr) {
                pfdsToClose.clear() // InternetDropzoneClient.uploadFiles closes preopened PFDs in its finally block
                InternetDropzoneClient.uploadFiles(
                    context = applicationContext,
                    uploadUrl = uploadUrl,
                    preopened = openedItems,
                    callback = progressCallback
                )
            } else {
                val target = when (mode) {
                    MODE_PAIRED -> {
                        val endpoint = inputData.getString(KEY_ENDPOINT).orEmpty()
                        val fp = inputData.getString(KEY_CERT_FP).orEmpty()
                        val token = inputData.getString(KEY_DEVICE_TOKEN).orEmpty()
                        TransferTarget.PairedPc(endpoint = endpoint, certFp = fp, deviceToken = token)
                    }
                    MODE_QR -> {
                        val textUrl = inputData.getString(KEY_TEXT_URL).orEmpty()
                        TransferTarget.QrDropzone(uploadUrl = uploadUrl, textUrl = textUrl)
                    }
                    else -> {
                        closePendingPfds()
                        return@withContext Result.failure()
                    }
                }

                val fds = openedItems.map { item ->
                    val fd = item.pfd.detachFd()
                    FdFileDescriptor(
                        fd = fd,
                        fileName = item.fileName,
                        mimeType = item.mimeType,
                        sizeBytes = item.sizeBytes.toULong()
                    )
                }
                pfdsToClose.clear()

                sendFilesFromFds(
                    target = target,
                    files = fds,
                    callback = progressCallback
                )
            }

            val summary = if (count == 1u) "Sent 1 file to $label" else "Sent $count files to $label"
            val namesDetail = sentNames.joinToString(", ")
            val firstUriStr = urisRaw.firstOrNull().orEmpty()
            val firstUri = firstUriStr.takeIf { it.isNotEmpty() }?.let { runCatching { Uri.parse(it) }.getOrNull() }
            val firstMime = firstUri?.let { runCatching { applicationContext.contentResolver.getType(it) }.getOrNull() }.orEmpty()
            val (histActionType, histActionTarget) = when {
                urisRaw.size == 1 && firstUri != null -> DeviceStore.ACTION_OPEN_FILE to firstUriStr
                urisRaw.size > 1 -> {
                    val arr = org.json.JSONArray()
                    urisRaw.forEachIndexed { idx, uriStr ->
                        val parsed = runCatching { Uri.parse(uriStr) }.getOrNull()
                        val mime = parsed?.let { runCatching { applicationContext.contentResolver.getType(it) }.getOrNull() }.orEmpty()
                        arr.put(
                            org.json.JSONObject().apply {
                                put("uri", uriStr)
                                put("name", sentNames.getOrNull(idx) ?: "File ${idx + 1}")
                                put("mime", mime)
                            }
                        )
                    }
                    DeviceStore.ACTION_OPEN_FILES to arr.toString()
                }
                else -> "" to ""
            }
            store.addHistory(
                title = summary,
                detail = namesDetail,
                isOutgoing = true,
                fileNames = sentNames,
                actionType = histActionType,
                actionTarget = histActionTarget,
                mimeType = firstMime
            )
            runCatching {
                NotifyHelper.postTransferComplete(applicationContext, notifId + 1, "Transfer Complete", summary)
            }
            Result.success()
        } catch (e: CancellationException) {
            closePendingPfds()
            throw e
        } catch (e: MobileCoreException.Auth) {
            closePendingPfds()
            val pcId = inputData.getString(KEY_PC_ID)
            if (mode == MODE_PAIRED && !pcId.isNullOrBlank()) {
                store.removePairedPc(pcId)
                (applicationContext as? FileUCApp)?.syncClient?.disconnect(pcId)
                DirectShareUpdater.refresh(applicationContext, store.getPairedPcs())
            }
            val authMsg = if (mode == MODE_QR) "Receive QR session expired" else "PC unpaired or QR expired"
            store.addHistory("Transfer Rejected", authMsg, isOutgoing = true)
            if (!suppressErrorNotif) {
                runCatching {
                    NotifyHelper.postTransferComplete(
                        applicationContext,
                        notifId + 1,
                        "Transfer Failed",
                        authMsg
                    )
                }
            }
            failWith(authMsg)
        } catch (e: MobileCoreException.Cancelled) {
            closePendingPfds()
            Result.failure()
        } catch (e: Exception) {
            closePendingPfds()
            val msg = friendlyMobileError(
                e,
                label,
                lanState,
                isInternetTarget = isInternetQr,
                isLocalQrTarget = isLocalQr
            )
            store.addHistory("Send failed ($label)", msg.take(64), isOutgoing = true)
            if (!suppressErrorNotif) {
                runCatching {
                    NotifyHelper.postTransferComplete(
                        applicationContext,
                        notifId + 1,
                        "Transfer Failed",
                        msg
                    )
                }
            }
            failWith(msg)
        }
    }

    private fun createForegroundInfo(id: Int, text: String, progress: Int): ForegroundInfo {
        NotifyHelper.ensureChannels(applicationContext)
        val cancelIntent = WorkManager.getInstance(applicationContext).createCancelPendingIntent(this.id)
        val notif = NotificationCompat.Builder(applicationContext, NotifyHelper.CHANNEL_TRANSFERS)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle("FileUC Transfer")
            .setContentText(text)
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
        private const val DEFAULT_NOTIF_ID = 5001
        const val KEY_BATCH_ID = "batch_id"
        const val KEY_URIS = "uris"
        const val KEY_TARGET_MODE = "target_mode"
        const val KEY_TARGET_LABEL = "target_label"
        const val KEY_PC_ID = "pc_id"
        const val KEY_ENDPOINT = "endpoint"
        const val KEY_CERT_FP = "cert_fp"
        const val KEY_DEVICE_TOKEN = "device_token"
        const val KEY_UPLOAD_URL = "upload_url"
        const val KEY_TEXT_URL = "text_url"
        const val KEY_SUPPRESS_ERROR_NOTIF = "suppress_error_notif"
        const val KEY_ERROR_MSG = "error_msg"
        const val MODE_PAIRED = "paired"
        const val MODE_QR = "qr"

        fun resolveMeta(context: Context, uri: Uri): Triple<String, String, Long> {
            var name: String? = null
            var size = 0L

            if (uri.scheme.equals("file", ignoreCase = true)) {
                uri.path?.let { p ->
                    val f = java.io.File(p)
                    if (f.name.isNotBlank()) name = f.name
                    if (f.exists() && f.isFile) size = f.length()
                }
            }

            fun readCursor(projection: Array<String>?): Boolean {
                var queried = false
                runCatching {
                    context.contentResolver.query(uri, projection, null, null, null)?.use { c ->
                        queried = true
                        if (c.moveToFirst()) {
                            val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            if (nameIdx >= 0 && !c.isNull(nameIdx)) {
                                c.getString(nameIdx)?.trim()?.takeIf { it.isNotEmpty() }?.let { name = it }
                            }
                            if (name.isNullOrBlank()) {
                                val dataIdx = c.getColumnIndex("_data")
                                if (dataIdx >= 0 && !c.isNull(dataIdx)) {
                                    c.getString(dataIdx)?.replace('\\', '/')?.substringAfterLast('/')?.trim()
                                        ?.takeIf { it.isNotEmpty() }?.let { name = it }
                                }
                            }
                            val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                            if (sizeIdx >= 0 && !c.isNull(sizeIdx)) {
                                size = c.getLong(sizeIdx).coerceAtLeast(0L)
                            }
                        }
                    }
                }
                return queried
            }

            if (uri.scheme.equals("content", ignoreCase = true)) {
                val ok = readCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
                if (!ok || name.isNullOrBlank() || size <= 0L) {
                    readCursor(null)
                }
            }

            if (name.isNullOrBlank()) {
                name = extractFileNameFromPath(uri)
            }

            var mime = context.contentResolver.getType(uri)?.trim().orEmpty()
            if (mime.isEmpty() || mime == "*/*" || mime == "application/octet-stream") {
                val extFromName = name?.substringAfterLast('.', "")?.lowercase().orEmpty()
                if (extFromName.isNotEmpty()) {
                    mime = mimeFromExtension(extFromName) ?: mime
                }
            }
            if (mime.isEmpty() || mime == "*/*") {
                mime = "application/octet-stream"
            }

            var finalName = name?.replace('\\', '/')?.substringAfterLast('/')?.trim().orEmpty()
            if (finalName.isBlank()) {
                finalName = "shared_file"
            }
            val currentExt = finalName.substringAfterLast('.', "")
            if (!finalName.contains('.') || currentExt.isBlank()) {
                val inferredExt = extensionFromMime(mime)
                if (!inferredExt.isNullOrBlank()) {
                    finalName = "$finalName.$inferredExt"
                }
            }

            return Triple(finalName, mime, size.coerceAtLeast(0L))
        }

        private fun extractFileNameFromPath(uri: Uri): String? {
            val rawSeg = uri.lastPathSegment?.let { runCatching { Uri.decode(it) }.getOrDefault(it) }
                ?: return null
            val candidate = rawSeg
                .substringAfterLast(':')
                .replace('\\', '/')
                .substringAfterLast('/')
                .trim()
            if (candidate.isEmpty() || candidate == "." || candidate == "..") return null
            if (candidate.all { it.isDigit() }) return null
            return candidate
        }

        private fun mimeFromExtension(ext: String): String? = when (ext) {
            "txt", "log", "cfg", "ini" -> "text/plain"
            "md", "markdown" -> "text/markdown"
            "json" -> "application/json"
            "csv" -> "text/csv"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
        }

        private fun extensionFromMime(mime: String): String? {
            val clean = mime.substringBefore(';').trim().lowercase()
            return when (clean) {
                "text/plain" -> "txt"
                "text/markdown", "text/x-markdown" -> "md"
                "text/csv" -> "csv"
                "application/json" -> "json"
                "application/octet-stream" -> null
                else -> MimeTypeMap.getSingleton().getExtensionFromMimeType(clean)
            }
        }
    }
}
