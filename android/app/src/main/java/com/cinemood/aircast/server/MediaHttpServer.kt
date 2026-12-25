package com.cinemood.aircast.server

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Lightweight multithreaded HTTP/1.1 server with full HTTP 206 Range support for:
 *  1) Local Android content:// URIs (zero-copy via FileChannel when seekable)
 *  2) Remote HTTP/HTTPS video proxy (bridges TLS 1.3 / modern certs to Android 6.0.1 cube)
 *  3) Remote HLS (.m3u8) playlist & segment proxy (rewrites all HTTPS/relative URLs to LAN HTTP)
 */
class MediaHttpServer(
    private val context: Context,
    private val preferredPort: Int = 8900,
    private val onLog: (String) -> Unit = {}
) {
    private sealed class Source {
        data class LocalUri(val uri: Uri, val mimeType: String, val fileName: String) : Source()
        data class LocalFile(val file: File, val mimeType: String, val fileName: String) : Source()
        data class RemoteProxy(
            val url: String,
            val headers: Map<String, String>,
            val defaultMime: String
        ) : Source()

        data class HlsProxy(
            val manifestUrl: String,
            val headers: Map<String, String>
        ) : Source()
    }

    private val sources = ConcurrentHashMap<String, Source>()
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val pool: ExecutorService = Executors.newCachedThreadPool()

    val okHttp: OkHttpClient = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    @Volatile
    var listeningPort: Int = preferredPort
        private set

    @Volatile
    private var running = false

    fun start() {
        if (running) return
        val ss = try {
            ServerSocket(preferredPort).apply { reuseAddress = true }
        } catch (_: IOException) {
            ServerSocket(0).apply { reuseAddress = true }
        }
        serverSocket = ss
        listeningPort = ss.localPort
        running = true
        onLog("HTTP server started on port $listeningPort")

        acceptThread = Thread({
            while (running) {
                try {
                    val client = ss.accept()
                    pool.execute { handleClient(client) }
                } catch (_: IOException) {
                    if (running) {
                        // brief error on accept
                    }
                }
            }
        }, "AirCast-HttpAccept").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        sources.clear()
        cleanupCache()
    }

    private fun cleanupCache() {
        try {
            val dir = File(context.cacheDir, "aircast_stream")
            if (dir.exists()) dir.deleteRecursively()
        } catch (_: Exception) {
        }
    }

    fun registerLocalVideo(phoneIp: String, uri: Uri): Pair<String, String> {
        val cr = context.contentResolver
        val fileName = queryDisplayName(uri) ?: "video.mp4"
        val mime = cr.getType(uri) ?: guessMime(fileName)
        val token = UUID.randomUUID().toString().substring(0, 8)

        // Verify seekability; if provider returns unknown length (e.g. virtual cloud file), cache locally
        val isSeekable = try {
            cr.openAssetFileDescriptor(uri, "r")?.use { it.length >= 0 } ?: false
        } catch (_: Exception) {
            false
        }

        if (isSeekable) {
            sources[token] = Source.LocalUri(uri, mime, fileName)
        } else {
            onLog("Caching non-seekable stream: $fileName")
            val dir = File(context.cacheDir, "aircast_stream").apply { mkdirs() }
            val outFile = File(dir, "$token.mp4")
            cr.openInputStream(uri)?.use { inp ->
                FileOutputStream(outFile).use { out -> inp.copyTo(out, 65536) }
            } ?: throw IOException("Cannot open input stream for $uri")
            sources[token] = Source.LocalFile(outFile, mime, fileName)
        }

        val encodedName = URLEncoder.encode(fileName, "UTF-8").replace("+", "%20")
        val url = "http://$phoneIp:$listeningPort/local/$token/$encodedName"
        return url to fileName
    }

    fun registerLocalFile(phoneIp: String, file: File, displayName: String = file.name): String {
        val token = UUID.randomUUID().toString().substring(0, 8)
        sources[token] = Source.LocalFile(file, guessMime(displayName), displayName)
        val encodedName = URLEncoder.encode(displayName, "UTF-8").replace("+", "%20")
        return "http://$phoneIp:$listeningPort/local/$token/$encodedName"
    }

    fun registerRemoteProxy(
        phoneIp: String,
        remoteUrl: String,
        headers: Map<String, String> = emptyMap(),
        defaultMime: String = "video/mp4"
    ): String {
        val token = UUID.randomUUID().toString().substring(0, 8)
        sources[token] = Source.RemoteProxy(remoteUrl, headers, defaultMime)
        return "http://$phoneIp:$listeningPort/proxy/$token/video.mp4"
    }

    fun registerHlsProxy(
        phoneIp: String,
        manifestUrl: String,
        headers: Map<String, String> = emptyMap()
    ): String {
        val token = UUID.randomUUID().toString().substring(0, 8)
        sources[token] = Source.HlsProxy(manifestUrl, headers)
        return "http://$phoneIp:$listeningPort/hls/$token/playlist.m3u8"
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 30_000
            socket.tcpNoDelay = true
            try {
                socket.sendBufferSize = 262_144
            } catch (_: Exception) {
            }
            val inp = BufferedInputStream(socket.getInputStream())
            val out = socket.getOutputStream()

            val requestLine = readLineAscii(inp) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase(Locale.US)
            val rawTarget = parts[1]

            val headers = LinkedHashMap<String, String>()
            while (true) {
                val line = readLineAscii(inp) ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) {
                    headers[line.substring(0, idx).trim().lowercase(Locale.US)] =
                        line.substring(idx + 1).trim()
                }
            }

            if (method != "GET" && method != "HEAD") {
                sendSimpleError(out, 405, "Method Not Allowed")
                return
            }

            val headOnly = (method == "HEAD")
            val pathOnly = rawTarget.substringBefore('?')
            val query = rawTarget.substringAfter('?', "")
            val segments = pathOnly.trimStart('/').split('/')

            when (segments.getOrNull(0)) {
                "local" -> {
                    val token = segments.getOrNull(1) ?: return sendSimpleError(out, 404, "Not Found")
                    val src = sources[token] ?: return sendSimpleError(out, 404, "Not Found")
                    when (src) {
                        is Source.LocalUri -> serveLocalUri(src, headers["range"], headOnly, out)
                        is Source.LocalFile -> serveLocalFile(src, headers["range"], headOnly, out)
                        else -> sendSimpleError(out, 404, "Not Found")
                    }
                }
                "proxy" -> {
                    val token = segments.getOrNull(1) ?: return sendSimpleError(out, 404, "Not Found")
                    val src = sources[token] as? Source.RemoteProxy
                        ?: return sendSimpleError(out, 404, "Not Found")
                    serveRemoteProxy(src.url, src.headers, src.defaultMime, headers["range"], headOnly, out)
                }
                "hls" -> {
                    val token = segments.getOrNull(1) ?: return sendSimpleError(out, 404, "Not Found")
                    val src = sources[token] as? Source.HlsProxy
                        ?: return sendSimpleError(out, 404, "Not Found")
                    val hostHeader = headers["host"] ?: "127.0.0.1:$listeningPort"
                    serveHlsPlaylist(token, src.manifestUrl, src.headers, hostHeader, headOnly, out)
                }
                "hls-sub" -> {
                    val token = segments.getOrNull(1) ?: return sendSimpleError(out, 404, "Not Found")
                    val src = sources[token] as? Source.HlsProxy
                        ?: return sendSimpleError(out, 404, "Not Found")
                    val targetUrl = decodeQueryParam(query, "u")
                        ?: return sendSimpleError(out, 400, "Bad Request")
                    val hostHeader = headers["host"] ?: "127.0.0.1:$listeningPort"
                    serveHlsPlaylist(token, targetUrl, src.headers, hostHeader, headOnly, out)
                }
                "hls-seg" -> {
                    val token = segments.getOrNull(1) ?: return sendSimpleError(out, 404, "Not Found")
                    val src = sources[token] as? Source.HlsProxy
                        ?: return sendSimpleError(out, 404, "Not Found")
                    val targetUrl = decodeQueryParam(query, "u")
                        ?: return sendSimpleError(out, 400, "Bad Request")
                    serveRemoteProxy(
                        targetUrl,
                        src.headers,
                        "video/MP2T",
                        headers["range"],
                        headOnly,
                        out
                    )
                }
                else -> sendSimpleError(out, 404, "Not Found")
            }
        } catch (_: IOException) {
            // Client disconnected / seeked (normal for AirReceiver)
        } catch (e: Exception) {
            onLog("HTTP error: ${e.message}")
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun serveLocalUri(
        src: Source.LocalUri,
        rangeHeader: String?,
        headOnly: Boolean,
        out: OutputStream
    ) {
        val afd = context.contentResolver.openAssetFileDescriptor(src.uri, "r")
            ?: return sendSimpleError(out, 404, "Cannot open file")
        afd.use {
            val totalSize = it.length
            if (totalSize <= 0) {
                sendSimpleError(out, 500, "Unknown file size")
                return
            }
            val (start, end, partial) = parseRange(rangeHeader, totalSize)
            val contentLength = end - start + 1

            writeStreamHeaders(out, partial, start, end, totalSize, contentLength, src.mimeType)
            if (headOnly) return

            FileInputStream(it.fileDescriptor).use { fis ->
                val baseOffset = it.startOffset
                fis.channel.position(baseOffset + start)
                streamBytes(fis, out, contentLength)
            }
        }
    }

    private fun serveLocalFile(
        src: Source.LocalFile,
        rangeHeader: String?,
        headOnly: Boolean,
        out: OutputStream
    ) {
        if (!src.file.isFile) return sendSimpleError(out, 404, "Not Found")
        val totalSize = src.file.length()
        val (start, end, partial) = parseRange(rangeHeader, totalSize)
        val contentLength = end - start + 1

        writeStreamHeaders(out, partial, start, end, totalSize, contentLength, src.mimeType)
        if (headOnly) return

        FileInputStream(src.file).use { fis ->
            fis.channel.position(start)
            streamBytes(fis, out, contentLength)
        }
    }

    private fun serveRemoteProxy(
        remoteUrl: String,
        customHeaders: Map<String, String>,
        defaultMime: String,
        rangeHeader: String?,
        headOnly: Boolean,
        out: OutputStream
    ) {
        val reqBuilder = Request.Builder()
            .url(remoteUrl)
            .header(
                "User-Agent",
                customHeaders["User-Agent"]
                    ?: "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
            )
        for ((k, v) in customHeaders) {
            reqBuilder.header(k, v)
        }
        if (rangeHeader != null) {
            reqBuilder.header("Range", rangeHeader)
        }
        if (headOnly) {
            reqBuilder.head()
        }

        okHttp.newCall(reqBuilder.build()).execute().use { resp ->
            val statusCode = resp.code
            val statusMsg = resp.message.ifBlank { if (statusCode == 206) "Partial Content" else "OK" }
            val ctype = resp.header("Content-Type") ?: defaultMime
            val contentLength = resp.header("Content-Length")
            val contentRange = resp.header("Content-Range")
            val acceptRanges = resp.header("Accept-Ranges") ?: "bytes"

            val sb = StringBuilder()
            sb.append("HTTP/1.1 $statusCode $statusMsg\r\n")
            sb.append("Content-Type: $ctype\r\n")
            sb.append("Accept-Ranges: $acceptRanges\r\n")
            if (contentRange != null) sb.append("Content-Range: $contentRange\r\n")
            if (contentLength != null) sb.append("Content-Length: $contentLength\r\n")
            sb.append("Connection: close\r\n\r\n")
            out.write(sb.toString().toByteArray(Charsets.US_ASCII))
            out.flush()

            if (headOnly) return
            val bodyStream = resp.body?.byteStream() ?: return
            val buf = ByteArray(65536)
            while (true) {
                val n = bodyStream.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
            }
            out.flush()
        }
    }

    private fun serveHlsPlaylist(
        token: String,
        playlistUrl: String,
        customHeaders: Map<String, String>,
        hostHeader: String,
        headOnly: Boolean,
        out: OutputStream
    ) {
        val reqBuilder = Request.Builder().url(playlistUrl)
        for ((k, v) in customHeaders) reqBuilder.header(k, v)

        okHttp.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                sendSimpleError(out, resp.code, "Upstream HLS error")
                return
            }
            val finalUrl = resp.request.url.toString()
            val raw = resp.body?.string() ?: ""
            val rewritten = rewriteHlsManifest(raw, finalUrl, hostHeader, token)
            val bytes = rewritten.toByteArray(Charsets.UTF_8)

            val sb = StringBuilder()
            sb.append("HTTP/1.1 200 OK\r\n")
            sb.append("Content-Type: application/vnd.apple.mpegurl\r\n")
            sb.append("Content-Length: ${bytes.size}\r\n")
            sb.append("Connection: close\r\n\r\n")
            out.write(sb.toString().toByteArray(Charsets.US_ASCII))
            if (!headOnly) {
                out.write(bytes)
            }
            out.flush()
        }
    }

    private fun rewriteHlsManifest(
        manifest: String,
        baseUrl: String,
        hostHeader: String,
        token: String
    ): String {
        val baseUri = URI(baseUrl)
        val uriAttrRegex = Regex("""URI="([^"]+)"""")
        val out = StringBuilder()
        var nextLineIsVariant = false

        for (rawLine in manifest.lineSequence()) {
            val line = rawLine.trimEnd('\r')
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                out.append("\n")
                continue
            }

            if (trimmed.startsWith("#")) {
                if (trimmed.startsWith("#EXT-X-STREAM-INF")) {
                    nextLineIsVariant = true
                }
                val rewrittenTag = uriAttrRegex.replace(line) { m ->
                    val resolved = resolveUrl(baseUri, m.groupValues[1])
                    val isPlaylist = resolved.contains(".m3u8", ignoreCase = true)
                    val endpoint = if (isPlaylist) "hls-sub" else "hls-seg"
                    val enc = encodeBase64Url(resolved)
                    """URI="http://$hostHeader/$endpoint/$token?u=$enc""""
                }
                out.append(rewrittenTag).append("\n")
            } else {
                val resolved = resolveUrl(baseUri, trimmed)
                val isPlaylist = nextLineIsVariant || resolved.contains(".m3u8", ignoreCase = true)
                nextLineIsVariant = false
                val endpoint = if (isPlaylist) "hls-sub" else "hls-seg"
                val enc = encodeBase64Url(resolved)
                out.append("http://$hostHeader/$endpoint/$token?u=$enc\n")
            }
        }
        return out.toString()
    }

    private fun resolveUrl(base: URI, ref: String): String {
        return try {
            base.resolve(ref).toString()
        } catch (_: Exception) {
            ref
        }
    }

    private fun encodeBase64Url(value: String): String =
        Base64.encodeToString(value.toByteArray(Charsets.UTF_8), Base64.URL_SAFE or Base64.NO_WRAP)

    private fun decodeQueryParam(query: String, key: String): String? {
        for (pair in query.split('&')) {
            val idx = pair.indexOf('=')
            if (idx > 0 && pair.substring(0, idx) == key) {
                val raw = pair.substring(idx + 1)
                return try {
                    String(Base64.decode(raw, Base64.URL_SAFE), Charsets.UTF_8)
                } catch (_: Exception) {
                    null
                }
            }
        }
        return null
    }

    private fun parseRange(rangeHeader: String?, size: Long): Triple<Long, Long, Boolean> {
        if (rangeHeader.isNullOrBlank()) return Triple(0L, size - 1, false)
        val match = Regex("bytes=(\\d*)-(\\d*)").find(rangeHeader.trim())
            ?: return Triple(0L, size - 1, false)
        val sStr = match.groupValues[1]
        val eStr = match.groupValues[2]
        var start: Long
        var end: Long
        if (sStr.isEmpty() && eStr.isNotEmpty()) {
            val suffix = eStr.toLongOrNull() ?: 0L
            start = (size - suffix).coerceAtLeast(0L)
            end = size - 1
        } else {
            start = sStr.toLongOrNull() ?: 0L
            end = eStr.toLongOrNull() ?: (size - 1)
        }
        start = start.coerceIn(0L, size - 1)
        end = end.coerceIn(start, size - 1)
        return Triple(start, end, true)
    }

    private fun writeStreamHeaders(
        out: OutputStream,
        partial: Boolean,
        start: Long,
        end: Long,
        totalSize: Long,
        contentLength: Long,
        mimeType: String
    ) {
        val sb = StringBuilder()
        sb.append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
        if (partial) {
            sb.append("Content-Range: bytes $start-$end/$totalSize\r\n")
        }
        sb.append("Content-Type: $mimeType\r\n")
        sb.append("Accept-Ranges: bytes\r\n")
        sb.append("Content-Length: $contentLength\r\n")
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.US_ASCII))
        out.flush()
    }

    private fun streamBytes(inp: FileInputStream, out: OutputStream, count: Long) {
        val buf = ByteArray(131_072)
        var remaining = count
        while (remaining > 0) {
            val toRead = minOf(buf.size.toLong(), remaining).toInt()
            val n = inp.read(buf, 0, toRead)
            if (n < 0) break
            out.write(buf, 0, n)
            remaining -= n
        }
        out.flush()
    }

    private fun sendSimpleError(out: OutputStream, code: Int, message: String) {
        val resp = "HTTP/1.1 $code $message\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        out.write(resp.toByteArray(Charsets.US_ASCII))
        out.flush()
    }

    private fun readLineAscii(inp: BufferedInputStream): String? {
        val baos = ByteArrayOutputStream()
        var sawAny = false
        while (true) {
            val b = inp.read()
            if (b == -1) return if (sawAny) baos.toString("ISO-8859-1").trimEnd('\r') else null
            sawAny = true
            if (b == '\n'.code) return baos.toString("ISO-8859-1").trimEnd('\r')
            baos.write(b)
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Exception) {
            uri.lastPathSegment
        }
    }

    private fun guessMime(fileName: String): String {
        val lower = fileName.lowercase(Locale.US)
        return when {
            lower.endsWith(".mp4") || lower.endsWith(".m4v") -> "video/mp4"
            lower.endsWith(".mkv") -> "video/x-matroska"
            lower.endsWith(".webm") -> "video/webm"
            lower.endsWith(".mov") -> "video/quicktime"
            lower.endsWith(".m3u8") -> "application/vnd.apple.mpegurl"
            else -> "video/mp4"
        }
    }
}
