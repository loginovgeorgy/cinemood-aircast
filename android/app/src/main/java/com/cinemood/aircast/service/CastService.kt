package com.cinemood.aircast.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.provider.OpenableColumns
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.cinemood.aircast.R
import com.cinemood.aircast.media.AmbientGenerator
import com.cinemood.aircast.media.AmbientScene
import com.cinemood.aircast.media.OfflineDownloader
import com.cinemood.aircast.media.PhotoHelper
import com.cinemood.aircast.media.PreparedVideo
import com.cinemood.aircast.media.ResolvedMedia
import com.cinemood.aircast.media.UrlResolver
import com.cinemood.aircast.media.VideoOptimizer
import com.cinemood.aircast.net.AirPlayClient
import com.cinemood.aircast.net.CubeDiscovery
import com.cinemood.aircast.net.DiscoveredCube
import com.cinemood.aircast.server.MediaHttpServer
import com.cinemood.aircast.ui.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.random.Random

enum class CastMode {
    IDLE,
    VIDEO,
    PHOTO,
    PREPARING
}

data class CastState(
    val cubeIp: String = "",
    val cubeName: String = "",
    val discoveredCubes: List<DiscoveredCube> = emptyList(),
    val isScanning: Boolean = false,
    val mode: CastMode = CastMode.IDLE,
    val title: String = "",
    val sourceBadge: String = "",
    val statusText: String = "Готов к работе",
    val isBusy: Boolean = false,
    val isPlaying: Boolean = false,
    val positionSec: Double = 0.0,
    val durationSec: Double = 0.0,
    val photoIndex: Int = 0,
    val photoCount: Int = 0,
    val slideshowRunning: Boolean = false,
    val slideshowIntervalSec: Int = 5,
    val slideshowShuffle: Boolean = false,
    val loopEnabled: Boolean = false,
    val sleepRemainingSec: Int = 0,
    val volume: Float = 1.0f,
    val isMuted: Boolean = false,
    val autoOptimize: Boolean = true,
    val rotationDeg: Int = 0,
    val preparedVideos: List<PreparedVideo> = emptyList(),
    val errorText: String? = null,
    val logs: List<String> = emptyList()
)

class CastService : Service() {

    companion object {
        private const val CHANNEL_ID = "cinemood_aircast_playback"
        private const val NOTIFICATION_ID = 1001
        private const val PREFS_NAME = "aircast_prefs"
        private const val KEY_CUBE_IP = "cube_ip"
        private const val KEY_CUBE_NAME = "cube_name"
        private const val KEY_AUTO_OPT = "auto_optimize"
        private const val KEY_ROTATION = "rotation_deg"

        const val ACTION_DISCOVER = "com.cinemood.aircast.ACTION_DISCOVER"
        const val ACTION_SET_CUBE = "com.cinemood.aircast.ACTION_SET_CUBE"
        const val ACTION_SET_AUTO_OPTIMIZE = "com.cinemood.aircast.ACTION_SET_AUTO_OPTIMIZE"
        const val ACTION_ROTATE_90 = "com.cinemood.aircast.ACTION_ROTATE_90"
        const val ACTION_REFRESH_LIBRARY = "com.cinemood.aircast.ACTION_REFRESH_LIBRARY"
        const val ACTION_CAST_LOCAL_VIDEO = "com.cinemood.aircast.ACTION_CAST_LOCAL_VIDEO"
        const val ACTION_PREPARE_LOCAL_VIDEO = "com.cinemood.aircast.ACTION_PREPARE_LOCAL_VIDEO"
        const val ACTION_CAST_PREPARED_FILE = "com.cinemood.aircast.ACTION_CAST_PREPARED_FILE"
        const val ACTION_DELETE_PREPARED_FILE = "com.cinemood.aircast.ACTION_DELETE_PREPARED_FILE"
        const val ACTION_CAST_URL = "com.cinemood.aircast.ACTION_CAST_URL"
        const val ACTION_DOWNLOAD_URL = "com.cinemood.aircast.ACTION_DOWNLOAD_URL"
        const val ACTION_CAST_CAPTURED = "com.cinemood.aircast.ACTION_CAST_CAPTURED"
        const val ACTION_DOWNLOAD_CAPTURED = "com.cinemood.aircast.ACTION_DOWNLOAD_CAPTURED"
        const val ACTION_CAST_PHOTOS = "com.cinemood.aircast.ACTION_CAST_PHOTOS"
        const val ACTION_CAST_AMBIENT = "com.cinemood.aircast.ACTION_CAST_AMBIENT"
        const val ACTION_SEND_DOODLE_FRAME = "com.cinemood.aircast.ACTION_SEND_DOODLE_FRAME"
        const val ACTION_CAST_DOODLE_VIDEO = "com.cinemood.aircast.ACTION_CAST_DOODLE_VIDEO"
        const val ACTION_TOGGLE_PLAY_PAUSE = "com.cinemood.aircast.ACTION_TOGGLE_PLAY_PAUSE"
        const val ACTION_SET_VOLUME = "com.cinemood.aircast.ACTION_SET_VOLUME"
        const val ACTION_TOGGLE_MUTE = "com.cinemood.aircast.ACTION_TOGGLE_MUTE"
        const val ACTION_TOGGLE_LOOP = "com.cinemood.aircast.ACTION_TOGGLE_LOOP"
        const val ACTION_CYCLE_SLEEP_TIMER = "com.cinemood.aircast.ACTION_CYCLE_SLEEP_TIMER"
        const val ACTION_SEEK = "com.cinemood.aircast.ACTION_SEEK"
        const val ACTION_SEEK_DELTA = "com.cinemood.aircast.ACTION_SEEK_DELTA"
        const val ACTION_PHOTO_NEXT = "com.cinemood.aircast.ACTION_PHOTO_NEXT"
        const val ACTION_PHOTO_PREV = "com.cinemood.aircast.ACTION_PHOTO_PREV"
        const val ACTION_TOGGLE_SLIDESHOW = "com.cinemood.aircast.ACTION_TOGGLE_SLIDESHOW"
        const val ACTION_CYCLE_SLIDESHOW_INTERVAL = "com.cinemood.aircast.ACTION_CYCLE_SLIDESHOW_INTERVAL"
        const val ACTION_TOGGLE_SLIDESHOW_SHUFFLE = "com.cinemood.aircast.ACTION_TOGGLE_SLIDESHOW_SHUFFLE"
        const val ACTION_STOP = "com.cinemood.aircast.ACTION_STOP"

        const val EXTRA_CUBE_IP = "extra_cube_ip"
        const val EXTRA_CUBE_NAME = "extra_cube_name"
        const val EXTRA_URI = "extra_uri"
        const val EXTRA_URIS = "extra_uris"
        const val EXTRA_URL = "extra_url"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_IS_HLS = "extra_is_hls"
        const val EXTRA_HEADER_KEYS = "extra_header_keys"
        const val EXTRA_HEADER_VALUES = "extra_header_values"
        const val EXTRA_FILE_PATH = "extra_file_path"
        const val EXTRA_AMBIENT_ID = "extra_ambient_id"
        const val EXTRA_JPEG_BYTES = "extra_jpeg_bytes"
        const val EXTRA_VOLUME = "extra_volume"
        const val EXTRA_AUTO_OPTIMIZE = "extra_auto_optimize"
        const val EXTRA_POSITION = "extra_position"
        const val EXTRA_DELTA = "extra_delta"

        private val _state = MutableStateFlow(CastState())
        val state: StateFlow<CastState> = _state.asStateFlow()

        @Volatile
        private var pendingDoodleBytes: ByteArray? = null

        fun sendLiveDoodleFrame(context: Context, jpegBytes: ByteArray) {
            pendingDoodleBytes = jpegBytes
            sendCommand(context, ACTION_SEND_DOODLE_FRAME)
        }

        fun sendCommand(context: Context, action: String, extras: (Intent.() -> Unit)? = null) {
            val intent = Intent(context, CastService::class.java).apply {
                this.action = action
                extras?.invoke(this)
            }
            val needsForeground = action in setOf(
                ACTION_CAST_LOCAL_VIDEO,
                ACTION_PREPARE_LOCAL_VIDEO,
                ACTION_CAST_PREPARED_FILE,
                ACTION_CAST_URL,
                ACTION_DOWNLOAD_URL,
                ACTION_CAST_CAPTURED,
                ACTION_DOWNLOAD_CAPTURED,
                ACTION_CAST_PHOTOS,
                ACTION_CAST_AMBIENT,
                ACTION_CAST_DOODLE_VIDEO
            )
            if (needsForeground && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var httpServer: MediaHttpServer
    private var airPlay: AirPlayClient? = null
    private var activeTaskJob: Job? = null
    private var pollJob: Job? = null
    private var photoKeepAliveJob: Job? = null
    private var slideshowJob: Job? = null
    private var clockJob: Job? = null
    private var sleepTimerJob: Job? = null
    private var doodleJob: Job? = null

    private var currentPhotoUris: List<Uri> = emptyList()
    private var currentRemotePhotoBytes: ByteArray? = null
    private var currentLocalVideoUri: Uri? = null
    private var currentAmbientScene: AmbientScene? = null
    private var currentMediaUrl: String? = null
    private var currentResumeKey: String? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        httpServer = MediaHttpServer(this, 8900) { addLog(it) }

        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val savedIp = prefs.getString(KEY_CUBE_IP, "") ?: ""
        val savedName = prefs.getString(KEY_CUBE_NAME, "") ?: ""
        val autoOpt = prefs.getBoolean(KEY_AUTO_OPT, true)
        val rot = prefs.getInt(KEY_ROTATION, 0)
        _state.update {
            it.copy(
                cubeIp = savedIp,
                cubeName = savedName.ifBlank { savedIp },
                autoOptimize = autoOpt,
                rotationDeg = rot,
                preparedVideos = VideoOptimizer.listPreparedVideos(this)
            )
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCOVER -> scope.launch { runDiscovery() }
            ACTION_REFRESH_LIBRARY -> refreshLibrary()
            ACTION_SET_CUBE -> {
                val ip = intent.getStringExtra(EXTRA_CUBE_IP)?.trim().orEmpty()
                val name = intent.getStringExtra(EXTRA_CUBE_NAME)?.trim().orEmpty()
                if (ip.isNotBlank()) {
                    saveCube(ip, name.ifBlank { "CINEMOOD ($ip)" })
                    addLog("Кубик выбран вручную: $ip")
                }
            }
            ACTION_SET_AUTO_OPTIMIZE -> {
                val enabled = intent.getBooleanExtra(EXTRA_AUTO_OPTIMIZE, true)
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                    .putBoolean(KEY_AUTO_OPT, enabled)
                    .apply()
                _state.update { it.copy(autoOptimize = enabled) }
                addLog("Авто-сжатие 480p: ${if (enabled) "ВКЛ" else "ВЫКЛ"}")
            }
            ACTION_ROTATE_90 -> {
                val nextRot = (_state.value.rotationDeg + 90) % 360
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                    .putInt(KEY_ROTATION, nextRot)
                    .apply()
                _state.update { it.copy(rotationDeg = nextRot) }
                addLog("Поворот: ${nextRot}°")

                when {
                    currentAmbientScene == AmbientScene.CLOCK -> scope.launch { renderAndSendClock() }
                    currentAmbientScene != null && !_state.value.isBusy -> {
                        val sc = currentAmbientScene!!
                        launchTask { castAmbientScene(sc) }
                    }
                    _state.value.mode == CastMode.PHOTO -> scope.launch { reapplyPhotoRotation() }
                    _state.value.mode == CastMode.VIDEO -> {
                        val localUri = currentLocalVideoUri
                        if (localUri != null && !_state.value.isBusy) {
                            launchTask { castLocalVideo(localUri) }
                        }
                    }
                }
            }
            ACTION_TOGGLE_LOOP -> {
                val next = !_state.value.loopEnabled
                _state.update { it.copy(loopEnabled = next) }
                addLog("Повтор (Loop): ${if (next) "ВКЛ" else "ВЫКЛ"}")
            }
            ACTION_CYCLE_SLEEP_TIMER -> cycleSleepTimer()
            ACTION_CAST_AMBIENT -> {
                val scene = AmbientScene.fromId(intent.getStringExtra(EXTRA_AMBIENT_ID))
                if (scene != null) {
                    startForegroundCompat("Запуск: ${scene.label}")
                    launchTask { castAmbientScene(scene) }
                }
            }
            ACTION_SEND_DOODLE_FRAME -> triggerLiveDoodleSend()
            ACTION_CAST_DOODLE_VIDEO -> {
                startForegroundCompat("Запуск анимации рисунка…")
                val path = intent.getStringExtra(EXTRA_FILE_PATH).orEmpty()
                if (path.isNotBlank()) launchTask { castDoodleAnimationFile(File(path)) }
            }
            ACTION_SET_VOLUME -> {
                val vol = intent.getFloatExtra(EXTRA_VOLUME, 1.0f).coerceIn(0f, 1f)
                scope.launch { applyVolume(vol, muted = vol <= 0.001f) }
            }
            ACTION_TOGGLE_MUTE -> {
                val nextMute = !_state.value.isMuted
                val targetVol = if (nextMute) 0f else _state.value.volume.takeIf { it > 0.05f } ?: 0.7f
                scope.launch { applyVolume(targetVol, muted = nextMute) }
            }
            ACTION_CAST_LOCAL_VIDEO -> {
                startForegroundCompat("Подготовка видео…")
                @Suppress("DEPRECATION")
                val uri = intent.getParcelableExtra<Uri>(EXTRA_URI)
                if (uri != null) launchTask { castLocalVideo(uri) }
            }
            ACTION_PREPARE_LOCAL_VIDEO -> {
                startForegroundCompat("Офлайн-подготовка фильма…")
                @Suppress("DEPRECATION")
                val uri = intent.getParcelableExtra<Uri>(EXTRA_URI)
                if (uri != null) launchTask { prepareLocalVideoOffline(uri) }
            }
            ACTION_CAST_PREPARED_FILE -> {
                startForegroundCompat("Запуск готового файла…")
                val path = intent.getStringExtra(EXTRA_FILE_PATH).orEmpty()
                if (path.isNotBlank()) launchTask { castPreparedFile(File(path)) }
            }
            ACTION_DELETE_PREPARED_FILE -> {
                val path = intent.getStringExtra(EXTRA_FILE_PATH).orEmpty()
                if (path.isNotBlank()) {
                    try {
                        val f = File(path)
                        if (f.delete()) addLog("Удалено: ${f.name}")
                    } catch (_: Exception) {
                    }
                    refreshLibrary()
                }
            }
            ACTION_CAST_URL -> {
                startForegroundCompat("Загрузка ссылки…")
                val rawUrl = intent.getStringExtra(EXTRA_URL).orEmpty()
                if (rawUrl.isNotBlank()) launchTask { castUrl(rawUrl) }
            }
            ACTION_DOWNLOAD_URL -> {
                startForegroundCompat("Скачивание видео офлайн…")
                val rawUrl = intent.getStringExtra(EXTRA_URL).orEmpty()
                if (rawUrl.isNotBlank()) launchTask { downloadUrlOffline(rawUrl) }
            }
            ACTION_CAST_CAPTURED -> {
                startForegroundCompat("Подключение потока…")
                val (url, title, isHls, hdrs) = extractCapturedExtras(intent)
                if (url.isNotBlank()) launchTask { castCapturedStream(url, title, isHls, hdrs) }
            }
            ACTION_DOWNLOAD_CAPTURED -> {
                startForegroundCompat("Скачивание веб-видео…")
                val (url, title, isHls, hdrs) = extractCapturedExtras(intent)
                if (url.isNotBlank()) launchTask { downloadCapturedOffline(url, title, isHls, hdrs) }
            }
            ACTION_CAST_PHOTOS -> {
                startForegroundCompat("Отправка фото…")
                @Suppress("DEPRECATION")
                val uris = intent.getParcelableArrayListExtra<Uri>(EXTRA_URIS).orEmpty()
                if (uris.isNotEmpty()) launchTask { castPhotos(uris) }
            }
            ACTION_TOGGLE_PLAY_PAUSE -> scope.launch { togglePlayPause() }
            ACTION_SEEK -> {
                val pos = intent.getDoubleExtra(EXTRA_POSITION, 0.0)
                scope.launch { seekTo(pos) }
            }
            ACTION_SEEK_DELTA -> {
                val delta = intent.getDoubleExtra(EXTRA_DELTA, 0.0)
                scope.launch { seekTo((_state.value.positionSec + delta).coerceAtLeast(0.0)) }
            }
            ACTION_PHOTO_NEXT -> scope.launch { stepPhoto(+1) }
            ACTION_PHOTO_PREV -> scope.launch { stepPhoto(-1) }
            ACTION_TOGGLE_SLIDESHOW -> toggleSlideshow()
            ACTION_CYCLE_SLIDESHOW_INTERVAL -> {
                val cur = _state.value.slideshowIntervalSec
                val next = when (cur) {
                    3 -> 5
                    5 -> 10
                    10 -> 30
                    else -> 3
                }
                _state.update { it.copy(slideshowIntervalSec = next) }
                addLog("Интервал слайдшоу: ${next}с")
            }
            ACTION_TOGGLE_SLIDESHOW_SHUFFLE -> {
                val next = !_state.value.slideshowShuffle
                _state.update { it.copy(slideshowShuffle = next) }
                addLog("Перемешивание фото: ${if (next) "ВКЛ" else "ВЫКЛ"}")
            }
            ACTION_STOP -> scope.launch { stopCasting(stopService = true) }
        }
        return START_NOT_STICKY
    }

    private data class CapturedPayload(
        val url: String,
        val title: String,
        val isHls: Boolean,
        val headers: Map<String, String>
    )

    private fun extractCapturedExtras(intent: Intent): CapturedPayload {
        val url = intent.getStringExtra(EXTRA_URL).orEmpty()
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "Веб-видео" }
        val isHls = intent.getBooleanExtra(EXTRA_IS_HLS, false)
        val keys = intent.getStringArrayListExtra(EXTRA_HEADER_KEYS).orEmpty()
        val vals = intent.getStringArrayListExtra(EXTRA_HEADER_VALUES).orEmpty()
        val hdrs = LinkedHashMap<String, String>()
        for (i in 0 until minOf(keys.size, vals.size)) {
            hdrs[keys[i]] = vals[i]
        }
        return CapturedPayload(url, title, isHls, hdrs)
    }

    private fun launchTask(block: suspend () -> Unit) {
        activeTaskJob?.cancel()
        activeTaskJob = scope.launch {
            try {
                block()
            } catch (_: CancellationException) {
                addLog("Операция отменена")
            }
        }
    }

    private fun cycleSleepTimer() {
        val cur = _state.value.sleepRemainingSec
        val nextMinutes = when {
            cur <= 0 -> 15
            cur <= 15 * 60 -> 30
            cur <= 30 * 60 -> 45
            cur <= 45 * 60 -> 60
            else -> 0
        }
        sleepTimerJob?.cancel()
        if (nextMinutes == 0) {
            _state.update { it.copy(sleepRemainingSec = 0) }
            addLog("Таймер сна: ВЫКЛ")
            return
        }
        val totalSec = nextMinutes * 60
        _state.update { it.copy(sleepRemainingSec = totalSec) }
        addLog("Таймер сна: $nextMinutes мин")
        sleepTimerJob = scope.launch {
            var rem = totalSec
            while (isActive && rem > 0) {
                delay(1000)
                rem--
                _state.update { it.copy(sleepRemainingSec = rem) }
            }
            if (isActive && rem == 0) {
                addLog("Таймер сна сработал — выключаю трансляцию")
                stopCasting(stopService = true)
            }
        }
    }

    private fun triggerLiveDoodleSend() {
        if (doodleJob?.isActive == true) return
        doodleJob = scope.launch {
            while (true) {
                val bytes = pendingDoodleBytes ?: break
                pendingDoodleBytes = null
                try {
                    if (airPlay == null || _state.value.mode != CastMode.PHOTO) {
                        val cubeIp = ensureCubeReady() ?: break
                        stopCurrentPlaybackOnly()
                        acquireLocks()
                        airPlay = AirPlayClient(cubeIp)
                    }
                    val finalBytes = if (_state.value.rotationDeg != 0) {
                        PhotoHelper.bytesToJpeg(bytes, _state.value.rotationDeg)
                    } else {
                        bytes
                    }
                    currentRemotePhotoBytes = bytes
                    val st = airPlay?.sendPhoto(finalBytes, "Dissolve") ?: 0
                    if (st in 200..299) {
                        startPhotoKeepAlive()
                        _state.update {
                            it.copy(
                                isBusy = false,
                                mode = CastMode.PHOTO,
                                title = "🎨 Рисовашка (Live)",
                                sourceBadge = "ХОЛСТ",
                                photoIndex = 0,
                                photoCount = 1,
                                slideshowRunning = false,
                                statusText = "Живой холст на кубике",
                                errorText = null
                            )
                        }
                    }
                } catch (e: Exception) {
                    addLog("Ошибка отправки рисунка: ${e.message}")
                    airPlay = null
                    break
                }
            }
        }
    }

    private suspend fun castDoodleAnimationFile(file: File) {
        if (!file.isFile) return
        stopCurrentPlaybackOnly(sendStop = false)
        _state.update {
            it.copy(
                isBusy = true,
                errorText = null,
                mode = CastMode.VIDEO,
                title = "🎨 Анимация рисунка",
                sourceBadge = "МУЛЬТИК",
                loopEnabled = true,
                statusText = "Подключение к кубику…"
            )
        }
        try {
            val cubeIp = ensureCubeReady() ?: return
            acquireLocks()
            httpServer.start()
            val phoneIp = CubeDiscovery.detectLocalIpForPeer(cubeIp)
            val mediaUrl = httpServer.registerLocalFile(phoneIp, file, file.name)
            startVideoSession(cubeIp, mediaUrl, "🎨 Анимация рисунка", "МУЛЬТИК", startPos = 0.0, resumeKey = null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleError("Ошибка запуска мультика: ${e.message}", e)
        }
    }

    private suspend fun applyVolume(vol: Float, muted: Boolean) {
        val safeVol = vol.coerceIn(0f, 1f)
        _state.update {
            it.copy(
                volume = if (!muted) safeVol else it.volume,
                isMuted = muted
            )
        }
        val client = airPlay ?: return
        try {
            val sendVal = if (muted) 0f else safeVol
            client.setVolume(sendVal)
            addLog(if (muted) "Звук: Mute (0%)" else "Звук: ${(sendVal * 100).toInt()}%")
        } catch (e: Exception) {
            addLog("Ошибка громкости: ${e.message}")
        }
    }

    private suspend fun castAmbientScene(scene: AmbientScene) {
        stopCurrentPlaybackOnly(sendStop = scene.isClock)
        currentAmbientScene = scene
        if (scene.isClock) {
            _state.update {
                it.copy(
                    isBusy = true,
                    errorText = null,
                    mode = CastMode.PHOTO,
                    title = "Ночные часы",
                    sourceBadge = "ЧАСЫ",
                    photoIndex = 0,
                    photoCount = 1,
                    slideshowRunning = false,
                    statusText = "Подключение к кубику…"
                )
            }
            try {
                val cubeIp = ensureCubeReady() ?: return
                acquireLocks()
                airPlay = AirPlayClient(cubeIp)
                renderAndSendClock()
                _state.update { it.copy(isBusy = false, statusText = "Обновляется каждую минуту") }
                clockJob?.cancel()
                clockJob = scope.launch {
                    var lastMinute = SimpleDateFormat("HH:mm", Locale.US).format(Date())
                    while (isActive && currentAmbientScene == AmbientScene.CLOCK) {
                        delay(10_000)
                        val nowMin = SimpleDateFormat("HH:mm", Locale.US).format(Date())
                        if (nowMin != lastMinute) {
                            lastMinute = nowMin
                            renderAndSendClock()
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handleError("Ошибка часов: ${e.message}", e)
            }
            return
        }

        _state.update {
            it.copy(
                isBusy = true,
                errorText = null,
                mode = CastMode.VIDEO,
                title = scene.label,
                sourceBadge = "НОЧНИК",
                loopEnabled = true,
                statusText = "Подключение к кубику…"
            )
        }
        try {
            val cubeIp = ensureCubeReady() ?: return
            acquireLocks()
            httpServer.start()
            val phoneIp = CubeDiscovery.detectLocalIpForPeer(cubeIp)
            val rot = _state.value.rotationDeg

            _state.update { it.copy(statusText = "Генерация сцены: 0%") }
            val file = AmbientGenerator.getOrGenerateVideo(
                context = this,
                scene = scene,
                rotationClockwiseDeg = rot,
                onProgress = { pct -> _state.update { it.copy(statusText = "Генерация сцены: $pct%") } },
                onLog = { addLog(it) }
            )
            val mediaUrl = httpServer.registerLocalFile(phoneIp, file, file.name)
            startVideoSession(cubeIp, mediaUrl, scene.label, "НОЧНИК", startPos = 0.0, resumeKey = null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleError("Ошибка сцены: ${e.message}", e)
        }
    }

    private suspend fun renderAndSendClock() {
        val client = airPlay ?: return
        try {
            val jpeg = AmbientGenerator.renderNightClockJpeg(_state.value.rotationDeg)
            val st = client.sendPhoto(jpeg, "None")
            if (st in 200..299) {
                val timeStr = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
                _state.update { it.copy(title = "Ночные часы ($timeStr)") }
                updateNotification("Ночные часы: $timeStr")
            }
        } catch (e: Exception) {
            addLog("Ошибка обновления часов: ${e.message}")
        }
    }

    private fun refreshLibrary() {
        val list = VideoOptimizer.listPreparedVideos(this)
        _state.update { it.copy(preparedVideos = list) }
    }

    private fun saveCube(ip: String, name: String) {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
            .putString(KEY_CUBE_IP, ip)
            .putString(KEY_CUBE_NAME, name)
            .apply()
        _state.update { it.copy(cubeIp = ip, cubeName = name, errorText = null) }
    }

    private suspend fun runDiscovery(): String? {
        _state.update { it.copy(isScanning = true, errorText = null) }
        addLog("Поиск кубика (Wi-Fi / Hotspot)…")
        val found = CubeDiscovery.discover(this, 3500L)
        _state.update { it.copy(isScanning = false, discoveredCubes = found) }
        return if (found.isNotEmpty()) {
            val first = found.first()
            saveCube(first.ip, first.name)
            addLog("Найден кубик: ${first.name} (${first.ip})")
            first.ip
        } else {
            addLog("Кубик не найден автоматически")
            _state.value.cubeIp.takeIf { it.isNotBlank() }
        }
    }

    private suspend fun ensureCubeReady(): String? {
        var ip = _state.value.cubeIp
        if (ip.isBlank() || !CubeDiscovery.isPortOpen(ip, CubeDiscovery.AIRPLAY_PORT, 600)) {
            ip = runDiscovery().orEmpty()
        }
        if (ip.isBlank() || !CubeDiscovery.isPortOpen(ip, CubeDiscovery.AIRPLAY_PORT, 800)) {
            val msg = "Кубик не отвечает на порту 7000. Проверьте Wi-Fi/Hotspot и что кубик включён."
            addLog(msg)
            _state.update {
                it.copy(isBusy = false, mode = CastMode.IDLE, statusText = "Ошибка подключения", errorText = msg)
            }
            releaseLocks()
            stopForeground(STOP_FOREGROUND_REMOVE)
            return null
        }
        return ip
    }

    private suspend fun prepareLocalVideoOffline(uri: Uri) {
        stopCurrentPlaybackOnly()
        val displayName = queryDisplayName(uri) ?: "movie"
        val rot = _state.value.rotationDeg
        _state.update {
            it.copy(
                isBusy = true,
                errorText = null,
                mode = CastMode.PREPARING,
                title = displayName,
                sourceBadge = "ПОДГОТОВКА",
                statusText = "Подготовка 480p: 0%"
            )
        }
        try {
            acquireLocks()
            updateNotification("Подготовка: $displayName")
            val outFile = VideoOptimizer.optimizeTo480p(
                context = this,
                inputUri = uri,
                rotationClockwiseDeg = rot,
                saveToLibraryName = displayName,
                onProgress = { pct ->
                    _state.update { it.copy(statusText = "Подготовка 480p: $pct%") }
                    if (pct % 10 == 0) updateNotification("Подготовка $pct%: $displayName")
                },
                onLog = { addLog(it) }
            )
            refreshLibrary()
            addLog("Готово офлайн: ${outFile.name} (${outFile.length() / (1024 * 1024)} МБ)")
            _state.update {
                it.copy(
                    isBusy = false,
                    mode = CastMode.IDLE,
                    statusText = "Сохранено в «Готовые для кубика»",
                    errorText = null
                )
            }
            releaseLocks()
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleError("Ошибка подготовки: ${e.message}", e)
        }
    }

    private suspend fun downloadUrlOffline(rawInput: String) {
        stopCurrentPlaybackOnly()
        val rot = _state.value.rotationDeg
        _state.update {
            it.copy(
                isBusy = true,
                errorText = null,
                mode = CastMode.PREPARING,
                title = "Разбор ссылки…",
                sourceBadge = "ОФЛАЙН",
                statusText = "Разбор ссылки…"
            )
        }
        try {
            acquireLocks()
            val resolved = UrlResolver.resolve(rawInput, httpServer.okHttp) { addLog(it) }
            when (resolved) {
                is ResolvedMedia.DirectVideo -> {
                    _state.update { it.copy(title = resolved.title) }
                    val out = OfflineDownloader.downloadToLibrary(
                        context = this,
                        url = resolved.url,
                        title = resolved.title,
                        isHls = false,
                        headers = resolved.headers,
                        okHttp = httpServer.okHttp,
                        rotationClockwiseDeg = rot,
                        optimizeAfter = _state.value.autoOptimize,
                        onStatus = { s ->
                            _state.update { it.copy(statusText = s) }
                            updateNotification("${resolved.title}: $s")
                        },
                        onLog = { addLog(it) }
                    )
                    finishOfflineDownload(out)
                }
                is ResolvedMedia.HlsStream -> {
                    _state.update { it.copy(title = resolved.title) }
                    val out = OfflineDownloader.downloadToLibrary(
                        context = this,
                        url = resolved.url,
                        title = resolved.title,
                        isHls = true,
                        headers = resolved.headers,
                        okHttp = httpServer.okHttp,
                        rotationClockwiseDeg = rot,
                        optimizeAfter = true,
                        onStatus = { s ->
                            _state.update { it.copy(statusText = s) }
                            updateNotification("${resolved.title}: $s")
                        },
                        onLog = { addLog(it) }
                    )
                    finishOfflineDownload(out)
                }
                is ResolvedMedia.RemoteImage -> {
                    throw Exception("Это картинка — используйте кнопку «На кубик»")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleError("Ошибка скачивания: ${e.message}", e)
        }
    }

    private suspend fun downloadCapturedOffline(
        url: String,
        title: String,
        isHls: Boolean,
        headers: Map<String, String>
    ) {
        stopCurrentPlaybackOnly()
        val rot = _state.value.rotationDeg
        _state.update {
            it.copy(
                isBusy = true,
                errorText = null,
                mode = CastMode.PREPARING,
                title = title,
                sourceBadge = "ОФЛАЙН",
                statusText = "Начало скачивания…"
            )
        }
        try {
            acquireLocks()
            val out = OfflineDownloader.downloadToLibrary(
                context = this,
                url = url,
                title = title,
                isHls = isHls,
                headers = headers,
                okHttp = httpServer.okHttp,
                rotationClockwiseDeg = rot,
                optimizeAfter = _state.value.autoOptimize,
                onStatus = { s ->
                    _state.update { it.copy(statusText = s) }
                    updateNotification("$title: $s")
                },
                onLog = { addLog(it) }
            )
            finishOfflineDownload(out)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleError("Ошибка скачивания: ${e.message}", e)
        }
    }

    private fun finishOfflineDownload(out: File) {
        refreshLibrary()
        addLog("Сохранено для офлайна: ${out.name} (${out.length() / (1024 * 1024)} МБ)")
        _state.update {
            it.copy(
                isBusy = false,
                mode = CastMode.IDLE,
                statusText = "Скачано: ${out.name}",
                errorText = null
            )
        }
        releaseLocks()
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private suspend fun castPreparedFile(file: File) {
        if (!file.isFile) {
            handleError("Файл не найден: ${file.name}", Exception("Missing file"))
            return
        }
        stopCurrentPlaybackOnly(sendStop = false)
        currentLocalVideoUri = Uri.fromFile(file)
        _state.update {
            it.copy(
                isBusy = true,
                errorText = null,
                title = file.name,
                loopEnabled = false,
                statusText = "Подключение к кубику…",
                mode = CastMode.VIDEO
            )
        }
        try {
            val cubeIp = ensureCubeReady() ?: return
            acquireLocks()
            httpServer.start()
            val phoneIp = CubeDiscovery.detectLocalIpForPeer(cubeIp)
            val rot = _state.value.rotationDeg

            val serveFile = if (rot != 0 && !file.name.contains("_r$rot.")) {
                _state.update { it.copy(statusText = "Поворот ${rot}°: 0%") }
                VideoOptimizer.optimizeTo480p(
                    context = this,
                    inputUri = Uri.fromFile(file),
                    rotationClockwiseDeg = rot,
                    onProgress = { pct -> _state.update { it.copy(statusText = "Поворот ${rot}°: $pct%") } },
                    onLog = { addLog(it) }
                )
            } else {
                file
            }

            val rKey = makeResumeKey(file.name)
            val savedPos = loadResumePos(rKey)
            val mediaUrl = httpServer.registerLocalFile(phoneIp, serveFile, serveFile.name)
            addLog("Офлайн-файл: ${serveFile.name} -> $mediaUrl")
            startVideoSession(cubeIp, mediaUrl, file.name, "ОФЛАЙН 480p", startPos = savedPos, resumeKey = rKey)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleError("Ошибка запуска файла: ${e.message}", e)
        }
    }

    private suspend fun castLocalVideo(uri: Uri) {
        stopCurrentPlaybackOnly(sendStop = false)
        currentLocalVideoUri = uri
        _state.update {
            it.copy(
                isBusy = true,
                errorText = null,
                loopEnabled = false,
                statusText = "Подключение к кубику…",
                mode = CastMode.VIDEO
            )
        }
        try {
            val cubeIp = ensureCubeReady() ?: return
            acquireLocks()
            httpServer.start()
            val phoneIp = CubeDiscovery.detectLocalIpForPeer(cubeIp)
            val rot = _state.value.rotationDeg

            var mediaUrl: String? = null
            var displayTitle = queryDisplayName(uri) ?: "Видео"
            var badge = "ВИДЕО"

            val probe = VideoOptimizer.probe(this, uri)
            val mustTranscode = rot != 0 || (_state.value.autoOptimize && probe.needsOptimization)
            addLog("Анализ: ${probe.width}x${probe.height}, ${probe.videoMime}, ${probe.bitrateBps / 1000} kbps, ${probe.frameRate.toInt()} fps")

            if (mustTranscode) {
                val why = if (rot != 0) "поворот ${rot}°" else probe.reason
                addLog("Оптимизация ($why) -> 480p H.264")
                _state.update { it.copy(title = displayTitle, statusText = "Сжатие в 480p: 0%") }
                updateNotification("Оптимизация видео для кубика…")
                try {
                    val optFile = VideoOptimizer.optimizeTo480p(
                        context = this,
                        inputUri = uri,
                        rotationClockwiseDeg = rot,
                        onProgress = { pct ->
                            _state.update { it.copy(statusText = "Сжатие в 480p: $pct%") }
                        },
                        onLog = { addLog(it) }
                    )
                    mediaUrl = httpServer.registerLocalFile(phoneIp, optFile, displayTitle)
                    badge = if (rot != 0) "480p ${rot}°" else "480p"
                    addLog("Сжато: ${optFile.length() / 1024} КБ")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    addLog("Сжатие не удалось (${e.message}), пробую оригинал…")
                }
            }

            if (mediaUrl == null) {
                val (directUrl, fileName) = httpServer.registerLocalVideo(phoneIp, uri)
                mediaUrl = directUrl
                displayTitle = fileName
            }

            val rKey = makeResumeKey(displayTitle)
            val savedPos = loadResumePos(rKey)
            addLog("Локальный файл: $displayTitle -> $mediaUrl")
            startVideoSession(cubeIp, mediaUrl, displayTitle, badge, startPos = savedPos, resumeKey = rKey)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleError("Ошибка отправки видео: ${e.message}", e)
        }
    }

    private suspend fun castCapturedStream(
        url: String,
        title: String,
        isHls: Boolean,
        headers: Map<String, String>
    ) {
        stopCurrentPlaybackOnly()
        _state.update {
            it.copy(
                isBusy = true,
                errorText = null,
                title = title,
                loopEnabled = false,
                statusText = "Подключение веб-потока…",
                mode = CastMode.VIDEO
            )
        }
        try {
            val cubeIp = ensureCubeReady() ?: return
            acquireLocks()
            httpServer.start()
            val phoneIp = CubeDiscovery.detectLocalIpForPeer(cubeIp)
            val proxied = if (isHls) {
                httpServer.registerHlsProxy(phoneIp, url, headers)
            } else {
                httpServer.registerRemoteProxy(phoneIp, url, headers)
            }
            addLog("Веб-поток (${if (isHls) "HLS" else "MP4"}): $proxied")
            startVideoSession(cubeIp, proxied, title, if (isHls) "WEB HLS" else "WEB", startPos = 0.0, resumeKey = null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleError("Ошибка веб-потока: ${e.message}", e)
        }
    }

    private suspend fun castUrl(rawInput: String) {
        stopCurrentPlaybackOnly()
        _state.update {
            it.copy(
                isBusy = true,
                errorText = null,
                loopEnabled = false,
                statusText = "Разбор ссылки…",
                mode = CastMode.VIDEO
            )
        }
        try {
            val cubeIp = ensureCubeReady() ?: return
            acquireLocks()
            httpServer.start()
            val phoneIp = CubeDiscovery.detectLocalIpForPeer(cubeIp)

            val resolved = UrlResolver.resolve(rawInput, httpServer.okHttp) { addLog(it) }
            when (resolved) {
                is ResolvedMedia.DirectVideo -> {
                    val proxied = httpServer.registerRemoteProxy(phoneIp, resolved.url, resolved.headers)
                    addLog("Прокси видео: $proxied")
                    startVideoSession(cubeIp, proxied, resolved.title, resolved.sourceLabel, startPos = 0.0, resumeKey = null)
                }
                is ResolvedMedia.HlsStream -> {
                    val proxied = httpServer.registerHlsProxy(phoneIp, resolved.url, resolved.headers)
                    addLog("Прокси HLS: $proxied")
                    startVideoSession(cubeIp, proxied, resolved.title, resolved.sourceLabel, startPos = 0.0, resumeKey = null)
                }
                is ResolvedMedia.RemoteImage -> {
                    currentRemotePhotoBytes = resolved.jpegBytes
                    val rotatedBytes = if (_state.value.rotationDeg != 0) {
                        PhotoHelper.bytesToJpeg(resolved.jpegBytes, _state.value.rotationDeg)
                    } else {
                        resolved.jpegBytes
                    }
                    val client = AirPlayClient(cubeIp)
                    airPlay = client
                    val code = client.sendPhoto(rotatedBytes, "Dissolve")
                    if (code !in 200..299) throw Exception("Кубик отклонил /photo (HTTP $code)")
                    _state.update {
                        it.copy(
                            isBusy = false,
                            mode = CastMode.PHOTO,
                            title = resolved.title,
                            sourceBadge = "ФОТО",
                            statusText = "Показ фото",
                            photoIndex = 0,
                            photoCount = 1,
                            slideshowRunning = false
                        )
                    }
                    updateNotification("Фото: ${resolved.title}")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleError("Ошибка ссылки: ${e.message}", e)
        }
    }

    private suspend fun startVideoSession(
        cubeIp: String,
        mediaUrl: String,
        title: String,
        badge: String,
        startPos: Double,
        resumeKey: String?
    ) {
        // Reuse existing AirPlay session on the same cube to avoid unnecessary POST /stop speaker pop
        val existing = airPlay
        val client = if (existing != null && existing.cubeIp == cubeIp) {
            existing
        } else {
            existing?.stop()
            AirPlayClient(cubeIp)
        }
        airPlay = client
        currentMediaUrl = mediaUrl
        currentResumeKey = resumeKey

        if (startPos > 15.0) {
            addLog("Продолжение с ${startPos.toInt() / 60}:${"%02d".format(startPos.toInt() % 60)}")
        }

        _state.update { it.copy(title = title, sourceBadge = badge, statusText = "Запуск на кубике…") }

        // Brief mute during video switch to suppress Allwinner A33 audio pop
        val targetVol = if (_state.value.isMuted) 0f else _state.value.volume
        try {
            client.setVolume(0f)
        } catch (_: Exception) {
        }

        val playStatus = client.play(mediaUrl, 0.0)
        if (playStatus !in 200..299) {
            throw Exception("Кубик отклонил /play (HTTP $playStatus)")
        }
        delay(800)
        client.rate(1.0)
        if (startPos > 15.0) {
            delay(450)
            try {
                client.scrub(startPos)
            } catch (_: Exception) {
            }
        }
        delay(250)
        try {
            client.setVolume(targetVol)
        } catch (_: Exception) {
        }

        _state.update {
            it.copy(
                isBusy = false,
                mode = CastMode.VIDEO,
                title = title,
                sourceBadge = badge,
                isPlaying = true,
                positionSec = startPos,
                durationSec = 0.0,
                statusText = "Воспроизведение"
            )
        }
        updateNotification(title)
        startKeepAliveLoop(client)
    }

    private fun startKeepAliveLoop(client: AirPlayClient) {
        pollJob?.cancel()
        pollJob = scope.launch {
            var tick = 0
            var everPlayed = false
            var lastLoopAttemptMs = 0L
            var zeroAfterPlayCount = 0

            while (isActive && airPlay === client) {
                tick++
                val isLoop = _state.value.loopEnabled
                try {
                    val info = client.playbackInfo()
                    val pos = info.position
                    val dur = info.duration
                    val rate = info.rate

                    if (dur != null && dur > 2.0 && pos != null && pos > 0.3) {
                        everPlayed = true
                        zeroAfterPlayCount = 0
                    }

                    if (pos != null || dur != null) {
                        _state.update { cur ->
                            cur.copy(
                                positionSec = pos ?: cur.positionSec,
                                durationSec = if (dur != null && dur > 0.1) dur else cur.durationSec,
                                isPlaying = if (rate != null) rate > 0.01 else cur.isPlaying,
                                statusText = if ((rate ?: if (cur.isPlaying) 1.0 else 0.0) > 0.01) {
                                    "Воспроизведение"
                                } else {
                                    "Пауза"
                                }
                            )
                        }

                        // Periodically persist Resume position for long videos
                        val rKey = currentResumeKey
                        if (rKey != null && tick % 10 == 0 && pos != null && dur != null && dur > 60.0) {
                            if (pos > 15.0 && dur - pos > 20.0) {
                                saveResumePos(rKey, pos)
                            }
                        }

                        val nowMs = System.currentTimeMillis()
                        val nearEnd = dur != null && pos != null && dur > 2.0 &&
                            pos >= dur - (if (isLoop) 0.75 else 0.8)

                        // Detect EOF where AirReceiver closed the player and now reports dur=0, pos=0
                        val eofReset = everPlayed &&
                            (dur == null || dur < 0.5) &&
                            (pos == null || pos < 0.1)

                        if (eofReset) {
                            zeroAfterPlayCount++
                        }

                        if (nearEnd) {
                            if (isLoop) {
                                if (nowMs - lastLoopAttemptMs > 1800L) {
                                    lastLoopAttemptMs = nowMs
                                    try {
                                        client.scrub(0.0)
                                        client.rate(1.0)
                                    } catch (_: Exception) {
                                        restartLoopPlayback(client)
                                    }
                                }
                            } else {
                                currentResumeKey?.let { clearResumePos(it) }
                                addLog("Видео завершено")
                                stopCasting(stopService = true)
                                return@launch
                            }
                        } else if (eofReset && zeroAfterPlayCount >= 2) {
                            if (isLoop) {
                                zeroAfterPlayCount = 0
                                lastLoopAttemptMs = nowMs
                                restartLoopPlayback(client)
                            } else {
                                currentResumeKey?.let { clearResumePos(it) }
                                addLog("Видео завершено")
                                stopCasting(stopService = true)
                                return@launch
                            }
                        }
                    }
                } catch (e: Exception) {
                    if (_state.value.loopEnabled && currentMediaUrl != null) {
                        try {
                            delay(500)
                            restartLoopPlayback(client)
                            continue
                        } catch (_: Exception) {
                        }
                    }
                    addLog("Сессия AirPlay прервана: ${e.message}")
                    _state.update {
                        it.copy(
                            mode = CastMode.IDLE,
                            isPlaying = false,
                            statusText = "Воспроизведение остановлено"
                        )
                    }
                    releaseLocks()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    return@launch
                }
                delay(if (isLoop) 350L else 1000L)
            }
        }
    }

    private suspend fun restartLoopPlayback(client: AirPlayClient) {
        val url = currentMediaUrl ?: return
        addLog("Повтор видео (Loop)…")
        val targetVol = if (_state.value.isMuted) 0f else _state.value.volume
        try {
            client.setVolume(0f)
        } catch (_: Exception) {
        }
        client.play(url, 0.0)
        delay(650)
        client.rate(1.0)
        delay(200)
        try {
            client.setVolume(targetVol)
        } catch (_: Exception) {
        }
    }

    private suspend fun castPhotos(uris: List<Uri>) {
        stopCurrentPlaybackOnly()
        currentPhotoUris = uris
        _state.update {
            it.copy(
                isBusy = true,
                errorText = null,
                mode = CastMode.PHOTO,
                photoIndex = 0,
                photoCount = uris.size,
                slideshowRunning = false,
                statusText = "Отправка фото…"
            )
        }
        try {
            val cubeIp = ensureCubeReady() ?: return
            acquireLocks()
            airPlay = AirPlayClient(cubeIp)
            showPhotoAt(0, "None")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleError("Ошибка фото: ${e.message}", e)
        }
    }

    private suspend fun reapplyPhotoRotation() {
        val client = airPlay ?: return
        try {
            if (currentPhotoUris.isNotEmpty()) {
                showPhotoAt(_state.value.photoIndex, "None")
            } else if (currentRemotePhotoBytes != null) {
                val bytes = PhotoHelper.bytesToJpeg(currentRemotePhotoBytes!!, _state.value.rotationDeg)
                client.sendPhoto(bytes, "None")
            }
        } catch (e: Exception) {
            addLog("Ошибка поворота фото: ${e.message}")
        }
    }

    private suspend fun showPhotoAt(index: Int, transition: String) {
        val list = currentPhotoUris
        if (list.isEmpty()) return
        val safeIdx = ((index % list.size) + list.size) % list.size
        val uri = list[safeIdx]
        val client = airPlay ?: return

        val rot = _state.value.rotationDeg
        val jpeg = PhotoHelper.loadAsJpeg(this, uri, rot)
        val status = client.sendPhoto(jpeg, transition)
        if (status !in 200..299) {
            throw Exception("Кубик отклонил /photo (HTTP $status)")
        }

        val rotLabel = if (rot != 0) " (${rot}°)" else ""
        val label = "Фото ${safeIdx + 1} из ${list.size}$rotLabel"
        addLog("Показано: $label (${jpeg.size / 1024} КБ)")
        _state.update {
            it.copy(
                isBusy = false,
                mode = CastMode.PHOTO,
                title = label,
                sourceBadge = "ФОТО",
                photoIndex = safeIdx,
                photoCount = list.size,
                statusText = if (it.slideshowRunning) "Слайдшоу (${it.slideshowIntervalSec}с)" else "Показ фото"
            )
        }
        updateNotification(label)
        startPhotoKeepAlive()
    }

    private suspend fun stepPhoto(delta: Int) {
        val list = currentPhotoUris
        if (list.isEmpty()) return
        val nextIdx = if (_state.value.slideshowShuffle && list.size > 2 && delta > 0) {
            var candidate = Random.nextInt(list.size)
            if (candidate == _state.value.photoIndex) candidate = (candidate + 1) % list.size
            candidate
        } else {
            _state.value.photoIndex + delta
        }
        val transition = if (delta >= 0) "Dissolve" else "SlideRight"
        try {
            showPhotoAt(nextIdx, transition)
        } catch (e: Exception) {
            addLog("Ошибка переключения фото: ${e.message}")
        }
    }

    private fun toggleSlideshow() {
        val nowRunning = !_state.value.slideshowRunning
        slideshowJob?.cancel()
        _state.update {
            it.copy(
                slideshowRunning = nowRunning,
                statusText = if (nowRunning) "Слайдшоу (${it.slideshowIntervalSec}с)" else "Показ фото"
            )
        }
        if (nowRunning && currentPhotoUris.size > 1) {
            slideshowJob = scope.launch {
                while (isActive && _state.value.slideshowRunning) {
                    delay(_state.value.slideshowIntervalSec * 1000L)
                    if (_state.value.slideshowRunning) {
                        stepPhoto(+1)
                    }
                }
            }
        }
    }

    private suspend fun togglePlayPause() {
        val client = airPlay ?: return
        if (_state.value.mode != CastMode.VIDEO) return
        val nextPlaying = !_state.value.isPlaying
        try {
            client.rate(if (nextPlaying) 1.0 else 0.0)
            _state.update {
                it.copy(
                    isPlaying = nextPlaying,
                    statusText = if (nextPlaying) "Воспроизведение" else "Пауза"
                )
            }
            updateNotification(_state.value.title)
        } catch (e: Exception) {
            addLog("Ошибка паузы: ${e.message}")
        }
    }

    private suspend fun seekTo(seconds: Double) {
        val client = airPlay ?: return
        if (_state.value.mode != CastMode.VIDEO) return
        val clamped = if (_state.value.durationSec > 0) {
            seconds.coerceIn(0.0, _state.value.durationSec)
        } else {
            seconds.coerceAtLeast(0.0)
        }
        try {
            client.scrub(clamped)
            _state.update { it.copy(positionSec = clamped) }
        } catch (e: Exception) {
            addLog("Ошибка перемотки: ${e.message}")
        }
    }

    private fun startPhotoKeepAlive() {
        if (photoKeepAliveJob?.isActive == true) return
        photoKeepAliveJob = scope.launch {
            while (isActive && _state.value.mode == CastMode.PHOTO) {
                delay(25_000L)
                if (_state.value.mode != CastMode.PHOTO) break
                try {
                    airPlay?.request("GET", "/server-info")
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun stopCurrentPlaybackOnly(sendStop: Boolean = true) {
        pollJob?.cancel()
        photoKeepAliveJob?.cancel()
        slideshowJob?.cancel()
        clockJob?.cancel()
        currentPhotoUris = emptyList()
        currentRemotePhotoBytes = null
        currentLocalVideoUri = null
        currentAmbientScene = null
        currentMediaUrl = null
        currentResumeKey = null
        if (sendStop) {
            airPlay?.stop()
            airPlay = null
        }
    }

    private fun stopCasting(stopService: Boolean) {
        activeTaskJob?.cancel()
        activeTaskJob = null
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        stopCurrentPlaybackOnly()
        httpServer.stop()
        releaseLocks()
        _state.update {
            it.copy(
                mode = CastMode.IDLE,
                isBusy = false,
                isPlaying = false,
                slideshowRunning = false,
                loopEnabled = false,
                sleepRemainingSec = 0,
                positionSec = 0.0,
                durationSec = 0.0,
                photoIndex = 0,
                photoCount = 0,
                title = "",
                sourceBadge = "",
                statusText = "Остановлено"
            )
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (stopService) {
            stopSelf()
        }
    }

    private fun handleError(message: String, e: Exception) {
        addLog("$message (${e.javaClass.simpleName})")
        stopCurrentPlaybackOnly()
        releaseLocks()
        _state.update {
            it.copy(
                isBusy = false,
                mode = CastMode.IDLE,
                isPlaying = false,
                statusText = "Ошибка",
                errorText = message
            )
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun makeResumeKey(name: String): String {
        val d = MessageDigest.getInstance("SHA-1").digest(name.toByteArray(Charsets.UTF_8))
        return "resume_" + d.take(6).joinToString("") { "%02x".format(it) }
    }

    private fun saveResumePos(key: String, pos: Double) {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit().putFloat(key, pos.toFloat()).apply()
    }

    private fun loadResumePos(key: String): Double {
        return getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getFloat(key, 0f).toDouble()
    }

    private fun clearResumePos(key: String) {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit().remove(key).apply()
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Exception) {
            uri.lastPathSegment
        }
    }

    private fun acquireLocks() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CinemoodAirCast::CastWakeLock")
            }
            if (wakeLock?.isHeld == false) wakeLock?.acquire(4 * 60 * 60 * 1000L)
        } catch (_: Exception) {
        }

        try {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
                @Suppress("DEPRECATION")
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "CinemoodAirCast::WifiLock")
            }
            if (wifiLock?.isHeld == false) wifiLock?.acquire()
        } catch (_: Exception) {
        }
    }

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                "CINEMOOD AirCast",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Управление трансляцией и ночником CINEMOOD"
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun startForegroundCompat(text: String) {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(text), type)
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(subtitle: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, CastService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cast)
            .setContentTitle("CINEMOOD AirCast")
            .setContentText(subtitle)
            .setOngoing(true)
            .setContentIntent(openIntent)

        val st = _state.value
        if (st.mode == CastMode.VIDEO) {
            val toggleIntent = PendingIntent.getService(
                this,
                2,
                Intent(this, CastService::class.java).apply { action = ACTION_TOGGLE_PLAY_PAUSE },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(
                if (st.isPlaying) R.drawable.ic_pause else R.drawable.ic_play,
                if (st.isPlaying) "Пауза" else "Играть",
                toggleIntent
            )
        } else if (st.mode == CastMode.PHOTO && st.photoCount > 1) {
            val nextIntent = PendingIntent.getService(
                this,
                3,
                Intent(this, CastService::class.java).apply { action = ACTION_PHOTO_NEXT },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(R.drawable.ic_next, "Далее", nextIntent)
        }

        val stopLabel = if (st.mode == CastMode.PREPARING) "Отмена" else "Стоп"
        builder.addAction(R.drawable.ic_stop, stopLabel, stopIntent)
        return builder.build()
    }

    private fun addLog(line: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val entry = "[$ts] $line"
        _state.update { cur ->
            cur.copy(logs = (cur.logs + entry).takeLast(60))
        }
    }

    override fun onDestroy() {
        activeTaskJob?.cancel()
        sleepTimerJob?.cancel()
        stopCurrentPlaybackOnly()
        httpServer.stop()
        releaseLocks()
        scope.cancel()
        super.onDestroy()
    }
}
