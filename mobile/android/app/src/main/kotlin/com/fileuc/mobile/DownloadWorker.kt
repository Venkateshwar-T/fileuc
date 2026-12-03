package com.fileuc.mobile

import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.fileuc.mobile.network.LanNetworkMonitor
import com.fileuc.mobile.notifications.NotifyHelper
import com.fileuc.mobile.security.DeviceStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.fileuc_mobile_core.MobileCoreException
import uniffi.fileuc_mobile_core.TransferProgressCallback
import uniffi.fileuc_mobile_core.downloadOfferToFd

class DownloadWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val fileName = inputData.getString(KEY_FILE_NAME) ?: "file"
        return createForegroundInfo(DEFAULT_NOTIF_ID, "Downloading $fileName...", 0)
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val pcId = inputData.getString(KEY_PC_ID).orEmpty()
        val rawName = inputData.getString(KEY_FILE_NAME) ?: "received_file"
        val downloadPath = inputData.getString(KEY_DOWNLOAD_PATH).orEmpty()
        val notifId = NotifyHelper.nextDownloadNotifId()
        val cleanName = DownloadStorageHelper.sanitizeFileName(rawName)
        runCatching { setForeground(createForegroundInfo(notifId, "Saving $cleanName...", 0)) }

        val app = applicationContext as? FileUCApp
        val liveOverride = app?.syncClient?.discoveredAddrs()?.get(pcId)
        val ok = DirectFileDownloader.downloadAndSave(
            appContext = applicationContext,
            pcId = pcId,
            rawName = rawName,
            downloadPath = downloadPath,
            liveEndpointOverride = liveOverride,
            notifId = notifId,
            isCancelledCheck = { isStopped },
            onProgressUpdate = { name, pct ->
                runCatching {
                    setForegroundAsync(createForegroundInfo(notifId, "Saving $name ($pct%)", pct))
                }
            }
        )
        if (ok) Result.success() else Result.failure()
    }

    private fun createForegroundInfo(id: Int, text: String, progress: Int): ForegroundInfo {
        NotifyHelper.ensureChannels(applicationContext)
        val notif = NotificationCompat.Builder(applicationContext, NotifyHelper.CHANNEL_TRANSFERS)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle("FileUC Download")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, progress, progress == 0)
            .build()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(id, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(id, notif)
        }
    }

    companion object {
        private const val DEFAULT_NOTIF_ID = 7001
        const val ACTION_START_DOWNLOAD = "com.fileuc.mobile.ACTION_START_DOWNLOAD"
        const val KEY_PC_ID = "pc_id"
        const val KEY_FILE_NAME = "file_name"
        const val KEY_FILE_SIZE = "file_size"
        const val KEY_DOWNLOAD_PATH = "download_path"
    }
}

internal object DirectFileDownloader {
    fun downloadAndSave(
        appContext: Context,
        pcId: String,
        rawName: String,
        downloadPath: String,
        liveEndpointOverride: String? = null,
        notifId: Int = NotifyHelper.nextDownloadNotifId(),
        isCancelledCheck: () -> Boolean = { false },
        onProgressUpdate: (String, Int) -> Unit = { name, pct ->
            runCatching { NotifyHelper.postDownloadProgress(appContext, notifId, name, pct) }
        }
    ): Boolean {
        val fileName = DownloadStorageHelper.sanitizeFileName(rawName)
        val store = DeviceStore(appContext)
        val pc = store.getPairedPcs().firstOrNull { it.pcId == pcId } ?: return false

        var pendingUri: Uri? = null
        var unownedPfd: ParcelFileDescriptor? = null
        val liveEndpoint = liveEndpointOverride?.takeIf { it.isNotBlank() } ?: pc.endpoint

        onProgressUpdate(fileName, 0)

        return try {
            val target = DownloadStorageHelper.openDownloadTarget(appContext, fileName)
            pendingUri = target.uri
            unownedPfd = target.pfd

            val fd = target.pfd.detachFd()
            unownedPfd = null
            var lastPct = -1
            downloadOfferToFd(
                endpoint = liveEndpoint,
                certFp = pc.certFp,
                deviceToken = pc.deviceToken,
                downloadPath = downloadPath,
                outFd = fd,
                callback = object : TransferProgressCallback {
                    override fun onProgress(bytesSent: ULong, totalBytes: ULong, percent: UByte) {
                        val p = percent.toInt().coerceIn(0, 100)
                        if (p >= lastPct + 5 || p == 100) {
                            lastPct = p
                            onProgressUpdate(fileName, p)
                        }
                    }

                    override fun isCancelled(): Boolean = isCancelledCheck()
                }
            )

            DownloadStorageHelper.finalizeDownloadUri(appContext, target.uri, target.localFilePath, fileName)
            pendingUri = null
            val mime = DownloadStorageHelper.guessMimeType(fileName)
            val savedTarget = target.localFilePath ?: target.uri.toString()
            val shareableUri = DownloadStorageHelper.resolveShareableUri(appContext, target)
            store.addHistory(
                title = "Received from ${pc.pcName}",
                detail = "$fileName • Saved to ${target.locationLabel}",
                isOutgoing = false,
                fileNames = listOf(fileName),
                actionType = DeviceStore.ACTION_OPEN_FILE,
                actionTarget = savedTarget,
                mimeType = mime
            )
            runCatching {
                NotifyHelper.postTransferComplete(
                    appContext,
                    notifId + 1,
                    "Saved to ${target.locationLabel}",
                    fileName,
                    shareableUri,
                    mime,
                    cancelProgressId = notifId
                )
            }
            true
        } catch (e: CancellationException) {
            unownedPfd?.let { runCatching { it.close() } }
            pendingUri?.let { DownloadStorageHelper.cleanupFailedDownloadUri(appContext, it) }
            throw e
        } catch (e: MobileCoreException.Auth) {
            unownedPfd?.let { runCatching { it.close() } }
            pendingUri?.let { DownloadStorageHelper.cleanupFailedDownloadUri(appContext, it) }
            store.removePairedPc(pcId)
            (appContext as? FileUCApp)?.syncClient?.disconnect(pcId)
            runCatching { DirectShareUpdater.refresh(appContext, store.getPairedPcs()) }
            val msg = "${pc.pcName} was unpaired or session expired."
            store.addHistory("Download failed", "$fileName: ${msg.take(48)}", isOutgoing = false)
            runCatching {
                NotifyHelper.postTransferComplete(
                    appContext,
                    notifId + 1,
                    "Download Failed",
                    msg,
                    cancelProgressId = notifId
                )
            }
            false
        } catch (e: Exception) {
            unownedPfd?.let { runCatching { it.close() } }
            pendingUri?.let { DownloadStorageHelper.cleanupFailedDownloadUri(appContext, it) }
            val msg = friendlyMobileError(e, pc.pcName, LanNetworkMonitor.snapshot(appContext))
            store.addHistory("Download failed", "$fileName: ${msg.take(48)}", isOutgoing = false)
            runCatching {
                NotifyHelper.postTransferComplete(
                    appContext,
                    notifId + 1,
                    "Download Failed",
                    msg,
                    cancelProgressId = notifId
                )
            }
            false
        }
    }
}
