package com.cinemood.aircast.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

enum class AmbientScene(val id: String, val label: String, val isClock: Boolean = false, val durationSec: Int = 16) {
    DELOREAN("delorean", "🏎 DeLorean"),
    JET_FLIGHT("jet", "✈ Истребитель", durationSec = 24),
    DISCO_BALL("disco", "🪩 Диско-шар"),
    ALPS_WINDOW("alps", "🏔 Альпы"),
    CHRISTMAS("xmas", "🎄 Рождество"),
    FIREWORKS("fireworks", "🎆 Салют"),
    TENT_LAKE("tent", "⛺ Палатка"),
    STARS("stars", "✨ Звёзды"),
    AQUARIUM("aquarium", "🪼 Аквариум"),
    FRACTALS("fractals", "🌀 Фракталы"),
    FIREPLACE("fireplace", "🔥 Камин"),
    CLOCK("clock", "🕰 Часы", isClock = true);

    companion object {
        fun fromId(id: String?): AmbientScene? = entries.firstOrNull { it.id == id }
    }
}

/**
 * Generates seamless 16-second 768x432 H.264 looping ambient videos locally on the phone
 * via hardware MediaCodec + Canvas (0 extra APK bloat, 100% offline, ~3-5s first time, cached).
 */
object AmbientGenerator {

    private const val WIDTH = 768   // 48 * 16 (exact 16:9, div by 16 for all HW encoders)
    private const val HEIGHT = 432  // 27 * 16
    private const val FPS = 24
    private const val DURATION_SEC = 16
    private const val TOTAL_FRAMES = FPS * DURATION_SEC
    private const val BITRATE = 1_400_000
    private const val TWO_PI = (2.0 * PI).toFloat()

    suspend fun getOrGenerateVideo(
        context: Context,
        scene: AmbientScene,
        rotationClockwiseDeg: Int = 0,
        onProgress: (Int) -> Unit,
        onLog: (String) -> Unit
    ): File = withContext(Dispatchers.Default) {
        val normRot = ((rotationClockwiseDeg % 360) + 360) % 360
        // Clean up legacy v1 video-only cache without silent AAC audio
        try {
            val oldDir = File(context.cacheDir, "aircast_ambient_v1")
            if (oldDir.exists()) oldDir.deleteRecursively()
        } catch (_: Exception) {
        }
        val dir = File(context.cacheDir, "aircast_ambient_v2").apply { mkdirs() }
        val outFile = File(dir, "scene_${scene.id}_r$normRot.mp4")
        if (outFile.isFile && outFile.length() > 64 * 1024) {
            onLog("Используется кэш сцены «${scene.label}»")
            onProgress(100)
            return@withContext outFile
        }

        val tmpFile = File(dir, "scene_${scene.id}_r$normRot.tmp.mp4")
        if (tmpFile.exists()) tmpFile.delete()

        onLog("Генерация сцены «${scene.label}» (768x432 H.264 + AAC)…")
        val silentAudio = SilentAudioHelper.encodeSilentAac(scene.durationSec)
        val swapDims = (normRot == 90 || normRot == 270)
        val encW = if (swapDims) HEIGHT else WIDTH
        val encH = if (swapDims) WIDTH else HEIGHT

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, encW, encH).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
            setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        }

        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var trackIndex = -1
        var audioTrackIndex = -1
        var encodedFrames = 0L
        val frameDurationUs = 1_000_000L / FPS
        val bufferInfo = MediaCodec.BufferInfo()

        fun drainEncoder(endOfStream: Boolean) {
            if (endOfStream) {
                encoder.signalEndOfInputStream()
            }
            while (true) {
                val idx = encoder.dequeueOutputBuffer(bufferInfo, if (endOfStream) 10_000L else 0L)
                when {
                    idx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (!endOfStream) break
                    }
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (!muxerStarted) {
                            trackIndex = muxer!!.addTrack(encoder.outputFormat)
                            if (silentAudio != null) {
                                audioTrackIndex = muxer!!.addTrack(silentAudio.format)
                            }
                            muxer!!.start()
                            muxerStarted = true
                            if (silentAudio != null && audioTrackIndex >= 0) {
                                SilentAudioHelper.writePacketsToMuxer(muxer!!, audioTrackIndex, silentAudio)
                            }
                        }
                    }
                    idx >= 0 -> {
                        val outBuf = encoder.getOutputBuffer(idx)
                        if (outBuf != null) {
                            val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            if (!isConfig && bufferInfo.size > 0 && muxerStarted) {
                                outBuf.position(bufferInfo.offset)
                                outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                bufferInfo.presentationTimeUs = encodedFrames * frameDurationUs
                                encodedFrames++
                                muxer!!.writeSampleData(trackIndex, outBuf, bufferInfo)
                            }
                        }
                        encoder.releaseOutputBuffer(idx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            break
                        }
                    }
                }
            }
        }

        try {
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val inputSurface = encoder.createInputSurface()
            muxer = MediaMuxer(tmpFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            encoder.start()

            val renderer = createRenderer(scene, WIDTH.toFloat(), HEIGHT.toFloat())
            val totalFrames = FPS * scene.durationSec

            for (frame in 0 until totalFrames) {
                currentCoroutineContext().ensureActive()
                val t = frame.toFloat() / totalFrames.toFloat()

                val canvas = inputSurface.lockCanvas(null)
                try {
                    canvas.save()
                    when (normRot) {
                        90 -> {
                            canvas.translate(encW.toFloat(), 0f)
                            canvas.rotate(90f)
                        }
                        180 -> {
                            canvas.translate(encW.toFloat(), encH.toFloat())
                            canvas.rotate(180f)
                        }
                        270 -> {
                            canvas.translate(0f, encH.toFloat())
                            canvas.rotate(270f)
                        }
                    }
                    renderer.draw(canvas, t)
                    canvas.restore()
                } finally {
                    inputSurface.unlockCanvasAndPost(canvas)
                }

                drainEncoder(endOfStream = false)
                if (frame % 12 == 0 || frame == totalFrames - 1) {
                    onProgress(((frame + 1) * 100 / totalFrames).coerceIn(0, 99))
                }
            }

            drainEncoder(endOfStream = true)
            inputSurface.release()
        } catch (e: Exception) {
            try {
                tmpFile.delete()
            } catch (_: Exception) {
            }
            throw e
        } finally {
            try {
                encoder.stop()
            } catch (_: Exception) {
            }
            try {
                encoder.release()
            } catch (_: Exception) {
            }
            try {
                if (muxerStarted) muxer?.stop()
            } catch (_: Exception) {
            }
            try {
                muxer?.release()
            } catch (_: Exception) {
            }
        }

        if (outFile.exists()) outFile.delete()
        tmpFile.renameTo(outFile)
        onProgress(100)
        onLog("Сцена «${scene.label}» готова (${outFile.length() / 1024} КБ)")
        outFile
    }

    /**
     * Renders a gentle amber/warm-red night clock image for ceiling projection via PUT /photo.
     */
    fun renderNightClockJpeg(rotationClockwiseDeg: Int = 0): ByteArray {
        val w = 854
        val h = 480
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.BLACK)

        // Subtle warm ambient vignette
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        bgPaint.shader = RadialGradient(
            w / 2f, h / 2f, w * 0.55f,
            Color.rgb(28, 12, 6), Color.BLACK, Shader.TileMode.CLAMP
        )
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), bgPaint)

        // Tiny subtle stars in corners
        val starPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(70, 255, 190, 120) }
        val rng = Random(42)
        for (i in 0 until 24) {
            c.drawCircle(rng.nextFloat() * w, rng.nextFloat() * h, 1f + rng.nextFloat() * 1.4f, starPaint)
        }

        val now = Date()
        val timeStr = SimpleDateFormat("HH:mm", Locale.getDefault()).format(now)
        val dateStr = SimpleDateFormat("EEEE, d MMMM", Locale("ru")).format(now)
            .replaceFirstChar { it.uppercase() }

        val timePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(255, 148, 66)
            textSize = 186f
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }
        val datePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(185, 105, 58)
            textSize = 36f
            textAlign = Paint.Align.CENTER
        }

        c.drawText(timeStr, w / 2f, h / 2f + 46f, timePaint)
        c.drawText(dateStr, w / 2f, h / 2f + 114f, datePaint)

        val baos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 90, baos)
        bmp.recycle()
        val raw = baos.toByteArray()
        return if (rotationClockwiseDeg % 360 != 0) {
            PhotoHelper.bytesToJpeg(raw, rotationClockwiseDeg)
        } else {
            raw
        }
    }

    // -------------------------------------------------------------------------
    // Scene Renderers (strictly periodic on t in [0, 1) for seamless looping!)
    // -------------------------------------------------------------------------
    private interface SceneRenderer {
        fun draw(c: Canvas, t: Float)
    }

    private fun createRenderer(scene: AmbientScene, w: Float, h: Float): SceneRenderer = when (scene) {
        AmbientScene.DELOREAN -> DeloreanSynthwaveRenderer(w, h)
        AmbientScene.JET_FLIGHT -> JetFlightRenderer(w, h)
        AmbientScene.DISCO_BALL -> DiscoBallRenderer(w, h)
        AmbientScene.ALPS_WINDOW -> AlpsWindowRenderer(w, h)
        AmbientScene.CHRISTMAS -> ChristmasRenderer(w, h)
        AmbientScene.FIREWORKS -> FireworksRenderer(w, h)
        AmbientScene.TENT_LAKE -> TentLakeRenderer(w, h)
        AmbientScene.STARS -> StarsRenderer(w, h)
        AmbientScene.AQUARIUM -> AquariumRenderer(w, h)
        AmbientScene.FRACTALS -> FractalsRenderer(w, h)
        AmbientScene.FIREPLACE -> FireplaceRenderer(w, h)
        AmbientScene.CLOCK -> StarsRenderer(w, h)
    }

    // 1. Cozy Wooden Window overlooking Snowy Alps
    private class AlpsWindowRenderer(private val w: Float, private val h: Float) : SceneRenderer {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rng = Random(101)
        private data class Flake(val x0: Float, val y0: Float, val speedY: Int, val r: Float, val drift: Float, val phase: Float, val alpha: Int)
        private val flakes = List(130) {
            val layer = it % 3
            Flake(
                x0 = rng.nextFloat() * w,
                y0 = rng.nextFloat() * h,
                speedY = layer + 1,
                r = 1.4f + layer * 1.5f,
                drift = 12f + layer * 14f,
                phase = rng.nextFloat() * TWO_PI,
                alpha = 110 + layer * 65
            )
        }

        private val skyShader = LinearGradient(
            0f, 0f, 0f, h,
            intArrayOf(Color.rgb(9, 18, 42), Color.rgb(24, 48, 86), Color.rgb(74, 112, 152)),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
        )

        private val farMtn = Path().apply {
            moveTo(0f, h)
            lineTo(0f, h * 0.62f)
            lineTo(w * 0.16f, h * 0.34f)
            lineTo(w * 0.32f, h * 0.54f)
            lineTo(w * 0.52f, h * 0.24f)
            lineTo(w * 0.70f, h * 0.50f)
            lineTo(w * 0.85f, h * 0.30f)
            lineTo(w, h * 0.56f)
            lineTo(w, h)
            close()
        }

        private val snowCap1 = Path().apply {
            moveTo(w * 0.52f, h * 0.24f)
            lineTo(w * 0.44f, h * 0.39f)
            lineTo(w * 0.49f, h * 0.36f)
            lineTo(w * 0.53f, h * 0.41f)
            lineTo(w * 0.59f, h * 0.37f)
            close()
        }

        private val snowCap2 = Path().apply {
            moveTo(w * 0.16f, h * 0.34f)
            lineTo(w * 0.10f, h * 0.46f)
            lineTo(w * 0.16f, h * 0.43f)
            lineTo(w * 0.22f, h * 0.45f)
            close()
        }

        private val snowCap3 = Path().apply {
            moveTo(w * 0.85f, h * 0.30f)
            lineTo(w * 0.79f, h * 0.42f)
            lineTo(w * 0.85f, h * 0.39f)
            lineTo(w * 0.91f, h * 0.43f)
            close()
        }

        private val nearHill = Path().apply {
            moveTo(0f, h)
            lineTo(0f, h * 0.76f)
            quadTo(w * 0.28f, h * 0.65f, w * 0.55f, h * 0.78f)
            quadTo(w * 0.82f, h * 0.88f, w, h * 0.72f)
            lineTo(w, h)
            close()
        }

        override fun draw(c: Canvas, t: Float) {
            // Sky
            p.shader = skyShader
            c.drawRect(0f, 0f, w, h, p)
            p.shader = null

            // Moon glow behind Alps
            p.shader = RadialGradient(w * 0.74f, h * 0.22f, 110f, Color.argb(140, 220, 238, 255), Color.TRANSPARENT, Shader.TileMode.CLAMP)
            c.drawCircle(w * 0.74f, h * 0.22f, 110f, p)
            p.shader = null
            p.color = Color.rgb(240, 248, 255)
            c.drawCircle(w * 0.74f, h * 0.22f, 22f, p)

            // Mountains
            p.color = Color.rgb(26, 44, 72)
            c.drawPath(farMtn, p)
            p.color = Color.rgb(212, 228, 245)
            c.drawPath(snowCap1, p)
            c.drawPath(snowCap2, p)
            c.drawPath(snowCap3, p)

            // Snowy foreground slope + pines
            p.color = Color.rgb(176, 200, 224)
            c.drawPath(nearHill, p)
            drawPine(c, w * 0.14f, h * 0.85f, 52f)
            drawPine(c, w * 0.22f, h * 0.88f, 40f)
            drawPine(c, w * 0.84f, h * 0.87f, 58f)

            // Falling snow (seamless periodic)
            for (f in flakes) {
                val y = (f.y0 + t * h * f.speedY) % h
                val x = (f.x0 + sin(t * TWO_PI + f.phase) * f.drift + w) % w
                p.color = Color.argb(f.alpha, 245, 250, 255)
                c.drawCircle(x, y, f.r, p)
            }

            // Wooden cabin window frame + warm candle glow on sill
            val frame = 26f
            val sill = 34f
            p.color = Color.rgb(34, 21, 14)
            c.drawRect(0f, 0f, w, frame, p)
            c.drawRect(0f, h - sill, w, h, p)
            c.drawRect(0f, 0f, frame, h, p)
            c.drawRect(w - frame, 0f, w, h, p)
            // Center mullions
            c.drawRect(w * 0.5f - 7f, 0f, w * 0.5f + 7f, h - sill, p)
            c.drawRect(0f, h * 0.52f - 6f, w, h * 0.52f + 6f, p)

            // Warm candlelight flicker on bottom right sill
            val flicker = 0.88f + 0.12f * sin(t * TWO_PI * 7f)
            val cx = w * 0.86f
            val cy = h - sill - 18f
            p.shader = RadialGradient(cx, cy, 95f * flicker, Color.argb(150, 255, 178, 72), Color.TRANSPARENT, Shader.TileMode.CLAMP)
            c.drawCircle(cx, cy, 95f * flicker, p)
            p.shader = null
            p.color = Color.rgb(245, 232, 200)
            c.drawRect(cx - 7f, h - sill - 18f, cx + 7f, h - sill + 2f, p)
            p.color = Color.rgb(255, 226, 110)
            c.drawOval(cx - 4f, cy - 11f, cx + 4f, cy + 2f, p)
        }

        private fun drawPine(c: Canvas, cx: Float, baseY: Float, size: Float) {
            p.color = Color.rgb(18, 36, 46)
            for (tier in 0..2) {
                val topY = baseY - size * (1.0f - tier * 0.22f)
                val botY = baseY - size * (0.45f - tier * 0.22f)
                val halfW = size * (0.22f + tier * 0.12f)
                val path = Path().apply {
                    moveTo(cx, topY)
                    lineTo(cx - halfW, botY)
                    lineTo(cx + halfW, botY)
                    close()
                }
                c.drawPath(path, p)
            }
        }
    }

    // 2. Christmas Mood — Glowing Tree, Twinkling Fairy Lights, Warm Bokeh & Snow
    private class ChristmasRenderer(private val w: Float, private val h: Float) : SceneRenderer {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rng = Random(2025)
        private data class Bulb(val x: Float, val y: Float, val color: Int, val phase: Float, val freq: Int)
        private data class Bokeh(val x: Float, val y: Float, val r: Float, val color: Int, val phase: Float)

        private val palette = intArrayOf(
            Color.rgb(255, 215, 95),
            Color.rgb(255, 78, 78),
            Color.rgb(80, 225, 145),
            Color.rgb(95, 195, 255),
            Color.rgb(255, 165, 65)
        )

        private val bulbs = List(54) {
            val row = rng.nextFloat()
            val y = h * (0.19f + row * 0.66f)
            val halfW = row * w * 0.23f + 8f
            val x = w * 0.5f + (rng.nextFloat() * 2f - 1f) * halfW
            Bulb(x, y, palette[it % palette.size], rng.nextFloat() * TWO_PI, 1 + (it % 3))
        }

        private val bokehs = List(22) {
            val side = if (it % 2 == 0) rng.nextFloat() * w * 0.30f else w * 0.70f + rng.nextFloat() * w * 0.30f
            Bokeh(side, rng.nextFloat() * h * 0.85f, 16f + rng.nextFloat() * 28f, palette[it % palette.size], rng.nextFloat() * TWO_PI)
        }

        private val snowX = FloatArray(70) { rng.nextFloat() * w }
        private val snowY = FloatArray(70) { rng.nextFloat() * h }
        private val snowR = FloatArray(70) { 1.2f + rng.nextFloat() * 2.2f }

        override fun draw(c: Canvas, t: Float) {
            // Cozy deep burgundy-night room background
            p.shader = RadialGradient(w * 0.5f, h * 0.55f, w * 0.65f, Color.rgb(42, 16, 20), Color.rgb(8, 7, 14), Shader.TileMode.CLAMP)
            c.drawRect(0f, 0f, w, h, p)
            p.shader = null

            // Soft background bokeh lights
            for (b in bokehs) {
                val pulse = 0.25f + 0.25f * sin(t * TWO_PI + b.phase)
                val a = (pulse * 120).toInt().coerceIn(15, 110)
                p.shader = RadialGradient(
                    b.x, b.y, b.r,
                    Color.argb(a, Color.red(b.color), Color.green(b.color), Color.blue(b.color)),
                    Color.TRANSPARENT, Shader.TileMode.CLAMP
                )
                c.drawCircle(b.x, b.y, b.r, p)
            }
            p.shader = null

            // Warm tree aura
            p.shader = RadialGradient(w * 0.5f, h * 0.54f, h * 0.52f, Color.argb(80, 255, 185, 80), Color.TRANSPARENT, Shader.TileMode.CLAMP)
            c.drawCircle(w * 0.5f, h * 0.54f, h * 0.52f, p)
            p.shader = null

            // Christmas tree tiers
            val tiers = 5
            for (i in 0 until tiers) {
                val topY = h * (0.14f + i * 0.13f)
                val botY = topY + h * 0.24f
                val halfW = w * (0.08f + i * 0.055f)
                val path = Path().apply {
                    moveTo(w * 0.5f, topY)
                    lineTo(w * 0.5f - halfW, botY)
                    lineTo(w * 0.5f + halfW, botY)
                    close()
                }
                p.color = Color.rgb(12, 46 + i * 4, 24)
                c.drawPath(path, p)
            }
            // Trunk
            p.color = Color.rgb(66, 36, 18)
            c.drawRect(w * 0.5f - 16f, h * 0.87f, w * 0.5f + 16f, h * 0.96f, p)

            // Glowing golden star topper
            val starPulse = 0.85f + 0.15f * sin(t * TWO_PI * 2f)
            val sx = w * 0.5f
            val sy = h * 0.13f
            p.shader = RadialGradient(sx, sy, 52f * starPulse, Color.argb(200, 255, 224, 110), Color.TRANSPARENT, Shader.TileMode.CLAMP)
            c.drawCircle(sx, sy, 52f * starPulse, p)
            p.shader = null
            drawStar5(c, sx, sy, 18f * starPulse, 8f * starPulse)

            // Twinkling fairy lights
            for (b in bulbs) {
                val glow = 0.35f + 0.65f * (0.5f + 0.5f * sin(t * TWO_PI * b.freq + b.phase))
                val r = 16f * glow
                val alpha = (glow * 170).toInt().coerceIn(30, 200)
                p.shader = RadialGradient(
                    b.x, b.y, r,
                    Color.argb(alpha, Color.red(b.color), Color.green(b.color), Color.blue(b.color)),
                    Color.TRANSPARENT, Shader.TileMode.CLAMP
                )
                c.drawCircle(b.x, b.y, r, p)
                p.shader = null
                p.color = Color.argb((glow * 255).toInt().coerceIn(80, 255), Color.red(b.color), Color.green(b.color), Color.blue(b.color))
                c.drawCircle(b.x, b.y, 3.6f, p)
            }

            // Gentle drifting snow sparkles
            for (i in snowX.indices) {
                val y = (snowY[i] + t * h) % h
                val x = (snowX[i] + sin(t * TWO_PI + i) * 14f + w) % w
                p.color = Color.argb(110, 255, 250, 240)
                c.drawCircle(x, y, snowR[i], p)
            }
        }

        private fun drawStar5(c: Canvas, cx: Float, cy: Float, outerR: Float, innerR: Float) {
            val path = Path()
            for (i in 0 until 10) {
                val ang = -PI / 2.0 + i * PI / 5.0
                val r = if (i % 2 == 0) outerR else innerR
                val x = cx + (cos(ang) * r).toFloat()
                val y = cy + (sin(ang) * r).toFloat()
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            path.close()
            p.color = Color.rgb(255, 232, 130)
            c.drawPath(path, p)
        }
    }

    // 3. Fireworks over Night Horizon
    private class FireworksRenderer(private val w: Float, private val h: Float) : SceneRenderer {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rng = Random(777)
        private data class Burst(val startT: Float, val x: Float, val y: Float, val color1: Int, val color2: Int, val rays: Int, val radius: Float)
        private val bursts = listOf(
            Burst(0.02f, w * 0.24f, h * 0.28f, Color.rgb(255, 210, 80), Color.rgb(255, 110, 70), 34, 115f),
            Burst(0.16f, w * 0.68f, h * 0.24f, Color.rgb(90, 220, 255), Color.rgb(185, 130, 255), 38, 125f),
            Burst(0.30f, w * 0.45f, h * 0.34f, Color.rgb(255, 95, 155), Color.rgb(255, 230, 140), 40, 130f),
            Burst(0.45f, w * 0.80f, h * 0.32f, Color.rgb(110, 255, 160), Color.rgb(255, 245, 130), 32, 105f),
            Burst(0.58f, w * 0.20f, h * 0.36f, Color.rgb(255, 140, 60), Color.rgb(255, 225, 120), 36, 115f),
            Burst(0.71f, w * 0.56f, h * 0.22f, Color.rgb(190, 120, 255), Color.rgb(95, 235, 255), 42, 135f),
            Burst(0.84f, w * 0.36f, h * 0.29f, Color.rgb(255, 85, 95), Color.rgb(255, 215, 95), 36, 120f)
        )
        private val bgStarsX = FloatArray(70) { rng.nextFloat() * w }
        private val bgStarsY = FloatArray(70) { rng.nextFloat() * h * 0.78f }

        override fun draw(c: Canvas, t: Float) {
            p.shader = LinearGradient(0f, 0f, 0f, h, Color.rgb(4, 7, 20), Color.rgb(16, 22, 48), Shader.TileMode.CLAMP)
            c.drawRect(0f, 0f, w, h, p)
            p.shader = null

            for (i in bgStarsX.indices) {
                p.color = Color.argb(120, 210, 225, 255)
                c.drawCircle(bgStarsX[i], bgStarsY[i], 1.2f, p)
            }

            for (b in bursts) {
                val age = (t - b.startT + 1f) % 1f
                if (age < 0.06f) {
                    // Rising rocket
                    val prog = age / 0.06f
                    val ry = h * 0.88f + (b.y - h * 0.88f) * prog
                    p.color = Color.argb(230, 255, 230, 160)
                    p.strokeWidth = 2.6f
                    c.drawLine(b.x, ry + 26f, b.x, ry, p)
                    c.drawCircle(b.x, ry, 3f, p)
                } else if (age < 0.28f) {
                    // Expanding burst
                    val prog = (age - 0.06f) / 0.22f
                    val ease = 1f - (1f - prog).pow(2.4f)
                    val fade = (1f - prog).coerceIn(0f, 1f)
                    val flashA = ((1f - (prog * 3f).coerceAtMost(1f)) * 130).toInt()
                    if (flashA > 4) {
                        p.shader = RadialGradient(
                            b.x, b.y, b.radius * 0.8f,
                            Color.argb(flashA, Color.red(b.color1), Color.green(b.color1), Color.blue(b.color1)),
                            Color.TRANSPARENT, Shader.TileMode.CLAMP
                        )
                        c.drawCircle(b.x, b.y, b.radius * 0.8f, p)
                        p.shader = null
                    }

                    val gravity = prog * prog * 48f
                    for (k in 0 until b.rays) {
                        val ang = (k.toFloat() / b.rays) * TWO_PI
                        val ringScale = if (k % 2 == 0) 1.0f else 0.62f
                        val dist = b.radius * ringScale * ease
                        val px = b.x + cos(ang) * dist
                        val py = b.y + sin(ang) * dist + gravity
                        val tx = b.x + cos(ang) * (dist * 0.82f)
                        val ty = b.y + sin(ang) * (dist * 0.82f) + gravity * 0.7f
                        val col = if (k % 2 == 0) b.color1 else b.color2
                        val alpha = (fade * 255).toInt().coerceIn(0, 255)
                        p.color = Color.argb((alpha * 0.55f).toInt(), Color.red(col), Color.green(col), Color.blue(col))
                        p.strokeWidth = 2.0f
                        c.drawLine(tx, ty, px, py, p)
                        p.color = Color.argb(alpha, Color.red(col), Color.green(col), Color.blue(col))
                        c.drawCircle(px, py, 2.6f * fade + 0.8f, p)
                    }
                }
            }

            // Dark silhouette horizon
            p.color = Color.rgb(5, 7, 14)
            c.drawRect(0f, h * 0.88f, w, h, p)
        }
    }

    // 4. Tranquil Moonlit Mountain Lake viewed from a Cozy Glowing Tent
    private class TentLakeRenderer(private val w: Float, private val h: Float) : SceneRenderer {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rng = Random(303)
        private val starX = FloatArray(55) { w * 0.20f + rng.nextFloat() * w * 0.60f }
        private val starY = FloatArray(55) { rng.nextFloat() * h * 0.45f }
        private val fireflyX = FloatArray(16) { w * 0.25f + rng.nextFloat() * w * 0.50f }
        private val fireflyY = FloatArray(16) { h * 0.56f + rng.nextFloat() * h * 0.28f }
        private val fireflyPhase = FloatArray(16) { rng.nextFloat() * TWO_PI }

        private val mtn = Path().apply {
            moveTo(0f, h * 0.56f)
            lineTo(w * 0.22f, h * 0.40f)
            lineTo(w * 0.38f, h * 0.50f)
            lineTo(w * 0.56f, h * 0.35f)
            lineTo(w * 0.76f, h * 0.48f)
            lineTo(w, h * 0.42f)
            lineTo(w, h * 0.56f)
            close()
        }

        private val tentLeft = Path().apply {
            moveTo(0f, 0f)
            lineTo(w * 0.50f, 0f)
            lineTo(w * 0.50f, h * 0.08f)
            quadTo(w * 0.24f, h * 0.46f, w * 0.14f, h)
            lineTo(0f, h)
            close()
        }

        private val tentRight = Path().apply {
            moveTo(w, 0f)
            lineTo(w * 0.50f, 0f)
            lineTo(w * 0.50f, h * 0.08f)
            quadTo(w * 0.76f, h * 0.46f, w * 0.86f, h)
            lineTo(w, h)
            close()
        }

        override fun draw(c: Canvas, t: Float) {
            // Night sky
            p.shader = LinearGradient(0f, 0f, 0f, h * 0.58f, Color.rgb(8, 16, 36), Color.rgb(22, 46, 74), Shader.TileMode.CLAMP)
            c.drawRect(0f, 0f, w, h * 0.58f, p)
            p.shader = null

            // Twinkling stars
            for (i in starX.indices) {
                val a = (110 + 110 * sin(t * TWO_PI * (1 + i % 2) + i)).toInt().coerceIn(40, 230)
                p.color = Color.argb(a, 225, 238, 255)
                c.drawCircle(starX[i], starY[i], 1.3f, p)
            }

            // Moon
            val mx = w * 0.50f
            val my = h * 0.24f
            p.shader = RadialGradient(mx, my, 90f, Color.argb(130, 215, 236, 255), Color.TRANSPARENT, Shader.TileMode.CLAMP)
            c.drawCircle(mx, my, 90f, p)
            p.shader = null
            p.color = Color.rgb(245, 250, 255)
            c.drawCircle(mx, my, 20f, p)

            // Distant mountains
            p.color = Color.rgb(15, 30, 48)
            c.drawPath(mtn, p)

            // Calm lake
            p.shader = LinearGradient(0f, h * 0.56f, 0f, h, Color.rgb(14, 34, 58), Color.rgb(6, 15, 28), Shader.TileMode.CLAMP)
            c.drawRect(0f, h * 0.56f, w, h, p)
            p.shader = null

            // Shimmering moon reflection ripples on water
            for (row in 0 until 18) {
                val ry = h * 0.58f + row * 12f
                val wave = sin(t * TWO_PI * 2f + row * 0.8f) * (8f + row * 0.8f)
                val halfW = (28f + row * 2.2f) * (0.75f + 0.25f * cos(t * TWO_PI + row))
                val alpha = (145 - row * 6).coerceIn(25, 160)
                p.color = Color.argb(alpha, 210, 232, 255)
                p.strokeWidth = 3.0f
                c.drawLine(mx + wave - halfW, ry, mx + wave + halfW, ry, p)
            }

            // Drifting fireflies over the shore
            for (i in fireflyX.indices) {
                val fx = fireflyX[i] + sin(t * TWO_PI + fireflyPhase[i]) * 26f
                val fy = fireflyY[i] + cos(t * TWO_PI + fireflyPhase[i]) * 14f
                val glow = 0.3f + 0.7f * (0.5f + 0.5f * sin(t * TWO_PI * 2f + fireflyPhase[i]))
                p.shader = RadialGradient(fx, fy, 12f, Color.argb((glow * 180).toInt(), 215, 255, 120), Color.TRANSPARENT, Shader.TileMode.CLAMP)
                c.drawCircle(fx, fy, 12f, p)
                p.shader = null
                p.color = Color.argb((glow * 255).toInt(), 240, 255, 175)
                c.drawCircle(fx, fy, 2.2f, p)
            }

            // Tent doorway canvas + warm lantern glow at top
            p.shader = LinearGradient(0f, 0f, w * 0.35f, h, Color.rgb(38, 22, 14), Color.rgb(18, 12, 10), Shader.TileMode.CLAMP)
            c.drawPath(tentLeft, p)
            p.shader = LinearGradient(w, 0f, w * 0.65f, h, Color.rgb(38, 22, 14), Color.rgb(18, 12, 10), Shader.TileMode.CLAMP)
            c.drawPath(tentRight, p)
            p.shader = null

            // Warm lantern glow from tent apex
            val lPulse = 0.9f + 0.1f * sin(t * TWO_PI * 3f)
            p.shader = RadialGradient(w * 0.5f, h * 0.08f, 115f * lPulse, Color.argb(120, 255, 188, 92), Color.TRANSPARENT, Shader.TileMode.CLAMP)
            c.drawCircle(w * 0.5f, h * 0.08f, 115f * lPulse, p)
            p.shader = null
            p.color = Color.rgb(255, 220, 130)
            c.drawCircle(w * 0.5f, h * 0.08f, 7f, p)

            // Tent floor shadow
            p.color = Color.rgb(20, 14, 11)
            c.drawRect(0f, h * 0.90f, w, h, p)
        }
    }

    // 5. Starry Night Planetarium
    private class StarsRenderer(private val w: Float, private val h: Float) : SceneRenderer {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rng = Random(42)
        private data class Star(val x: Float, val y: Float, val r: Float, val phase: Float, val freq: Int, val color: Int)
        private val stars = List(165) {
            val tint = when (it % 5) {
                0 -> Color.rgb(190, 220, 255)
                1 -> Color.rgb(255, 235, 195)
                else -> Color.rgb(245, 248, 255)
            }
            Star(rng.nextFloat() * w, rng.nextFloat() * h, 0.9f + rng.nextFloat() * 2.1f, rng.nextFloat() * TWO_PI, 1 + it % 3, tint)
        }

        override fun draw(c: Canvas, t: Float) {
            c.drawColor(Color.rgb(4, 6, 16))

            // Breathing nebula clouds
            val nx1 = w * (0.32f + 0.05f * sin(t * TWO_PI))
            val ny1 = h * (0.42f + 0.04f * cos(t * TWO_PI))
            p.shader = RadialGradient(nx1, ny1, 240f, Color.argb(75, 86, 48, 165), Color.TRANSPARENT, Shader.TileMode.CLAMP)
            c.drawCircle(nx1, ny1, 240f, p)

            val nx2 = w * (0.68f - 0.05f * sin(t * TWO_PI))
            val ny2 = h * (0.58f - 0.04f * cos(t * TWO_PI))
            p.shader = RadialGradient(nx2, ny2, 220f, Color.argb(65, 28, 120, 160), Color.TRANSPARENT, Shader.TileMode.CLAMP)
            c.drawCircle(nx2, ny2, 220f, p)
            p.shader = null

            // Twinkling stars
            for (s in stars) {
                val tw = 0.35f + 0.65f * (0.5f + 0.5f * sin(t * TWO_PI * s.freq + s.phase))
                p.color = Color.argb((tw * 255).toInt(), Color.red(s.color), Color.green(s.color), Color.blue(s.color))
                c.drawCircle(s.x, s.y, s.r, p)
            }

            // Shooting stars (2 per loop)
            drawMeteor(c, t, 0.15f, w * 0.15f, h * 0.12f, 260f, 120f)
            drawMeteor(c, t, 0.62f, w * 0.78f, h * 0.18f, -240f, 130f)
        }

        private fun drawMeteor(c: Canvas, t: Float, startT: Float, sx: Float, sy: Float, dx: Float, dy: Float) {
            val age = (t - startT + 1f) % 1f
            if (age > 0.08f) return
            val prog = age / 0.08f
            val hx = sx + dx * prog
            val hy = sy + dy * prog
            val tx = hx - dx * 0.18f
            val ty = hy - dy * 0.18f
            val alpha = (sin(prog * PI.toFloat()) * 240).toInt().coerceIn(0, 240)
            p.color = Color.argb(alpha, 235, 245, 255)
            p.strokeWidth = 2.4f
            c.drawLine(tx, ty, hx, hy, p)
            c.drawCircle(hx, hy, 2.5f, p)
        }
    }

    // 6. Glowing Deep Ocean Aquarium
    private class AquariumRenderer(private val w: Float, private val h: Float) : SceneRenderer {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rng = Random(505)
        private data class Fish(val y0: Float, val x0: Float, val dir: Int, val size: Float, val color: Int, val phase: Float)
        private val fishes = listOf(
            Fish(h * 0.28f, w * 0.1f, 1, 26f, Color.rgb(255, 145, 65), 0f),
            Fish(h * 0.44f, w * 0.6f, -1, 22f, Color.rgb(255, 215, 75), 1.4f),
            Fish(h * 0.62f, w * 0.3f, 1, 30f, Color.rgb(95, 235, 215), 2.8f),
            Fish(h * 0.36f, w * 0.8f, -1, 18f, Color.rgb(255, 110, 155), 4.1f),
            Fish(h * 0.72f, w * 0.5f, 1, 20f, Color.rgb(160, 215, 255), 5.0f)
        )
        private val bubX = FloatArray(45) { rng.nextFloat() * w }
        private val bubY = FloatArray(45) { rng.nextFloat() * h }
        private val bubR = FloatArray(45) { 2f + rng.nextFloat() * 4.5f }

        override fun draw(c: Canvas, t: Float) {
            p.shader = LinearGradient(0f, 0f, 0f, h, Color.rgb(6, 52, 92), Color.rgb(3, 14, 34), Shader.TileMode.CLAMP)
            c.drawRect(0f, 0f, w, h, p)
            p.shader = null

            // Sun rays from surface
            for (r in 0..3) {
                val rx = w * (0.18f + r * 0.22f) + sin(t * TWO_PI + r) * 28f
                val ray = Path().apply {
                    moveTo(rx - 22f, 0f)
                    lineTo(rx + 22f, 0f)
                    lineTo(rx + 85f, h)
                    lineTo(rx - 45f, h)
                    close()
                }
                p.color = Color.argb(18, 140, 230, 255)
                c.drawPath(ray, p)
            }

            // Glowing jellyfish
            drawJelly(c, w * 0.24f + sin(t * TWO_PI) * 30f, h * 0.42f + cos(t * TWO_PI * 2f) * 22f, t, Color.rgb(195, 120, 255))
            drawJelly(c, w * 0.74f + cos(t * TWO_PI) * 26f, h * 0.55f + sin(t * TWO_PI * 2f) * 20f, t + 0.4f, Color.rgb(90, 225, 255))

            // Swimming fish (wrap seamlessly around width + margin)
            val span = w + 120f
            for (f in fishes) {
                val rawX = (f.x0 + t * span * f.dir + span * 2f) % span - 60f
                val fy = f.y0 + sin(t * TWO_PI * 2f + f.phase) * 14f
                drawFish(c, rawX, fy, f.size, f.dir, f.color)
            }

            // Rising bubbles
            p.style = Paint.Style.STROKE
            p.strokeWidth = 1.6f
            for (i in bubX.indices) {
                val y = (bubY[i] - t * h + h) % h
                val x = bubX[i] + sin(t * TWO_PI * 2f + i) * 8f
                p.color = Color.argb(105, 190, 240, 255)
                c.drawCircle(x, y, bubR[i], p)
            }
            p.style = Paint.Style.FILL

            // Swaying kelp silhouettes at bottom
            for (k in 0..7) {
                val kx = w * (0.06f + k * 0.13f)
                val sway = sin(t * TWO_PI + k) * 18f
                p.color = Color.rgb(6, 38, 42)
                p.strokeWidth = 9f
                p.style = Paint.Style.STROKE
                val path = Path().apply {
                    moveTo(kx, h)
                    quadTo(kx + sway, h - 55f, kx - sway * 0.6f, h - 105f)
                }
                c.drawPath(path, p)
            }
            p.style = Paint.Style.FILL
        }

        private fun drawFish(c: Canvas, x: Float, y: Float, size: Float, dir: Int, color: Int) {
            p.color = color
            c.drawOval(x - size, y - size * 0.48f, x + size, y + size * 0.48f, p)
            val tail = Path().apply {
                moveTo(x - dir * size * 0.85f, y)
                lineTo(x - dir * size * 1.45f, y - size * 0.48f)
                lineTo(x - dir * size * 1.45f, y + size * 0.48f)
                close()
            }
            c.drawPath(tail, p)
            p.color = Color.rgb(12, 20, 30)
            c.drawCircle(x + dir * size * 0.45f, y - size * 0.12f, size * 0.11f, p)
        }

        private fun drawJelly(c: Canvas, x: Float, y: Float, t: Float, color: Int) {
            val pulse = 0.88f + 0.12f * sin(t * TWO_PI * 4f)
            p.shader = RadialGradient(x, y, 56f, Color.argb(95, Color.red(color), Color.green(color), Color.blue(color)), Color.TRANSPARENT, Shader.TileMode.CLAMP)
            c.drawCircle(x, y, 56f, p)
            p.shader = null
            p.color = Color.argb(190, Color.red(color), Color.green(color), Color.blue(color))
            c.drawArc(x - 26f * pulse, y - 22f, x + 26f * pulse, y + 20f, 180f, 180f, true, p)
            p.strokeWidth = 2.2f
            p.style = Paint.Style.STROKE
            for (i in -2..2) {
                val tx = x + i * 8f
                val sway = sin(t * TWO_PI * 3f + i) * 9f
                val path = Path().apply {
                    moveTo(tx, y)
                    quadTo(tx + sway, y + 24f, tx - sway * 0.7f, y + 48f)
                }
                c.drawPath(path, p)
            }
            p.style = Paint.Style.FILL
        }
    }

    // 7. Hypnotic Fractals / Kaleidoscope Mandala + Aurora
    private class FractalsRenderer(private val w: Float, private val h: Float) : SceneRenderer {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun draw(c: Canvas, t: Float) {
            c.drawColor(Color.rgb(5, 4, 14))
            val cx = w * 0.5f
            val cy = h * 0.5f
            val phase = t * TWO_PI

            // Morphing aurora glow background
            for (k in 0..2) {
                val gx = cx + cos(phase + k * 2.1f) * 160f
                val gy = cy + sin(phase * 2f + k * 2.1f) * 90f
                val col = Color.HSVToColor(90, floatArrayOf(((t * 360f + k * 120f) % 360f), 0.85f, 0.9f))
                p.shader = RadialGradient(gx, gy, 240f, col, Color.TRANSPARENT, Shader.TileMode.CLAMP)
                c.drawCircle(gx, gy, 240f, p)
            }
            p.shader = null

            // Recursive-style kaleidoscopic fractal petals
            p.style = Paint.Style.STROKE
            val rings = 10
            val petals = 12
            for (rIdx in 1..rings) {
                val normR = rIdx.toFloat() / rings
                val baseRadius = 22f + normR * 185f * (0.85f + 0.15f * sin(phase * 2f + rIdx))
                val hue = (t * 360f + rIdx * 28f) % 360f
                p.color = Color.HSVToColor(175, floatArrayOf(hue, 0.82f, 1.0f))
                p.strokeWidth = 2.6f - normR * 1.1f

                val spin = phase * (if (rIdx % 2 == 0) 1f else -1f)
                for (k in 0 until petals) {
                    val ang = spin + (k.toFloat() / petals) * TWO_PI
                    val px = cx + cos(ang) * baseRadius
                    val py = cy + sin(ang) * baseRadius
                    val subR = 12f + normR * 28f * (0.7f + 0.3f * cos(phase * 3f + k))
                    c.drawCircle(px, py, subR, p)
                }
            }
            p.style = Paint.Style.FILL
        }
    }

    // 8. Cozy Crackling Fireplace
    private class FireplaceRenderer(private val w: Float, private val h: Float) : SceneRenderer {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rng = Random(909)
        private val sparkX = FloatArray(45) { w * 0.25f + rng.nextFloat() * w * 0.50f }
        private val sparkY = FloatArray(45) { rng.nextFloat() * h }
        private val sparkSpeed = IntArray(45) { 1 + rng.nextInt(3) }

        override fun draw(c: Canvas, t: Float) {
            c.drawColor(Color.rgb(12, 6, 5))

            // Warm pulsing hearth glow
            val glowPulse = 0.88f + 0.12f * sin(t * TWO_PI * 5f)
            p.shader = RadialGradient(w * 0.5f, h * 0.78f, w * 0.55f * glowPulse, Color.argb(175, 255, 115, 25), Color.TRANSPARENT, Shader.TileMode.CLAMP)
            c.drawRect(0f, 0f, w, h, p)
            p.shader = null

            // Multi-layered flickering flames
            drawFlameLayer(c, t, 9, Color.argb(210, 220, 48, 12), 185f, 44f, 3)
            drawFlameLayer(c, t, 7, Color.argb(225, 255, 125, 20), 145f, 34f, 4)
            drawFlameLayer(c, t, 5, Color.argb(235, 255, 220, 85), 95f, 24f, 5)

            // Charred logs
            p.color = Color.rgb(34, 18, 12)
            c.drawRoundRect(w * 0.24f, h * 0.80f, w * 0.76f, h * 0.89f, 16f, 16f, p)
            p.color = Color.rgb(255, 95, 25)
            c.drawRoundRect(w * 0.30f, h * 0.87f, w * 0.70f, h * 0.91f, 8f, 8f, p)

            // Rising glowing embers
            for (i in sparkX.indices) {
                val y = (sparkY[i] - t * h * sparkSpeed[i] + h * 4f) % h
                val x = sparkX[i] + sin(t * TWO_PI * 2f + i) * 22f
                val alpha = ((y / h) * 240).toInt().coerceIn(20, 240)
                p.color = Color.argb(alpha, 255, 195, 80)
                c.drawCircle(x, y, 2.2f, p)
            }
        }

        private fun drawFlameLayer(c: Canvas, t: Float, count: Int, color: Int, maxH: Float, baseW: Float, freq: Int) {
            p.color = color
            for (i in 0 until count) {
                val frac = (i.toFloat() / (count - 1).coerceAtLeast(1)) - 0.5f
                val cx = w * 0.5f + frac * w * 0.38f
                val sway = sin(t * TWO_PI * freq + i * 1.3f) * 24f
                val height = maxH * (0.72f + 0.28f * cos(t * TWO_PI * (freq - 1) + i * 2.1f)) * (1f - abs(frac) * 0.55f)
                val baseY = h * 0.84f
                val path = Path().apply {
                    moveTo(cx - baseW, baseY)
                    quadTo(cx - baseW * 0.6f + sway * 0.4f, baseY - height * 0.55f, cx + sway, baseY - height)
                    quadTo(cx + baseW * 0.6f + sway * 0.4f, baseY - height * 0.55f, cx + baseW, baseY)
                    close()
                }
                c.drawPath(path, p)
            }
        }
    }

    // 9. Fighter Jet Flight Around Earth (Night -> Sunrise -> Noon -> Sunset -> Night)
    private class JetFlightRenderer(private val w: Float, private val h: Float) : SceneRenderer {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rng = Random(2026)

        private data class Cloud(val xFrac: Float, val z0: Float, val wScale: Float, val hScale: Float, val layer: Int)
        private data class CityDot(val xFrac: Float, val z0: Float, val size: Float)

        private val starsX = FloatArray(110) { rng.nextFloat() * w }
        private val starsY = FloatArray(110) { rng.nextFloat() * h * 0.56f }
        private val starsR = FloatArray(110) { 0.8f + rng.nextFloat() * 1.6f }

        private val clouds = List(38) {
            Cloud(
                xFrac = rng.nextFloat() * 2.2f - 1.1f,
                z0 = rng.nextFloat(),
                wScale = 0.6f + rng.nextFloat() * 1.1f,
                hScale = 0.5f + rng.nextFloat() * 0.7f,
                layer = it % 3
            )
        }

        private val cityDots = List(85) {
            CityDot(
                xFrac = rng.nextFloat() * 2.0f - 1.0f,
                z0 = rng.nextFloat(),
                size = 1.2f + rng.nextFloat() * 2.4f
            )
        }

        private fun lerpColor(c1: Int, c2: Int, f: Float): Int {
            val k = f.coerceIn(0f, 1f)
            val r = (Color.red(c1) + (Color.red(c2) - Color.red(c1)) * k).toInt()
            val g = (Color.green(c1) + (Color.green(c2) - Color.green(c1)) * k).toInt()
            val b = (Color.blue(c1) + (Color.blue(c2) - Color.blue(c1)) * k).toInt()
            return Color.rgb(r, g, b)
        }

        private fun samplePalette(t: Float, keys: IntArray): Int {
            val n = keys.size
            val pos = (t % 1f) * n
            val i0 = pos.toInt() % n
            val i1 = (i0 + 1) % n
            return lerpColor(keys[i0], keys[i1], pos - pos.toInt())
        }

        // Cycle keys: [0=Night, 1=Dawn, 2=Noon, 3=Golden Sunset, 4=Dusk]
        private val zenithKeys = intArrayOf(
            Color.rgb(4, 8, 22),
            Color.rgb(26, 36, 78),
            Color.rgb(18, 92, 188),
            Color.rgb(48, 28, 76),
            Color.rgb(12, 16, 42)
        )
        private val horizonKeys = intArrayOf(
            Color.rgb(14, 24, 52),
            Color.rgb(245, 118, 78),
            Color.rgb(142, 206, 250),
            Color.rgb(255, 96, 52),
            Color.rgb(42, 26, 68)
        )
        private val groundKeys = intArrayOf(
            Color.rgb(8, 14, 28),
            Color.rgb(44, 48, 70),
            Color.rgb(26, 78, 128),
            Color.rgb(58, 38, 52),
            Color.rgb(12, 18, 36)
        )
        private val cloudKeys = intArrayOf(
            Color.rgb(34, 46, 76),
            Color.rgb(255, 178, 140),
            Color.rgb(242, 248, 255),
            Color.rgb(255, 145, 108),
            Color.rgb(66, 52, 88)
        )

        override fun draw(c: Canvas, t: Float) {
            val skyTop = samplePalette(t, zenithKeys)
            val skyHor = samplePalette(t, horizonKeys)
            val groundCol = samplePalette(t, groundKeys)
            val cloudCol = samplePalette(t, cloudKeys)

            // Night factor (1 at night t~0/0.95, 0 at midday t~0.45)
            val sunElev = -cos(t * TWO_PI) // -1 at t=0 (midnight), +1 at t=0.5 (noon)
            val nightFactor = ((-sunElev + 0.15f) / 1.15f).coerceIn(0f, 1f)
            val horizonY = h * 0.50f

            // 1. Sky gradient
            p.shader = LinearGradient(0f, 0f, 0f, horizonY + 18f, skyTop, skyHor, Shader.TileMode.CLAMP)
            c.drawRect(0f, 0f, w, horizonY + 18f, p)
            p.shader = null

            // 2. Stars visible at night / dawn / dusk
            if (nightFactor > 0.05f) {
                for (i in starsX.indices) {
                    val tw = 0.55f + 0.45f * sin(t * TWO_PI * 4f + i)
                    val a = (nightFactor * tw * 235f).toInt().coerceIn(0, 240)
                    p.color = Color.argb(a, 232, 242, 255)
                    c.drawCircle(starsX[i], starsY[i], starsR[i], p)
                }
            }

            // 3. Sun & Moon orbiting across the sky
            val sunAngle = t * TWO_PI - PI.toFloat() / 2f
            val sunX = w * 0.5f + cos(sunAngle) * w * 0.44f
            val sunY = horizonY - sin(sunAngle) * h * 0.38f
            if (sunY < horizonY + 35f) {
                val sunR = 115f
                val sunColor = if (sunElev < 0.35f) Color.rgb(255, 145, 70) else Color.rgb(255, 245, 210)
                p.shader = RadialGradient(
                    sunX, sunY, sunR,
                    Color.argb(195, Color.red(sunColor), Color.green(sunColor), Color.blue(sunColor)),
                    Color.TRANSPARENT, Shader.TileMode.CLAMP
                )
                c.drawCircle(sunX, sunY, sunR, p)
                p.shader = null
                p.color = Color.rgb(255, 252, 235)
                c.drawCircle(sunX, sunY, 19f, p)
            }

            // Moon on opposite side
            val moonX = w * 0.5f - cos(sunAngle) * w * 0.42f
            val moonY = horizonY + sin(sunAngle) * h * 0.34f
            if (moonY < horizonY + 20f && nightFactor > 0.15f) {
                p.shader = RadialGradient(
                    moonX, moonY, 64f,
                    Color.argb((nightFactor * 120).toInt(), 210, 230, 255),
                    Color.TRANSPARENT, Shader.TileMode.CLAMP
                )
                c.drawCircle(moonX, moonY, 64f, p)
                p.shader = null
                p.color = Color.argb((nightFactor * 240).toInt(), 240, 248, 255)
                c.drawCircle(moonX, moonY, 13f, p)
            }

            // 4. Curved Earth surface & ocean below horizon
            val earthTop = horizonY - 4f
            p.shader = LinearGradient(
                0f, earthTop, 0f, h,
                lerpColor(skyHor, groundCol, 0.45f), groundCol, Shader.TileMode.CLAMP
            )
            val earthPath = Path().apply {
                moveTo(0f, earthTop + 14f)
                quadTo(w * 0.5f, earthTop - 16f, w, earthTop + 14f)
                lineTo(w, h)
                lineTo(0f, h)
                close()
            }
            c.drawPath(earthPath, p)
            p.shader = null

            // Atmospheric rim glow along planet curvature
            p.style = Paint.Style.STROKE
            p.strokeWidth = 6f
            p.color = Color.argb(110, Color.red(skyHor), Color.green(skyHor), Color.blue(skyHor))
            val rimPath = Path().apply {
                moveTo(0f, earthTop + 14f)
                quadTo(w * 0.5f, earthTop - 16f, w, earthTop + 14f)
            }
            c.drawPath(rimPath, p)
            p.style = Paint.Style.FILL

            // 5. Scrolling glowing city grids at night (3D perspective streaming toward camera!)
            if (nightFactor > 0.18f) {
                for (d in cityDots) {
                    val z = (d.z0 + t * 8f) % 1f // 0 = far horizon, 1 = under jet
                    val persp = z * z
                    val py = horizonY + 8f + persp * (h - horizonY + 12f)
                    val px = w * 0.5f + d.xFrac * w * (0.14f + persp * 0.78f)
                    val a = (nightFactor * (0.3f + 0.7f * z) * 235f).toInt().coerceIn(0, 245)
                    p.color = Color.argb(a, 255, 206, 118)
                    c.drawCircle(px, py, d.size * (0.5f + persp * 1.4f), p)
                }
            }

            // 6. Sun shimmer reflection on ocean during dawn / day / sunset
            if (sunY < horizonY + 25f) {
                for (row in 0 until 12) {
                    val ry = horizonY + 14f + row * 17f
                    val halfW = (24f + row * 7f) * (0.75f + 0.25f * sin(t * TWO_PI * 6f + row))
                    val alpha = (95 - row * 6).coerceIn(14, 95)
                    p.color = Color.argb(alpha, 255, 224, 155)
                    c.drawOval(sunX - halfW, ry - 2f, sunX + halfW, ry + 2.5f, p)
                }
            }

            // 7. Fast perspective cloud sea racing beneath the fighter jet
            val sortedClouds = clouds.sortedBy { ((it.z0 + t * (4f + it.layer * 2f)) % 1f) }
            for (cl in sortedClouds) {
                val speed = 4f + cl.layer * 2f
                val z = (cl.z0 + t * speed) % 1f
                val persp = z * z
                val cy = horizonY + 6f + persp * (h - horizonY + 45f)
                val cx = w * 0.5f + cl.xFrac * w * (0.15f + persp * 0.92f)
                val cw = (24f + persp * 155f) * cl.wScale
                val ch = (6f + persp * 34f) * cl.hScale
                val alpha = (sin(z * PI.toFloat()) * 175f).toInt().coerceIn(0, 185)
                p.color = Color.argb(alpha, Color.red(cloudCol), Color.green(cloudCol), Color.blue(cloudCol))
                c.drawOval(cx - cw * 0.5f, cy - ch * 0.5f, cx + cw * 0.5f, cy + ch * 0.5f, p)
            }

            // 8. Fighter Jet (sleek twin-tail chase view banking smoothly through the sky)
            val bankDeg = sin(t * TWO_PI * 2f) * 14f
            val jetX = w * 0.5f + sin(t * TWO_PI * 2f) * 38f
            val jetY = h * 0.62f + cos(t * TWO_PI * 3f) * 12f
            drawFighterJet(c, jetX, jetY, bankDeg, t, nightFactor, skyHor)
        }

        private fun drawFighterJet(
            c: Canvas,
            cx: Float,
            cy: Float,
            bankDeg: Float,
            t: Float,
            nightFactor: Float,
            rimLightColor: Int
        ) {
            c.save()
            c.translate(cx, cy)
            c.rotate(bankDeg)

            // Supersonic wingtip vapor trails streaming down/back
            p.style = Paint.Style.STROKE
            p.strokeWidth = 3.2f
            p.color = Color.argb(115, 235, 245, 255)
            c.drawLine(-114f, 34f, -138f, 165f, p)
            c.drawLine(114f, 34f, 138f, 165f, p)
            p.style = Paint.Style.FILL

            // Twin flickering afterburner plumes
            val burn = 0.85f + 0.15f * sin(t * TWO_PI * 24f)
            for (side in intArrayOf(-1, 1)) {
                val nx = side * 14f
                val ny = 42f
                p.shader = RadialGradient(
                    nx, ny + 20f, 34f * burn,
                    Color.argb(210, 255, 165, 60), Color.TRANSPARENT, Shader.TileMode.CLAMP
                )
                c.drawCircle(nx, ny + 20f, 34f * burn, p)
                p.shader = null

                // Outer orange jet cone
                val flameOuter = Path().apply {
                    moveTo(nx - 7f, ny)
                    lineTo(nx + 7f, ny)
                    lineTo(nx, ny + 54f * burn)
                    close()
                }
                p.color = Color.argb(220, 255, 130, 35)
                c.drawPath(flameOuter, p)

                // Inner electric blue-white core
                val flameCore = Path().apply {
                    moveTo(nx - 4.5f, ny)
                    lineTo(nx + 4.5f, ny)
                    lineTo(nx, ny + 30f * burn)
                    close()
                }
                p.color = Color.argb(245, 185, 238, 255)
                c.drawPath(flameCore, p)
            }

            // Main swept delta wings
            val bodyDark = lerpColor(Color.rgb(42, 48, 60), Color.rgb(18, 22, 32), nightFactor)
            val bodyHighlight = lerpColor(Color.rgb(92, 102, 118), rimLightColor, 0.35f)

            val wings = Path().apply {
                moveTo(0f, -68f)        // sharp nose
                lineTo(15f, -20f)
                lineTo(116f, 26f)       // right wingtip
                lineTo(112f, 38f)
                lineTo(36f, 28f)
                lineTo(54f, 44f)        // right tailplane
                lineTo(24f, 46f)
                lineTo(20f, 40f)
                lineTo(-20f, 40f)
                lineTo(-24f, 46f)
                lineTo(-54f, 44f)       // left tailplane
                lineTo(-36f, 28f)
                lineTo(-112f, 38f)
                lineTo(-116f, 26f)      // left wingtip
                lineTo(-15f, -20f)
                close()
            }
            p.color = bodyDark
            c.drawPath(wings, p)

            // Upper fuselage spine highlight
            val spine = Path().apply {
                moveTo(0f, -68f)
                lineTo(14f, -14f)
                lineTo(20f, 38f)
                lineTo(-20f, 38f)
                lineTo(-14f, -14f)
                close()
            }
            p.color = bodyHighlight
            c.drawPath(spine, p)

            // Twin angled vertical stabilizers (F-22 / Su-57 style)
            p.color = lerpColor(bodyDark, Color.BLACK, 0.25f)
            val finL = Path().apply {
                moveTo(-16f, 16f); lineTo(-34f, -12f); lineTo(-28f, 38f); lineTo(-14f, 38f); close()
            }
            val finR = Path().apply {
                moveTo(16f, 16f); lineTo(34f, -12f); lineTo(28f, 38f); lineTo(14f, 38f); close()
            }
            c.drawPath(finL, p)
            c.drawPath(finR, p)

            // Cockpit canopy tinted gold/blue
            p.color = Color.rgb(32, 42, 62)
            c.drawOval(-6.5f, -44f, 6.5f, -14f, p)
            p.color = Color.argb(145, 255, 220, 145)
            c.drawOval(-3.5f, -40f, 3.5f, -22f, p)

            // Wingtip navigation lights (Red left, Green right, subtle pulse)
            val navPulse = 0.65f + 0.35f * sin(t * TWO_PI * 10f)
            val navA = (navPulse * 255).toInt()
            p.color = Color.argb(navA, 255, 55, 55)
            c.drawCircle(-114f, 31f, 3.2f, p)
            p.color = Color.argb(navA, 60, 255, 110)
            c.drawCircle(114f, 31f, 3.2f, p)

            c.restore()
        }
    }

    // 10. Spinning Mirror Disco Ball with Sweeping Spotlights & Wall/Ceiling Reflections
    private class DiscoBallRenderer(private val w: Float, private val h: Float) : SceneRenderer {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rng = Random(1979)

        private val discoColors = intArrayOf(
            Color.rgb(255, 56, 175),  // hot pink
            Color.rgb(55, 225, 255),  // electric cyan
            Color.rgb(255, 215, 65),  // gold
            Color.rgb(165, 85, 255),  // violet
            Color.rgb(75, 255, 155),  // neon mint
            Color.rgb(255, 105, 55)   // tangerine
        )

        private data class Spot(
            val rowY: Float,
            val phase: Float,
            val speed: Int,
            val size: Float,
            val color: Int,
            val twinkleFreq: Int
        )

        private val spots = List(96) {
            Spot(
                rowY = rng.nextFloat() * h,
                phase = rng.nextFloat(),
                speed = 1 + (it % 2),
                size = 5.5f + rng.nextFloat() * 11f,
                color = discoColors[it % discoColors.size],
                twinkleFreq = 2 + (it % 4)
            )
        }

        override fun draw(c: Canvas, t: Float) {
            // Deep club dark backdrop
            c.drawColor(Color.rgb(5, 3, 12))

            val cx = w * 0.5f
            val cy = h * 0.44f
            val ballR = 86f
            val spin = t * TWO_PI * 2f // 2 full rotations per 16s loop

            // 1. Sweeping volumetric colored spotlight cones across the room
            for (b in 0 until 6) {
                val ang = spin * (if (b % 2 == 0) 0.5f else -0.5f) + b * (TWO_PI / 6f)
                val col = discoColors[b % discoColors.size]
                val reach = w * 0.72f
                val halfSpread = 0.14f
                val beam = Path().apply {
                    moveTo(cx, cy)
                    lineTo(cx + cos(ang - halfSpread) * reach, cy + sin(ang - halfSpread) * reach)
                    lineTo(cx + cos(ang + halfSpread) * reach, cy + sin(ang + halfSpread) * reach)
                    close()
                }
                p.shader = RadialGradient(
                    cx, cy, reach,
                    Color.argb(65, Color.red(col), Color.green(col), Color.blue(col)),
                    Color.TRANSPARENT, Shader.TileMode.CLAMP
                )
                c.drawPath(beam, p)
            }
            p.shader = null

            // 2. Orbiting mirror-ball light reflections sweeping across wall/ceiling
            val span = w + 80f
            for (s in spots) {
                val sx = ((s.phase + t * s.speed) % 1f) * span - 40f
                val sy = s.rowY + sin(t * TWO_PI * 2f + s.phase * TWO_PI) * 14f
                // Skip spots hidden right behind the ball
                val dx = sx - cx
                val dy = sy - cy
                if (dx * dx + dy * dy < (ballR + 10f) * (ballR + 10f)) continue

                val shimmer = 0.45f + 0.55f * (0.5f + 0.5f * sin(t * TWO_PI * s.twinkleFreq + s.phase * 12f))
                val glowR = s.size * 2.1f
                p.shader = RadialGradient(
                    sx, sy, glowR,
                    Color.argb((shimmer * 145).toInt(), Color.red(s.color), Color.green(s.color), Color.blue(s.color)),
                    Color.TRANSPARENT, Shader.TileMode.CLAMP
                )
                c.drawCircle(sx, sy, glowR, p)
                p.shader = null

                // Crisp angled mirror reflection tile
                c.save()
                c.translate(sx, sy)
                c.rotate(18f * sin(s.phase * TWO_PI))
                p.color = Color.argb((shimmer * 245).toInt(), Color.red(s.color), Color.green(s.color), Color.blue(s.color))
                val hs = s.size * 0.52f
                c.drawRoundRect(-hs, -hs * 0.78f, hs, hs * 0.78f, 2f, 2f, p)
                p.color = Color.argb((shimmer * 230).toInt(), 255, 255, 255)
                c.drawCircle(0f, 0f, hs * 0.42f, p)
                c.restore()
            }

            // 3. Hanging silver rod from top
            p.color = Color.rgb(170, 180, 198)
            p.strokeWidth = 4f
            c.drawLine(cx, 0f, cx, cy - ballR, p)

            // 4. Outer halo around disco ball
            val haloCol = discoColors[((t * 12f).toInt()) % discoColors.size]
            p.shader = RadialGradient(
                cx, cy, ballR * 1.65f,
                Color.argb(105, Color.red(haloCol), Color.green(haloCol), Color.blue(haloCol)),
                Color.TRANSPARENT, Shader.TileMode.CLAMP
            )
            c.drawCircle(cx, cy, ballR * 1.65f, p)
            p.shader = null

            // 5. 3D Mirror Ball sphere base
            p.color = Color.rgb(26, 28, 38)
            c.drawCircle(cx, cy, ballR, p)

            // 3D latitude/longitude spinning mirror facets
            val latSteps = 11
            val lonSteps = 22
            for (latIdx in 0 until latSteps) {
                val v0 = -0.88f + (latIdx.toFloat() / latSteps) * 1.76f
                val v1 = -0.88f + ((latIdx + 1).toFloat() / latSteps) * 1.76f
                val latMid = (v0 + v1) * 0.5f * (PI.toFloat() * 0.5f)
                val ringR = cos(latMid) * ballR
                val yTop = cy + sin(v0 * PI.toFloat() * 0.5f) * ballR
                val yBot = cy + sin(v1 * PI.toFloat() * 0.5f) * ballR

                for (lonIdx in 0 until lonSteps) {
                    val lon0 = (lonIdx.toFloat() / lonSteps) * TWO_PI + spin
                    val lon1 = ((lonIdx + 1).toFloat() / lonSteps) * TWO_PI + spin
                    val lonMid = (lon0 + lon1) * 0.5f
                    val zDepth = cos(lonMid) // > 0 means front-facing hemisphere!
                    if (zDepth <= 0.05f) continue

                    val x0 = cx + sin(lon0) * ringR
                    val x1 = cx + sin(lon1) * ringR
                    val left = minOf(x0, x1) + 0.7f
                    val right = maxOf(x0, x1) - 0.7f
                    if (right <= left) continue

                    val tileColor = discoColors[(latIdx * 5 + lonIdx * 3) % discoColors.size]
                    val spec = (0.5f + 0.5f * sin(lonMid * 3f + latIdx * 1.7f + spin * 2f)).pow(3f)
                    val shade = (0.28f + 0.72f * zDepth)

                    val r = (Color.red(tileColor) * shade * 0.65f + 255f * spec * 0.75f).toInt().coerceIn(0, 255)
                    val g = (Color.green(tileColor) * shade * 0.65f + 255f * spec * 0.75f).toInt().coerceIn(0, 255)
                    val b = (Color.blue(tileColor) * shade * 0.65f + 255f * spec * 0.75f).toInt().coerceIn(0, 255)
                    p.color = Color.rgb(r, g, b)
                    c.drawRect(left, yTop + 0.7f, right, yBot - 0.7f, p)

                    // Bright star-glint on peak specular facets
                    if (spec > 0.78f && zDepth > 0.45f) {
                        val gx = (left + right) * 0.5f
                        val gy = (yTop + yBot) * 0.5f
                        p.color = Color.argb(235, 255, 255, 255)
                        p.strokeWidth = 2.0f
                        c.drawLine(gx - 12f, gy, gx + 12f, gy, p)
                        c.drawLine(gx, gy - 12f, gx, gy + 12f, p)
                        c.drawCircle(gx, gy, 3.2f, p)
                    }
                }
            }
        }
    }

    // 11. Flying DMC-12 DeLorean over 80s Synthwave / Outrun Neon Grid
    private class DeloreanSynthwaveRenderer(private val w: Float, private val h: Float) : SceneRenderer {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rng = Random(1985)
        private val starX = FloatArray(85) { rng.nextFloat() * w }
        private val starY = FloatArray(85) { rng.nextFloat() * h * 0.46f }
        private val starR = FloatArray(85) { 0.8f + rng.nextFloat() * 1.4f }

        private val skyShader = LinearGradient(
            0f, 0f, 0f, h * 0.54f,
            intArrayOf(Color.rgb(8, 4, 28), Color.rgb(42, 10, 74), Color.rgb(168, 24, 112), Color.rgb(255, 72, 128)),
            floatArrayOf(0f, 0.42f, 0.80f, 1f),
            Shader.TileMode.CLAMP
        )

        private val mountainPts = floatArrayOf(
            0f, 0.52f,
            0.09f, 0.38f,
            0.18f, 0.48f,
            0.28f, 0.34f,
            0.39f, 0.49f,
            0.50f, 0.46f,
            0.61f, 0.49f,
            0.73f, 0.33f,
            0.83f, 0.46f,
            0.92f, 0.37f,
            1.0f, 0.52f
        )

        override fun draw(c: Canvas, t: Float) {
            val horizonY = h * 0.52f
            val cx = w * 0.5f

            // 1. Outrun twilight sky
            p.shader = skyShader
            c.drawRect(0f, 0f, w, horizonY, p)
            p.shader = null

            // Stars in upper sky
            for (i in starX.indices) {
                val tw = 0.45f + 0.55f * sin(t * TWO_PI * (1 + i % 3) + i)
                p.color = Color.argb((tw * 210).toInt(), 240, 225, 255)
                c.drawCircle(starX[i], starY[i], starR[i], p)
            }

            // 2. Giant Striped Outrun Sun
            val sunR = 112f
            val sunY = horizonY - 26f
            // Outer neon halo
            p.shader = RadialGradient(
                cx, sunY, sunR * 1.65f,
                Color.argb(145, 255, 65, 165), Color.TRANSPARENT, Shader.TileMode.CLAMP
            )
            c.drawCircle(cx, sunY, sunR * 1.65f, p)
            // Sun disc gradient
            p.shader = LinearGradient(
                cx, sunY - sunR, cx, sunY + sunR,
                intArrayOf(Color.rgb(255, 240, 95), Color.rgb(255, 130, 55), Color.rgb(255, 32, 135)),
                floatArrayOf(0f, 0.52f, 1f), Shader.TileMode.CLAMP
            )
            c.save()
            c.clipRect(0f, 0f, w, horizonY)
            c.drawCircle(cx, sunY, sunR, p)
            p.shader = null

            // Iconic horizontal synthwave cutouts across lower half of sun
            p.color = Color.rgb(92, 14, 78)
            for (s in 0 until 7) {
                val stripeY = sunY + 6f + s * 13.5f
                val stripeH = 2.0f + s * 0.95f
                c.drawRect(cx - sunR - 4f, stripeY, cx + sunR + 4f, stripeY + stripeH, p)
            }
            c.restore()

            // 3. Wireframe Neon Mountain Silhouette
            val mPath = Path().apply {
                moveTo(0f, horizonY)
                for (i in mountainPts.indices step 2) {
                    lineTo(mountainPts[i] * w, mountainPts[i + 1] * h)
                }
                lineTo(w, horizonY)
                close()
            }
            p.color = Color.rgb(14, 6, 32)
            c.drawPath(mPath, p)

            p.style = Paint.Style.STROKE
            p.strokeWidth = 2.2f
            p.color = Color.rgb(65, 235, 255)
            val ridgePath = Path().apply {
                for (i in mountainPts.indices step 2) {
                    val mx = mountainPts[i] * w
                    val my = mountainPts[i + 1] * h
                    if (i == 0) moveTo(mx, my) else lineTo(mx, my)
                }
            }
            c.drawPath(ridgePath, p)
            // Subtle inner wireframe ridges
            p.strokeWidth = 1.2f
            p.color = Color.argb(120, 255, 65, 210)
            for (i in 2 until mountainPts.size - 2 step 4) {
                val px = mountainPts[i] * w
                val py = mountainPts[i + 1] * h
                c.drawLine(px, py, px - 22f, horizonY, p)
                c.drawLine(px, py, px + 26f, horizonY, p)
            }
            p.style = Paint.Style.FILL

            // 4. Deep Synthwave Ground & 3D Perspective Neon Laser Grid
            p.shader = LinearGradient(0f, horizonY, 0f, h, Color.rgb(24, 6, 48), Color.rgb(7, 3, 18), Shader.TileMode.CLAMP)
            c.drawRect(0f, horizonY, w, h, p)
            p.shader = null

            // Bright horizon laser bar
            p.shader = LinearGradient(0f, horizonY - 4f, 0f, horizonY + 14f, Color.argb(220, 255, 70, 200), Color.TRANSPARENT, Shader.TileMode.CLAMP)
            c.drawRect(0f, horizonY - 3f, w, horizonY + 14f, p)
            p.shader = null

            p.style = Paint.Style.STROKE
            // Converging perspective vertical grid lines
            val numVLines = 18
            for (i in -numVLines / 2..numVLines / 2) {
                val topX = cx + i * 24f
                val botX = cx + i * 168f
                p.strokeWidth = if (abs(i) <= 1) 2.2f else 1.5f
                p.color = if (i % 2 == 0) Color.argb(185, 255, 45, 195) else Color.argb(150, 50, 235, 255)
                c.drawLine(topX, horizonY, botX, h, p)
            }

            // Racing horizontal grid lines (seamless 12-cycle scroll!)
            val numHLines = 14
            val scroll = (t * 12f) % 1f
            for (i in 0 until numHLines) {
                val z = (i.toFloat() + scroll) / numHLines.toFloat()
                val persp = z * z * z
                val y = horizonY + persp * (h - horizonY)
                p.strokeWidth = 1.0f + persp * 2.2f
                val alpha = (60 + persp * 195).toInt().coerceIn(40, 255)
                p.color = Color.argb(alpha, 55, 238, 255)
                c.drawLine(0f, y, w, y, p)
            }
            p.style = Paint.Style.FILL

            // 5. Flying Hover-DeLorean (Back to the Future Part II chase view)
            val hoverY = h * 0.68f + sin(t * TWO_PI * 3f) * 10f
            val hoverX = cx + sin(t * TWO_PI * 2f) * 34f
            val bank = sin(t * TWO_PI * 2f) * 6.5f
            drawHoverDelorean(c, hoverX, hoverY, bank, t)
        }

        private fun drawHoverDelorean(c: Canvas, cx: Float, cy: Float, bankDeg: Float, t: Float) {
            // Neon cyan undercarriage glow reflected onto the laser grid below
            val pulse = 0.85f + 0.15f * sin(t * TWO_PI * 16f)
            p.shader = RadialGradient(
                cx, cy + 56f, 110f * pulse,
                Color.argb(135, 45, 235, 255), Color.TRANSPARENT, Shader.TileMode.CLAMP
            )
            c.drawOval(cx - 115f, cy + 32f, cx + 115f, cy + 78f, p)
            p.shader = null

            c.save()
            c.translate(cx, cy)
            c.rotate(bankDeg)

            // Twin electric-blue / orange 88-MPH hover exhaust trails behind rear vents
            for (side in intArrayOf(-1, 1)) {
                val vx = side * 34f
                val vy = 6f
                val trailLen = 78f * pulse
                p.shader = LinearGradient(
                    vx, vy, vx + side * 12f, vy + trailLen,
                    Color.argb(235, 95, 245, 255), Color.TRANSPARENT, Shader.TileMode.CLAMP
                )
                val plume = Path().apply {
                    moveTo(vx - 11f, vy)
                    lineTo(vx + 11f, vy)
                    lineTo(vx + side * 16f, vy + trailLen)
                    lineTo(vx + side * 4f, vy + trailLen)
                    close()
                }
                c.drawPath(plume, p)
                p.shader = null

                // Fiery core inside reactor thruster
                p.color = Color.argb(220, 255, 165, 65)
                c.drawOval(vx - 8f, vy - 2f, vx + 8f, vy + 18f * pulse, p)
                p.color = Color.rgb(220, 252, 255)
                c.drawOval(vx - 5f, vy, vx + 5f, vy + 9f, p)
            }

            // Folded horizontal glowing hover-wheels underneath!
            for (side in intArrayOf(-1, 1)) {
                val wx = side * 72f
                val wy = 34f
                p.shader = RadialGradient(
                    wx, wy + 6f, 30f * pulse,
                    Color.argb(185, 50, 235, 255), Color.TRANSPARENT, Shader.TileMode.CLAMP
                )
                c.drawCircle(wx, wy + 6f, 30f * pulse, p)
                p.shader = null
                p.color = Color.rgb(24, 28, 38)
                c.drawRoundRect(wx - 22f, wy - 5f, wx + 22f, wy + 7f, 4f, 4f, p)
                p.color = Color.rgb(120, 248, 255)
                c.drawRect(wx - 16f, wy + 3f, wx + 16f, wy + 7f, p)
            }

            // Lower rear bumper (dark charcoal)
            p.color = Color.rgb(26, 26, 36)
            c.drawRoundRect(-88f, 14f, 88f, 34f, 6f, 6f, p)

            // Main brushed stainless-steel rear body (classic wedge shape)
            val bodyPath = Path().apply {
                moveTo(-88f, 16f)
                lineTo(-82f, -12f)
                lineTo(-58f, -44f)
                lineTo(58f, -44f)
                lineTo(82f, -12f)
                lineTo(88f, 16f)
                close()
            }
            p.shader = LinearGradient(
                0f, -44f, 0f, 18f,
                intArrayOf(Color.rgb(205, 195, 225), Color.rgb(128, 124, 152), Color.rgb(58, 52, 82)),
                floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
            )
            c.drawPath(bodyPath, p)
            p.shader = null

            // Pink/cyan synthwave rim highlight along roof & shoulders
            p.style = Paint.Style.STROKE
            p.strokeWidth = 2.0f
            p.color = Color.argb(190, 255, 110, 215)
            c.drawLine(-58f, -44f, 58f, -44f, p)
            p.color = Color.argb(180, 80, 240, 255)
            c.drawLine(-82f, -12f, 82f, -12f, p)
            p.style = Paint.Style.FILL

            // Iconic black rear window louvers (жалюзи)
            val louverBg = Path().apply {
                moveTo(-54f, -41f)
                lineTo(54f, -41f)
                lineTo(66f, -14f)
                lineTo(-66f, -14f)
                close()
            }
            p.color = Color.rgb(16, 14, 28)
            c.drawPath(louverBg, p)
            p.color = Color.rgb(74, 70, 96)
            for (slat in 0 until 5) {
                val sy = -38f + slat * 5.2f
                val inset = 54f + slat * 2.4f
                c.drawRect(-inset, sy, inset, sy + 2.2f, p)
            }

            // Twin Time-Machine rear reactor exhaust vents (flux vents)
            p.color = Color.rgb(36, 40, 56)
            c.drawRoundRect(-48f, -16f, -20f, 6f, 3f, 3f, p)
            c.drawRoundRect(20f, -16f, 48f, 6f, 3f, 3f, p)
            p.color = Color.rgb(95, 242, 255)
            c.drawRect(-44f, -10f, -24f, -5f, p)
            c.drawRect(24f, -10f, 44f, -5f, p)

            // Iconic glowing DeLorean grid taillights + red aura
            p.shader = RadialGradient(-62f, 4f, 38f, Color.argb(145, 255, 24, 58), Color.TRANSPARENT, Shader.TileMode.CLAMP)
            c.drawCircle(-62f, 4f, 38f, p)
            p.shader = RadialGradient(62f, 4f, 38f, Color.argb(145, 255, 24, 58), Color.TRANSPARENT, Shader.TileMode.CLAMP)
            c.drawCircle(62f, 4f, 38f, p)
            p.shader = null

            // Left & right taillight housings
            for (side in intArrayOf(-1, 1)) {
                val left = if (side < 0) -82f else 36f
                val right = if (side < 0) -36f else 82f
                p.color = Color.rgb(255, 34, 64)
                c.drawRect(left, -4f, right, 10f, p)
                p.color = Color.rgb(255, 185, 55)
                val amberL = if (side < 0) -82f else 66f
                val amberR = if (side < 0) -66f else 82f
                c.drawRect(amberL, -4f, amberR, 3f, p)
                // Black grid dividers on taillights
                p.color = Color.rgb(20, 14, 24)
                c.drawRect(left, 2.5f, right, 4f, p)
            }

            // OUTATIME glowing license plate in center!
            p.color = Color.rgb(245, 240, 225)
            c.drawRoundRect(-18f, 16f, 18f, 29f, 2f, 2f, p)
            p.color = Color.rgb(255, 85, 45)
            c.drawRect(-14f, 20f, 14f, 25f, p)

            c.restore()
        }
    }
}
