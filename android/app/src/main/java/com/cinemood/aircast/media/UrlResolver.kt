package com.cinemood.aircast.media

import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request as NpRequest
import org.schabi.newpipe.extractor.downloader.Response as NpResponse
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.stream.StreamInfo
import java.io.IOException
import java.util.Locale

sealed class ResolvedMedia {
    data class DirectVideo(
        val title: String,
        val url: String,
        val headers: Map<String, String> = emptyMap(),
        val sourceLabel: String = "URL"
    ) : ResolvedMedia()

    data class HlsStream(
        val title: String,
        val url: String,
        val headers: Map<String, String> = emptyMap(),
        val sourceLabel: String = "HLS"
    ) : ResolvedMedia()

    data class RemoteImage(
        val title: String,
        val jpegBytes: ByteArray
    ) : ResolvedMedia()
}

private class OkHttpNewPipeDownloader(private val client: OkHttpClient) : Downloader() {
    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; rv:128.0) Gecko/20100101 Firefox/128.0"
    }

    @Throws(IOException::class, ReCaptchaException::class)
    override fun execute(request: NpRequest): NpResponse {
        val builder = okhttp3.Request.Builder()
            .url(request.url())
            .header("User-Agent", USER_AGENT)

        for ((key, values) in request.headers()) {
            builder.removeHeader(key)
            for (v in values) {
                builder.addHeader(key, v)
            }
        }

        val dataToSend = request.dataToSend()
        val reqBody = dataToSend?.toRequestBody("application/octet-stream".toMediaTypeOrNull())
        when (request.httpMethod().uppercase(Locale.US)) {
            "GET" -> builder.get()
            "HEAD" -> builder.head()
            "POST" -> builder.post(reqBody ?: ByteArray(0).toRequestBody(null))
            else -> builder.method(request.httpMethod(), reqBody)
        }

        client.newCall(builder.build()).execute().use { resp ->
            if (resp.code == 429) {
                throw ReCaptchaException("reCaptcha Challenge requested", request.url())
            }
            val bodyStr = resp.body?.string() ?: ""
            return NpResponse(
                resp.code,
                resp.message,
                resp.headers.toMultimap(),
                bodyStr,
                resp.request.url.toString()
            )
        }
    }
}

object UrlResolver {

    @Volatile
    private var initialized = false

    private val URL_REGEX = Regex("""https?://[^\s<>"']+""")

    @Synchronized
    private fun ensureNewPipeInit(client: OkHttpClient) {
        if (!initialized) {
            NewPipe.init(OkHttpNewPipeDownloader(client))
            initialized = true
        }
    }

    fun extractFirstUrl(rawInput: String): String? {
        val trimmed = rawInput.trim()
        val found = URL_REGEX.find(trimmed)?.value ?: return null
        return found.trimEnd('.', ',', ';', ')', ']')
    }

    fun resolve(
        rawInput: String,
        okHttp: OkHttpClient,
        onLog: (String) -> Unit = {}
    ): ResolvedMedia {
        val url = extractFirstUrl(rawInput)
            ?: throw IOException("Не найдена ссылка http:// или https://")

        val pathLower = url.substringBefore('?').substringBefore('#').lowercase(Locale.US)
        val fileName = pathLower.substringAfterLast('/').ifBlank { "Stream" }

        // 1. Direct image URL
        if (pathLower.endsWith(".jpg") || pathLower.endsWith(".jpeg") ||
            pathLower.endsWith(".png") || pathLower.endsWith(".webp")
        ) {
            onLog("Downloading image: $url")
            return fetchRemoteImage(url, fileName, okHttp)
        }

        // 2. Direct HLS playlist
        if (pathLower.endsWith(".m3u8")) {
            onLog("Direct HLS playlist detected")
            return ResolvedMedia.HlsStream(title = fileName, url = url, sourceLabel = "HLS")
        }

        // 3. Direct MP4 / video file
        if (pathLower.endsWith(".mp4") || pathLower.endsWith(".m4v") ||
            pathLower.endsWith(".mov") || pathLower.endsWith(".mkv") || pathLower.endsWith(".webm")
        ) {
            onLog("Direct video URL detected")
            return ResolvedMedia.DirectVideo(title = fileName, url = url, sourceLabel = "URL")
        }

        // 4. Try NewPipeExtractor (YouTube, PeerTube, SoundCloud, etc.)
        try {
            ensureNewPipeInit(okHttp)
            val service = NewPipe.getServiceByUrl(url)
            if (service != null) {
                onLog("Extracting via ${service.serviceInfo.name}...")
                val info = StreamInfo.getInfo(service, url)
                val title = info.name.ifBlank { "Online Video" }

                // Prefer muxed H.264 MP4 up to 720p (ideal for Allwinner A33 / 480p cube)
                val muxed = info.videoStreams.orEmpty()
                    .filter { !it.content.isNullOrBlank() }

                val mp4Streams = muxed.filter {
                    val fmt = it.format?.mimeType?.lowercase(Locale.US) ?: ""
                    fmt.contains("mp4")
                }

                val candidates = mp4Streams.ifEmpty { muxed }
                val chosen = candidates
                    .sortedWith(
                        compareBy<org.schabi.newpipe.extractor.stream.VideoStream>(
                            { parseHeight(it.resolution) > 720 }, // prefer <= 720p
                            { kotlin.math.abs(parseHeight(it.resolution) - 480) } // closest to 480p
                        )
                    )
                    .firstOrNull()

                if (chosen != null) {
                    onLog("Selected ${service.serviceInfo.name} stream: ${chosen.resolution} (${chosen.format?.name})")
                    return ResolvedMedia.DirectVideo(
                        title = title,
                        url = chosen.content,
                        sourceLabel = service.serviceInfo.name
                    )
                }

                val hlsUrl = info.hlsUrl
                if (!hlsUrl.isNullOrBlank()) {
                    onLog("Selected ${service.serviceInfo.name} HLS stream")
                    return ResolvedMedia.HlsStream(
                        title = title,
                        url = hlsUrl,
                        sourceLabel = "${service.serviceInfo.name} HLS"
                    )
                }
            }
        } catch (e: Exception) {
            onLog("Extractor note: ${e.message}")
            if (url.contains("youtube.com", true) || url.contains("youtu.be", true)) {
                throw IOException("Не удалось извлечь поток YouTube: ${e.message}", e)
            }
        }

        // 5. Fallback: inspect Content-Type via HEAD
        try {
            val req = okhttp3.Request.Builder().url(url).head().build()
            okHttp.newCall(req).execute().use { resp ->
                val ctype = resp.header("Content-Type")?.lowercase(Locale.US) ?: ""
                if (ctype.startsWith("image/")) {
                    return fetchRemoteImage(url, fileName, okHttp)
                }
                if (ctype.contains("mpegurl") || ctype.contains("m3u8")) {
                    return ResolvedMedia.HlsStream(title = fileName, url = url, sourceLabel = "HLS")
                }
                if (ctype.contains("text/html")) {
                    throw IOException("Это веб-страница (HTML). Нажмите кнопку «Веб-браузер» — он откроет сайт и сам перехватит видеопоток!")
                }
            }
        } catch (e: IOException) {
            if (e.message?.contains("веб-страница", ignoreCase = true) == true) throw e
        } catch (_: Exception) {
        }

        return ResolvedMedia.DirectVideo(title = fileName, url = url, sourceLabel = "URL")
    }

    private fun fetchRemoteImage(url: String, title: String, okHttp: OkHttpClient): ResolvedMedia.RemoteImage {
        val req = okhttp3.Request.Builder().url(url).build()
        okHttp.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("Image HTTP ${resp.code}")
            val raw = resp.body?.bytes() ?: throw IOException("Empty image response")
            return ResolvedMedia.RemoteImage(title = title, jpegBytes = PhotoHelper.bytesToJpeg(raw))
        }
    }

    private fun parseHeight(resolution: String?): Int {
        if (resolution.isNullOrBlank()) return 360
        return Regex("(\\d+)").find(resolution)?.groupValues?.get(1)?.toIntOrNull() ?: 360
    }
}
