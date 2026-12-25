package com.cinemood.aircast.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.cinemood.aircast.databinding.ActivityDrawBinding
import com.cinemood.aircast.media.SilentAudioHelper
import com.cinemood.aircast.service.CastService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File

data class DoodleStroke(
    val points: MutableList<PointF>,
    val color: Int,
    val widthNorm: Float,
    val neonGlow: Boolean,
    val isEraser: Boolean = false
)

class DrawCastActivity : AppCompatActivity() {

    private lateinit var binding: ActivityDrawBinding
    private lateinit var doodleView: DoodleCanvasView

    private var liveEnabled = true
    private var debounceSendJob: Job? = null

    // Crocodile / Pictionary mode state (secret word stays ONLY on phone screen!)
    private var crocodileMode = false
    private var crocDiff = 1 // 0=Kids, 1=Normal, 2=Hard
    private var crocWord = ""
    private var crocScoreA = 0
    private var crocScoreB = 0
    private var crocTurnA = true
    private var crocSecondsLeft = 60
    private var crocTimerJob: Job? = null

    private val kidsWords = listOf(
        "Кот", "Собака", "Слон", "Жираф", "Пингвин", "Бабочка", "Рыбка", "Черепаха",
        "Солнце", "Ракета", "Машина", "Самолёт", "Корабль", "Поезд", "Велосипед",
        "Дом", "Ёлка", "Снеговик", "Зонтик", "Торт", "Пицца", "Мороженое", "Яблоко",
        "Арбуз", "Банан", "Гриб", "Цветок", "Радуга", "Звезда", "Луна", "Замок",
        "Робот", "Динозавр", "Дракон", "Пчела", "Паук", "Лягушка", "Сова", "Кит", "Осьминог"
    )
    private val normalWords = listOf(
        "Космонавт", "Подводная лодка", "Маяк", "Вулкан", "Водопад", "Компас", "Телескоп",
        "Гитара", "Пианино", "Барабан", "Скейтборд", "Парашют", "Воздушный шар", "Палатка",
        "Костёр", "Рыбалка", "Сноуборд", "Шахматы", "Фотоаппарат", "Проектор", "Наушники",
        "Будильник", "Микроскоп", "Светофор", "Мост", "Небоскрёб", "Пирамида", "Кактус",
        "Пальма", "Айсберг", "Торнадо", "Молния", "Фейерверк", "Скрипка", "Рюкзак",
        "Чемодан", "Ключ", "Замок", "Корона", "Пират", "Ниндзя", "Фокусник", "Пожарный"
    )
    private val hardWords = listOf(
        "Гравитация", "Машина времени", "Телепортация", "Эволюция", "Горизонт", "Эхо",
        "Бессонница", "Ностальгия", "Иллюзия", "Лабиринт", "Зеркало", "Тень", "Мираж",
        "Северное сияние", "Чёрная дыра", "Искусственный интеллект", "Wi-Fi", "Синхронизация",
        "Пароль", "Очередь", "Пробка на дороге", "Отпуск", "Понедельник", "Бумеранг",
        "Эффект домино", "Прятки", "Караоке", "Детектив", "Сюрприз", "Компромисс"
    )

    private val paletteColors = intArrayOf(
        Color.rgb(255, 255, 255), // White
        Color.rgb(255, 70, 95),   // Neon Red
        Color.rgb(255, 165, 50),  // Orange
        Color.rgb(255, 230, 75),  // Yellow
        Color.rgb(65, 238, 145),  // Neon Green
        Color.rgb(55, 225, 255),  // Electric Cyan
        Color.rgb(108, 140, 255), // Blue
        Color.rgb(255, 85, 220),  // Magenta
        Color.TRANSPARENT         // Eraser sentinel
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDrawBinding.inflate(layoutInflater)
        setContentView(binding.root)

        doodleView = DoodleCanvasView(this) { isStrokeFinished ->
            if (!liveEnabled) return@DoodleCanvasView
            // Cancel pending update while actively drawing so the cube NEVER blinks mid-stroke;
            // send smoothly once after a short 900ms pause when the finger lifts!
            debounceSendJob?.cancel()
            if (isStrokeFinished) {
                debounceSendJob = lifecycleScope.launch {
                    delay(900L)
                    sendSnapshotToCube()
                }
            }
        }
        binding.canvasHost.addView(
            doodleView,
            android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        setupPalette()
        setupControls()

        crocodileMode = intent.getBooleanExtra(EXTRA_CROCODILE_MODE, false)
        if (crocodileMode) {
            setupCrocodileMode()
        }
    }

    private fun setupCrocodileMode() {
        binding.barCrocodile.visibility = View.VISIBLE
        binding.tvDrawStatus.text = "🐊 Рисуйте загаданное слово — оно видно ТОЛЬКО на телефоне!"
        binding.btnCrocDiff.setOnClickListener {
            crocDiff = (crocDiff + 1) % 3
            binding.btnCrocDiff.text = when (crocDiff) {
                0 -> "Детские"
                1 -> "Обычн."
                else -> "Сложные"
            }
            nextCrocodileRound(keepTurn = true)
        }
        binding.btnCrocSkip.setOnClickListener {
            crocTurnA = !crocTurnA
            nextCrocodileRound(keepTurn = true)
        }
        binding.btnCrocGuessed.setOnClickListener {
            if (crocTurnA) crocScoreA++ else crocScoreB++
            val revealed = crocWord
            val team = if (crocTurnA) "Команда A" else "Команда B"
            crocTurnA = !crocTurnA
            sendCrocodileBanner("🎉 УГАДАЛИ! ($team +1)", revealed)
            lifecycleScope.launch {
                delay(2400L)
                nextCrocodileRound(keepTurn = true)
            }
        }
        nextCrocodileRound(keepTurn = true)
    }

    private fun nextCrocodileRound(keepTurn: Boolean) {
        if (!keepTurn) crocTurnA = !crocTurnA
        val pool = when (crocDiff) {
            0 -> kidsWords
            1 -> normalWords
            else -> hardWords
        }
        crocWord = pool.random()
        crocSecondsLeft = 60
        doodleView.clearAll()
        updateCrocodileUi()
        sendSnapshotToCube()

        crocTimerJob?.cancel()
        crocTimerJob = lifecycleScope.launch {
            while (crocSecondsLeft > 0) {
                delay(1000L)
                crocSecondsLeft--
                updateCrocodileUi()
            }
            val revealed = crocWord
            sendCrocodileBanner("⏰ ВРЕМЯ ВЫШЛО!", "Было слово: $revealed")
            delay(2500L)
            crocTurnA = !crocTurnA
            nextCrocodileRound(keepTurn = true)
        }
    }

    private fun updateCrocodileUi() {
        val turn = if (crocTurnA) "Ход A" else "Ход B"
        binding.tvCrocWord.text = "🐊 $crocWord"
        binding.tvCrocTimer.text = "⏱ ${crocSecondsLeft}с"
        binding.tvCrocScore.text = "Счёт: A $crocScoreA : $crocScoreB B ($turn)"
    }

    private fun sendCrocodileBanner(headline: String, subtitle: String) {
        lifecycleScope.launch(Dispatchers.Default) {
            val bmp = Bitmap.createBitmap(854, 480, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            c.drawColor(Color.rgb(16, 12, 32))
            val p1 = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(61, 213, 152)
                textSize = 54f
                textAlign = Paint.Align.CENTER
                isFakeBoldText = true
            }
            val p2 = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(255, 224, 102)
                textSize = 64f
                textAlign = Paint.Align.CENTER
                isFakeBoldText = true
            }
            val p3 = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(180, 190, 215)
                textSize = 32f
                textAlign = Paint.Align.CENTER
            }
            c.drawText(headline, 427f, 175f, p1)
            c.drawText(subtitle, 427f, 275f, p2)
            c.drawText("Счёт: Команда A  $crocScoreA : $crocScoreB  Команда B", 427f, 375f, p3)
            val baos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 86, baos)
            bmp.recycle()
            CastService.sendLiveDoodleFrame(this@DrawCastActivity, baos.toByteArray())
        }
    }

    private fun setupPalette() {
        val swatchViews = mutableListOf<View>()

        fun updateSelection(selectedIdx: Int) {
            swatchViews.forEachIndexed { idx, v ->
                val col = paletteColors[idx]
                val isEraser = col == Color.TRANSPARENT
                val bg = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(if (isEraser) Color.rgb(65, 70, 88) else col)
                    val strokeW = if (idx == selectedIdx) 7 else 2
                    val strokeC = if (idx == selectedIdx) Color.WHITE else Color.rgb(90, 96, 118)
                    setStroke(strokeW, strokeC)
                }
                v.background = bg
            }
        }

        paletteColors.forEachIndexed { idx, col ->
            val sizePx = (34 * resources.displayMetrics.density).toInt()
            val marginPx = (4 * resources.displayMetrics.density).toInt()
            val v = android.widget.TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(sizePx, sizePx).apply {
                    setMargins(marginPx, 0, marginPx, 0)
                }
                gravity = android.view.Gravity.CENTER
                if (col == Color.TRANSPARENT) {
                    text = "⌫"
                    setTextColor(Color.WHITE)
                    textSize = 13f
                }
                setOnClickListener {
                    if (col == Color.TRANSPARENT) {
                        doodleView.eraserMode = true
                    } else {
                        doodleView.eraserMode = false
                        doodleView.brushColor = col
                    }
                    updateSelection(idx)
                }
            }
            swatchViews.add(v)
            binding.rowColors.addView(v)
        }

        // Default to Electric Cyan
        doodleView.brushColor = paletteColors[5]
        updateSelection(5)
    }

    private fun setupControls() {
        binding.btnDrawBack.setOnClickListener { finish() }

        binding.btnDrawLive.setOnClickListener {
            liveEnabled = !liveEnabled
            binding.btnDrawLive.text = if (liveEnabled) "⚡ Авто" else "⚡ Ручной"
            if (liveEnabled) sendSnapshotToCube()
        }

        binding.btnDrawSendNow.setOnClickListener {
            debounceSendJob?.cancel()
            sendSnapshotToCube()
        }

        binding.btnDrawUndo.setOnClickListener {
            if (doodleView.undo() && liveEnabled) {
                sendSnapshotToCube()
            }
        }

        binding.btnDrawClear.setOnClickListener {
            doodleView.clearAll()
            if (liveEnabled) sendSnapshotToCube()
        }

        binding.btnSizeThin.setOnClickListener { doodleView.brushWidthNorm = 0.008f }
        binding.btnSizeMed.setOnClickListener { doodleView.brushWidthNorm = 0.017f }
        binding.btnSizeThick.setOnClickListener { doodleView.brushWidthNorm = 0.032f }

        binding.btnNeon.setOnClickListener {
            doodleView.neonGlow = !doodleView.neonGlow
            binding.btnNeon.text = if (doodleView.neonGlow) "✨ Неон" else "Обычн."
        }

        binding.btnBgToggle.setOnClickListener {
            doodleView.darkBackground = !doodleView.darkBackground
            binding.btnBgToggle.text = if (doodleView.darkBackground) "🌙 Тёмный" else "☀ Белый"
            if (liveEnabled) sendSnapshotToCube()
        }

        binding.btnDrawAnimate.setOnClickListener {
            val snapshot = doodleView.copyStrokes()
            if (snapshot.isEmpty()) {
                Toast.makeText(this, "Сначала нарисуйте что-нибудь!", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val darkBg = doodleView.darkBackground
            val rot = CastService.state.value.rotationDeg
            binding.btnDrawAnimate.isEnabled = false
            binding.tvDrawStatus.text = "Создаю мультик рисования…"

            lifecycleScope.launch {
                try {
                    val mp4 = withContext(Dispatchers.Default) {
                        encodeDoodleAnimation(snapshot, darkBg, rot)
                    }
                    CastService.sendCommand(this@DrawCastActivity, CastService.ACTION_CAST_DOODLE_VIDEO) {
                        putExtra(CastService.EXTRA_FILE_PATH, mp4.absolutePath)
                    }
                    startActivity(
                        Intent(this@DrawCastActivity, MainActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                        }
                    )
                    finish()
                } catch (e: Exception) {
                    binding.btnDrawAnimate.isEnabled = true
                    binding.tvDrawStatus.text = "Ошибка: ${e.message}"
                }
            }
        }
    }

    private fun sendSnapshotToCube() {
        val snapshot = doodleView.copyStrokes()
        val darkBg = doodleView.darkBackground
        val hudLine = if (crocodileMode) {
            val turn = if (crocTurnA) "A" else "B"
            "🐊 КРОКОДИЛ   |   A $crocScoreA : $crocScoreB B   |   Ход: $turn"
        } else null

        lifecycleScope.launch(Dispatchers.Default) {
            val bmp = Bitmap.createBitmap(854, 480, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            drawDoodleToCanvas(canvas, 854f, 480f, snapshot, darkBg, maxPointsToDraw = Int.MAX_VALUE)
            if (hudLine != null) {
                val barP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(170, 12, 14, 24) }
                canvas.drawRect(0f, 0f, 854f, 38f, barP)
                val txtP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.rgb(220, 230, 255)
                    textSize = 22f
                    textAlign = Paint.Align.CENTER
                    isFakeBoldText = true
                }
                canvas.drawText(hudLine, 427f, 27f, txtP)
            }
            val baos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 84, baos)
            bmp.recycle()
            CastService.sendLiveDoodleFrame(this@DrawCastActivity, baos.toByteArray())
        }
    }

    /**
     * Renders the user's strokes progressively stroke-by-stroke into a smooth 768x432 H.264 MP4
     * so the drawing literally draws itself on the wall/ceiling!
     */
    private fun encodeDoodleAnimation(
        strokes: List<DoodleStroke>,
        darkBg: Boolean,
        rotationClockwiseDeg: Int
    ): File {
        val w = 768
        val h = 432
        val fps = 24
        val drawFrames = fps * 6   // 6s progressive drawing
        val holdFrames = fps * 3   // 3s hold finished artwork
        val totalFrames = drawFrames + holdFrames

        val totalPoints = strokes.sumOf { it.points.size }.coerceAtLeast(1)
        val normRot = ((rotationClockwiseDeg % 360) + 360) % 360
        val swapDims = (normRot == 90 || normRot == 270)
        val encW = if (swapDims) h else w
        val encH = if (swapDims) w else h

        val dir = File(cacheDir, "aircast_doodle").apply { mkdirs() }
        val outFile = File(dir, "doodle_anim.mp4")
        if (outFile.exists()) outFile.delete()

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, encW, encH).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 1_400_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        }

        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val silentAudio = SilentAudioHelper.encodeSilentAac(totalFrames / fps)
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var trackIndex = -1
        var audioTrackIndex = -1
        var encodedFrames = 0L
        val frameDurationUs = 1_000_000L / fps
        val bufferInfo = MediaCodec.BufferInfo()

        fun drain(eos: Boolean) {
            if (eos) encoder.signalEndOfInputStream()
            while (true) {
                val idx = encoder.dequeueOutputBuffer(bufferInfo, if (eos) 10_000L else 0L)
                when {
                    idx == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!eos) break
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
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    }
                }
            }
        }

        try {
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = encoder.createInputSurface()
            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            encoder.start()

            for (frame in 0 until totalFrames) {
                val ptsToDraw = if (frame < drawFrames) {
                    (((frame + 1).toFloat() / drawFrames) * totalPoints).toInt().coerceAtLeast(1)
                } else {
                    Int.MAX_VALUE
                }

                val canvas = surface.lockCanvas(null)
                try {
                    canvas.save()
                    when (normRot) {
                        90 -> { canvas.translate(encW.toFloat(), 0f); canvas.rotate(90f) }
                        180 -> { canvas.translate(encW.toFloat(), encH.toFloat()); canvas.rotate(180f) }
                        270 -> { canvas.translate(0f, encH.toFloat()); canvas.rotate(270f) }
                    }
                    drawDoodleToCanvas(canvas, w.toFloat(), h.toFloat(), strokes, darkBg, ptsToDraw)
                    canvas.restore()
                } finally {
                    surface.unlockCanvasAndPost(canvas)
                }
                drain(false)
            }
            drain(true)
            surface.release()
        } finally {
            try { encoder.stop() } catch (_: Exception) {}
            try { encoder.release() } catch (_: Exception) {}
            try { if (muxerStarted) muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
        }
        return outFile
    }

    companion object {
        const val EXTRA_CROCODILE_MODE = "extra_crocodile_mode"

        fun drawDoodleToCanvas(
            c: Canvas,
            w: Float,
            h: Float,
            strokes: List<DoodleStroke>,
            darkBg: Boolean,
            maxPointsToDraw: Int
        ) {
            val bgColor = if (darkBg) Color.rgb(6, 7, 14) else Color.rgb(248, 249, 252)
            c.drawColor(bgColor)

            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }
            val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }

            var remaining = maxPointsToDraw
            for (s in strokes) {
                if (remaining <= 0) break
                val pts = s.points
                if (pts.isEmpty()) continue
                val count = minOf(pts.size, remaining)
                remaining -= count

                val drawColor = if (s.isEraser) bgColor else s.color
                val strokePx = (s.widthNorm * h).coerceAtLeast(3f)

                val path = Path()
                path.moveTo(pts[0].x * w, pts[0].y * h)
                if (count == 1) {
                    path.lineTo(pts[0].x * w + 0.5f, pts[0].y * h + 0.5f)
                } else {
                    for (i in 1 until count) {
                        path.lineTo(pts[i].x * w, pts[i].y * h)
                    }
                }

                if (s.neonGlow && !s.isEraser && darkBg) {
                    glowPaint.color = Color.argb(65, Color.red(drawColor), Color.green(drawColor), Color.blue(drawColor))
                    glowPaint.strokeWidth = strokePx * 2.8f
                    c.drawPath(path, glowPaint)

                    glowPaint.color = Color.argb(125, Color.red(drawColor), Color.green(drawColor), Color.blue(drawColor))
                    glowPaint.strokeWidth = strokePx * 1.7f
                    c.drawPath(path, glowPaint)
                }

                paint.color = drawColor
                paint.strokeWidth = strokePx
                c.drawPath(path, paint)
            }
        }
    }
}

private class DoodleCanvasView(
    context: Context,
    private val onChanged: (finishedStroke: Boolean) -> Unit
) : View(context) {

    var brushColor: Int = Color.rgb(55, 225, 255)
    var brushWidthNorm: Float = 0.017f
    var neonGlow: Boolean = true
    var eraserMode: Boolean = false
    var darkBackground: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    private val strokes = mutableListOf<DoodleStroke>()
    private var activeStroke: DoodleStroke? = null
    private val canvasRect = RectF()
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = Color.rgb(75, 92, 138)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // Fit a clean 16:9 projector canvas inside the view
        val targetAspect = 16f / 9f
        val viewAspect = w.toFloat() / h.coerceAtLeast(1).toFloat()
        val cw: Float
        val ch: Float
        if (viewAspect > targetAspect) {
            ch = h.toFloat()
            cw = ch * targetAspect
        } else {
            cw = w.toFloat()
            ch = cw / targetAspect
        }
        val left = (w - cw) * 0.5f
        val top = (h - ch) * 0.5f
        canvasRect.set(left, top, left + cw, top + ch)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (canvasRect.width() <= 0f || canvasRect.height() <= 0f) return

        canvas.save()
        canvas.clipRect(canvasRect)
        canvas.translate(canvasRect.left, canvasRect.top)
        DrawCastActivity.drawDoodleToCanvas(
            canvas,
            canvasRect.width(),
            canvasRect.height(),
            strokes,
            darkBackground,
            Int.MAX_VALUE
        )
        canvas.restore()

        canvas.drawRect(canvasRect, borderPaint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (canvasRect.width() <= 0f || canvasRect.height() <= 0f) return false
        val nx = ((event.x - canvasRect.left) / canvasRect.width()).coerceIn(0f, 1f)
        val ny = ((event.y - canvasRect.top) / canvasRect.height()).coerceIn(0f, 1f)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val s = DoodleStroke(
                    points = mutableListOf(PointF(nx, ny)),
                    color = brushColor,
                    widthNorm = brushWidthNorm,
                    neonGlow = neonGlow,
                    isEraser = eraserMode
                )
                strokes.add(s)
                activeStroke = s
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                activeStroke?.let { s ->
                    val last = s.points.lastOrNull()
                    if (last == null || kotlin.math.hypot((nx - last.x).toDouble(), (ny - last.y).toDouble()) > 0.004) {
                        s.points.add(PointF(nx, ny))
                        invalidate()
                        onChanged(false)
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                activeStroke = null
                invalidate()
                onChanged(true)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    fun undo(): Boolean {
        if (strokes.isEmpty()) return false
        strokes.removeAt(strokes.lastIndex)
        invalidate()
        return true
    }

    fun clearAll() {
        strokes.clear()
        invalidate()
    }

    fun copyStrokes(): List<DoodleStroke> =
        strokes.map { s ->
            DoodleStroke(
                points = s.points.map { PointF(it.x, it.y) }.toMutableList(),
                color = s.color,
                widthNorm = s.widthNorm,
                neonGlow = s.neonGlow,
                isEraser = s.isEraser
            )
        }
}
