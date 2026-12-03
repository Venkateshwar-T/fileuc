package com.fileuc.mobile.network

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import com.fileuc.mobile.DownloadStorageHelper
import com.fileuc.mobile.PreopenedFile
import org.json.JSONObject
import uniffi.fileuc_mobile_core.MobileCoreException
import uniffi.fileuc_mobile_core.TransferProgressCallback
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Native Android HTTPS client for Internet Receive QR portals (e.g. Cloudflare / Pinggy tunnels).
 * Routes through the OS network stack so cellular mobile data, Private DNS, system CAs,
 * and dual-stack routing work identically to the system browser.
 */
object InternetDropzoneClient {
    private const val STREAM_BUF_SIZE = 64 * 1024
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 45_000
    private val dohCache = ConcurrentHashMap<String, Pair<String, Long>>() // host -> (ipv4, cachedAtMs)

    fun isInternetUrl(rawUrl: String): Boolean =
        rawUrl.trim().startsWith("https://", ignoreCase = true)

    private fun cleanHttpError(code: Int, respText: String): String {
        val trimmed = respText.trim()
        val looksHtml = trimmed.startsWith("<!", ignoreCase = true) ||
            trimmed.startsWith("<html", ignoreCase = true) ||
            trimmed.contains("Cloudflare Tunnel error", ignoreCase = true) ||
            trimmed.contains("<title>", ignoreCase = true)
        if (looksHtml) {
            return when {
                code == 530 || trimmed.contains("1033") || trimmed.contains("Cloudflare Tunnel error", ignoreCase = true) ->
                    "The Internet link was closed or interrupted on the PC. Keep the PC popup open and scan again."
                code in 502..504 ->
                    "The PC could not be reached through the Internet link (HTTP $code)."
                else -> "Internet link returned HTTP $code."
            }
        }
        return trimmed.ifBlank { "HTTP $code" }
    }

    fun invalidateDohCache() {
        dohCache.clear()
    }

    private fun isValidPublicIpv4(ip: String): Boolean {
        val parts = ip.trim().split('.')
        if (parts.size != 4) return false
        for (p in parts) {
            val v = p.toIntOrNull() ?: return false
            if (v !in 0..255) return false
        }
        val addr = runCatching { InetAddress.getByName(ip) }.getOrNull() as? Inet4Address ?: return false
        return !addr.isLoopbackAddress &&
            !addr.isLinkLocalAddress &&
            !addr.isSiteLocalAddress &&
            !addr.isMulticastAddress &&
            !addr.isAnyLocalAddress
    }

    private fun isAllowedLanHttpHost(host: String): Boolean {
        val clean = host.trim().removePrefix("[").removeSuffix("]")
        val isNumericIpv4 = clean.split('.').let { parts ->
            parts.size == 4 && parts.all { p -> p.toIntOrNull()?.let { it in 0..255 } == true }
        }
        if (!isNumericIpv4 && !clean.contains(':')) return false
        val addr = runCatching { InetAddress.getByName(clean) }.getOrNull() ?: return false
        return addr.isSiteLocalAddress || addr.isLinkLocalAddress || addr.isLoopbackAddress
    }

    private fun resolveHostViaDoH(host: String): String? {
        val clean = host.trim().lowercase()
        if (clean.isEmpty()) return null
        val now = System.currentTimeMillis()
        dohCache[clean]?.let { (ip, ts) ->
            if (now - ts < 120_000L) return ip
        }
        val enc = runCatching { URLEncoder.encode(clean, "UTF-8") }.getOrDefault(clean)
        val endpoints = listOf(
            "https://1.1.1.1/dns-query?name=$enc&type=A",
            "https://dns.google/resolve?name=$enc&type=A"
        )
        for (ep in endpoints) {
            val conn = (URL(ep).openConnection() as? HttpsURLConnection) ?: continue
            try {
                conn.requestMethod = "GET"
                conn.connectTimeout = 4_000
                conn.readTimeout = 4_000
                conn.instanceFollowRedirects = false
                conn.useCaches = false
                conn.setRequestProperty("Accept", "application/dns-json")
                conn.setRequestProperty("User-Agent", "FileUC-Mobile/1.0")
                conn.setRequestProperty("Connection", "close")
                if (conn.responseCode in 200..299) {
                    val body = readResponseText(conn)
                    val answers = JSONObject(body).optJSONArray("Answer") ?: continue
                    for (i in 0 until answers.length()) {
                        val entry = answers.optJSONObject(i) ?: continue
                        if (entry.optInt("type") == 1) {
                            val ip = entry.optString("data").trim()
                            if (isValidPublicIpv4(ip)) {
                                dohCache[clean] = ip to System.currentTimeMillis()
                                return ip
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                conn.disconnect()
            }
        }
        return null
    }

    private fun attachSni(socket: Socket, host: String): Socket {
        if (socket is SSLSocket) {
            runCatching {
                val params = socket.sslParameters
                params.serverNames = listOf(SNIHostName(host))
                socket.sslParameters = params
            }
        }
        return socket
    }

    private fun openConnection(rawUrl: String, forceDoH: Boolean = false): HttpURLConnection {
        val parsed = URL(rawUrl.trim())
        val scheme = parsed.protocol.lowercase()
        if (scheme != "https" && scheme != "http") {
            throw MobileCoreException.Security("Unsupported URL scheme: ${parsed.protocol}")
        }
        val host = parsed.host
        val isHttps = scheme == "https"
        if (!isHttps && !isAllowedLanHttpHost(host)) {
            throw MobileCoreException.Security("Cleartext HTTP is only permitted for local LAN portals.")
        }
        val cachedIp = dohCache[host.lowercase()]?.takeIf { System.currentTimeMillis() - it.second < 120_000L }?.first
        val overrideIp = when {
            !isHttps -> null
            cachedIp != null -> cachedIp
            forceDoH -> resolveHostViaDoH(host)
            else -> null
        }

        if (overrideIp != null) {
            val portPart = if (parsed.port != -1) ":${parsed.port}" else ""
            val directUrl = URL("https://$overrideIp$portPart${parsed.file}")
            val conn = directUrl.openConnection() as HttpsURLConnection
            val defaultFactory = HttpsURLConnection.getDefaultSSLSocketFactory()
            val defaultVerifier = HttpsURLConnection.getDefaultHostnameVerifier()
            conn.sslSocketFactory = object : SSLSocketFactory() {
                override fun getDefaultCipherSuites(): Array<String> = defaultFactory.defaultCipherSuites
                override fun getSupportedCipherSuites(): Array<String> = defaultFactory.supportedCipherSuites
                override fun createSocket(): Socket = defaultFactory.createSocket()
                override fun createSocket(s: Socket, ignoredHost: String, port: Int, autoClose: Boolean): Socket =
                    attachSni(defaultFactory.createSocket(s, host, port, autoClose), host)
                override fun createSocket(ignoredHost: String, port: Int): Socket =
                    attachSni(defaultFactory.createSocket(overrideIp, port), host)
                override fun createSocket(ignoredHost: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
                    attachSni(defaultFactory.createSocket(overrideIp, port, localHost, localPort), host)
                override fun createSocket(addr: InetAddress, port: Int): Socket =
                    attachSni(defaultFactory.createSocket(addr, port), host)
                override fun createSocket(addr: InetAddress, port: Int, localAddr: InetAddress, localPort: Int): Socket =
                    attachSni(defaultFactory.createSocket(addr, port, localAddr, localPort), host)
            }
            conn.setHostnameVerifier { _, session -> defaultVerifier.verify(host, session) }
            conn.setRequestProperty("Host", if (parsed.port != -1) "$host:${parsed.port}" else host)
            return conn
        }
        return parsed.openConnection() as HttpURLConnection
    }

    private inline fun <T> withInternetRetry(
        shouldRetry: Boolean,
        attempts: Int = 4,
        crossinline block: (forceDoH: Boolean) -> T
    ): T {
        val total = if (shouldRetry) attempts.coerceAtLeast(1) else 1
        val backoffs = longArrayOf(650L, 1000L, 1500L)
        var lastErr: Throwable? = null
        var nextDoH = false
        for (i in 0 until total) {
            try {
                return block(nextDoH)
            } catch (e: MobileCoreException.Http) {
                lastErr = e
                val code = e.code.toInt()
                val retryable = code == 502 || code == 503 || code == 504 || code == 522 || code == 524 || code == 530
                if (!retryable || i == total - 1) throw e
            } catch (e: MobileCoreException.Network) {
                lastErr = e
                val msg = e.msg.lowercase()
                if (msg.contains("unable to resolve") || msg.contains("no address associated") || msg.contains("unknownhost")) {
                    nextDoH = true
                }
                if (i == total - 1) throw e
            } catch (e: MobileCoreException) {
                throw e
            } catch (e: UnknownHostException) {
                lastErr = e
                nextDoH = true
                if (i == total - 1) throw e
            } catch (e: IOException) {
                lastErr = e
                val msg = e.message?.lowercase().orEmpty()
                if (msg.contains("unable to resolve") || msg.contains("no address associated") || msg.contains("unknownhost")) {
                    nextDoH = true
                }
                if (i == total - 1) throw e
            }
            try {
                Thread.sleep(backoffs.getOrElse(i) { 1500L })
            } catch (_: InterruptedException) {
                throw (lastErr as? Exception) ?: MobileCoreException.Cancelled()
            }
        }
        throw (lastErr ?: MobileCoreException.Network("Internet connection failed"))
    }

    fun notifyConnected(qrUrl: String) {
        val target = qrUrl.trim()
        val isInet = isInternetUrl(target)
        withInternetRetry(shouldRetry = isInet) { forceDoH ->
            fun openAndCheck(method: String): Int {
                val conn = openConnection(target, forceDoH).apply {
                    requestMethod = method
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = 10_000
                    instanceFollowRedirects = false
                    useCaches = false
                    setRequestProperty("User-Agent", "FileUC-Mobile/1.0")
                    setRequestProperty("Connection", "close")
                }
                return try {
                    val code = conn.responseCode
                    if (method == "GET" && code in 200..299) {
                        runCatching { conn.inputStream.close() }
                    }
                    code
                } catch (e: IOException) {
                    throw MobileCoreException.Network(e.message ?: "Internet connection failed")
                } finally {
                    conn.disconnect()
                }
            }

            var code = openAndCheck("HEAD")
            if (code == 405 || code == 501) {
                code = openAndCheck("GET")
            }
            when (code) {
                200, 204 -> Unit
                403, 404 -> throw MobileCoreException.Auth("This Receive QR session has expired.")
                else -> throw MobileCoreException.Http(code.toUShort(), cleanHttpError(code, ""))
            }
        }
    }

    fun sendText(textUrl: String, text: String) {
        val target = textUrl.trim()
        val bytes = text.toByteArray(Charsets.UTF_8)
        withInternetRetry(shouldRetry = isInternetUrl(target)) { forceDoH ->
            val conn = openConnection(target, forceDoH).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                useCaches = false
                setFixedLengthStreamingMode(bytes.size)
                setRequestProperty("User-Agent", "FileUC-Mobile/1.0")
                setRequestProperty("Content-Type", "text/plain; charset=utf-8")
                setRequestProperty("Connection", "close")
            }
            try {
                conn.outputStream.use { out ->
                    out.write(bytes)
                    out.flush()
                }
                val code = conn.responseCode
                val respText = readResponseText(conn)
                when (code) {
                    in 200..299 -> Unit
                    401, 403 -> throw MobileCoreException.Auth("This Receive QR session has expired.")
                    else -> throw MobileCoreException.Http(code.toUShort(), cleanHttpError(code, respText))
                }
            } catch (e: MobileCoreException) {
                throw e
            } catch (e: IOException) {
                throw MobileCoreException.Network(e.message ?: "Internet connection failed")
            } finally {
                conn.disconnect()
            }
        }
    }

    fun uploadFiles(
        context: Context,
        uploadUrl: String,
        preopened: List<PreopenedFile>,
        callback: TransferProgressCallback
    ): UInt {
        val boundary = "----FileUCBoundary${System.nanoTime().toString(16)}"
        val resolvedParts = mutableListOf<PreparedPart>()
        val ownedTempFiles = mutableListOf<File>()
        val ownedPfds = mutableListOf<ParcelFileDescriptor>()

        try {
            preopened.forEachIndexed { idx, item ->
                ownedPfds.add(item.pfd)
                val prepared = preparePart(context.cacheDir, item, idx, boundary, ownedTempFiles)
                resolvedParts.add(prepared)
            }

            if (resolvedParts.isEmpty()) {
                throw MobileCoreException.Io("No readable files selected")
            }

            val trailer = "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)
            var totalPayload = 0L
            var totalContentLen = trailer.size.toLong()
            for (part in resolvedParts) {
                totalPayload += part.sizeBytes
                totalContentLen += part.headerBytes.size.toLong() + part.sizeBytes
            }

            val conn = openConnection(uploadUrl).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                useCaches = false
                setFixedLengthStreamingMode(totalContentLen)
                setRequestProperty("User-Agent", "FileUC-Mobile/1.0")
                setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                setRequestProperty("Connection", "close")
            }

            try {
                val buf = ByteArray(STREAM_BUF_SIZE)
                var sentPayload = 0L
                var lastPct = 0
                var lastEmitMs = System.currentTimeMillis()

                conn.outputStream.use { out ->
                    for (part in resolvedParts) {
                        if (callback.isCancelled()) throw MobileCoreException.Cancelled()
                        out.write(part.headerBytes)

                        var remaining = part.sizeBytes
                        part.openStream().use { input ->
                            while (remaining > 0) {
                                if (callback.isCancelled()) throw MobileCoreException.Cancelled()
                                val toRead = minOf(remaining, buf.size.toLong()).toInt()
                                val n = input.read(buf, 0, toRead)
                                if (n <= 0) {
                                    throw MobileCoreException.Io("Selected file changed or ended mid-transfer")
                                }
                                out.write(buf, 0, n)
                                remaining -= n
                                sentPayload += n

                                val pct = if (totalPayload > 0L) {
                                    ((sentPayload * 100L) / totalPayload).toInt().coerceIn(0, 99)
                                } else {
                                    99
                                }
                                val now = System.currentTimeMillis()
                                if (pct >= lastPct + 2 || now - lastEmitMs >= 120L) {
                                    lastPct = pct
                                    lastEmitMs = now
                                    callback.onProgress(sentPayload.toULong(), totalPayload.toULong(), pct.toUByte())
                                }
                            }
                        }
                    }
                    out.write(trailer)
                    out.flush()
                }

                val code = conn.responseCode
                val respText = readResponseText(conn)
                when (code) {
                    in 200..299 -> {
                        callback.onProgress(totalPayload.toULong(), totalPayload.toULong(), 100u)
                        val parsedCount = runCatching {
                            JSONObject(respText).optInt("count", resolvedParts.size)
                        }.getOrDefault(resolvedParts.size)
                        return parsedCount.coerceAtLeast(1).toUInt()
                    }
                    401, 403 -> throw MobileCoreException.Auth("This Receive QR session has expired.")
                    413 -> throw MobileCoreException.Http(
                        413u,
                        "File is too large for Internet quick transfer."
                    )
                    else -> throw MobileCoreException.Http(
                        code.toUShort(),
                        cleanHttpError(code, respText)
                    )
                }
            } catch (e: MobileCoreException) {
                throw e
            } catch (e: IOException) {
                throw MobileCoreException.Network(e.message ?: "Internet upload failed")
            } finally {
                conn.disconnect()
            }
        } finally {
            ownedPfds.forEach { runCatching { it.close() } }
            ownedTempFiles.forEach { runCatching { it.delete() } }
        }
    }

    private data class PreparedPart(
        val headerBytes: ByteArray,
        val sizeBytes: Long,
        val openStream: () -> BufferedInputStream
    )

    private fun preparePart(
        cacheDir: File,
        item: PreopenedFile,
        index: Int,
        boundary: String,
        tempFilesOut: MutableList<File>
    ): PreparedPart {
        val safeName = item.fileName
            .ifBlank { "shared_file" }
            .replace("\"", "_")
            .replace("\r", "_")
            .replace("\n", "_")
        val mime = item.mimeType.ifBlank { "application/octet-stream" }
        val prefix = if (index == 0) "" else "\r\n"
        val hdr = "${prefix}--$boundary\r\n" +
            "Content-Disposition: form-data; name=\"files\"; filename=\"$safeName\"\r\n" +
            "Content-Type: $mime\r\n\r\n"
        val hdrBytes = hdr.toByteArray(Charsets.UTF_8)

        val seekableSize = runCatching {
            Os.lseek(item.pfd.fileDescriptor, 0L, OsConstants.SEEK_SET)
            val end = Os.lseek(item.pfd.fileDescriptor, 0L, OsConstants.SEEK_END)
            Os.lseek(item.pfd.fileDescriptor, 0L, OsConstants.SEEK_SET)
            if (end >= 0L) end else null
        }.getOrNull()

        if (seekableSize != null) {
            return PreparedPart(hdrBytes, seekableSize) {
                Os.lseek(item.pfd.fileDescriptor, 0L, OsConstants.SEEK_SET)
                BufferedInputStream(FileInputStream(item.pfd.fileDescriptor), STREAM_BUF_SIZE)
            }
        }

        // Unseekable pipe / virtual provider FD: spool to cache temp file once for exact Content-Length
        val tmp = File.createTempFile("fileuc_inet_", ".part", cacheDir)
        tempFilesOut.add(tmp)
        var copied = 0L
        FileInputStream(item.pfd.fileDescriptor).use { input ->
            FileOutputStream(tmp).use { output ->
                val buf = ByteArray(STREAM_BUF_SIZE)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    output.write(buf, 0, n)
                    copied += n
                }
            }
        }
        return PreparedPart(hdrBytes, copied) {
            BufferedInputStream(FileInputStream(tmp), STREAM_BUF_SIZE)
        }
    }

    private fun readResponseText(conn: HttpURLConnection): String {
        val stream = runCatching { conn.inputStream }.getOrNull()
            ?: runCatching { conn.errorStream }.getOrNull()
            ?: return ""
        return runCatching { stream.bufferedReader(Charsets.UTF_8).use { it.readText() } }.getOrDefault("")
    }

    data class SharePortalInfo(
        val kind: String,
        val title: String,
        val sizeBytes: Long,
        val text: String,
        val isLink: Boolean,
        val downloadUrl: String,
        val notifyUrl: String
    )

    data class DownloadedShareResult(
        val fileName: String,
        val locationLabel: String,
        val savedTarget: String,
        val mimeType: String,
        val shareableUri: Uri?
    )

    private fun resolveSameOriginUrl(pathOrUrl: String, cleanBase: String): String? {
        val raw = pathOrUrl.trim()
        if (raw.isEmpty()) return null
        if (raw.startsWith("/") && !raw.startsWith("//")) return "$cleanBase$raw"
        val baseParsed = runCatching { URL(cleanBase) }.getOrNull() ?: return null
        val candParsed = runCatching { URL(raw) }.getOrNull() ?: return null
        val sameOrigin = candParsed.protocol.equals(baseParsed.protocol, ignoreCase = true) &&
            candParsed.host.equals(baseParsed.host, ignoreCase = true) &&
            candParsed.port == baseParsed.port
        return if (sameOrigin) raw else null
    }

    fun fetchShareInfo(
        infoUrl: String,
        baseUrl: String,
        fallbackNotifyUrl: String
    ): SharePortalInfo {
        val target = infoUrl.trim()
        return withInternetRetry(shouldRetry = isInternetUrl(target)) { forceDoH ->
            val conn = openConnection(target, forceDoH).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = 15_000
                instanceFollowRedirects = false
                useCaches = false
                setRequestProperty("User-Agent", "FileUC-Mobile/1.0")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Connection", "close")
            }
            try {
                val code = conn.responseCode
                val body = readResponseText(conn)
                if (code == 401 || code == 403 || code == 404) {
                    throw MobileCoreException.Auth("This Share QR session has expired.")
                }
                if (code !in 200..299) {
                    throw MobileCoreException.Http(code.toUShort(), cleanHttpError(code, body))
                }
                val obj = JSONObject(body)
                val kind = obj.optString("kind", "file")
                val cleanBase = baseUrl.trimEnd('/')
                val notifyPath = obj.optString("notify_path", "")
                val notifyUrl = resolveSameOriginUrl(notifyPath, cleanBase) ?: fallbackNotifyUrl
                if (kind == "text") {
                    SharePortalInfo(
                        kind = "text",
                        title = obj.optString("title", "Clipboard Text"),
                        sizeBytes = 0L,
                        text = obj.optString("text", ""),
                        isLink = obj.optBoolean("is_link", false),
                        downloadUrl = "",
                        notifyUrl = notifyUrl
                    )
                } else {
                    val dlPath = obj.optString("download_path", "")
                    val fullDl = resolveSameOriginUrl(dlPath, cleanBase)
                        ?: throw MobileCoreException.Security("Untrusted download path returned by Share portal.")
                    SharePortalInfo(
                        kind = "file",
                        title = obj.optString("name", "Shared File"),
                        sizeBytes = obj.optLong("size", 0L),
                        text = "",
                        isLink = false,
                        downloadUrl = fullDl,
                        notifyUrl = notifyUrl
                    )
                }
            } catch (e: MobileCoreException) {
                throw e
            } catch (e: IOException) {
                throw MobileCoreException.Network(e.message ?: "Connection failed")
            } finally {
                conn.disconnect()
            }
        }
    }

    fun postShareNotify(notifyUrl: String) {
        val target = notifyUrl.trim()
        if (target.isBlank()) return
        runCatching {
            withInternetRetry(shouldRetry = isInternetUrl(target), attempts = 3) { forceDoH ->
                val conn = openConnection(target, forceDoH).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = 10_000
                    useCaches = false
                    setFixedLengthStreamingMode(0)
                    setRequestProperty("User-Agent", "FileUC-Mobile/1.0")
                    setRequestProperty("Connection", "close")
                }
                try {
                    conn.outputStream.close()
                    val code = conn.responseCode
                    if (code !in 200..299 && code != 401 && code != 403 && code != 404) {
                        throw MobileCoreException.Http(code.toUShort(), cleanHttpError(code, ""))
                    }
                } catch (e: IOException) {
                    throw MobileCoreException.Network(e.message ?: "Notify failed")
                } finally {
                    conn.disconnect()
                }
            }
        }
    }

    fun downloadShareFile(
        context: Context,
        downloadUrl: String,
        rawFileName: String,
        notifyUrl: String,
        onProgress: (Int) -> Unit
    ): DownloadedShareResult {
        val targetUrl = downloadUrl.trim()
        val fileName = DownloadStorageHelper.sanitizeFileName(rawFileName)
        val conn = withInternetRetry(shouldRetry = isInternetUrl(targetUrl), attempts = 3) { forceDoH ->
            val c = openConnection(targetUrl, forceDoH).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                useCaches = false
                setRequestProperty("User-Agent", "FileUC-Mobile/1.0")
                setRequestProperty("Connection", "close")
            }
            try {
                val code = c.responseCode
                if (code == 401 || code == 403 || code == 404) {
                    c.disconnect()
                    throw MobileCoreException.Auth("This Share QR session has expired.")
                }
                if (code !in 200..299) {
                    val msg = readResponseText(c)
                    c.disconnect()
                    throw MobileCoreException.Http(code.toUShort(), cleanHttpError(code, msg))
                }
                c
            } catch (e: MobileCoreException) {
                c.disconnect()
                throw e
            } catch (e: IOException) {
                c.disconnect()
                throw MobileCoreException.Network(e.message ?: "Download interrupted")
            }
        }
        var pendingUri: Uri? = null
        var ownedPfd: ParcelFileDescriptor? = null
        try {
            val totalBytes = conn.contentLengthLong
            val target = DownloadStorageHelper.openDownloadTarget(context, fileName)
            pendingUri = target.uri
            ownedPfd = target.pfd

            ParcelFileDescriptor.AutoCloseOutputStream(target.pfd).use { out ->
                ownedPfd = null
                conn.inputStream.use { input ->
                    val buf = ByteArray(STREAM_BUF_SIZE)
                    var downloaded = 0L
                    var lastPct = -1
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        downloaded += n
                        if (totalBytes > 0L) {
                            val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 99)
                            if (pct >= lastPct + 2) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                    out.flush()
                    if (totalBytes > 0L && downloaded != totalBytes) {
                        throw IOException("Download truncated ($downloaded of $totalBytes bytes received)")
                    }
                }
            }
            DownloadStorageHelper.finalizeDownloadUri(context, target.uri, target.localFilePath, fileName)
            pendingUri = null
            onProgress(100)
            postShareNotify(notifyUrl)
            return DownloadedShareResult(
                fileName = fileName,
                locationLabel = target.locationLabel,
                savedTarget = target.localFilePath ?: target.uri.toString(),
                mimeType = DownloadStorageHelper.guessMimeType(fileName),
                shareableUri = DownloadStorageHelper.resolveShareableUri(context, target)
            )
        } catch (e: MobileCoreException) {
            ownedPfd?.let { runCatching { it.close() } }
            pendingUri?.let { DownloadStorageHelper.cleanupFailedDownloadUri(context, it) }
            throw e
        } catch (e: IOException) {
            ownedPfd?.let { runCatching { it.close() } }
            pendingUri?.let { DownloadStorageHelper.cleanupFailedDownloadUri(context, it) }
            throw MobileCoreException.Network(e.message ?: "Download interrupted")
        } finally {
            conn.disconnect()
        }
    }
}
