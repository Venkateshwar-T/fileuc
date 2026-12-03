package com.fileuc.mobile

import android.app.DownloadManager
import android.content.ClipData
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import java.io.File

internal data class SavedFolderFile(
    val id: String,
    val name: String,
    val uri: Uri,
    val mimeType: String,
    val sizeBytes: Long,
    val modifiedMs: Long,
    val relativeFolder: String
)

internal data class DownloadTarget(
    val uri: Uri,
    val pfd: ParcelFileDescriptor,
    val locationLabel: String,
    val localFilePath: String? = null
)

internal data class SavedOutputEntry(
    val fileName: String,
    val uri: Uri,
    val shareableUri: Uri?,
    val mimeType: String,
    val locationLabel: String,
    val sizeBytes: Long
)

internal object DownloadStorageHelper {
    fun openDownloadTarget(context: Context, rawFileName: String, subfolder: String? = null): DownloadTarget {
        val fileName = sanitizeFileName(rawFileName)
        val mime = guessMimeType(fileName)
        val cleanSub = subfolder
            ?.replace('\\', '/')
            ?.trim('/')
            ?.takeIf { it.isNotBlank() && !it.contains("..") }
        val relPath = if (cleanSub != null) "${Environment.DIRECTORY_DOWNLOADS}/FileUC/$cleanSub" else "${Environment.DIRECTORY_DOWNLOADS}/FileUC"
        val label = if (cleanSub != null) "Downloads/FileUC/$cleanSub" else "Downloads/FileUC"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val primary = tryInsertAndOpenMediaStore(
                context = context,
                fileName = fileName,
                mimeType = mime,
                relativePath = relPath
            )
            if (primary != null) {
                return DownloadTarget(primary.first, primary.second, label)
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
        val publicDir = if (cleanSub != null) File(File(publicDownloads, "FileUC"), cleanSub) else File(publicDownloads, "FileUC")
        if (publicDir.exists() || publicDir.mkdirs()) {
            val target = uniqueFile(publicDir, fileName)
            val opened = runCatching {
                ParcelFileDescriptor.open(
                    target,
                    ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_TRUNCATE
                )
            }.getOrNull()
            if (opened != null) {
                return DownloadTarget(Uri.fromFile(target), opened, label, target.absolutePath)
            }
        }

        val baseAppDownloads = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
        val appDownloads = if (cleanSub != null) File(baseAppDownloads, cleanSub) else baseAppDownloads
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

    fun saveConvertedOutputToDownloads(
        context: Context,
        srcFile: File,
        subfolder: String? = null
    ): SavedOutputEntry {
        val fileName = sanitizeFileName(srcFile.name)
        val mime = guessMimeType(fileName)
        val target = openDownloadTarget(context, fileName, subfolder)
        try {
            ParcelFileDescriptor.AutoCloseOutputStream(target.pfd).use { out ->
                srcFile.inputStream().use { input ->
                    input.copyTo(out, bufferSize = 64 * 1024)
                }
                out.flush()
            }
            finalizeDownloadUri(context, target.uri, target.localFilePath, fileName)
            val shareUri = resolveShareableUri(context, target)
            return SavedOutputEntry(
                fileName = fileName,
                uri = target.uri,
                shareableUri = shareUri,
                mimeType = mime,
                locationLabel = target.locationLabel,
                sizeBytes = srcFile.length().coerceAtLeast(0L)
            )
        } catch (t: Throwable) {
            runCatching { target.pfd.close() }
            cleanupFailedDownloadUri(context, target.uri)
            throw t
        }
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
        if (target.uri.scheme == "content") {
            val pathFromMedia = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching {
                    context.contentResolver.query(
                        target.uri,
                        arrayOf(MediaStore.MediaColumns.DATA),
                        null,
                        null,
                        null
                    )?.use { c ->
                        if (c.moveToFirst()) {
                            val idx = c.getColumnIndex(MediaStore.MediaColumns.DATA)
                            if (idx >= 0) c.getString(idx) else null
                        } else null
                    }
                }.getOrNull()
            } else null
            if (!pathFromMedia.isNullOrBlank()) {
                val f = File(pathFromMedia)
                if (f.exists() && f.canRead()) {
                    val fp = runCatching {
                        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f)
                    }.getOrNull()
                    if (fp != null) return fp
                }
            }
            return target.uri
        }
        return target.localFilePath?.let { path ->
            runCatching {
                FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    File(path)
                )
            }.getOrNull()
        }
    }

    fun listFileUcDownloads(context: Context): List<SavedFolderFile> {
        val result = ArrayList<SavedFolderFile>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val proj = arrayOf(
                MediaStore.Downloads._ID,
                MediaStore.Downloads.DISPLAY_NAME,
                MediaStore.Downloads.MIME_TYPE,
                MediaStore.Downloads.SIZE,
                MediaStore.Downloads.DATE_MODIFIED,
                MediaStore.Downloads.RELATIVE_PATH,
                MediaStore.MediaColumns.DATA
            )
            runCatching {
                context.contentResolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    proj,
                    "${MediaStore.Downloads.RELATIVE_PATH} LIKE ?",
                    arrayOf("%Download/FileUC%"),
                    "${MediaStore.Downloads.DATE_MODIFIED} DESC"
                )?.use { cursor ->
                    val idCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads._ID)
                    val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.DISPLAY_NAME)
                    val mimeCol = cursor.getColumnIndex(MediaStore.Downloads.MIME_TYPE)
                    val sizeCol = cursor.getColumnIndex(MediaStore.Downloads.SIZE)
                    val dateCol = cursor.getColumnIndex(MediaStore.Downloads.DATE_MODIFIED)
                    val relCol = cursor.getColumnIndex(MediaStore.Downloads.RELATIVE_PATH)
                    val dataCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)

                    while (cursor.moveToNext()) {
                        val id = cursor.getLong(idCol)
                        val name = cursor.getString(nameCol)?.takeIf { it.isNotBlank() } ?: continue
                        val rawMime = if (mimeCol >= 0) cursor.getString(mimeCol) else null
                        val mime = rawMime?.takeIf { it.isNotBlank() && it != "*/*" } ?: guessMimeType(name)
                        val size = if (sizeCol >= 0) cursor.getLong(sizeCol).coerceAtLeast(0L) else 0L
                        val modSec = if (dateCol >= 0) cursor.getLong(dateCol).coerceAtLeast(0L) else 0L
                        val rel = (if (relCol >= 0) cursor.getString(relCol) else null)
                            ?.trimEnd('/')
                            ?.replace("Download/", "Downloads/")
                            ?: "Downloads/FileUC"
                        val mediaUri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
                        val diskPath = if (dataCol >= 0) cursor.getString(dataCol) else null
                        val fpUri = diskPath?.let { p ->
                            val f = File(p)
                            if (f.exists() && f.canRead()) {
                                runCatching {
                                    FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f)
                                }.getOrNull()
                            } else null
                        }
                        result.add(
                            SavedFolderFile(
                                id = id.toString(),
                                name = name,
                                uri = fpUri ?: mediaUri,
                                mimeType = mime,
                                sizeBytes = size,
                                modifiedMs = modSec * 1000L,
                                relativeFolder = rel
                            )
                        )
                    }
                }
            }
            if (result.isNotEmpty()) return result
        }

        @Suppress("DEPRECATION")
        val baseDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "FileUC"
        )
        if (baseDir.exists() && baseDir.isDirectory) {
            baseDir.walkTopDown()
                .filter { it.isFile }
                .sortedByDescending { it.lastModified() }
                .forEach { file ->
                    val fp = runCatching {
                        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                    }.getOrNull() ?: Uri.fromFile(file)
                    val relParent = file.parentFile?.relativeToOrNull(baseDir)?.path
                        ?.takeIf { it.isNotBlank() }
                        ?.let { "Downloads/FileUC/$it" }
                        ?: "Downloads/FileUC"
                    result.add(
                        SavedFolderFile(
                            id = file.absolutePath,
                            name = file.name,
                            uri = fp,
                            mimeType = guessMimeType(file.name),
                            sizeBytes = file.length().coerceAtLeast(0L),
                            modifiedMs = file.lastModified(),
                            relativeFolder = relParent
                        )
                    )
                }
        }
        return result
    }

    fun openFileWithChooser(context: Context, uri: Uri, mimeType: String): Boolean {
        val cleanMime = mimeType.takeIf { it.isNotBlank() && it != "*/*" } ?: "*/*"
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, cleanMime)
            clipData = ClipData.newRawUri("", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return runCatching {
            context.startActivity(
                Intent.createChooser(viewIntent, "Open file")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            )
        }.isSuccess
    }

    fun launchSystemDownloadsApp(context: Context): Boolean {
        val folderUri = runCatching {
            DocumentsContract.buildDocumentUri(
                "com.android.externalstorage.documents",
                "primary:Download/FileUC"
            )
        }.getOrNull()
        val googleDocs = if (folderUri != null) {
            listOf("com.google.android.documentsui", "com.android.documentsui").firstNotNullOfOrNull { pkg ->
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setPackage(pkg)
                    setDataAndType(folderUri, "vnd.android.document/directory")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                if (intent.resolveActivity(context.packageManager) != null) intent else null
            }
        } else null
        if (googleDocs != null && runCatching { context.startActivity(googleDocs) }.isSuccess) {
            return true
        }
        return runCatching {
            context.startActivity(
                Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }.isSuccess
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
