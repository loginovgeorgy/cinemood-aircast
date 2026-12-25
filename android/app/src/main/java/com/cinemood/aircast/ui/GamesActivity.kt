package com.cinemood.aircast.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.cinemood.aircast.databinding.ActivityGamesBinding
import com.cinemood.aircast.service.CastService
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

class GamesActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_INITIAL_GAME = "extra_initial_game"
        const val GAME_CONNECT4 = "connect4"
        const val GAME_WORD = "word"
    }

    private lateinit var binding: ActivityGamesBinding
    private var activeGame = GAME_CONNECT4

    // --- Connect Four state (6 rows x 7 cols) ---
    private val c4Board = Array(6) { IntArray(7) } // 0=empty, 1=Red, 2=Yellow
    private var c4Turn = 1
    private var c4Winner = 0 // 0=playing, 1=Red, 2=Yellow, 3=Draw
    private var c4WinCells: List<Pair<Int, Int>> = emptyList()
    private var c4LastMove: Pair<Int, Int>? = null
    private var c4VsAi = true

    // --- Word Guess (Поле чудес / Виселица) state ---
    private val wordBank = listOf(
        "ЖИВОТНЫЕ" to "ДИНОЗАВР", "ЖИВОТНЫЕ" to "ХАМЕЛЕОН", "ЖИВОТНЫЕ" to "ПАНДА",
        "ЖИВОТНЫЕ" to "ОСЬМИНОГ", "ЖИВОТНЫЕ" to "ФЛАМИНГО", "ЖИВОТНЫЕ" to "КЕНГУРУ",
        "ЖИВОТНЫЕ" to "ПИНГВИН", "ЖИВОТНЫЕ" to "ДЕЛЬФИН", "ЖИВОТНЫЕ" to "ЛЕОПАРД",
        "КОСМОС" to "ГАЛАКТИКА", "КОСМОС" to "АСТЕРОИД", "КОСМОС" to "КОСМОНАВТ",
        "КОСМОС" to "ТЕЛЕСКОП", "КОСМОС" to "СПУТНИК", "КОСМОС" to "ВСЕЛЕННАЯ",
        "КОСМОС" to "ПЛАНЕТА", "КОСМОС" to "КОМЕТА", "КОСМОС" to "ОРБИТА",
        "ПРИКЛЮЧЕНИЯ" to "СОКРОВИЩЕ", "ПРИКЛЮЧЕНИЯ" to "ЛАБИРИНТ", "ПРИКЛЮЧЕНИЯ" to "ПАЛАТКА",
        "ПРИКЛЮЧЕНИЯ" to "КОМПАС", "ПРИКЛЮЧЕНИЯ" to "ВОДОПАД", "ПРИКЛЮЧЕНИЯ" to "ВУЛКАН",
        "ПРИКЛЮЧЕНИЯ" to "МАЯК", "ПРИКЛЮЧЕНИЯ" to "ПИРАТ", "ПРИКЛЮЧЕНИЯ" to "ЭКСПЕДИЦИЯ",
        "КИНО И ТЕХНИКА" to "ПРОЕКТОР", "КИНО И ТЕХНИКА" to "ДЕЛОРЕАН", "КИНО И ТЕХНИКА" to "ГОЛОГРАММА",
        "КИНО И ТЕХНИКА" to "МУЛЬТФИЛЬМ", "КИНО И ТЕХНИКА" to "РЕЖИССЁР", "КИНО И ТЕХНИКА" to "ИСТРЕБИТЕЛЬ",
        "ЕДА" to "ШОКОЛАД", "ЕДА" to "МОРОЖЕНОЕ", "ЕДА" to "МАНДАРИН",
        "ЕДА" to "АНАНАС", "ЕДА" to "ПИЦЦА", "ЕДА" to "КРУАССАН",
        "ЗИМА" to "СНЕГОВИК", "ЗИМА" to "СНЕЖИНКА", "ЗИМА" to "ГИРЛЯНДА",
        "ЗИМА" to "МЕТЕЛЬ", "ЗИМА" to "Фейерверк".uppercase(), "ЗИМА" to "РОЖДЕСТВО"
    )
    private var secretCategory = ""
    private var secretWord = ""
    private val guessedLetters = LinkedHashSet<Char>()
    private var mistakes = 0
    private val maxMistakes = 6
    private val keyButtons = HashMap<Char, MaterialButton>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityGamesBinding.inflate(layoutInflater)
        setContentView(binding.root)

        activeGame = intent.getStringExtra(EXTRA_INITIAL_GAME) ?: GAME_CONNECT4

        setupHeader()
        setupConnect4Controls()
        setupWordKeyboard()

        resetConnect4(render = false)
        resetWordGuess(render = false)
        switchGame(activeGame)
    }

    private fun setupHeader() {
        binding.btnGameBack.setOnClickListener { finish() }
        binding.btnTabConnect4.setOnClickListener { switchGame(GAME_CONNECT4) }
        binding.btnTabWordGuess.setOnClickListener { switchGame(GAME_WORD) }
        binding.btnGameRestart.setOnClickListener {
            if (activeGame == GAME_CONNECT4) resetConnect4(render = true)
            else resetWordGuess(render = true)
        }
        binding.btnC4AiToggle.setOnClickListener {
            c4VsAi = !c4VsAi
            binding.btnC4AiToggle.text = if (c4VsAi) "🤖 Против ИИ" else "👥 2 игрока"
            resetConnect4(render = true)
        }
        binding.btnCustomWord.setOnClickListener { showCustomWordDialog() }
    }

    private fun switchGame(game: String) {
        activeGame = game
        val isC4 = (game == GAME_CONNECT4)
        binding.layoutConnect4.visibility = if (isC4) View.VISIBLE else View.GONE
        binding.layoutWordGuess.visibility = if (!isC4) View.VISIBLE else View.GONE
        binding.tvGameTitle.text = if (isC4) "🔴 4 в ряд (на стене)" else "🔤 Угадай слово"
        if (isC4) renderAndCastConnect4() else renderAndCastWordGuess()
    }

    // -------------------------------------------------------------------------
    // GAME 1: CONNECT FOUR (7x6 board, 2-player or smart AI)
    // -------------------------------------------------------------------------
    private fun setupConnect4Controls() {
        binding.rowC4Cols.removeAllViews()
        for (col in 0 until 7) {
            val btn = MaterialButton(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, (52 * resources.displayMetrics.density).toInt(), 1f).apply {
                    setMargins(4, 0, 4, 0)
                }
                minWidth = 0
                minimumWidth = 0
                setPadding(0, 0, 0, 0)
                text = "${col + 1}"
                textSize = 16f
                setOnClickListener { onConnect4ColumnTap(col) }
            }
            binding.rowC4Cols.addView(btn)
        }
    }

    private fun resetConnect4(render: Boolean) {
        for (r in 0 until 6) for (c in 0 until 7) c4Board[r][c] = 0
        c4Turn = 1
        c4Winner = 0
        c4WinCells = emptyList()
        c4LastMove = null
        updateConnect4StatusText()
        if (render) renderAndCastConnect4()
    }

    private fun onConnect4ColumnTap(col: Int) {
        if (c4Winner != 0) return
        if (c4VsAi && c4Turn == 2) return
        if (!dropDisc(col, c4Turn)) return

        renderAndCastConnect4()
        if (c4Winner == 0 && c4VsAi && c4Turn == 2) {
            lifecycleScope.launch {
                delay(550L)
                val aiCol = chooseAiColumn()
                if (aiCol >= 0 && c4Winner == 0) {
                    dropDisc(aiCol, 2)
                    renderAndCastConnect4()
                }
            }
        }
    }

    private fun dropDisc(col: Int, player: Int): Boolean {
        for (r in 5 downTo 0) {
            if (c4Board[r][col] == 0) {
                c4Board[r][col] = player
                c4LastMove = r to col
                val win = findWinningLine(player)
                if (win != null) {
                    c4Winner = player
                    c4WinCells = win
                } else if ((0 until 7).all { c4Board[0][it] != 0 }) {
                    c4Winner = 3
                } else {
                    c4Turn = if (player == 1) 2 else 1
                }
                updateConnect4StatusText()
                return true
            }
        }
        return false
    }

    private fun chooseAiColumn(): Int {
        val valid = (0 until 7).filter { c4Board[0][it] == 0 }
        if (valid.isEmpty()) return -1
        // 1. Win immediately
        for (c in valid) if (wouldWin(c, 2)) return c
        // 2. Block player win
        for (c in valid) if (wouldWin(c, 1)) return c
        // 3. Prefer center columns
        val pref = listOf(3, 2, 4, 1, 5, 0, 6)
        return pref.firstOrNull { it in valid } ?: valid.random()
    }

    private fun wouldWin(col: Int, player: Int): Boolean {
        var row = -1
        for (r in 5 downTo 0) if (c4Board[r][col] == 0) { row = r; break }
        if (row < 0) return false
        c4Board[row][col] = player
        val won = findWinningLine(player) != null
        c4Board[row][col] = 0
        return won
    }

    private fun findWinningLine(player: Int): List<Pair<Int, Int>>? {
        val dirs = arrayOf(0 to 1, 1 to 0, 1 to 1, 1 to -1)
        for (r in 0 until 6) {
            for (c in 0 until 7) {
                if (c4Board[r][c] != player) continue
                for ((dr, dc) in dirs) {
                    val cells = mutableListOf(r to c)
                    for (k in 1..3) {
                        val nr = r + dr * k
                        val nc = c + dc * k
                        if (nr in 0..5 && nc in 0..6 && c4Board[nr][nc] == player) {
                            cells.add(nr to nc)
                        } else break
                    }
                    if (cells.size == 4) return cells
                }
            }
        }
        return null
    }

    private fun updateConnect4StatusText() {
        binding.tvC4Status.text = when (c4Winner) {
            1 -> "🎉 Победили Красные 🔴!"
            2 -> if (c4VsAi) "🤖 Победил ИИ 🟡!" else "🎉 Победили Жёлтые 🟡!"
            3 -> "🤝 Ничья!"
            else -> if (c4Turn == 1) "Ход: Красные 🔴" else if (c4VsAi) "Думает ИИ 🟡…" else "Ход: Жёлтые 🟡"
        }
    }

    private fun renderAndCastConnect4() {
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.Default) { drawConnect4Bitmap() }
            binding.ivBoardPreview.setImageBitmap(bmp)
            val bytes = withContext(Dispatchers.Default) { bitmapToJpeg(bmp) }
            CastService.sendLiveDoodleFrame(this@GamesActivity, bytes)
        }
    }

    private fun drawConnect4Bitmap(): Bitmap {
        val w = 854
        val h = 480
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.rgb(10, 13, 24))

        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        // Top status banner
        val title = when (c4Winner) {
            1 -> "🎉 ПОБЕДА КРАСНЫХ!"
            2 -> if (c4VsAi) "🤖 ПОБЕДА ИИ (ЖЁЛТЫЕ)!" else "🎉 ПОБЕДА ЖЁЛТЫХ!"
            3 -> "🤝 НИЧЬЯ!"
            else -> if (c4Turn == 1) "4 В РЯД  •  ХОД КРАСНЫХ" else "4 В РЯД  •  ХОД ЖЁЛТЫХ"
        }
        p.color = when (c4Winner) {
            1 -> Color.rgb(255, 90, 95)
            2 -> Color.rgb(255, 220, 75)
            else -> Color.rgb(225, 234, 255)
        }
        p.textSize = 30f
        p.textAlign = Paint.Align.CENTER
        p.isFakeBoldText = true
        c.drawText(title, w / 2f, 40f, p)

        // Blue board frame
        val boardW = 546f
        val boardH = 396f
        val left = (w - boardW) / 2f
        val top = 66f
        p.color = Color.rgb(26, 62, 152)
        c.drawRoundRect(left, top, left + boardW, top + boardH, 22f, 22f, p)

        val cellW = boardW / 7f
        val cellH = boardH / 6f

        // Column numbers 1..7 above board
        p.color = Color.rgb(138, 162, 210)
        p.textSize = 20f
        for (col in 0 until 7) {
            c.drawText("${col + 1}", left + col * cellW + cellW / 2f, top - 6f, p)
        }

        // Discs
        val winSet = c4WinCells.toSet()
        for (row in 0 until 6) {
            for (col in 0 until 7) {
                val cx = left + col * cellW + cellW / 2f
                val cy = top + row * cellH + cellH / 2f
                val r = minOf(cellW, cellH) * 0.39f
                val v = c4Board[row][col]

                if (winSet.contains(row to col)) {
                    p.color = Color.WHITE
                    c.drawCircle(cx, cy, r + 5f, p)
                } else if (c4LastMove == (row to col)) {
                    p.color = Color.argb(150, 255, 255, 255)
                    c.drawCircle(cx, cy, r + 3f, p)
                }

                p.color = when (v) {
                    1 -> Color.rgb(245, 62, 74)
                    2 -> Color.rgb(255, 212, 54)
                    else -> Color.rgb(12, 16, 30)
                }
                c.drawCircle(cx, cy, r, p)
            }
        }
        return bmp
    }

    // -------------------------------------------------------------------------
    // GAME 2: WORD GUESS (Поле чудес / Виселица)
    // -------------------------------------------------------------------------
    private fun setupWordKeyboard() {
        val rows = listOf("АБВГДЕЁЖЗ", "ИЙКЛМНОПР", "СТУФХЦЧШЩ", "ЪЫЬЭЮЯ")
        binding.containerKeyboard.removeAllViews()
        keyButtons.clear()

        for (rowStr in rows) {
            val rowLayout = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = 4 }
            }
            for (ch in rowStr) {
                val btn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    layoutParams = LinearLayout.LayoutParams(0, (44 * resources.displayMetrics.density).toInt(), 1f).apply {
                        setMargins(2, 0, 2, 0)
                    }
                    minWidth = 0
                    minimumWidth = 0
                    setPadding(0, 0, 0, 0)
                    text = ch.toString()
                    textSize = 13f
                    setOnClickListener { onGuessLetter(ch) }
                }
                keyButtons[ch] = btn
                rowLayout.addView(btn)
            }
            binding.containerKeyboard.addView(rowLayout)
        }
    }

    private fun resetWordGuess(render: Boolean, customCat: String? = null, customWord: String? = null) {
        if (customWord != null) {
            secretCategory = customCat?.ifBlank { "СВОЁ СЛОВО" } ?: "СВОЁ СЛОВО"
            secretWord = customWord.uppercase().trim()
        } else {
            val (cat, w) = wordBank.random()
            secretCategory = cat
            secretWord = w
        }
        guessedLetters.clear()
        mistakes = 0
        keyButtons.values.forEach { it.isEnabled = true }
        updateWordStatus()
        if (render) renderAndCastWordGuess()
    }

    private fun onGuessLetter(ch: Char) {
        if (isWordWon() || mistakes >= maxMistakes) return
        if (!guessedLetters.add(ch)) return
        keyButtons[ch]?.isEnabled = false
        val matched = secretWord.any { normalizeChar(it) == normalizeChar(ch) }
        if (!matched) {
            mistakes++
        }
        updateWordStatus()
        renderAndCastWordGuess()
    }

    private fun normalizeChar(c: Char): Char = if (c == 'Ё') 'Е' else c

    private fun isWordWon(): Boolean =
        secretWord.all { !it.isLetter() || guessedLetters.any { g -> normalizeChar(g) == normalizeChar(it) } }

    private fun updateWordStatus() {
        val won = isWordWon()
        val lost = mistakes >= maxMistakes
        binding.tvWordStatus.text = when {
            won -> "🎉 Слово угадано: $secretWord!"
            lost -> "💀 Поражение! Слово: $secretWord"
            else -> "Тема: $secretCategory  •  Ошибок: $mistakes/$maxMistakes"
        }
    }

    private fun showCustomWordDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            hint = "Например: МАШИНА"
            setPadding(48, 32, 48, 32)
        }
        AlertDialog.Builder(this)
            .setTitle("Загадать своё слово")
            .setMessage("Введите слово (на стене появятся пустые клеточки):")
            .setView(input)
            .setPositiveButton("Загадать") { _, _ ->
                val w = input.text?.toString()?.trim().orEmpty()
                if (w.length >= 2) {
                    resetWordGuess(render = true, customCat = "ЗАГАДАНО ВЕДУЩИМ", customWord = w)
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun renderAndCastWordGuess() {
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.Default) { drawWordGuessBitmap() }
            binding.ivBoardPreview.setImageBitmap(bmp)
            val bytes = withContext(Dispatchers.Default) { bitmapToJpeg(bmp) }
            CastService.sendLiveDoodleFrame(this@GamesActivity, bytes)
        }
    }

    private fun drawWordGuessBitmap(): Bitmap {
        val w = 854
        val h = 480
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.rgb(12, 14, 28))

        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val won = isWordWon()
        val lost = mistakes >= maxMistakes

        // Category header
        p.color = Color.rgb(120, 175, 255)
        p.textSize = 28f
        p.textAlign = Paint.Align.CENTER
        p.isFakeBoldText = true
        c.drawText("ТЕМА: $secretCategory", w / 2f, 54f, p)

        // Lives hearts
        val hearts = (0 until maxMistakes).joinToString(" ") { if (it < maxMistakes - mistakes) "❤" else "🖤" }
        p.color = Color.rgb(255, 85, 110)
        p.textSize = 36f
        c.drawText(hearts, w / 2f, 112f, p)

        // Word letter tiles
        val n = secretWord.length.coerceAtLeast(1)
        val tileW = minOf(68f, (w - 80f) / n - 8f)
        val gap = 8f
        val totalW = n * tileW + (n - 1) * gap
        val startX = (w - totalW) / 2f
        val tileTop = 175f
        val tileH = 88f

        for (i in secretWord.indices) {
            val ch = secretWord[i]
            val revealed = !ch.isLetter() || lost || guessedLetters.any { normalizeChar(it) == normalizeChar(ch) }
            val left = startX + i * (tileW + gap)

            p.color = when {
                won -> Color.rgb(34, 130, 92)
                lost && !guessedLetters.any { normalizeChar(it) == normalizeChar(ch) } -> Color.rgb(130, 38, 52)
                revealed -> Color.rgb(42, 62, 112)
                else -> Color.rgb(26, 30, 48)
            }
            c.drawRoundRect(left, tileTop, left + tileW, tileTop + tileH, 12f, 12f, p)

            if (revealed) {
                p.color = Color.WHITE
                p.textSize = (tileW * 0.65f).coerceIn(24f, 48f)
                p.textAlign = Paint.Align.CENTER
                c.drawText(ch.toString(), left + tileW / 2f, tileTop + tileH * 0.68f, p)
            }
        }

        // Win / Lose banner or wrong letters list
        if (won) {
            p.color = Color.rgb(61, 213, 152)
            p.textSize = 48f
            c.drawText("🎉 ПОБЕДА! СЛОВО УГАДАНО!", w / 2f, 360f, p)
        } else if (lost) {
            p.color = Color.rgb(255, 107, 107)
            p.textSize = 42f
            c.drawText("ПОПЫТКИ ЗАКОНЧИЛИСЬ!", w / 2f, 360f, p)
        } else {
            val wrong = guessedLetters.filter { g -> secretWord.none { normalizeChar(it) == normalizeChar(g) } }
            p.color = Color.rgb(185, 195, 215)
            p.textSize = 24f
            val wrongStr = if (wrong.isEmpty()) "Называйте буквы!" else "Мимо: ${wrong.joinToString(" ")}"
            c.drawText(wrongStr, w / 2f, 355f, p)
        }

        return bmp
    }

    private fun bitmapToJpeg(bmp: Bitmap): ByteArray {
        val baos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 86, baos)
        return baos.toByteArray()
    }
}
