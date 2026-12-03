package com.fileuc.mobile.notifications

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import com.fileuc.mobile.ClipboardActionActivity
import com.fileuc.mobile.DownloadWorker
import com.fileuc.mobile.MainActivity
import com.fileuc.mobile.QuickPanelActivity
import com.fileuc.mobile.R
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

object NotifyHelper {
    const val CHANNEL_TRANSFERS = "fileuc_transfers"
    const val CHANNEL_TRANSFER_ALERTS = "fileuc_transfer_alerts"
    const val CHANNEL_INCOMING = "fileuc_incoming"
    const val CHANNEL_BACKGROUND = "fileuc_background"

    private val channelsCreated = AtomicBoolean(false)
    private val clipboardSeq = AtomicInteger(0)
    private val fileOfferSeq = AtomicInteger(0)
    private val uploadSeq = AtomicInteger(0)
    private val downloadSeq = AtomicInteger(0)

    private fun nextPairInRange(seq: AtomicInteger, base: Int, span: Int): Int {
        val offset = ((seq.getAndIncrement() and 0x7FFF_FFFF) * 2) % span
        return base + offset
    }

    fun nextUploadNotifId(): Int = nextPairInRange(uploadSeq, 30_000, 9_000)
    fun nextDownloadNotifId(): Int = nextPairInRange(downloadSeq, 40_000, 9_000)

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (!channelsCreated.compareAndSet(false, true)) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val transferChannel = NotificationChannel(
            CHANNEL_TRANSFERS,
            "Transfer Progress",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Ongoing progress bars for active uploads, downloads, and conversions"
        }
        val transferAlertsChannel = NotificationChannel(
            CHANNEL_TRANSFER_ALERTS,
            "Completed Transfers & Conversions",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Pop-up alerts when files are saved or conversions complete"
        }
        val incomingChannel = NotificationChannel(
            CHANNEL_INCOMING,
            "Incoming from PC",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Links, clipboard notes, and files pushed from your paired PC"
        }
        val backgroundChannel = NotificationChannel(
            CHANNEL_BACKGROUND,
            "Persistent Status Card",
            NotificationManager.IMPORTANCE_MIN
        ).apply {
            description = "Shows the ongoing 'FileUC Connected' card in your notification drawer. Turning this off ONLY hides that card — background sync, file alerts, and clipboard alerts keep working normally."
            setShowBadge(false)
        }
        nm.createNotificationChannel(transferChannel)
        nm.createNotificationChannel(transferAlertsChannel)
        nm.createNotificationChannel(incomingChannel)
        nm.createNotificationChannel(backgroundChannel)
    }

    fun isBackgroundChannelHidden(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        ensureChannels(context)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!nm.areNotificationsEnabled()) return true
        val ch = nm.getNotificationChannel(CHANNEL_BACKGROUND) ?: return false
        return ch.importance == NotificationManager.IMPORTANCE_NONE
    }

    fun openBackgroundChannelSettings(context: Context) {
        ensureChannels(context)
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                putExtra(Settings.EXTRA_CHANNEL_ID, CHANNEL_BACKGROUND)
            }
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", context.packageName, null)
            }
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }

    fun buildBackgroundStatusNotification(context: Context, statusText: String): Notification {
        ensureChannels(context)
        val openSheetIntent = Intent(context, QuickPanelActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val openPi = PendingIntent.getActivity(
            context,
            8801,
            openSheetIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(context, CHANNEL_BACKGROUND)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle("FileUC")
            .setContentText(statusText)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setContentIntent(openPi)
            .build()
    }

    fun postIncomingClipboard(context: Context, pcName: String, text: String, isLink: Boolean) {
        ensureChannels(context)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val id = nextPairInRange(clipboardSeq, 10_000, 9_000)

        val copyIntent = Intent(context, ClipboardActionActivity::class.java).apply {
            putExtra(ClipboardActionActivity.EXTRA_TEXT, text)
            putExtra(ClipboardActionActivity.EXTRA_NOTIF_ID, id)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val copyPi = PendingIntent.getActivity(
            context,
            id,
            copyIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(context, CHANNEL_INCOMING)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle(if (isLink) "Link from $pcName" else "Clipboard from $pcName")
            .setContentText(text.take(120))
            .setStyle(NotificationCompat.BigTextStyle().bigText(text.take(500)))
            .setAutoCancel(true)
            .setContentIntent(copyPi)
            .addAction(0, "Copy", copyPi)

        if (isLink && (text.startsWith("http://") || text.startsWith("https://"))) {
            val viewIntent = Intent(Intent.ACTION_VIEW, Uri.parse(text.trim()))
            val viewPi = PendingIntent.getActivity(
                context,
                id + 1,
                viewIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(0, "Open Link", viewPi)
        }

        nm.notify(id, builder.build())
    }

    fun postIncomingFileOffer(
        context: Context,
        pcId: String,
        pcName: String,
        fileName: String,
        fileSize: Long,
        downloadPath: String
    ) {
        ensureChannels(context)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val id = nextPairInRange(fileOfferSeq, 20_000, 9_000)

        val saveIntent = Intent(context, MainActivity::class.java).apply {
            action = DownloadWorker.ACTION_START_DOWNLOAD
            putExtra(DownloadWorker.KEY_PC_ID, pcId)
            putExtra(DownloadWorker.KEY_FILE_NAME, fileName)
            putExtra(DownloadWorker.KEY_FILE_SIZE, fileSize)
            putExtra(DownloadWorker.KEY_DOWNLOAD_PATH, downloadPath)
            putExtra(ClipboardActionActivity.EXTRA_NOTIF_ID, id)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val savePi = PendingIntent.getActivity(
            context,
            id,
            saveIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val sizeLabel = formatBytes(fileSize)
        val notif = NotificationCompat.Builder(context, CHANNEL_INCOMING)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle("File from $pcName")
            .setContentText("$fileName ($sizeLabel)")
            .setAutoCancel(true)
            .setContentIntent(savePi)
            .addAction(0, "Save to Downloads", savePi)
            .build()

        nm.notify(id, notif)
    }

    fun postDownloadProgress(
        context: Context,
        id: Int,
        fileName: String,
        percent: Int
    ) {
        ensureChannels(context)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val clamped = percent.coerceIn(0, 100)
        val notif = NotificationCompat.Builder(context, CHANNEL_TRANSFERS)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle("Saving $fileName")
            .setContentText(
                if (clamped > 0) "$clamped% • Downloads/FileUC"
                else "Saving to Downloads/FileUC..."
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, clamped, clamped == 0)
            .build()
        nm.notify(id, notif)
    }

    fun postOperationProgress(
        context: Context,
        id: Int,
        title: String,
        detail: String,
        percent: Int,
        cancelIntent: PendingIntent? = null
    ) {
        ensureChannels(context)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val clamped = percent.coerceIn(0, 100)
        val builder = NotificationCompat.Builder(context, CHANNEL_TRANSFERS)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle(title)
            .setContentText(detail)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, clamped, clamped == 0)
        if (cancelIntent != null) {
            builder.addAction(0, "Cancel", cancelIntent)
        }
        nm.notify(id, builder.build())
    }

    fun postTransferComplete(
        context: Context,
        id: Int,
        title: String,
        detail: String,
        viewUri: Uri? = null,
        mimeType: String = "*/*",
        cancelProgressId: Int = -1,
        shareUris: List<Uri> = emptyList(),
        openIntentOverride: Intent? = null
    ) {
        ensureChannels(context)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (cancelProgressId != -1 && cancelProgressId != id) {
            nm.cancel(cancelProgressId)
        }
        val builder = NotificationCompat.Builder(context, CHANNEL_TRANSFER_ALERTS)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle(title)
            .setContentText(detail)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setOngoing(false)
            .setProgress(0, 0, false)
            .setAutoCancel(true)

        val openIntent = openIntentOverride ?: viewUri?.takeIf { it.scheme == "content" }?.let { uri ->
            val rawView = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mimeType.ifBlank { "*/*" })
                clipData = ClipData.newRawUri("", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            Intent.createChooser(rawView, "Open file").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        if (openIntent != null) {
            val pi = PendingIntent.getActivity(
                context,
                id * 10 + 1,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.setContentIntent(pi)
            builder.addAction(0, "Open", pi)
        }

        val validShareUris = shareUris.filter { it.scheme == "content" }
        if (validShareUris.isNotEmpty()) {
            val baseShare = if (validShareUris.size == 1) {
                Intent(Intent.ACTION_SEND).apply {
                    type = mimeType.ifBlank { "*/*" }
                    putExtra(Intent.EXTRA_STREAM, validShareUris.first())
                    clipData = ClipData.newRawUri("", validShareUris.first())
                }
            } else {
                Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                    type = mimeType.ifBlank { "*/*" }
                    putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(validShareUris))
                    val cd = ClipData.newRawUri("", validShareUris.first())
                    for (i in 1 until validShareUris.size) {
                        cd.addItem(ClipData.Item(validShareUris[i]))
                    }
                    clipData = cd
                }
            }
            baseShare.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val chooser = Intent.createChooser(baseShare, "Share converted file(s)").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val sharePi = PendingIntent.getActivity(
                context,
                id * 10 + 2,
                chooser,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(0, "Share", sharePi)
        }

        nm.notify(id, builder.build())
    }

    fun formatBytes(bytes: Long): String {
        return when {
            bytes < 1024 -> "$bytes B"
            bytes < 1024 * 1024 -> String.format("%.1f KB", bytes / 1024.0)
            bytes < 1024 * 1024 * 1024 -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
            else -> String.format("%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
        }
    }
}
