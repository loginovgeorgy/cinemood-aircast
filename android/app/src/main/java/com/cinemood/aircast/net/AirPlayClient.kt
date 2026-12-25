package com.cinemood.aircast.net

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import java.util.UUID

data class PlaybackInfo(
    val statusCode: Int,
    val position: Double?,
    val duration: Double?,
    val rate: Double?
)

data class HttpResponse(
    val statusCode: Int,
    val headers: Map<String, String>,
    val body: ByteArray
)

/**
 * Persistent HTTP/1.1 keep-alive client for CINEMOOD AirReceiver (legacy AirPlay on TCP 7000).
 * Thread-safe: all requests are serialized on this session socket so 1s keep-alive polling
 * never races with user Pause / Seek / Stop / Photo actions.
 */
class AirPlayClient(
    val cubeIp: String,
    val port: Int = CubeDiscovery.AIRPLAY_PORT
) {
    private val sessionId: String = UUID.randomUUID().toString().uppercase(Locale.US)
    private var socket: Socket? = null
    private var input: BufferedInputStream? = null
    private var output: OutputStream? = null

    companion object {
        private const val UA = "AirPlay/211.3"
        private val RE_POS = Regex("<key>position</key>\\s*<(?:real|integer)>([\\d.]+)</(?:real|integer)>")
        private val RE_DUR = Regex("<key>duration</key>\\s*<(?:real|integer)>([\\d.]+)</(?:real|integer)>")
        private val RE_RATE = Regex("<key>rate</key>\\s*<(?:real|integer)>([\\d.]+)</(?:real|integer)>")
        private val RE_SCRUB_DUR = Regex("duration:\\s*([\\d.]+)")
        private val RE_SCRUB_POS = Regex("position:\\s*([\\d.]+)")
    }

    @Synchronized
    private fun ensureConnected() {
        val s = socket
        if (s != null && s.isConnected && !s.isClosed) return
        closeSocketQuietly()
        val ns = Socket()
        ns.tcpNoDelay = true
        ns.soTimeout = 10_000
        ns.connect(InetSocketAddress(cubeIp, port), 5_000)
        socket = ns
        input = BufferedInputStream(ns.getInputStream())
        output = ns.getOutputStream()
    }

    @Synchronized
    private fun closeSocketQuietly() {
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
        input = null
        output = null
    }

    @Synchronized
    fun request(
        method: String,
        path: String,
        body: ByteArray? = null,
        contentType: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        retryOnEof: Boolean = true
    ): HttpResponse {
        try {
            return executeOnce(method, path, body, contentType, extraHeaders)
        } catch (ex: IOException) {
            closeSocketQuietly()
            if (retryOnEof) {
                return executeOnce(method, path, body, contentType, extraHeaders)
            }
            throw ex
        }
    }

    private fun executeOnce(
        method: String,
        path: String,
        body: ByteArray?,
        contentType: String?,
        extraHeaders: Map<String, String>
    ): HttpResponse {
        ensureConnected()
        val out = output ?: throw IOException("Socket not connected")
        val inp = input ?: throw IOException("Socket input unavailable")

        val sb = StringBuilder()
        sb.append("$method $path HTTP/1.1\r\n")
        sb.append("Host: $cubeIp:$port\r\n")
        sb.append("User-Agent: $UA\r\n")
        sb.append("X-Apple-Session-ID: $sessionId\r\n")
        sb.append("Connection: keep-alive\r\n")
        if (contentType != null) {
            sb.append("Content-Type: $contentType\r\n")
        }
        for ((k, v) in extraHeaders) {
            sb.append("$k: $v\r\n")
        }
        val bodyLen = body?.size ?: 0
        sb.append("Content-Length: $bodyLen\r\n")
        sb.append("\r\n")

        out.write(sb.toString().toByteArray(Charsets.US_ASCII))
        if (body != null && body.isNotEmpty()) {
            out.write(body)
        }
        out.flush()

        val statusLine = readLineAscii(inp) ?: throw IOException("EOF reading HTTP status from cube")
        val parts = statusLine.split(" ")
        val statusCode = parts.getOrNull(1)?.toIntOrNull()
            ?: throw IOException("Malformed HTTP status line: $statusLine")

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

        val respBody = when {
            headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true -> {
                readChunked(inp)
            }
            headers["content-length"] != null -> {
                val len = headers["content-length"]?.toIntOrNull() ?: 0
                if (len > 0) readExact(inp, len) else ByteArray(0)
            }
            else -> ByteArray(0)
        }

        if (headers["connection"]?.equals("close", ignoreCase = true) == true) {
            closeSocketQuietly()
        }

        return HttpResponse(statusCode, headers, respBody)
    }

    private fun readLineAscii(inp: BufferedInputStream): String? {
        val baos = ByteArrayOutputStream()
        var sawAny = false
        while (true) {
            val b = inp.read()
            if (b == -1) {
                return if (sawAny) baos.toString("ISO-8859-1").trimEnd('\r') else null
            }
            sawAny = true
            if (b == '\n'.code) {
                return baos.toString("ISO-8859-1").trimEnd('\r')
            }
            baos.write(b)
        }
    }

    private fun readExact(inp: BufferedInputStream, length: Int): ByteArray {
        val buf = ByteArray(length)
        var off = 0
        while (off < length) {
            val n = inp.read(buf, off, length - off)
            if (n < 0) throw IOException("Unexpected EOF after $off/$length bytes")
            off += n
        }
        return buf
    }

    private fun readChunked(inp: BufferedInputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readLineAscii(inp) ?: break
            val chunkSize = sizeLine.substringBefore(';').trim().toIntOrNull(16) ?: break
            if (chunkSize == 0) {
                // consume trailing CRLF / trailers
                while (true) {
                    val trailer = readLineAscii(inp) ?: break
                    if (trailer.isEmpty()) break
                }
                break
            }
            out.write(readExact(inp, chunkSize))
            readLineAscii(inp) // consume CRLF after chunk
        }
        return out.toByteArray()
    }

    fun play(mediaUrl: String, startPosition: Double = 0.0): Int {
        val body = String.format(
            Locale.US,
            "Content-Location: %s\r\nStart-Position: %.6f\r\n",
            mediaUrl,
            startPosition
        ).toByteArray(Charsets.UTF_8)
        return request("POST", "/play", body, "text/parameters").statusCode
    }

    fun rate(value: Double): Int {
        val path = String.format(Locale.US, "/rate?value=%.6f", value)
        return request("POST", path).statusCode
    }

    fun scrub(positionSeconds: Double): Int {
        val path = String.format(Locale.US, "/scrub?position=%.6f", positionSeconds.coerceAtLeast(0.0))
        return request("POST", path).statusCode
    }

    fun setVolume(level01: Float): Int {
        val v = level01.coerceIn(0f, 1f)
        val path = String.format(Locale.US, "/volume?value=%.4f&volume=%.4f", v, v)
        return request("POST", path).statusCode
    }

    fun playbackInfo(): PlaybackInfo {
        val resp = request("GET", "/playback-info")
        val text = String(resp.body, Charsets.UTF_8)
        var pos = RE_POS.find(text)?.groupValues?.get(1)?.toDoubleOrNull()
        var dur = RE_DUR.find(text)?.groupValues?.get(1)?.toDoubleOrNull()
        val rate = RE_RATE.find(text)?.groupValues?.get(1)?.toDoubleOrNull()

        // Fallback to /scrub if /playback-info plist was empty
        if (pos == null && dur == null) {
            try {
                val scrubResp = request("GET", "/scrub")
                val scrubTxt = String(scrubResp.body, Charsets.UTF_8)
                pos = RE_SCRUB_POS.find(scrubTxt)?.groupValues?.get(1)?.toDoubleOrNull()
                dur = RE_SCRUB_DUR.find(scrubTxt)?.groupValues?.get(1)?.toDoubleOrNull()
            } catch (_: Exception) {
            }
        }
        return PlaybackInfo(resp.statusCode, pos, dur, rate)
    }

    fun sendPhoto(jpegBytes: ByteArray, transition: String = "None"): Int {
        val assetKey = UUID.randomUUID().toString().uppercase(Locale.US)
        val resp = request(
            method = "PUT",
            path = "/photo",
            body = jpegBytes,
            contentType = "image/jpeg",
            extraHeaders = mapOf(
                "X-Apple-AssetKey" to assetKey,
                "X-Apple-Transition" to transition
            )
        )
        return resp.statusCode
    }

    fun stop() {
        try {
            request("POST", "/stop", retryOnEof = false)
        } catch (_: Exception) {
        }
        closeSocketQuietly()
    }
}
