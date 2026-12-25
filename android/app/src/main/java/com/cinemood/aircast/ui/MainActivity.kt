package com.cinemood.aircast.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.cinemood.aircast.R
import com.cinemood.aircast.databinding.ActivityMainBinding
import com.cinemood.aircast.media.AmbientScene
import com.cinemood.aircast.media.PreparedVideo
import com.cinemood.aircast.service.CastMode
import com.cinemood.aircast.service.CastService
import com.cinemood.aircast.service.CastState
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var userSeeking = false
    private var userAdjustingVolume = false

    private val pickVideoLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) {
                takePersistableReadPermission(uri)
                CastService.sendCommand(this, CastService.ACTION_CAST_LOCAL_VIDEO) {
                    putExtra(CastService.EXTRA_URI, uri)
                }
            }
        }

    private val prepareVideoLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) {
                takePersistableReadPermission(uri)
                CastService.sendCommand(this, CastService.ACTION_PREPARE_LOCAL_VIDEO) {
                    putExtra(CastService.EXTRA_URI, uri)
                }
            }
        }

    private val pickPhotosLauncher =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
            if (uris.isNotEmpty()) {
                uris.forEach { takePersistableReadPermission(it) }
                CastService.sendCommand(this, CastService.ACTION_CAST_PHOTOS) {
                    putParcelableArrayListExtra(CastService.EXTRA_URIS, ArrayList(uris))
                }
            }
        }

    private val notifPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        requestNotificationPermissionIfNeeded()
        setupListeners()
        observeState()

        // Initial discovery if no cube saved yet + refresh offline library
        CastService.sendCommand(this, CastService.ACTION_REFRESH_LIBRARY)
        if (CastService.state.value.cubeIp.isBlank()) {
            CastService.sendCommand(this, CastService.ACTION_DISCOVER)
        }

        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun setupListeners() {
        binding.btnScan.setOnClickListener {
            CastService.sendCommand(this, CastService.ACTION_DISCOVER)
        }

        binding.btnManualIp.setOnClickListener {
            showManualIpDialog()
        }

        binding.btnRotateTop.setOnClickListener {
            CastService.sendCommand(this, CastService.ACTION_ROTATE_90)
        }

        binding.btnRemoteRotate.setOnClickListener {
            CastService.sendCommand(this, CastService.ACTION_ROTATE_90)
        }

        binding.btnBattery.setOnClickListener {
            openBatterySettings()
        }

        binding.btnPickVideo.setOnClickListener {
            pickVideoLauncher.launch(arrayOf("video/*"))
        }

        binding.btnPrepareOffline.setOnClickListener {
            prepareVideoLauncher.launch(arrayOf("video/*"))
        }

        binding.btnOpenDraw.setOnClickListener {
            startActivity(Intent(this, DrawCastActivity::class.java))
        }

        binding.btnGameCroc.setOnClickListener {
            startActivity(
                Intent(this, DrawCastActivity::class.java).apply {
                    putExtra(DrawCastActivity.EXTRA_CROCODILE_MODE, true)
                }
            )
        }

        binding.btnGameC4.setOnClickListener {
            startActivity(
                Intent(this, GamesActivity::class.java).apply {
                    putExtra(GamesActivity.EXTRA_INITIAL_GAME, GamesActivity.GAME_CONNECT4)
                }
            )
        }

        binding.btnGameWord.setOnClickListener {
            startActivity(
                Intent(this, GamesActivity::class.java).apply {
                    putExtra(GamesActivity.EXTRA_INITIAL_GAME, GamesActivity.GAME_WORD)
                }
            )
        }

        binding.btnMute.setOnClickListener {
            CastService.sendCommand(this, CastService.ACTION_TOGGLE_MUTE)
        }

        binding.seekVolume.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    binding.tvVolume.text = "$progress%"
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                userAdjustingVolume = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                userAdjustingVolume = false
                if (seekBar != null) {
                    val v = seekBar.progress / 100f
                    CastService.sendCommand(this@MainActivity, CastService.ACTION_SET_VOLUME) {
                        putExtra(CastService.EXTRA_VOLUME, v)
                    }
                }
            }
        })

        binding.btnPickPhotos.setOnClickListener {
            pickPhotosLauncher.launch(arrayOf("image/*"))
        }

        binding.btnOpenBrowser.setOnClickListener {
            val typed = binding.etUrl.text?.toString()?.trim().orEmpty()
            val intent = Intent(this, BrowserCastActivity::class.java).apply {
                if (typed.startsWith("http://") || typed.startsWith("https://")) {
                    putExtra(BrowserCastActivity.EXTRA_INITIAL_URL, typed)
                }
            }
            startActivity(intent)
        }

        binding.swAutoOptimize.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked != CastService.state.value.autoOptimize) {
                CastService.sendCommand(this, CastService.ACTION_SET_AUTO_OPTIMIZE) {
                    putExtra(CastService.EXTRA_AUTO_OPTIMIZE, isChecked)
                }
            }
        }

        binding.btnPaste.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
            if (text.isNotBlank()) {
                binding.etUrl.setText(text)
            } else {
                Toast.makeText(this, "Буфер обмена пуст", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnCastUrl.setOnClickListener {
            val raw = binding.etUrl.text?.toString()?.trim().orEmpty()
            if (raw.isBlank()) {
                Toast.makeText(this, "Вставьте ссылку", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            CastService.sendCommand(this, CastService.ACTION_CAST_URL) {
                putExtra(CastService.EXTRA_URL, raw)
            }
        }

        binding.btnDownloadUrl.setOnClickListener {
            val raw = binding.etUrl.text?.toString()?.trim().orEmpty()
            if (raw.isBlank()) {
                Toast.makeText(this, "Вставьте ссылку", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            CastService.sendCommand(this, CastService.ACTION_DOWNLOAD_URL) {
                putExtra(CastService.EXTRA_URL, raw)
            }
        }

        binding.btnPlayPause.setOnClickListener {
            CastService.sendCommand(this, CastService.ACTION_TOGGLE_PLAY_PAUSE)
        }

        binding.btnBack60.setOnClickListener {
            CastService.sendCommand(this, CastService.ACTION_SEEK_DELTA) {
                putExtra(CastService.EXTRA_DELTA, -60.0)
            }
        }

        binding.btnBack15.setOnClickListener {
            CastService.sendCommand(this, CastService.ACTION_SEEK_DELTA) {
                putExtra(CastService.EXTRA_DELTA, -15.0)
            }
        }

        binding.btnFwd15.setOnClickListener {
            CastService.sendCommand(this, CastService.ACTION_SEEK_DELTA) {
                putExtra(CastService.EXTRA_DELTA, 15.0)
            }
        }

        binding.btnFwd60.setOnClickListener {
            CastService.sendCommand(this, CastService.ACTION_SEEK_DELTA) {
                putExtra(CastService.EXTRA_DELTA, 60.0)
            }
        }

        binding.btnLoop.setOnClickListener {
            CastService.sendCommand(this, CastService.ACTION_TOGGLE_LOOP)
        }

        binding.btnSleepTimer.setOnClickListener {
            CastService.sendCommand(this, CastService.ACTION_CYCLE_SLEEP_TIMER)
        }

        binding.btnPhotoSleep.setOnClickListener {
            CastService.sendCommand(this, CastService.ACTION_CYCLE_SLEEP_TIMER)
        }

        binding.btnSlideInterval.setOnClickListener {
            CastService.sendCommand(this, CastService.ACTION_CYCLE_SLIDESHOW_INTERVAL)
        }

        binding.btnSlideShuffle.setOnClickListener {
            CastService.sendCommand(this, CastService.ACTION_TOGGLE_SLIDESHOW_SHUFFLE)
        }

        val ambientMap = mapOf(
            binding.btnAmbDelorean to AmbientScene.DELOREAN,
            binding.btnAmbJet to AmbientScene.JET_FLIGHT,
            binding.btnAmbDisco to AmbientScene.DISCO_BALL,
            binding.btnAmbAlps to AmbientScene.ALPS_WINDOW,
            binding.btnAmbXmas to AmbientScene.CHRISTMAS,
            binding.btnAmbFireworks to AmbientScene.FIREWORKS,
            binding.btnAmbTent to AmbientScene.TENT_LAKE,
            binding.btnAmbStars to AmbientScene.STARS,
            binding.btnAmbAquarium to AmbientScene.AQUARIUM,
            binding.btnAmbFractals to AmbientScene.FRACTALS,
            binding.btnAmbFire to AmbientScene.FIREPLACE,
            binding.btnAmbClock to AmbientScene.CLOCK
        )
        for ((btn, scene) in ambientMap) {
            btn.setOnClickListener {
                CastService.sendCommand(this, CastService.ACTION_CAST_AMBIENT) {
                    putExtra(CastService.EXTRA_AMBIENT_ID, scene.id)
                }
            }
        }

        binding.btnPhotoPrev.setOnClickListener {
            CastService.sendCommand(this, CastService.ACTION_PHOTO_PREV)
        }

        binding.btnPhotoNext.setOnClickListener {
            CastService.sendCommand(this, CastService.ACTION_PHOTO_NEXT)
        }

        binding.btnSlideshow.setOnClickListener {
            CastService.sendCommand(this, CastService.ACTION_TOGGLE_SLIDESHOW)
        }

        binding.btnStop.setOnClickListener {
            CastService.sendCommand(this, CastService.ACTION_STOP)
        }

        binding.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val dur = CastService.state.value.durationSec
                    if (dur > 0) {
                        val preview = dur * (progress / 1000.0)
                        binding.tvPos.text = formatTime(preview)
                    }
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                userSeeking = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                userSeeking = false
                val dur = CastService.state.value.durationSec
                if (dur > 0 && seekBar != null) {
                    val target = dur * (seekBar.progress / 1000.0)
                    CastService.sendCommand(this@MainActivity, CastService.ACTION_SEEK) {
                        putExtra(CastService.EXTRA_POSITION, target)
                    }
                }
            }
        })
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                CastService.state.collect { render(it) }
            }
        }
    }

    private fun render(st: CastState) {
        if (st.cubeIp.isNotBlank()) {
            binding.tvCubeName.text = st.cubeName.ifBlank { "CINEMOOD" }
            binding.tvCubeIp.text = "${st.cubeIp}:7000"
        } else {
            binding.tvCubeName.text = "Кубик не найден"
            binding.tvCubeIp.text = "Подключитесь к Wi-Fi кубика и нажмите «Поиск»"
        }

        binding.pbScan.visibility = if (st.isScanning) View.VISIBLE else View.GONE
        binding.btnScan.isEnabled = !st.isScanning
        if (binding.swAutoOptimize.isChecked != st.autoOptimize) {
            binding.swAutoOptimize.isChecked = st.autoOptimize
        }

        if (!st.errorText.isNullOrBlank()) {
            binding.tvError.visibility = View.VISIBLE
            binding.tvError.text = st.errorText
        } else {
            binding.tvError.visibility = View.GONE
        }

        val rotText = "↻ ${st.rotationDeg}°"
        binding.btnRotateTop.text = rotText
        binding.btnRemoteRotate.text = rotText

        val showRemote = st.mode != CastMode.IDLE || st.isBusy
        binding.cardRemote.visibility = if (showRemote) View.VISIBLE else View.GONE
        binding.pbBusy.visibility = if (st.isBusy) View.VISIBLE else View.GONE

        if (showRemote) {
            binding.tvBadge.text = st.sourceBadge.ifBlank {
                when (st.mode) {
                    CastMode.PHOTO -> "ФОТО"
                    CastMode.PREPARING -> "ОФЛАЙН"
                    else -> "ВИДЕО"
                }
            }
            binding.tvStatus.text = st.statusText
            binding.tvMediaTitle.text = st.title.ifBlank { "Подготовка…" }

            val isVideo = st.mode == CastMode.VIDEO && !st.isBusy
            binding.layoutVideoControls.visibility = if (isVideo) View.VISIBLE else View.GONE
            binding.layoutPhotoControls.visibility =
                if (st.mode == CastMode.PHOTO) View.VISIBLE else View.GONE
            binding.btnRemoteRotate.visibility =
                if (st.mode == CastMode.PREPARING) View.GONE else View.VISIBLE
            binding.btnStop.text =
                if (st.mode == CastMode.PREPARING || st.isBusy) "Отменить" else "Остановить"

            val sleepText = if (st.sleepRemainingSec > 0) {
                "⏲ ${formatTime(st.sleepRemainingSec.toDouble())}"
            } else {
                "⏲ Сон: Выкл"
            }
            binding.btnSleepTimer.text = sleepText
            binding.btnPhotoSleep.text = if (st.sleepRemainingSec > 0) {
                "⏲ ${formatTime(st.sleepRemainingSec.toDouble())}"
            } else {
                "⏲ Сон"
            }

            if (isVideo) {
                binding.btnPlayPause.text = if (st.isPlaying) "Пауза" else "Играть"
                binding.btnLoop.text = if (st.loopEnabled) "🔁 Повтор: ВКЛ" else "🔁 Повтор: Выкл"
                binding.btnMute.text = if (st.isMuted) "🔇" else "🔊"
                if (!userAdjustingVolume) {
                    val volPct = if (st.isMuted) 0 else (st.volume * 100f).toInt().coerceIn(0, 100)
                    binding.seekVolume.progress = volPct
                    binding.tvVolume.text = "$volPct%"
                }
                binding.tvDur.text = formatTime(st.durationSec)
                if (!userSeeking) {
                    binding.tvPos.text = formatTime(st.positionSec)
                    val progress = if (st.durationSec > 0) {
                        ((st.positionSec / st.durationSec) * 1000.0).toInt().coerceIn(0, 1000)
                    } else 0
                    binding.seekBar.progress = progress
                }
            } else if (st.mode == CastMode.PHOTO) {
                val hasMulti = st.photoCount > 1
                binding.btnPhotoPrev.isEnabled = hasMulti
                binding.btnPhotoNext.isEnabled = hasMulti
                binding.btnSlideshow.isEnabled = hasMulti
                binding.btnSlideshow.text = if (st.slideshowRunning) "Стоп слайд" else "Слайдшоу"
                binding.btnSlideInterval.text = "⏱ ${st.slideshowIntervalSec}с"
                binding.btnSlideShuffle.text = if (st.slideshowShuffle) "🔀 Случайно" else "🔀 По порядку"
            }
        }

        renderLibrary(st.preparedVideos)

        if (st.logs.isNotEmpty()) {
            binding.tvLogs.text = st.logs.takeLast(12).joinToString("\n")
        }
    }

    private var lastLibraryKey: String = ""

    private fun renderLibrary(items: List<PreparedVideo>) {
        val key = items.joinToString("|") { "${it.file.absolutePath}:${it.sizeBytes}:${it.lastModified}" }
        if (key == lastLibraryKey) return
        lastLibraryKey = key

        binding.cardLibrary.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
        binding.containerLibrary.removeAllViews()

        for (item in items) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 8, 0, 8)
            }

            val sizeMb = item.sizeBytes / (1024.0 * 1024.0)
            val label = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                text = String.format(Locale.US, "%s  (%.1f МБ)", item.name, sizeMb)
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                textSize = 13f
                maxLines = 2
                setOnClickListener {
                    CastService.sendCommand(this@MainActivity, CastService.ACTION_CAST_PREPARED_FILE) {
                        putExtra(CastService.EXTRA_FILE_PATH, item.file.absolutePath)
                    }
                }
            }

            val btnPlay = MaterialButton(this).apply {
                text = "▶"
                textSize = 12f
                minWidth = 0
                minimumWidth = 0
                setPadding(24, 0, 24, 0)
                setOnClickListener {
                    CastService.sendCommand(this@MainActivity, CastService.ACTION_CAST_PREPARED_FILE) {
                        putExtra(CastService.EXTRA_FILE_PATH, item.file.absolutePath)
                    }
                }
            }

            val btnDel = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "✕"
                textSize = 12f
                minWidth = 0
                minimumWidth = 0
                setPadding(20, 0, 20, 0)
                setTextColor(ContextCompat.getColor(context, R.color.accent_secondary))
                setOnClickListener {
                    CastService.sendCommand(this@MainActivity, CastService.ACTION_DELETE_PREPARED_FILE) {
                        putExtra(CastService.EXTRA_FILE_PATH, item.file.absolutePath)
                    }
                }
            }

            row.addView(label)
            row.addView(btnPlay)
            row.addView(btnDel)
            binding.containerLibrary.addView(row)
        }
    }

    private fun openBatterySettings() {
        AlertDialog.Builder(this)
            .setTitle("Стабильная работа в фоне (MIUI)")
            .setMessage("Чтобы Xiaomi/Android не прерывал длинный фильм или фоновое сжатие 480p при выключенном экране, откройте «Контроль активности» (Батарея) и выберите «Нет ограничений».")
            .setPositiveButton("Открыть настройки") { _, _ ->
                try {
                    startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = Uri.fromParts("package", packageName, null)
                        }
                    )
                } catch (_: Exception) {
                }
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        val action = intent.action ?: return
        val type = intent.type.orEmpty()

        when (action) {
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                val streamUri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                    ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri

                when {
                    type.startsWith("video/") -> {
                        val uri = streamUri ?: return
                        stageSharedVideoAndCast(uri)
                    }
                    type.startsWith("image/") -> {
                        val uri = streamUri ?: return
                        stageSharedPhotosAndCast(listOf(uri))
                    }
                    type == "text/plain" -> {
                        val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
                        if (sharedText.isNotBlank()) {
                            binding.etUrl.setText(sharedText)
                            CastService.sendCommand(this, CastService.ACTION_CAST_URL) {
                                putExtra(CastService.EXTRA_URL, sharedText)
                            }
                        }
                    }
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                if (type.startsWith("image/")) {
                    @Suppress("DEPRECATION")
                    val extraUris = intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                    val uris = if (!extraUris.isNullOrEmpty()) {
                        extraUris
                    } else {
                        val cd = intent.clipData
                        if (cd != null) {
                            (0 until cd.itemCount).mapNotNull { cd.getItemAt(it).uri }
                        } else emptyList()
                    }
                    if (uris.isNotEmpty()) {
                        stageSharedPhotosAndCast(uris)
                    }
                }
            }
        }
    }

    /**
     * Copies shared photos into app cache while MainActivity holds the temporary
     * FLAG_GRANT_READ_URI_PERMISSION from Google Photos / Gallery / Telegram.
     */
    private fun stageSharedPhotosAndCast(uris: List<Uri>) {
        lifecycleScope.launch {
            val localUris = withContext(Dispatchers.IO) {
                val dir = File(cacheDir, "aircast_shared_photos").apply {
                    if (exists()) deleteRecursively()
                    mkdirs()
                }
                val result = ArrayList<Uri>()
                uris.forEachIndexed { idx, uri ->
                    try {
                        val outFile = File(dir, "photo_$idx.bin")
                        contentResolver.openInputStream(uri)?.use { inp ->
                            FileOutputStream(outFile).use { out -> inp.copyTo(out, 65536) }
                        }
                        if (outFile.isFile && outFile.length() > 0) {
                            result.add(Uri.fromFile(outFile))
                        } else {
                            result.add(uri)
                        }
                    } catch (_: Exception) {
                        result.add(uri)
                    }
                }
                result
            }
            if (localUris.isNotEmpty()) {
                CastService.sendCommand(this@MainActivity, CastService.ACTION_CAST_PHOTOS) {
                    putParcelableArrayListExtra(CastService.EXTRA_URIS, localUris)
                }
            }
        }
    }

    /**
     * Forwards temporary URI read grant (ClipData + FLAG_GRANT_READ_URI_PERMISSION)
     * to CastService; falls back to copying if Google Photos serves a one-shot stream.
     */
    private fun stageSharedVideoAndCast(uri: Uri) {
        val isGooglePhotos = uri.authority?.contains("photos.contentprovider", ignoreCase = true) == true
        if (!isGooglePhotos) {
            CastService.sendCommand(this, CastService.ACTION_CAST_LOCAL_VIDEO) {
                putExtra(CastService.EXTRA_URI, uri)
                clipData = ClipData.newRawUri("video", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            return
        }

        Toast.makeText(this, "Загрузка видео из Google Фото…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val stagedUri = withContext(Dispatchers.IO) {
                try {
                    val dir = File(cacheDir, "aircast_shared_video").apply {
                        if (exists()) deleteRecursively()
                        mkdirs()
                    }
                    val outFile = File(dir, "shared_video.mp4")
                    contentResolver.openInputStream(uri)?.use { inp ->
                        FileOutputStream(outFile).use { out -> inp.copyTo(out, 131072) }
                    }
                    if (outFile.isFile && outFile.length() > 0) Uri.fromFile(outFile) else uri
                } catch (_: Exception) {
                    uri
                }
            }
            CastService.sendCommand(this@MainActivity, CastService.ACTION_CAST_LOCAL_VIDEO) {
                putExtra(CastService.EXTRA_URI, stagedUri)
                clipData = ClipData.newRawUri("video", stagedUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
    }

    private fun showManualIpDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            hint = "Например: 192.168.1.183"
            setText(CastService.state.value.cubeIp)
            setPadding(48, 32, 48, 32)
        }
        AlertDialog.Builder(this)
            .setTitle("IP-адрес кубика CINEMOOD")
            .setMessage("Введите IP кубика в вашей Wi-Fi сети:")
            .setView(input)
            .setPositiveButton("Сохранить") { _, _ ->
                val ip = input.text?.toString()?.trim().orEmpty()
                if (ip.isNotBlank()) {
                    CastService.sendCommand(this, CastService.ACTION_SET_CUBE) {
                        putExtra(CastService.EXTRA_CUBE_IP, ip)
                        putExtra(CastService.EXTRA_CUBE_NAME, "CINEMOOD ($ip)")
                    }
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun takePersistableReadPermission(uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: Exception) {
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val st = CastService.state.value
        if (st.mode == CastMode.VIDEO && !st.isBusy && event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP -> {
                    val next = ((if (st.isMuted) 0f else st.volume) + 0.1f).coerceIn(0f, 1f)
                    CastService.sendCommand(this, CastService.ACTION_SET_VOLUME) {
                        putExtra(CastService.EXTRA_VOLUME, next)
                    }
                    return true
                }
                KeyEvent.KEYCODE_VOLUME_DOWN -> {
                    val next = ((if (st.isMuted) 0f else st.volume) - 0.1f).coerceIn(0f, 1f)
                    CastService.sendCommand(this, CastService.ACTION_SET_VOLUME) {
                        putExtra(CastService.EXTRA_VOLUME, next)
                    }
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun formatTime(seconds: Double): String {
        val total = seconds.toLong().coerceAtLeast(0L)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%02d:%02d", m, s)
        }
    }
}
