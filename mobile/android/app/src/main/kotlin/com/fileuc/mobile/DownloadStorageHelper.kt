package com.fileuc.mobile

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import java.io.File

internal data class DownloadTarget(
    val uri: Uri,
    val pfd: ParcelFileDescriptor,
    val locationLabel: String,
    val localFilePath: String? = null
)

internal object DownloadStorageHelper {
    fun openDownloadTarget(context: Context, rawFileName: String): DownloadTarget {
        val fileName = sanitizeFileName(rawFileName)
        val mime = guessMimeType(fileName)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val primary = tryInsertAndOpenMediaStore(
                context = context,
                fileName = fileName,
                mimeType = mime,
                relativePath = "${Environment.DIRECTORY_DOWNLOADS}/FileUC"
            )
            if (primary != null) {
                return DownloadTarget(primary.first, primary.second, "Downloads/FileUC")
            }

            val rootFallback = tryInsertAndOpenMediaStore(
                context = context,
                fileName = fileName,
                mimeType = mime,
                relativePath = Environment.DIRECTORY_DOWNLOADS
            )
            if (rootFallback != null) {
                return DownloadTarget(rootFallback.first, rootFallback.second, "Downloads")
            }

            throw java.io.IOException("Failed to open $fileName in Downloads")
        }

        @Suppress("DEPRECATION")
        val publicDownloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val publicDir = File(publicDownloads, "FileUC")
        if (publicDir.exists() || publicDir.mkdirs()) {
            val target = uniqueFile(publicDir, fileName)
            val opened = runCatching {
                ParcelFileDescriptor.open(
                    target,
                    ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_TRUNCATE
                )
            }.getOrNull()
            if (opened != null) {
                return DownloadTarget(Uri.fromFile(target), opened, "Downloads/FileUC", target.absolutePath)
            }
        }

        val appDownloads = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
        appDownloads.mkdirs()
        val fallbackTarget = uniqueFile(appDownloads, fileName)
        val fallbackPfd = ParcelFileDescriptor.open(
            fallbackTarget,
            ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_TRUNCATE
        )
        return DownloadTarget(
            Uri.fromFile(fallbackTarget),
            fallbackPfd,
            "App Downloads (allow Storage permission for Downloads)",
            fallbackTarget.absolutePath
        )
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private fun tryInsertAndOpenMediaStore(
        context: Context,
        fileName: String,
        mimeType: String,
        relativePath: String
    ): Pair<Uri, ParcelFileDescriptor>? {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, mimeType)
            put(MediaStore.Downloads.RELATIVE_PATH, relativePath)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = runCatching {
            context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        }.getOrNull() ?: return null

        val pfd = runCatching {
            context.contentResolver.openFileDescriptor(uri, "w")
        }.getOrNull() ?: runCatching {
            context.contentResolver.openFileDescriptor(uri, "wt")
        }.getOrNull()

        if (pfd != null) {
            return uri to pfd
        }
        runCatching { context.contentResolver.delete(uri, null, null) }
        return null
    }

    fun sanitizeFileName(raw: String): String {
        val base = raw.replace('\\', '/').substringAfterLast('/').trim()
        val cleaned = base.replace(Regex("[\\x00-\\x1F/:*?\"<>|]"), "_")
        return if (cleaned.isBlank() || cleaned == "." || cleaned == "..") {
            "received_file"
        } else {
            cleaned
        }
    }

    fun guessMimeType(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        if (ext.isNotEmpty()) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
        }
        return "application/octet-stream"
    }

    fun cleanupFailedDownloadUri(context: Context, uri: Uri) {
        if (uri.scheme == "content") {
            runCatching { context.contentResolver.delete(uri, null, null) }
        } else if (uri.scheme == "file") {
            uri.path?.let { p -> runCatching { File(p).delete() } }
        }
    }

    fun finalizeDownloadUri(context: Context, uri: Uri, localFilePath: String?, fileName: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && uri.scheme == "content") {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            runCatching { context.contentResolver.update(uri, values, null, null) }
        } else if (!localFilePath.isNullOrBlank()) {
            runCatching {
                MediaScannerConnection.scanFile(
                    context,
                    arrayOf(localFilePath),
                    arrayOf(guessMimeType(fileName)),
                    null
                )
            }
        }
    }

    fun resolveShareableUri(context: Context, target: DownloadTarget): Uri? {
        return if (target.uri.scheme == "content") {
            target.uri
        } else {
            target.localFilePath?.let { path ->
                runCatching {
                    FileProvider.getUriForFile(
                        context,
                        "${context.packageName}.fileprovider",
                        File(path)
                    )
                }.getOrNull()
            }
        }
    }

    private fun uniqueFile(dir: File, rawName: String): File {
        var candidate = File(dir, rawName)
        if (!candidate.exists()) return candidate
        val dot = rawName.lastIndexOf('.')
        val stem = if (dot > 0) rawName.substring(0, dot) else rawName
        val ext = if (dot > 0) rawName.substring(dot) else ""
        for (i in 1..999) {
            candidate = File(dir, "$stem ($i)$ext")
            if (!candidate.exists()) return candidate
        }
        return candidate
    }
}
