package com.cinemood.aircast.media

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import androidx.annotation.OptIn
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.effect.ScaleAndRotateTransformation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class VideoProbe(
    val width: Int,
    val height: Int,
    val bitrateBps: Long,
    val frameRate: Float,
    val videoMime: String,
    val needsOptimization: Boolean,
    val reason: String
)

data class PreparedVideo(
    val file: File,
    val name: String,
    val sizeBytes: Long,
    val lastModified: Long
)

object VideoOptimizer {

    private const val TARGET_HEIGHT = 480
    private const val TARGET_BITRATE_BPS = 1_500_000
    private const val MAX_DIRECT_BITRATE_BPS = 3_200_000L
    private const val MIN_FREE_BYTES = 250L * 1024L * 1024L

    fun getLibraryDir(context: Context): File {
        val base = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir
        return File(base, "CINEMOOD").apply { mkdirs() }
    }

    fun listPreparedVideos(context: Context): List<PreparedVideo> {
        val dir = getLibraryDir(context)
        return dir.listFiles()
            .orEmpty()
            .filter { it.isFile && it.name.endsWith(".mp4", ignoreCase = true) && !it.name.endsWith(".tmp.mp4") }
            .sortedByDescending { it.lastModified() }
            .map { PreparedVideo(it, it.name, it.length(), it.lastModified()) }
    }

    fun ensureDiskSpace(dir: File) {
        val stat = StatFs(dir.absolutePath)
        val avail = stat.availableBytes
        if (avail < MIN_FREE_BYTES) {
            throw IOException("Мало свободного места на телефоне (${avail / (1024 * 1024)} МБ). Освободите минимум 250 МБ.")
        }
    }

    fun sanitizeFileName(raw: String, fallback: String = "video"): String {
        val clean = raw.replace(Regex("[^\\p{L}\\p{N}._\\- ]"), "_")
            .trim()
            .take(55)
            .ifBlank { fallback }
        return clean.removeSuffix(".mp4").removeSuffix(".mkv").removeSuffix(".mov").removeSuffix(".m3u8")
    }

    fun probe(context: Context, uri: Uri): VideoProbe {
        var width = 0
        var height = 0
        var bitrate = 0L
        var fps = 30f
        var videoMime = "video/avc"

        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(context, uri)
            width = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            height = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            bitrate = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull() ?: 0L
        } catch (_: Exception) {
        } finally {
            try {
                mmr.release()
            } catch (_: Exception) {
            }
        }

        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    videoMime = mime
                    if (width == 0 && fmt.containsKey(MediaFormat.KEY_WIDTH)) {
                        width = fmt.getInteger(MediaFormat.KEY_WIDTH)
                    }
                    if (height == 0 && fmt.containsKey(MediaFormat.KEY_HEIGHT)) {
                        height = fmt.getInteger(MediaFormat.KEY_HEIGHT)
                    }
                    if (fmt.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                        fps = try {
                            fmt.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat()
                        } catch (_: Exception) {
                            try {
                                fmt.getFloat(MediaFormat.KEY_FRAME_RATE)
                            } catch (_: Exception) {
                                30f
                            }
                        }
                    }
                    break
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                extractor.release()
            } catch (_: Exception) {
            }
        }

        val shortSide = minOf(width, height)
        val longSide = maxOf(width, height)
        val reasons = mutableListOf<String>()
        if (videoMime != "video/avc") reasons += "кодек $videoMime"
        if (shortSide > 540 || longSide > 960) reasons += "${width}x${height}"
        if (bitrate > MAX_DIRECT_BITRATE_BPS) reasons += "${bitrate / 1_000_000} Мбит/с"
        if (fps > 35f) reasons += "${fps.toInt()} fps"

        return VideoProbe(
            width = width,
            height = height,
            bitrateBps = bitrate,
            frameRate = fps,
            videoMime = videoMime,
            needsOptimization = reasons.isNotEmpty(),
            reason = reasons.joinToString(", ")
        )
    }

    @OptIn(UnstableApi::class)
    suspend fun optimizeTo480p(
        context: Context,
        inputUri: Uri,
        rotationClockwiseDeg: Int = 0,
        saveToLibraryName: String? = null,
        onProgress: (Int) -> Unit,
        onLog: (String) -> Unit
    ): File = withContext(Dispatchers.Main) {
        val normRot = ((rotationClockwiseDeg % 360) + 360) % 360

        val targetDir: File
        val outFile: File
        if (saveToLibraryName != null) {
            targetDir = getLibraryDir(context)
            ensureDiskSpace(targetDir)
            val rotSuffix = if (normRot != 0) "_r$normRot" else ""
            val safeName = sanitizeFileName(saveToLibraryName, "movie")
            outFile = File(targetDir, "${safeName}_480p${rotSuffix}.mp4")
        } else {
            targetDir = File(context.cacheDir, "aircast_opt").apply { mkdirs() }
            ensureDiskSpace(targetDir)
            targetDir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(2)?.forEach {
                try {
                    it.delete()
                } catch (_: Exception) {
                }
            }
            val hash = sha1Short("${inputUri}|r=$normRot")
            outFile = File(targetDir, "cube_${hash}_480p.mp4")
            if (outFile.isFile && outFile.length() > 32 * 1024) {
                onLog("Используется кэш 480p (${outFile.length() / 1024} КБ)")
                onProgress(100)
                return@withContext outFile
            }
        }

        val tmpFile = File(targetDir, "${outFile.nameWithoutExtension}.tmp.mp4")
        if (tmpFile.exists()) tmpFile.delete()

        val videoEncoderSettings = VideoEncoderSettings.Builder()
            .setBitrate(TARGET_BITRATE_BPS)
            .build()

        val encoderFactory = DefaultEncoderFactory.Builder(context)
            .setRequestedVideoEncoderSettings(videoEncoderSettings)
            .build()

        val videoEffects = mutableListOf<Effect>()
        if (normRot != 0) {
            // Media3 ScaleAndRotateTransformation uses counter-clockwise degrees
            val ccwDeg = ((360 - normRot) % 360).toFloat()
            videoEffects.add(
                ScaleAndRotateTransformation.Builder()
                    .setRotationDegrees(ccwDeg)
                    .build()
            )
        }
        videoEffects.add(Presentation.createForHeight(TARGET_HEIGHT))

        val editedItem = EditedMediaItem.Builder(MediaItem.fromUri(inputUri))
            .setEffects(Effects(emptyList(), videoEffects))
            .build()

        val mainHandler = Handler(Looper.getMainLooper())
        val progressHolder = ProgressHolder()

        suspendCancellableCoroutine { cont: CancellableContinuation<File> ->
            var pollRunnable: Runnable? = null

            val transformer = Transformer.Builder(context)
                .setVideoMimeType(MimeTypes.VIDEO_H264)
                .setAudioMimeType(MimeTypes.AUDIO_AAC)
                .setEncoderFactory(encoderFactory)
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        pollRunnable?.let { mainHandler.removeCallbacks(it) }
                        if (outFile.exists()) outFile.delete()
                        if (tmpFile.renameTo(outFile) || outFile.isFile) {
                            onProgress(100)
                            if (cont.isActive) cont.resume(outFile)
                        } else {
                            if (cont.isActive) cont.resume(tmpFile)
                        }
                    }

                    override fun onError(
                        composition: Composition,
                        exportResult: ExportResult,
                        exportException: ExportException
                    ) {
                        pollRunnable?.let { mainHandler.removeCallbacks(it) }
                        try {
                            tmpFile.delete()
                        } catch (_: Exception) {
                        }
                        if (cont.isActive) cont.resumeWithException(exportException)
                    }
                })
                .build()

            pollRunnable = object : Runnable {
                override fun run() {
                    if (!cont.isActive) return
                    val state = transformer.getProgress(progressHolder)
                    if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                        onProgress(progressHolder.progress.coerceIn(0, 99))
                    }
                    mainHandler.postDelayed(this, 300)
                }
            }

            cont.invokeOnCancellation {
                mainHandler.post {
                    pollRunnable?.let { mainHandler.removeCallbacks(it) }
                    try {
                        transformer.cancel()
                    } catch (_: Exception) {
                    }
                    try {
                        tmpFile.delete()
                    } catch (_: Exception) {
                    }
                }
            }

            val rotInfo = if (normRot != 0) ", поворот ${normRot}°" else ""
            onLog("Аппаратная перекодировка (480p H.264 SDR$rotInfo)…")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val composition = Composition.Builder(EditedMediaItemSequence(editedItem))
                    .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
                    .build()
                transformer.start(composition, tmpFile.absolutePath)
            } else {
                transformer.start(editedItem, tmpFile.absolutePath)
            }
            mainHandler.postDelayed(pollRunnable!!, 300)
        }
    }

    private fun sha1Short(input: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(input.toByteArray(Charsets.UTF_8))
        return digest.take(6).joinToString("") { "%02x".format(it) }
    }
}
