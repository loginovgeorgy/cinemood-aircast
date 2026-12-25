package com.cinemood.aircast.media

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URI
import java.util.Locale

/**
 * Resilient offline video downloader for poor / flaky mobile connections:
 *  - Direct MP4/YouTube streams: supports automatic HTTP Range resume on connection drops.
 *  - HLS (.m3u8) streams: downloads all media segments with per-segment retries, then
 *    remuxes/transcodes via Media3 Transformer into a single cube-ready 480p MP4.
 */
object OfflineDownloader {

    private const val MAX_RETRIES = 6

    suspend fun downloadToLibrary(
        context: Context,
        url: String,
        title: String,
        isHls: Boolean,
        headers: Map<String, String>,
        okHttp: OkHttpClient,
        rotationClockwiseDeg: Int = 0,
        optimizeAfter: Boolean = true,
        onStatus: (String) -> Unit,
        onLog: (String) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val libDir = VideoOptimizer.getLibraryDir(context)
        VideoOptimizer.ensureDiskSpace(libDir)

        val safeTitle = VideoOptimizer.sanitizeFileName(title, "offline_video")
        if (isHls) {
            downloadHlsAsMp4(
                context = context,
                manifestUrl = url,
                safeTitle = safeTitle,
                headers = headers,
                okHttp = okHttp,
                rotationClockwiseDeg = rotationClockwiseDeg,
                onStatus = onStatus,
                onLog = onLog
            )
        } else {
            val rawTmp = File(libDir, "${safeTitle}_dl.tmp.mp4")
            downloadResumableMp4(
                url = url,
                destFile = rawTmp,
                headers = headers,
                okHttp = okHttp,
                onStatus = onStatus,
                onLog = onLog
            )

            val rawUri = Uri.fromFile(rawTmp)
            val probe = VideoOptimizer.probe(context, rawUri)
            val mustTranscode = rotationClockwiseDeg != 0 || (optimizeAfter && probe.needsOptimization)

            if (mustTranscode) {
                onLog("Скачано (${rawTmp.length() / (1024 * 1024)} МБ), оптимизируем в 480p…")
                try {
                    val out = VideoOptimizer.optimizeTo480p(
                        context = context,
                        inputUri = rawUri,
                        rotationClockwiseDeg = rotationClockwiseDeg,
                        saveToLibraryName = safeTitle,
                        onProgress = { pct -> onStatus("Оптимизация 480p: $pct%") },
                        onLog = onLog
                    )
                    rawTmp.delete()
                    out
                } catch (e: Exception) {
                    onLog("Оптимизация не удалась (${e.message}), сохраняю оригинал")
                    val finalRaw = File(libDir, "${safeTitle}.mp4")
                    if (finalRaw.exists()) finalRaw.delete()
                    rawTmp.renameTo(finalRaw)
                    finalRaw
                }
            } else {
                val finalRaw = File(libDir, "${safeTitle}.mp4")
                if (finalRaw.exists()) finalRaw.delete()
                rawTmp.renameTo(finalRaw)
                onLog("Сохранено офлайн: ${finalRaw.name} (${finalRaw.length() / (1024 * 1024)} МБ)")
                finalRaw
            }
        }
    }

    private suspend fun downloadResumableMp4(
        url: String,
        destFile: File,
        headers: Map<String, String>,
        okHttp: OkHttpClient,
        onStatus: (String) -> Unit,
        onLog: (String) -> Unit
    ) {
        if (destFile.exists()) destFile.delete()
        var downloaded = 0L
        var totalSize = -1L
        var attempt = 0

        while (true) {
            currentCoroutineContext().ensureActive()
            try {
                val reqBuilder = Request.Builder()
                    .url(url)
                    .header(
                        "User-Agent",
                        headers["User-Agent"]
                            ?: "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
                    )
                for ((k, v) in headers) reqBuilder.header(k, v)
                if (downloaded > 0L) {
                    reqBuilder.header("Range", "bytes=$downloaded-")
                }

                okHttp.newCall(reqBuilder.build()).execute().use { resp ->
                    if (resp.code == 416 && totalSize > 0 && downloaded >= totalSize) {
                        return
                    }
                    if (!resp.isSuccessful) {
                        throw IOException("HTTP ${resp.code}")
                    }
                    val isPartial = resp.code == 206
                    val contentLen = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                    if (!isPartial) {
                        downloaded = 0L
                        totalSize = contentLen
                    } else if (totalSize < 0 && contentLen > 0) {
                        totalSize = downloaded + contentLen
                    }

                    val body = resp.body?.byteStream() ?: throw IOException("Empty response body")
                    FileOutputStream(destFile, isPartial).use { fos ->
                        val buf = ByteArray(65536)
                        var lastReport = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = body.read(buf)
                            if (n < 0) break
                            fos.write(buf, 0, n)
                            downloaded += n
                            val now = System.currentTimeMillis()
                            if (now - lastReport > 400) {
                                lastReport = now
                                val mb = downloaded / (1024.0 * 1024.0)
                                val msg = if (totalSize > 0) {
                                    val pct = ((downloaded * 100) / totalSize).toInt().coerceIn(0, 100)
                                    val totMb = totalSize / (1024.0 * 1024.0)
                                    String.format(Locale.US, "Скачивание: %d%% (%.1f / %.1f МБ)", pct, mb, totMb)
                                } else {
                                    String.format(Locale.US, "Скачивание: %.1f МБ", mb)
                                }
                                onStatus(msg)
                            }
                        }
                    }
                }
                return // Completed cleanly!
            } catch (e: IOException) {
                attempt++
                if (attempt > MAX_RETRIES) {
                    try {
                        destFile.delete()
                    } catch (_: Exception) {
                    }
                    throw IOException("Обрыв скачивания после $MAX_RETRIES попыток: ${e.message}", e)
                }
                onLog("Обрыв связи, докачка (попытка $attempt/$MAX_RETRIES)…")
                onStatus("Переподключение ($attempt/$MAX_RETRIES)…")
                delay(1500L * attempt)
            }
        }
    }

    private suspend fun downloadHlsAsMp4(
        context: Context,
        manifestUrl: String,
        safeTitle: String,
        headers: Map<String, String>,
        okHttp: OkHttpClient,
        rotationClockwiseDeg: Int,
        onStatus: (String) -> Unit,
        onLog: (String) -> Unit
    ): File {
        onStatus("Загрузка плейлиста HLS…")
        var playlistUrl = manifestUrl
        var manifestText = fetchTextWithRetry(playlistUrl, headers, okHttp)

        // If master playlist, pick best variant <= 720p (prefer ~480p)
        if (manifestText.contains("#EXT-X-STREAM-INF")) {
            val chosenVariant = pickBestHlsVariant(manifestText, playlistUrl)
            if (chosenVariant != null) {
                onLog("Выбран вариант HLS: $chosenVariant")
                playlistUrl = chosenVariant
                manifestText = fetchTextWithRetry(playlistUrl, headers, okHttp)
            }
        }

        if (manifestText.contains("#EXT-X-KEY") && !manifestText.contains("METHOD=NONE")) {
            throw IOException("Зашифрованный HLS-поток (AES/DRM) — смотрите онлайн через кнопку «На кубик»")
        }

        val baseUri = URI(playlistUrl)
        val segUrls = manifestText.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .map { baseUri.resolve(it).toString() }
            .toList()

        if (segUrls.isEmpty()) {
            throw IOException("В плейлисте HLS не найдено видеосегментов")
        }

        val workDir = File(context.cacheDir, "aircast_hls_dl").apply {
            if (exists()) deleteRecursively()
            mkdirs()
        }
        val tsFile = File(workDir, "$safeTitle.ts")

        try {
            FileOutputStream(tsFile).use { fos ->
                segUrls.forEachIndexed { idx, segUrl ->
                    currentCoroutineContext().ensureActive()
                    val bytes = fetchBytesWithRetry(segUrl, headers, okHttp)
                    fos.write(bytes)
                    if (idx % 3 == 0 || idx == segUrls.lastIndex) {
                        val pct = (((idx + 1) * 100) / segUrls.size).coerceIn(0, 100)
                        onStatus("Скачивание HLS: $pct% (${idx + 1}/${segUrls.size})")
                    }
                }
            }

            onLog("HLS скачан (${tsFile.length() / (1024 * 1024)} МБ), сборка в 480p MP4…")
            return VideoOptimizer.optimizeTo480p(
                context = context,
                inputUri = Uri.fromFile(tsFile),
                rotationClockwiseDeg = rotationClockwiseDeg,
                saveToLibraryName = safeTitle,
                onProgress = { pct -> onStatus("Сборка MP4 480p: $pct%") },
                onLog = onLog
            )
        } finally {
            try {
                workDir.deleteRecursively()
            } catch (_: Exception) {
            }
        }
    }

    private fun pickBestHlsVariant(master: String, baseUrl: String): String? {
        val baseUri = URI(baseUrl)
        val lines = master.lines().map { it.trim() }
        val variants = mutableListOf<Pair<Int, String>>()
        val resRegex = Regex("RESOLUTION=\\d+x(\\d+)")
        var i = 0
        while (i < lines.size) {
            if (lines[i].startsWith("#EXT-X-STREAM-INF")) {
                val height = resRegex.find(lines[i])?.groupValues?.get(1)?.toIntOrNull() ?: 480
                val nextUrl = lines.drop(i + 1).firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                if (nextUrl != null) {
                    variants.add(height to baseUri.resolve(nextUrl).toString())
                }
            }
            i++
        }
        if (variants.isEmpty()) return null
        return variants.sortedWith(
            compareBy<Pair<Int, String>>(
                { it.first > 720 },
                { kotlin.math.abs(it.first - 480) }
            )
        ).first().second
    }

    private suspend fun fetchTextWithRetry(
        url: String,
        headers: Map<String, String>,
        okHttp: OkHttpClient
    ): String = String(fetchBytesWithRetry(url, headers, okHttp), Charsets.UTF_8)

    private suspend fun fetchBytesWithRetry(
        url: String,
        headers: Map<String, String>,
        okHttp: OkHttpClient
    ): ByteArray {
        var attempt = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            try {
                val rb = Request.Builder().url(url)
                for ((k, v) in headers) rb.header(k, v)
                okHttp.newCall(rb.build()).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                    return resp.body?.bytes() ?: throw IOException("Empty body")
                }
            } catch (e: IOException) {
                attempt++
                if (attempt > 4) throw e
                delay(1000L * attempt)
            }
        }
    }
}
