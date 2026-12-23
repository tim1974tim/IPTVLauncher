package com.example.iptvlauncher

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.graphics.BitmapFactory
import android.widget.ImageView
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.*
import android.net.Uri
import android.os.Build
import android.media.AudioManager
import android.provider.DocumentsContract
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.ui.PlayerView
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlin.concurrent.thread
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * Прозрачный диагностический AudioProcessor. Не меняет формат и содержимое PCM:
 * копирует входной буфер на выход, считая ненулевые PCM-сэмплы и peak.
 */
@OptIn(UnstableApi::class)
private class PcmDiagnosticsAudioProcessor(
    private val enabled: () -> Boolean = { true },
    private val emit: (String) -> Unit
) : BaseAudioProcessor() {
    private var configuredEncoding: Int = C.ENCODING_INVALID
    private var configuredSampleRate: Int = -1
    private var configuredChannels: Int = -1
    private var totalBuffers = 0L
    private var totalBytes = 0L
    private var totalSamples = 0L
    private var sampledSamples = 0L
    private var nonZeroSamples = 0L
    private var peakValue = 0.0
    private var lastReportMs = 0L

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        // Выключенная диагностика не участвует в звуковом тракте (меняется при следующем запуске канала).
        if (!enabled()) return AudioProcessor.AudioFormat.NOT_SET
        configuredEncoding = inputAudioFormat.encoding
        configuredSampleRate = inputAudioFormat.sampleRate
        configuredChannels = inputAudioFormat.channelCount
        totalBuffers = 0L
        totalBytes = 0L
        totalSamples = 0L
        sampledSamples = 0L
        nonZeroSamples = 0L
        peakValue = 0.0
        lastReportMs = android.os.SystemClock.elapsedRealtime()
        emit(
            "PCM ДИАГНОСТИКА CONFIG: sampleRate=$configuredSampleRate; " +
                "channels=$configuredChannels; encoding=$configuredEncoding; sampleStrideFrames=32"
        )
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val byteCount = inputBuffer.remaining()
        if (byteCount == 0) return

        // Диагностика не должна сканировать каждый PCM-сэмпл на слабых ТВ-приставках.
        // Считываем все каналы каждого 32-го аудиокадра через абсолютные методы ByteBuffer:
        // исходный буфер, его позиция и сами аудиоданные остаются неизменными.
        val scan = inputBuffer.duplicate().order(ByteOrder.nativeOrder())
        val startPosition = inputBuffer.position()
        val sampleSize = when (configuredEncoding) {
            C.ENCODING_PCM_16BIT -> 2
            C.ENCODING_PCM_FLOAT -> 4
            C.ENCODING_PCM_8BIT -> 1
            else -> 0
        }
        if (sampleSize > 0) {
            val samplesInBuffer = byteCount / sampleSize
            val channels = configuredChannels.coerceIn(1, 32)
            val frameStrideSamples = 32 * channels
            var frameStart = 0
            while (frameStart < samplesInBuffer) {
                // Проверяем все каналы выбранного кадра, а не только один канал стереопары.
                for (channel in 0 until channels) {
                    val sampleIndex = frameStart + channel
                    if (sampleIndex >= samplesInBuffer) break
                    val offset = startPosition + sampleIndex * sampleSize
                    val magnitude = when (configuredEncoding) {
                        C.ENCODING_PCM_16BIT -> {
                            val value = scan.getShort(offset).toInt()
                            abs(value.toDouble()) / 32768.0
                        }
                        C.ENCODING_PCM_FLOAT -> abs(scan.getFloat(offset).toDouble())
                        C.ENCODING_PCM_8BIT -> {
                            val value = (scan.get(offset).toInt() and 0xFF) - 128
                            abs(value.toDouble()) / 128.0
                        }
                        else -> 0.0
                    }
                    sampledSamples++
                    if (magnitude > 0.000001) nonZeroSamples++
                    if (magnitude > peakValue) peakValue = magnitude
                }
                frameStart += frameStrideSamples
            }
            totalSamples += samplesInBuffer.toLong()
        }

        totalBuffers++
        totalBytes += byteCount

        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastReportMs >= 10_000L) {
            val percent = if (sampledSamples > 0) nonZeroSamples * 100.0 / sampledSamples else -1.0
            emit(
                "PCM ДИАГНОСТИКА DATA: encoding=$configuredEncoding; sampleRate=$configuredSampleRate; " +
                    "channels=$configuredChannels; buffers=$totalBuffers; bytes=$totalBytes; " +
                    "samples=$totalSamples; sampled=$sampledSamples; sampleStrideFrames=32; nonZero=$nonZeroSamples; " +
                    "nonZeroPercent=${if (percent >= 0) String.format(Locale.US, "%.2f", percent) else "n/a"}; " +
                    "peak=${String.format(Locale.US, "%.6f", peakValue)}"
            )
            lastReportMs = now
        }

        val outputBuffer = replaceOutputBuffer(byteCount)
        outputBuffer.put(inputBuffer)
        outputBuffer.flip()
    }
}

@OptIn(UnstableApi::class)
class MainActivity : AppCompatActivity() {
    private lateinit var root: FrameLayout
    private lateinit var playerView: PlayerView
    private lateinit var browser: LinearLayout
    private lateinit var channelList: LinearLayout
    private lateinit var channelScroll: ScrollView
    private lateinit var programmeDetails: LinearLayout
    private lateinit var playbackBar: LinearLayout
    private val statusHandler = Handler(Looper.getMainLooper())
    private var okLongPressTriggered = false
    // Ввод номера канала цифрами пульта (в том числе пришедшими по HDMI-CEC), CH+/CH−, «предыдущий канал».
    private val numberBuffer = StringBuilder()
    private var numberOverlay: TextView? = null
    private var previousChannelUrl: String? = null
    private val commitNumberRunnable = Runnable { commitChannelNumber() }
    private var lastEpgCheckWall = 0L
    // Усиление звука (дБ): общее для всех каналов + добавка канала; см. AudioGain.kt.
    private val gainProcessor = GainAudioProcessor()
    // Диагностика плавности: пропущенные кадры и сборка мусора (раз в минуту).
    private var droppedFramesTotal = 0L
    private val lastGcStats = LongArray(4)
    private val memoryLogRunnable = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            if (!loggingEnabled) {
                statusHandler.postDelayed(this, 60_000L)
                return
            }
            val runtime = Runtime.getRuntime()
            val usedMb = (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024)
            val maxMb = runtime.maxMemory() / (1024 * 1024)
            fun stat(name: String): Long = runCatching { android.os.Debug.getRuntimeStat(name).toLong() }.getOrDefault(0L)
            val now = longArrayOf(stat("art.gc.gc-count"), stat("art.gc.blocking-gc-count"), stat("art.gc.gc-time"), stat("art.gc.blocking-gc-time"))
            logEvent("ПАМЯТЬ: heap=$usedMb/$maxMb МБ; сборок GC за минуту=${now[0] - lastGcStats[0]} (блокирующих ${now[1] - lastGcStats[1]}); " +
                "время GC=${now[2] - lastGcStats[2]} мс (блокирующих ${now[3] - lastGcStats[3]} мс); кадров пропущено всего=$droppedFramesTotal")
            for (i in now.indices) lastGcStats[i] = now[i]
            statusHandler.postDelayed(this, 60_000L)
        }
    }
    private val longOkRunnable = Runnable { if (!browserVisible && channels.isNotEmpty()) { okLongPressTriggered = true; showAppearanceSettings() } }
    private val statusBarColors = listOf(
        0xFF000000.toInt(), // Чёрный — исходный цвет #000000
        0xFF30343B.toInt(), // Тёмно-серый
        0xFF123B66.toInt(), // Синий
        0xFF174B36.toInt(), // Зелёный
        0xFF43265F.toInt(), // Фиолетовый
        0xFF642638.toInt()  // Бордовый
    )
    private val statusBarColorNames = listOf("Чёрный", "Тёмно-серый", "Синий", "Зелёный", "Фиолетовый", "Бордовый")
    private val palettes = listOf(
        intArrayOf(0xFF252525.toInt(), 0xFFFFFFFF.toInt(), 0xFF101010.toInt()), // Чёрно-белая
        intArrayOf(0xFF145B91.toInt(), 0xFF45C7FF.toInt(), 0xFF17334B.toInt()), // Океан
        intArrayOf(0xFF176B4A.toInt(), 0xFF63E6A5.toInt(), 0xFF183D30.toInt()), // Изумруд
        intArrayOf(0xFF59318A.toInt(), 0xFFC49AFF.toInt(), 0xFF34204F.toInt()), // Аметист
        intArrayOf(0xFF9A5718.toInt(), 0xFFFFC45A.toInt(), 0xFF503018.toInt()), // Янтарь
        intArrayOf(0xFF922E50.toInt(), 0xFFFF789A.toInt(), 0xFF4A2033.toInt())  // Рубин
    )
    private val hideStatusRunnable = Runnable {
        if (!browserVisible && ::playbackBar.isInitialized) {
            // Состояние BUFFERING иногда запаздывает относительно уже пошедшего видео.
            // Если плеер READY, баннер не должен удерживаться устаревшим флагом.
            val playbackReady = ::player.isInitialized &&
                player.playbackState == androidx.media3.common.Player.STATE_READY
            if (playbackReady) isChannelBuffering = false
            if (playbackReady || !isChannelBuffering) {
                playbackBar.visibility = View.GONE
            }
        }
    }
    private lateinit var urlInput: EditText
    private lateinit var epgInput: EditText
    private var setupLoadButton: Button? = null
    private var setupFileButton: Button? = null
    private var setupFocusIndex = 0
    private var pendingBackupJson: JSONObject? = null
    private var pendingBackupContent: String? = null
    private var pendingDiagnosticContent: String? = null
    private var restoreOfferDialog: android.app.AlertDialog? = null
    private var restoreOfferButton: Button? = null
    private var setupWrapper: FrameLayout? = null
    private var optionsWrapper: FrameLayout? = null
    private var pendingPlaylist: List<TvChannel> = emptyList()
    private var pendingRestoreIndex: Int = 0
    private lateinit var player: ExoPlayer
    private val channels = mutableListOf<TvChannel>()
    // Полный исходный плейлист хранится отдельно от отображаемых каналов, включая скрытые категории.
    private var allPlaylistChannels: List<TvChannel> = emptyList()
    private var epgProgrammes: List<EpgProgramme> = emptyList()
    private var epgLoading = false
    @Volatile private var epgRequestInProgress = false
    @Volatile private var epgReloadPending = false
    @Volatile private var epgBatchInProgress = false
    private var isChannelBuffering = false
    private var endedDialogShown = false
    private var endedRetryCount = 0
    // Автовосстановление потока: сетевые сбои и зависшая буферизация.
    private var recoveryCount = 0
    // Заголовки (User-Agent, Referer…) текущего канала: подставляются во все HTTP-запросы потока.
    @Volatile private var currentStreamHeaders: Map<String, String> = emptyMap()
    // Каналы, отмеченные проверкой как неотвечающие (по адресу), для активного плейлиста.
    private var deadUrls: Set<String> = emptySet()
    private var channelCheckRunning = false
    private val slotChannelMemo = HashMap<Int, Triple<Long, Long, List<TvChannel>>>()
    private var bufferingStartedAt = 0L
    // Короткая история буферизаций для оценки качества потока за последнюю минуту.
    private val recentBufferingEvents = mutableListOf<Pair<Long, Long>>() // время завершения, длительность
    private var networkProblemUntil = 0L
    private val networkIndicatorRunnable = object : Runnable {
        override fun run() {
            if (isFinishing || !::player.isInitialized) return
            if (player.playbackState == androidx.media3.common.Player.STATE_BUFFERING && player.playWhenReady) {
                if (::playbackBar.isInitialized && !browserVisible && channels.isNotEmpty()) updatePlaybackBar()
                statusHandler.postDelayed(this, 2_000L)
            }
        }
    }
    private val bufferingWatchdogRunnable = Runnable {
        if (isFinishing || channels.isEmpty() || !::player.isInitialized) return@Runnable
        if (player.playbackState == androidx.media3.common.Player.STATE_BUFFERING && player.playWhenReady) {
            if (recoveryCount < 3) {
                recoveryCount++
                logEvent("WATCHDOG: буферизация дольше 25 с; перезапуск потока, попытка $recoveryCount/3")
                restartCurrentStream("watchdog")
            } else {
                logEvent("WATCHDOG: попытки автоперезапуска исчерпаны; канал=${channels.getOrNull(selectedChannel)?.name}")
                Toast.makeText(this, "Поток не отвечает. Перезагрузите канал", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun restartCurrentStream(reason: String) {
        val index = selectedChannel
        if (isFinishing || index !in channels.indices) return
        logEvent("ПЕРЕЗАПУСК ПОТОКА ($reason); канал=${channels[index].name}")
        currentStreamHeaders = channels[index].headers
        player.stop()
        player.clearMediaItems()
        player.setMediaItem(MediaItem.fromUri(channels[index].url))
        player.prepare()
        player.playWhenReady = true
    }
    private var endedRetryChannelIndex = -1
    private var epgProgress = 0
    private var epgProgressText = ""
    private var epgById: Map<String, List<EpgProgramme>> = emptyMap()
    private var epgByName: Map<String, List<EpgProgramme>> = emptyMap()
    private var groups = listOf<String>()
    private var channelIndicesByGroup: Map<String, List<Int>> = emptyMap()
    private var groupIndex = 0
    private var activePlaylistSlot = 1
    private var selectedChannel = 0
    private var browserVisible = false
    private var homeReturnPending = false
    private val prefs by lazy { getSharedPreferences("iptv", MODE_PRIVATE) }
    private val decoderNames = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val diagnosticLog = java.util.Collections.synchronizedList(mutableListOf<String>())
    // Запись журнала можно полностью отключить в настройках (по умолчанию включена).
    @Volatile private var loggingEnabled = true
    private val logTimeFormat = object : ThreadLocal<java.text.SimpleDateFormat>() {
        override fun initialValue() = java.text.SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())
    }
    private val logSaveExecutor = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "log-save").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }
    private val logSavePending = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Сохраняет журнал в настройки целиком. Вызывается не чаще раза в 15 с и при остановке приложения. */
    private fun persistLogNow() {
        if (!loggingEnabled) return
        val text = synchronized(diagnosticLog) { diagnosticLog.joinToString("\n") }
        runCatching { prefs.edit().putString("diagnostic_log", text).apply() }
    }

    private fun logEvent(message: String) {
        if (!loggingEnabled) return
        val line = "${logTimeFormat.get()!!.format(java.util.Date())}  $message"
        synchronized(diagnosticLog) {
            diagnosticLog.add(line)
            while (diagnosticLog.size > 500) diagnosticLog.removeAt(0)
        }
        // Раньше каждая строка журнала заново записывала все 500 строк на диск (из потока плеера).
        if (logSavePending.compareAndSet(false, true)) {
            logSaveExecutor.schedule(Runnable {
                logSavePending.set(false)
                persistLogNow()
            }, 15L, java.util.concurrent.TimeUnit.SECONDS)
        }
        android.util.Log.i("IPTVLauncher", message)
    }

    /**
     * Записывает фактические выходные аудиоустройства Android и параметры аудиосистемы.
     * Это диагностика: метод не меняет маршрутизацию и громкость.
     */
    private fun logAudioRouteSnapshot(reason: String) {
        runCatching {
            val audioManager = getSystemService(android.content.Context.AUDIO_SERVICE) as AudioManager
            val devices = if (Build.VERSION.SDK_INT >= 23) {
                audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { device ->
                    val type = when (device.type) {
                        android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "speaker"
                        android.media.AudioDeviceInfo.TYPE_HDMI -> "hdmi"
                        android.media.AudioDeviceInfo.TYPE_HDMI_ARC -> "hdmi_arc"
                        android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "wired_headphones"
                        android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired_headset"
                        android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "bluetooth_a2dp"
                        android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "bluetooth_sco"
                        android.media.AudioDeviceInfo.TYPE_USB_DEVICE -> "usb_device"
                        android.media.AudioDeviceInfo.TYPE_USB_HEADSET -> "usb_headset"
                        else -> "type_${device.type}"
                    }
                    "$type(name=${device.productName}, id=${device.id}, channels=${device.channelCounts.joinToString(",")})"
                }
            } else {
                emptyList()
            }
            logEvent(
                "АУДИОМАРШРУТ[$reason]: devices=${devices.joinToString(" | ").ifBlank { "нет данных" }}; " +
                    "outputSampleRate=${audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE) ?: "?"}; " +
                    "outputFramesPerBuffer=${audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER) ?: "?"}; " +
                    "musicVolume=${audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)}/" +
                    "${audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}; musicActive=${audioManager.isMusicActive}"
            )
        }.onFailure {
            logEvent("АУДИОМАРШРУТ[$reason]: ошибка чтения AudioManager: ${it.javaClass.simpleName}: ${it.message}")
        }
    }

    private val openFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            prefs.edit().putString("playlist_uri", uri.toString()).remove("playlist_url").apply()
            thread {
                val data = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                runOnUiThread { if (data != null) loadPlaylist(data) else toast("Не удалось открыть файл") }
            }
        }
    }

    private val createBackupFile = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val content = pendingBackupContent
        pendingBackupContent = null
        if (uri != null && content != null) {
            rememberBackupDirectory(uri)
            thread(name = "settings-backup-write") {
                val result = runCatching {
                    contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { it.write(content) }
                        ?: throw java.io.IOException("Не удалось открыть файл для записи")
                }
                runOnUiThread {
                    if (result.isSuccess) toast("Резервная копия сохранена")
                    else toast("Не удалось сохранить копию: ${result.exceptionOrNull()?.message ?: "ошибка"}")
                }
            }
        }
    }

    // Диагностический журнал создаётся через SAF в той же папке, где пользователь
    // в последний раз сохранял резервную копию настроек.
    private val createDiagnosticFile = registerForActivityResult(object : ActivityResultContract<String, Uri?>() {
        override fun createIntent(context: android.content.Context, input: String): Intent {
            return Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "text/plain"
                putExtra(Intent.EXTRA_TITLE, input)
                if (Build.VERSION.SDK_INT >= 26) {
                    prefs.getString("settings_backup_directory_uri", null)?.let { saved ->
                        runCatching { putExtra(DocumentsContract.EXTRA_INITIAL_URI, Uri.parse(saved)) }
                    }
                }
            }
        }

        override fun parseResult(resultCode: Int, intent: Intent?): Uri? =
            if (resultCode == android.app.Activity.RESULT_OK) intent?.data else null
    }) { uri ->
        val content = pendingDiagnosticContent
        pendingDiagnosticContent = null
        if (uri != null && content != null) {
            rememberBackupDirectory(uri)
            thread(name = "diagnostic-log-write") {
                val result = runCatching {
                    contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { it.write(content) }
                        ?: throw java.io.IOException("Не удалось открыть файл журнала для записи")
                }
                runOnUiThread {
                    if (result.isSuccess) toast("Файл журнала сохранён рядом с резервной копией настроек")
                    else toast("Не удалось сохранить журнал: ${result.exceptionOrNull()?.message ?: "ошибка"}")
                }
            }
        }
    }

    private fun rememberBackupDirectory(fileUri: Uri) {
        // Сохраняем URI выбранного файла и пытаемся получить URI его родительской папки.
        // EXTRA_INITIAL_URI позволит следующему диалогу сохранения открыться в этой папке.
        runCatching {
            contentResolver.takePersistableUriPermission(
                fileUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }
        runCatching {
            val documentId = DocumentsContract.getDocumentId(fileUri)
            val slash = documentId.lastIndexOf('/')
            val parentId = when {
                slash >= 0 -> documentId.substring(0, slash)
                documentId.contains(':') -> documentId.substringBefore(':') + ":"
                else -> null
            }
            val editor = prefs.edit().putString("settings_backup_last_file_uri", fileUri.toString())
            if (!parentId.isNullOrBlank() && !fileUri.authority.isNullOrBlank()) {
                val parentUri = DocumentsContract.buildDocumentUri(fileUri.authority!!, parentId)
                editor.putString("settings_backup_directory_uri", parentUri.toString())
            }
            editor.apply()
        }
    }

    private val openBackupFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            rememberBackupDirectory(uri)
            thread(name = "settings-backup-read") {
                val parsed = runCatching {
                    val text = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                        ?: throw java.io.IOException("Не удалось прочитать файл")
                    JSONObject(text)
                }
                runOnUiThread {
                    if (parsed.isSuccess) {
                        pendingBackupJson = parsed.getOrNull()
                        val offer = restoreOfferDialog
                        if (offer != null) {
                            restoreOfferButton?.isEnabled = true
                            restoreOfferButton?.alpha = 1f
                            toast("Резервная копия выбрана")
                        } else {
                            android.app.AlertDialog.Builder(this)
                                .setTitle("Восстановить настройки?")
                                .setMessage("Выбран файл резервной копии. Текущие настройки будут заменены данными из копии.")
                                .setNegativeButton("Отмена", null)
                                .setPositiveButton("Восстановить") { _, _ -> restoreBackup(pendingBackupJson) }
                                .show()
                        }
                    } else {
                        toast("Не удалось прочитать резервную копию: ${parsed.exceptionOrNull()?.message ?: "неверный JSON"}")
                    }
                }
            }
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // HOME: запоминаем канал и останавливаем поток, чтобы он не продолжал играть на главном экране.
        if (::player.isInitialized && channels.isNotEmpty() && !isFinishing) {
            saveLastChannelIdentity()
            homeReturnPending = true
            player.stop()
        }
    }

    override fun onResume() {
        super.onResume()
        // Плановая проверка срока EPG: приставка может работать сутками без перезапуска приложения.
        statusHandler.removeCallbacks(epgStaleCheckRunnable)
        statusHandler.postDelayed(epgStaleCheckRunnable, 60_000L)
        statusHandler.removeCallbacks(memoryLogRunnable)
        statusHandler.postDelayed(memoryLogRunnable, 60_000L)
        // После возврата из свернутого состояния восстанавливаем последний канал.
        if (::player.isInitialized && channels.isNotEmpty() && !browserVisible) {
            applyInterfaceOpacity()
            if (homeReturnPending) {
                homeReturnPending = false
                playChannel(resolveLastChannelIndex(channels, selectedChannel))
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        loggingEnabled = prefs.getBoolean("logging_enabled", true)
        // Явно связываем аппаратные клавиши громкости с системным музыкальным потоком.
        setVolumeControlStream(AudioManager.STREAM_MUSIC)
        // Не давать Android TV включать системную заставку во время работы плеера.
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.decorView.systemUiVisibility = 5894 or 1024 or 512
        // Увеличенные сетевые таймауты для IPTV-потоков, включая HLS.
        val streamDataSourceFactory = DefaultHttpDataSource.Factory()
            .setConnectTimeoutMs(20_000)
            .setReadTimeoutMs(20_000)
            .setAllowCrossProtocolRedirects(true)
        // Добавляет заголовки текущего канала (из #EXTVLCOPT / #KODIPROP / |Header=value) ко всем запросам потока.
        val headerAwareDataSourceFactory = androidx.media3.datasource.ResolvingDataSource.Factory(
            streamDataSourceFactory,
            object : androidx.media3.datasource.ResolvingDataSource.Resolver {
                override fun resolveDataSpec(dataSpec: androidx.media3.datasource.DataSpec): androidx.media3.datasource.DataSpec {
                    val extra = currentStreamHeaders
                    if (extra.isEmpty()) return dataSpec
                    val scheme = dataSpec.uri.scheme
                    if (scheme != "http" && scheme != "https") return dataSpec
                    val merged = HashMap<String, String>(dataSpec.httpRequestHeaders)
                    merged.putAll(extra)
                    return dataSpec.buildUpon().setHttpRequestHeaders(merged).build()
                }
            }
        )
        // Режим выбирается пользователем в меню декодера.
        // 0 auto; 1 hardware preferred; 2 hardware only; 3 software preferred;
        // 4 software only; 5 standard selector + Media3 decoder fallback; 6 software audio preferred, hardware video preferred.
        val decoderMode = prefs.getInt("video_decoder_mode", 0).coerceIn(0, 6)
        // IPTV streams can contain AC3/E-AC3/DTS 5.1 tracks. Some Android TV firmware
        // advertises HDMI passthrough even when the actual TV/audio route cannot decode it,
        // which results in completely silent playback. Build the sink without a Context and
        // expose only the default PCM capabilities: Media3 must decode compressed audio to PCM
        // instead of sending encoded 5.1 bitstreams through passthrough. The default capability
        // layout is stereo, so multichannel decoder output is requested as 2-channel audio.
        // Звуковой декодер: 0 — FFmpeg (программный) первым, 1 — системные декодеры первыми, FFmpeg запасной.
        val ffmpegFirst = prefs.getInt("audio_engine", 0) == 0
        val renderersFactory = object : DefaultRenderersFactory(this) {
            init {
                // FFmpeg-декодер AC3/EAC3 переводит звук в PCM, которым управляет системная громкость Android.
                // PREFER: FFmpeg первым; ON: сначала системные декодеры, FFmpeg только если системного нет.
                setExtensionRendererMode(
                    if (ffmpegFirst) DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
                    else DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
                )
            }

            @Suppress("DEPRECATION")
            override fun buildAudioSink(
                context: android.content.Context,
                enableFloatOutput: Boolean,
                enableAudioOutputPlaybackParams: Boolean
            ): AudioSink {
                // Намеренно НЕ используем HDMI passthrough: на Vontar X3 он создавал
                // AudioTrack encoding=5 (AC3 bitstream), не подчинявшийся STREAM_MUSIC.
                // Default PCM capabilities заставляют Media3 декодировать AC3 в PCM.
                // Для AC3/EAC3 первым предлагается FFmpeg extension renderer.
                val audioCapabilities = AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES
                logEvent(
                    "Аудиовывод: PCM-only; HDMI passthrough отключён; " +
                        "FFmpeg extension renderer ${if (ffmpegFirst) "preferred" else "fallback (системные декодеры первыми)"}"
                )
                return DefaultAudioSink.Builder()
                    .setAudioCapabilities(audioCapabilities)
                    // Прозрачный PCM-процессор: копирует данные без преобразования,
                    // одновременно считает ненулевые сэмплы и пиковый уровень после декодера.
                    .setAudioProcessors(arrayOf(gainProcessor, PcmDiagnosticsAudioProcessor(enabled = { loggingEnabled && prefs.getBoolean("pcm_diagnostics", false) }) { line -> logEvent(line) }))
                    .build()
            }
        }.setEnableDecoderFallback(decoderMode == 5)
        if (decoderMode in 1..4 || decoderMode == 6) {
            renderersFactory.setMediaCodecSelector(object : MediaCodecSelector {
                override fun getDecoderInfos(
                    mimeType: String,
                    requiresSecureDecoder: Boolean,
                    requiresTunnelingDecoder: Boolean
                ): List<MediaCodecInfo> {
                    val available = MediaCodecSelector.DEFAULT.getDecoderInfos(
                        mimeType, requiresSecureDecoder, requiresTunnelingDecoder
                    )
                    val hardware = available.filter { it.hardwareAccelerated }
                    val software = available.filter { it.softwareOnly }
                    val chosen = when (decoderMode) {
                        1 -> hardware + software
                        2 -> hardware
                        3 -> software + hardware
                        4 -> software
                        // Диагностический режим: программный декодер пробуется только для звука.
                        // Видео остаётся с аппаратным приоритетом, чтобы не перегружать приставку.
                        6 -> if (mimeType.startsWith("audio/")) {
                            // На Android 9 некоторые vendor OMX-кодеки помечаются softwareOnly=true,
                            // хотя фактически являются аппаратными/прошивочными. Не считать OMX.amlogic
                            // программным декодером только по этому флагу.
                            val genuineSoftware = available.filter {
                                it.name.startsWith("OMX.google.", ignoreCase = true) ||
                                    it.name.startsWith("c2.android.", ignoreCase = true)
                            }
                            genuineSoftware + available.filterNot { it in genuineSoftware }
                        } else hardware + software
                        else -> available
                    }
                    decoderNames.addAll(chosen.map { it.name })
                    if (mimeType.startsWith("audio/")) {
                        logEvent(
                            "АУДИОКОДЕКИ: mime=$mimeType; mode=$decoderMode; " +
                                "available=${available.joinToString(",") { "${it.name}(hw=${it.hardwareAccelerated},sw=${it.softwareOnly})" }}; " +
                                "ordered=${chosen.joinToString(",") { it.name }}"
                        )
                    }
                    return chosen
                }
            })
        } else {
            // Записываем список декодеров, который Android предлагает в обычном режиме.
            runCatching {
                val selector = MediaCodecSelector.DEFAULT
                listOf("video/avc", "video/hevc", "video/mp4v-es", "video/x-vnd.on2.vp9")
                    .forEach { mime -> selector.getDecoderInfos(mime, false, false).forEach { decoderNames.add(it.name) } }
            }
        }
        // Независимая проверка списка кодеков при старте. В отличие от callback
        // MediaCodecSelector, эта запись не зависит от того, вызвал ли его Media3.
        if (decoderMode == 6) {
            listOf(
                "audio/ac3", "audio/eac3", "audio/mp4a-latm", "audio/aac",
                "audio/opus", "audio/vnd.dts", "audio/vnd.dts.hd", "audio/true-hd"
            ).forEach { mime ->
                runCatching {
                    val available = MediaCodecSelector.DEFAULT.getDecoderInfos(mime, false, false)
                    val genuineSoftware = available.filter {
                        it.name.startsWith("OMX.google.", ignoreCase = true) ||
                            it.name.startsWith("c2.android.", ignoreCase = true)
                    }
                    val ordered = genuineSoftware + available.filterNot { it in genuineSoftware }
                    logEvent(
                        "АУДИОКОДЕКИ STARTUP: mime=$mime; mode=$decoderMode; " +
                            "available=${available.joinToString(",") { "${it.name}(hw=${it.hardwareAccelerated},sw=${it.softwareOnly})" }}; " +
                            "androidSoftwareFirst=${ordered.joinToString(",") { it.name }}"
                    )
                }.onFailure {
                    logEvent("АУДИОКОДЕКИ STARTUP ERROR: mime=$mime; ${it.javaClass.simpleName}: ${it.message}")
                }
            }
        }

        player = ExoPlayer.Builder(this)
            .setRenderersFactory(renderersFactory)
            .setMediaSourceFactory(DefaultMediaSourceFactory(headerAwareDataSourceFactory))
            .build()
        // Используем системный музыкальный поток Android, чтобы VOL+/VOL− на пульте
        // регулировали громкость приставки так же, как в других видеоплеерах.
        // Не перехватываем volume keys и не меняем player.volume программно:
        // при AC3 passthrough программный множитель может не влиять на HDMI bitstream.
        player.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build(),
            true
        )

        // Расширенная диагностика аудиотракта Media3. Ничего не меняет в декодировании:
        // фиксирует создание декодера, AudioTrack, начало вывода и ошибки AudioSink.
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onAudioDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long
            ) {
                logEvent(
                    "АУДИОДЕКОДЕР СОЗДАН: name=$decoderName; initMs=$initializationDurationMs; " +
                        "mediaTimeMs=${eventTime.eventPlaybackPositionMs}"
                )
            }

            override fun onAudioDecoderReleased(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String
            ) {
                logEvent("АУДИОДЕКОДЕР ОСВОБОЖДЁН: name=$decoderName")
            }

            override fun onAudioInputFormatChanged(
                eventTime: AnalyticsListener.EventTime,
                format: androidx.media3.common.Format,
                decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?
            ) {
                logEvent(
                    "АУДИОФОРМАТ ВХОДА: mime=${format.sampleMimeType}; codecs=${format.codecs}; " +
                        "channels=${format.channelCount}; sampleRate=${format.sampleRate}; " +
                        "pcmEncoding=${format.pcmEncoding}; bitrate=${format.averageBitrate}; " +
                        "language=${format.language}"
                )
            }

            override fun onAudioEnabled(
                eventTime: AnalyticsListener.EventTime,
                counters: androidx.media3.exoplayer.DecoderCounters
            ) {
                counters.ensureUpdated()
                logEvent(
                    "АУДИОРЕНДЕРЕР ВКЛЮЧЁН: decoderInit=${counters.decoderInitCount}; " +
                        "queuedInput=${counters.queuedInputBufferCount}"
                )
                logAudioRouteSnapshot("audio_enabled")
            }

            override fun onAudioDisabled(
                eventTime: AnalyticsListener.EventTime,
                counters: androidx.media3.exoplayer.DecoderCounters
            ) {
                counters.ensureUpdated()
                logEvent(
                    "АУДИОРЕНДЕРЕР ВЫКЛЮЧЕН: decoderInit=${counters.decoderInitCount}; " +
                        "decoderRelease=${counters.decoderReleaseCount}; " +
                        "queuedInput=${counters.queuedInputBufferCount}; " +
                        "renderedOutput=${counters.renderedOutputBufferCount}; " +
                        "skippedOutput=${counters.skippedOutputBufferCount}"
                )
            }

            override fun onAudioTrackInitialized(
                eventTime: AnalyticsListener.EventTime,
                audioTrackConfig: AudioSink.AudioTrackConfig
            ) {
                logEvent("AUDIOTRACK СОЗДАН: sampleRate=${audioTrackConfig.sampleRate}; channelConfig=${audioTrackConfig.channelConfig}; encoding=${audioTrackConfig.encoding}; bufferBytes=${audioTrackConfig.bufferSize}; tunneling=${audioTrackConfig.tunneling}; offload=${audioTrackConfig.offload}")
                logAudioRouteSnapshot("track_initialized")
            }

            override fun onAudioTrackReleased(
                eventTime: AnalyticsListener.EventTime,
                audioTrackConfig: AudioSink.AudioTrackConfig
            ) {
                logEvent("AUDIOTRACK ОСВОБОЖДЁН: sampleRate=${audioTrackConfig.sampleRate}; channelConfig=${audioTrackConfig.channelConfig}; encoding=${audioTrackConfig.encoding}; bufferBytes=${audioTrackConfig.bufferSize}; tunneling=${audioTrackConfig.tunneling}; offload=${audioTrackConfig.offload}")
            }

            override fun onAudioPositionAdvancing(
                eventTime: AnalyticsListener.EventTime,
                playoutStartSystemTimeMs: Long
            ) {
                logEvent(
                    "АУДИОВЫВОД НАЧАЛСЯ: playoutStart=$playoutStartSystemTimeMs; " +
                        "mediaTimeMs=${eventTime.eventPlaybackPositionMs}"
                )
            }

            override fun onAudioUnderrun(
                eventTime: AnalyticsListener.EventTime,
                bufferSize: Int,
                bufferSizeMs: Long,
                elapsedSinceLastFeedMs: Long
            ) {
                logEvent(
                    "АУДИО UNDERRUN: bufferBytes=$bufferSize; bufferMs=$bufferSizeMs; " +
                        "elapsedSinceFeedMs=$elapsedSinceLastFeedMs"
                )
            }

            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long
            ) {
                logEvent("ВИДЕОДЕКОДЕР: $decoderName; инициализация=${initializationDurationMs} мс")
            }

            override fun onDroppedVideoFrames(
                eventTime: AnalyticsListener.EventTime,
                droppedFrames: Int,
                elapsedMs: Long
            ) {
                droppedFramesTotal += droppedFrames
                if (droppedFrames >= 3) logEvent("ПРОПУЩЕНО КАДРОВ: $droppedFrames за $elapsedMs мс; всего=$droppedFramesTotal")
            }

            override fun onAudioSinkError(
                eventTime: AnalyticsListener.EventTime,
                audioSinkError: Exception
            ) {
                logEvent(
                    "ОШИБКА AUDIOSINK: ${audioSinkError.javaClass.name}: ${audioSinkError.message}; " +
                        "cause=${audioSinkError.cause?.javaClass?.name}: ${audioSinkError.cause?.message}"
                )
            }

            override fun onAudioCodecError(
                eventTime: AnalyticsListener.EventTime,
                audioCodecError: Exception
            ) {
                logEvent(
                    "ОШИБКА АУДИОДЕКОДЕРА: ${audioCodecError.javaClass.name}: ${audioCodecError.message}; " +
                        "cause=${audioCodecError.cause?.javaClass?.name}: ${audioCodecError.cause?.message}"
                )
            }

            override fun onAudioSessionIdChanged(
                eventTime: AnalyticsListener.EventTime,
                audioSessionId: Int
            ) {
                logEvent("АУДИОСЕССИЯ: id=$audioSessionId")
            }

            override fun onAudioAttributesChanged(
                eventTime: AnalyticsListener.EventTime,
                audioAttributes: androidx.media3.common.AudioAttributes
            ) {
                logEvent(
                    "АУДИОАТРИБУТЫ: usage=${audioAttributes.usage}; " +
                        "contentType=${audioAttributes.contentType}; flags=${audioAttributes.flags}"
                )
            }
        })

        // Восстанавливаем журнал предыдущего запуска, чтобы его можно было открыть после перезапуска.
        if (loggingEnabled) {
            prefs.getString("diagnostic_log", "")?.lineSequence()?.filter { it.isNotBlank() }?.toList()?.takeLast(500)?.let {
                synchronized(diagnosticLog) { diagnosticLog.addAll(it) }
            }
        }
        player.addListener(object : androidx.media3.common.Player.Listener {
            override fun onTracksChanged(tracks: Tracks) {
                val audioLines = mutableListOf<String>()
                tracks.groups.forEachIndexed { groupIndex, group ->
                    if (group.type == C.TRACK_TYPE_AUDIO) {
                        for (trackIndex in 0 until group.length) {
                            val format = group.getTrackFormat(trackIndex)
                            audioLines.add(
                                "group=$groupIndex track=$trackIndex selected=${group.isTrackSelected(trackIndex)} " +
                                    "supported=${group.isTrackSupported(trackIndex)} mime=${format.sampleMimeType ?: "?"} " +
                                    "codecs=${format.codecs ?: "?"} channels=${format.channelCount} " +
                                    "sampleRate=${format.sampleRate} language=${format.language ?: "?"}"
                            )
                        }
                    }
                }
                if (audioLines.isEmpty()) {
                    logEvent("АУДИОДОРОЖКИ: Media3 не обнаружил аудиодорожек в текущем потоке")
                } else {
                    logEvent("АУДИОДОРОЖКИ: ${audioLines.joinToString(" | ")}")
                }
            }

            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                logEvent("Размер видео: ${videoSize.width}x${videoSize.height}; pixelRatio=${videoSize.pixelWidthHeightRatio}")
            }

            override fun onRenderedFirstFrame() {
                logEvent("Отображён первый видеокадр")
                // Первый кадр — надёжный признак, что канал уже показывает видео.
                // Сбрасываем возможный устаревший BUFFERING и запускаем обычное
                // скрытие баннера по пользовательской длительности (3/5/7 секунд).
                runOnUiThread {
                    if (isFinishing || browserVisible || !::playbackBar.isInitialized) return@runOnUiThread
                    isChannelBuffering = false
                    statusHandler.removeCallbacks(bufferingWatchdogRunnable)
                    statusHandler.removeCallbacks(networkIndicatorRunnable)
                    updatePlaybackBar()
                    playbackBar.visibility = View.VISIBLE
                    statusHandler.removeCallbacks(hideStatusRunnable)
                    statusHandler.postDelayed(hideStatusRunnable, statusBarDurationMs())
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                isChannelBuffering = playbackState == androidx.media3.common.Player.STATE_BUFFERING
                val stateName = when (playbackState) {
                    androidx.media3.common.Player.STATE_IDLE -> "IDLE"
                    androidx.media3.common.Player.STATE_BUFFERING -> "BUFFERING"
                    androidx.media3.common.Player.STATE_READY -> "READY"
                    androidx.media3.common.Player.STATE_ENDED -> "ENDED"
                    else -> playbackState.toString()
                }
                logEvent("Состояние плеера: $stateName; канал: ${channels.getOrNull(selectedChannel)?.name ?: "не выбран"}")
                if (playbackState == androidx.media3.common.Player.STATE_BUFFERING) {
                    if (bufferingStartedAt == 0L) bufferingStartedAt = android.os.SystemClock.elapsedRealtime()
                    statusHandler.removeCallbacks(bufferingWatchdogRunnable)
                    statusHandler.postDelayed(bufferingWatchdogRunnable, 25_000L)
                    statusHandler.removeCallbacks(networkIndicatorRunnable)
                    statusHandler.postDelayed(networkIndicatorRunnable, 2_000L)
                } else {
                    statusHandler.removeCallbacks(bufferingWatchdogRunnable)
                    statusHandler.removeCallbacks(networkIndicatorRunnable)
                    if (bufferingStartedAt != 0L) {
                        val now = android.os.SystemClock.elapsedRealtime()
                        val bufferingMs = now - bufferingStartedAt
                        bufferingStartedAt = 0L
                        if (bufferingMs >= 1500L) {
                            recentBufferingEvents.add(now to bufferingMs)
                            logEvent("БУФЕРИЗАЦИЯ ЗАВЕРШЕНА: ${bufferingMs} мс; новое состояние=$stateName")
                        }
                    }
                }
                if (playbackState == androidx.media3.common.Player.STATE_READY) {
                    endedRetryCount = 0
                    recoveryCount = 0
                    channels.getOrNull(selectedChannel)?.url?.let { readyUrl ->
                        if (readyUrl in deadUrls) {
                            deadUrls = deadUrls - readyUrl
                            prefs.edit().putStringSet("dead_channels_$activePlaylistSlot", HashSet(deadUrls)).apply()
                        }
                    }
                    endedRetryChannelIndex = selectedChannel
                }
                if (playbackState == androidx.media3.common.Player.STATE_ENDED && !endedDialogShown && channels.isNotEmpty()) {
                    endedDialogShown = true
                    isChannelBuffering = false
                    runOnUiThread { handleStreamEnded() }
                }
                if (::playbackBar.isInitialized && channels.isNotEmpty() && !browserVisible) {
                    updatePlaybackBar()
                    if (isChannelBuffering) {
                        statusHandler.removeCallbacks(hideStatusRunnable)
                        playbackBar.visibility = View.VISIBLE
                    } else if (playbackState == androidx.media3.common.Player.STATE_READY) {
                        playbackBar.visibility = View.VISIBLE
                        statusHandler.removeCallbacks(hideStatusRunnable)
                        statusHandler.postDelayed(hideStatusRunnable, statusBarDurationMs())
                    }
                }
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                logEvent("ОШИБКА ExoPlayer: ${error.errorCodeName}; ${error.message ?: "без описания"}; cause=${error.cause?.javaClass?.simpleName}: ${error.cause?.message}")
                // Код ответа сервера помогает отличить проблему провайдера/плейлиста от проблемы плеера.
                val httpCode = generateSequence<Throwable>(error) { it.cause }
                    .filterIsInstance<androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException>()
                    .firstOrNull()?.responseCode
                if (httpCode != null) logEvent("ОШИБКА ExoPlayer: HTTP-код ответа сервера=$httpCode")
                isChannelBuffering = false
                val transient = when (error.errorCode) {
                    androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                    androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                    androidx.media3.common.PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                    androidx.media3.common.PlaybackException.ERROR_CODE_TIMEOUT,
                    androidx.media3.common.PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW -> true
                    else -> httpCode != null && (httpCode >= 500 || httpCode == 408 || httpCode == 429 || httpCode == 404)
                }
                if (transient) networkProblemUntil = android.os.SystemClock.elapsedRealtime() + 20_000L
                val willRetry = transient && recoveryCount < 3 && channels.indices.contains(selectedChannel)
                if (willRetry) {
                    recoveryCount++
                    val attempt = recoveryCount
                    val index = selectedChannel
                    logEvent("Автовосстановление после ошибки: попытка $attempt/3; канал=${channels[index].name}")
                    statusHandler.postDelayed({
                        if (!isFinishing && selectedChannel == index) restartCurrentStream("ошибка ${error.errorCodeName}")
                    }, 1500L * attempt)
                } else if (transient) {
                    logEvent("Автовосстановление: попытки исчерпаны; канал=${channels.getOrNull(selectedChannel)?.name}")
                }
                runOnUiThread {
                    if (!willRetry) toast("Ошибка воспроизведения: ${error.errorCodeName}")
                    if (::playbackBar.isInitialized && !browserVisible) {
                        updatePlaybackBar()
                        statusHandler.removeCallbacks(hideStatusRunnable)
                        statusHandler.postDelayed(hideStatusRunnable, statusBarDurationMs())
                    }
                }
            }
        })
        root = FrameLayout(this).apply { setBackgroundColor(0xFF090B10.toInt()) }
        logEvent("Запуск приложения; устройство=${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}; Android ${android.os.Build.VERSION.RELEASE}; движок=ExoPlayer/Media3; режим декодера=$decoderMode; версия=${runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull()}")
        logAudioRouteSnapshot("app_start")
        playerView = PlayerView(this).apply {
            player = this@MainActivity.player
            useController = false
            setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
        }
        root.addView(playerView, FrameLayout.LayoutParams(-1, -1))
        playbackBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(4), dp(18), dp(6))
            setBackgroundColor(statusBackgroundColor())
            visibility = View.GONE
        }
        root.addView(playbackBar, FrameLayout.LayoutParams(-1, dp((176 * statusSizeScale()).toInt()), statusGravity()).apply {
            if (statusAtTop()) topMargin = dp(28) else bottomMargin = dp(28)
        })
        applyStatusAppearance()
        setContentView(root)

        activePlaylistSlot = prefs.getInt("active_playlist_slot", 1).coerceIn(1, 3)
        val savedUrl = prefs.getString("playlist_${activePlaylistSlot}_url", null)
            ?: if (activePlaylistSlot == 1) prefs.getString("playlist_url", null) else null
        val savedEpgUrl = prefs.getString("playlist_${activePlaylistSlot}_epg", null)
        if (savedEpgUrl != null || activePlaylistSlot != 1) {
            prefs.edit().putString("epg_url", savedEpgUrl.orEmpty()).apply()
        }
        val savedUri = prefs.getString("playlist_uri", null)
        val cacheFileAvailable = playlistCacheFile().let { it.exists() && it.length() > 0L }
        val restoredCache = cacheFileAvailable && (prefs.getBoolean("restored_from_backup", false) || prefs.getBoolean("restored_local_playlist", false))
        when {
            restoredCache -> {
                prefs.edit().remove("restored_from_backup").apply()
                val cache = playlistCacheFile()
                thread(name = "restored-playlist-cache") {
                    val parsed = runCatching { parsePlaylistForSlot(cache.readText(), activePlaylistSlot) }.getOrDefault(emptyList())
                    runOnUiThread {
                        if (parsed.isNotEmpty()) {
                            allPlaylistChannels = parsed
                            val hidden = prefs.getStringSet("hidden_groups_${activePlaylistSlot}", if (activePlaylistSlot == 1) prefs.getStringSet("hidden_groups", emptySet()) else emptySet()) ?: emptySet()
                            val visible = parsed.filter { it.group !in hidden }
                            applyPlaylist(visible.ifEmpty { parsed }, prefs.getInt("last_channel", 0))
                            if (!savedUrl.isNullOrBlank()) fetchPlaylist(savedUrl, selectedChannel, false)
                        } else {
                            toast("Кэш плейлиста из резервной копии повреждён")
                            if (!savedUrl.isNullOrBlank()) fetchPlaylist(savedUrl, prefs.getInt("last_channel", -1)) else showSetup()
                        }
                    }
                }
            }
            savedUrl != null -> {
                val cache = playlistCacheFile()
                if (cache.exists() && cache.length() > 0L) {
                    thread(name = "playlist-cache") {
                        val parsed = runCatching { parsePlaylistForSlot(cache.readText(), activePlaylistSlot) }.getOrDefault(emptyList())
                        runOnUiThread {
                            if (parsed.isNotEmpty()) {
                                allPlaylistChannels = parsed
                                val hidden = prefs.getStringSet("hidden_groups_${activePlaylistSlot}", if (activePlaylistSlot == 1) prefs.getStringSet("hidden_groups", emptySet()) else emptySet()) ?: emptySet()
                                val visible = parsed.filter { it.group !in hidden }
                                applyPlaylist(visible.ifEmpty { parsed }, prefs.getInt("last_channel", 0))
                                val interval = prefs.getInt("playlist_interval_hours", 24).coerceIn(12, 48)
                                val last = prefs.getLong("playlist_updated_at", 0L)
                                if (System.currentTimeMillis() - last >= interval * 60L * 60L * 1000L) fetchPlaylist(savedUrl, selectedChannel, false)
                            } else fetchPlaylist(savedUrl, prefs.getInt("last_channel", -1))
                        }
                    }
                } else fetchPlaylist(savedUrl, prefs.getInt("last_channel", -1))
            }
            savedUri != null -> reopenSavedFile(savedUri)
            else -> {
                if (!prefs.getBoolean("first_launch_banner_shown", false)) {
                    prefs.edit().putBoolean("first_launch_banner_shown", true).apply()
                    showFirstLaunchBanner()
                } else showSetup()
            }
        }
    }

    private fun showFirstLaunchBanner() {
        val banner = FrameLayout(this).apply { setBackgroundColor(0xFF090B10.toInt()) }
        val title = TextView(this).apply {
            text = "IPTV Launcher"
            textSize = 38f
            setTextColor(0xFFFFFFFF.toInt())
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        banner.addView(title, FrameLayout.LayoutParams(-1, -1))
        root.addView(banner, FrameLayout.LayoutParams(-1, -1))
        banner.alpha = 0f
        banner.animate().alpha(1f).setDuration(250).start()
        statusHandler.postDelayed({
            if (!isFinishing && !isDestroyed) {
                banner.animate().alpha(0f).setDuration(200).withEndAction {
                    root.removeView(banner)
                    showRestoreOffer()
                }.start()
            }
        }, 3_000L)
    }

    private fun showRestoreOffer() {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(28), dp(22), dp(28), dp(22))
            setBackgroundColor(0xFF101722.toInt())
        }
        panel.addView(label("Восстановление настроек", 25f))
        panel.addView(label("Если у вас есть резервная копия IPTV Launcher в формате JSON, выберите её для восстановления. Если копии нет, нажмите «Пропустить».", 16f).apply {
            gravity = Gravity.CENTER
            setTextColor(0xFFB8C4D4.toInt())
        })
        val searchButton = button("Поиск резервной копии вручную", focusable = true) {
            openBackupFile.launch(arrayOf("application/json", "text/json", "*/*"))
        }
        val restoreButton = button("Восстановить", focusable = true) {
            val backup = pendingBackupJson
            if (backup == null) toast("Сначала выберите файл резервной копии")
            else {
                restoreOfferDialog?.dismiss()
                restoreOfferDialog = null
                restoreBackup(backup)
            }
        }.apply {
            isEnabled = false
            alpha = 0.45f
        }
        val skipButton = button("Пропустить", focusable = true) {
            restoreOfferDialog?.dismiss()
            restoreOfferDialog = null
            pendingBackupJson = null
            showSetup()
        }
        restoreOfferButton = restoreButton
        panel.addView(searchButton, LinearLayout.LayoutParams(dp(620), dp(58)).apply { topMargin = dp(18); bottomMargin = dp(8) })
        panel.addView(restoreButton, LinearLayout.LayoutParams(dp(620), dp(58)).apply { bottomMargin = dp(8) })
        panel.addView(skipButton, LinearLayout.LayoutParams(dp(620), dp(58)))
        restoreOfferDialog = android.app.AlertDialog.Builder(this).setView(panel).setCancelable(false).create()
        restoreOfferDialog?.setOnDismissListener { restoreOfferDialog = null }
        restoreOfferDialog?.show()
        restoreOfferDialog?.window?.setBackgroundDrawableResource(android.R.color.transparent)
        restoreOfferDialog?.window?.setLayout(minOf(resources.displayMetrics.widthPixels - dp(48), dp(760)), -2)
        searchButton.requestFocus()
    }

    private fun buildBackupJson(): String {
        val root = JSONObject()
        root.put("format", "IPTVLauncherBackup")
        root.put("version", 1)
        root.put("createdAt", java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).format(java.util.Date()))
        val values = JSONObject()
        prefs.all.forEach { (key, value) ->
            val item = JSONObject()
            when (value) {
                is String -> { item.put("type", "string"); item.put("value", value) }
                is Boolean -> { item.put("type", "boolean"); item.put("value", value) }
                is Int -> { item.put("type", "int"); item.put("value", value) }
                is Long -> { item.put("type", "long"); item.put("value", value) }
                is Float -> { item.put("type", "float"); item.put("value", value.toDouble()) }
                is Set<*> -> {
                    item.put("type", "stringSet")
                    val array = JSONArray()
                    value.filterIsInstance<String>().sorted().forEach { array.put(it) }
                    item.put("value", array)
                }
                else -> return@forEach
            }
            values.put(key, item)
        }
        root.put("preferences", values)
        val cache = playlistCacheFile()
        if (cache.exists() && cache.length() <= 30L * 1024L * 1024L) {
            root.put("playlistCacheBase64", Base64.encodeToString(cache.readBytes(), Base64.NO_WRAP))
        }
        return root.toString(2)
    }

    private fun createSettingsBackup() {
        try {
            pendingBackupContent = buildBackupJson()
            createBackupFile.launch("IPTVLauncher-backup-${java.text.SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(java.util.Date())}.json")
        } catch (e: Exception) {
            pendingBackupContent = null
            toast("Не удалось подготовить копию: ${e.message ?: "ошибка"}")
        }
    }

    private fun chooseBackupToRestore() {
        openBackupFile.launch(arrayOf("application/json", "text/json", "*/*"))
    }

    private fun restoreBackup(backup: JSONObject?) {
        if (backup == null) { toast("Сначала выберите резервную копию"); return }
        if (backup.optString("format") != "IPTVLauncherBackup" || backup.optInt("version", -1) != 1) {
            toast("Формат резервной копии не поддерживается")
            return
        }
        val values = backup.optJSONObject("preferences") ?: run {
            toast("В резервной копии отсутствуют настройки")
            return
        }
        try {
            val cacheEncoded = backup.optString("playlistCacheBase64", "")
            val restoredCacheBytes = if (cacheEncoded.isNotBlank()) Base64.decode(cacheEncoded, Base64.DEFAULT) else null
            if (restoredCacheBytes != null && restoredCacheBytes.size > 30 * 1024 * 1024) {
                throw IllegalArgumentException("Кэш плейлиста слишком большой")
            }
            val backupPrefs = backup.optJSONObject("preferences") ?: JSONObject()
            fun hasNonBlankPreference(key: String): Boolean =
                backupPrefs.optJSONObject(key)?.optString("value", "")?.isNotBlank() == true
            val hasPlaylistUrl = hasNonBlankPreference("playlist_url") ||
                hasNonBlankPreference("playlist_1_url") || hasNonBlankPreference("playlist_2_url") ||
                hasNonBlankPreference("playlist_3_url")
            val editor = prefs.edit().clear()
            val keys = values.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val item = values.optJSONObject(key) ?: continue
                val value = item.opt("value")
                when (item.optString("type")) {
                    "string" -> if (value is String) editor.putString(key, value)
                    "boolean" -> editor.putBoolean(key, value as? Boolean ?: false)
                    "int" -> editor.putInt(key, (value as? Number)?.toInt() ?: 0)
                    "long" -> editor.putLong(key, (value as? Number)?.toLong() ?: 0L)
                    "float" -> editor.putFloat(key, (value as? Number)?.toFloat() ?: 0f)
                    "stringSet" -> {
                        val array = item.optJSONArray("value") ?: JSONArray()
                        val set = mutableSetOf<String>()
                        for (i in 0 until array.length()) if (!array.isNull(i)) set.add(array.optString(i))
                        editor.putStringSet(key, set)
                    }
                }
            }
            editor.putBoolean("restored_from_backup", true)
                .putBoolean("restored_local_playlist", restoredCacheBytes != null && !hasPlaylistUrl)
                .putBoolean("first_launch_banner_shown", true)
            if (restoredCacheBytes != null && !hasPlaylistUrl) editor.remove("playlist_uri")
            editor.apply()
            // Кэш относится к активному слоту из резервной копии; старый общий файл больше не используется.
            val restoredSlot = (backupPrefs.optJSONObject("active_playlist_slot")?.opt("value") as? Number)?.toInt()?.coerceIn(1, 3) ?: 1
            java.io.File(filesDir, "playlist_cache.m3u").delete()
            if (restoredCacheBytes != null) {
                java.io.File(filesDir, "playlist_cache_$restoredSlot.m3u").writeBytes(restoredCacheBytes)
            } else {
                java.io.File(filesDir, "playlist_cache_$restoredSlot.m3u").delete()
            }
            pendingBackupJson = null
            toast("Настройки восстановлены. Перезапуск приложения…")
            statusHandler.postDelayed({ if (!isFinishing) recreate() }, 700L)
        } catch (e: Exception) {
            toast("Ошибка восстановления: ${e.message ?: "неверные данные"}")
        }
    }

    private fun showSetup() {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(28), dp(24), dp(28), dp(24))
            setBackgroundColor(0xFF10141D.toInt())
        }
        panel.addView(label("IPTV Launcher", 30f))
        panel.addView(label("Добавьте M3U / M3U8 плейлист", 18f))
        val homeHint = label("Чтобы открыть главное меню приставки, нажмите и удерживайте кнопку OK на пульте 3 секунды.", 14f).apply {
            setTextColor(0xFF9EADC2.toInt())
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(14))
        }
        panel.addView(homeHint)
        urlInput = EditText(this).apply {
            hint = "https://example.com/playlist.m3u"
            setSingleLine(true)
            textSize = 16f
            setTextColor(-1)
            setHintTextColor(0xFF8993A4.toInt())
            setPadding(dp(14), dp(10), dp(14), dp(10))
            minHeight = dp(64)
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isFocusableInTouchMode = true
            setBackgroundColor(0xFF202A3A.toInt())
        }
        panel.addView(urlInput, LinearLayout.LayoutParams(dp(620), dp(64)).apply {
            bottomMargin = dp(8)
        })
        epgInput = EditText(this).apply {
            hint = "Ссылка на EPG XMLTV (.xml или .xml.gz)"
            setSingleLine(true)
            textSize = 16f
            setTextColor(-1)
            setHintTextColor(0xFF8993A4.toInt())
            setPadding(dp(14), dp(10), dp(14), dp(10))
            minHeight = dp(60)
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isFocusableInTouchMode = true
            setBackgroundColor(0xFF202A3A.toInt())
            setText(prefs.getString("epg_url", "") ?: "")
        }
        panel.addView(epgInput, LinearLayout.LayoutParams(dp(620), dp(64)).apply {
            bottomMargin = dp(12)
        })
        val loadButton = button("Далее — настройки плейлиста", focusable = true) {
            val url = urlInput.text.toString().trim()
            val epgUrl = epgInput.text.toString().trim()
            prefs.edit().putString("epg_url", epgUrl).putString("playlist_1_epg", epgUrl).apply()
            if (url.isNotEmpty()) {
                prefs.edit().putString("playlist_url", url).remove("playlist_uri").apply()
                fetchPlaylist(url, -1)
            } else {
                toast("Сначала введите адрес плейлиста")
                urlInput.requestFocus()
            }
        }
        val fileButton = button("Открыть файл M3U", focusable = true) {
            prefs.edit().putString("epg_url", epgInput.text.toString().trim()).putString("playlist_1_epg", epgInput.text.toString().trim()).apply()
            openFile.launch(arrayOf("*/*"))
        }
        setupLoadButton = loadButton
        setupFileButton = fileButton
        setupFocusIndex = 0
        urlInput.id = View.generateViewId()
        epgInput.id = View.generateViewId()
        loadButton.id = View.generateViewId()
        fileButton.id = View.generateViewId()
        urlInput.nextFocusDownId = epgInput.id
        epgInput.nextFocusUpId = urlInput.id
        epgInput.nextFocusDownId = loadButton.id
        loadButton.nextFocusUpId = epgInput.id
        loadButton.nextFocusDownId = fileButton.id
        fileButton.nextFocusUpId = loadButton.id
        panel.addView(loadButton)
        panel.addView(fileButton)
        val wrapper = FrameLayout(this)
        wrapper.addView(panel, FrameLayout.LayoutParams(
            minOf(resources.displayMetrics.widthPixels - dp(48), dp(760)),
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ))
        setupWrapper = wrapper
        root.addView(wrapper, FrameLayout.LayoutParams(-1, -1))
        urlInput.post {
            urlInput.requestFocus()
            setupFocusIndex = 0
        }
    }

    private fun reopenSavedFile(uriText: String) {
        thread {
            try {
                val uri = android.net.Uri.parse(uriText)
                val data = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                runOnUiThread {
                    if (!data.isNullOrBlank()) {
                        val parsed = parsePlaylistForSlot(data, activePlaylistSlot)
                        allPlaylistChannels = parsed
                        val hidden = prefs.getStringSet("hidden_groups_${activePlaylistSlot}", if (activePlaylistSlot == 1) prefs.getStringSet("hidden_groups", emptySet()) else emptySet()) ?: emptySet()
                        val visible = parsed.filter { it.group !in hidden }
                        if (visible.isNotEmpty()) applyPlaylist(visible, prefs.getInt("last_channel", 0))
                        else { toast("В плейлисте не найдены доступные каналы"); showSetup() }
                    } else {
                        toast("Не удалось восстановить плейлист. Выберите файл ещё раз.")
                        showSetup()
                    }
                }
            } catch (_: Exception) {
                runOnUiThread {
                    toast("Нет доступа к сохранённому файлу. Выберите плейлист ещё раз.")
                    prefs.edit().remove("playlist_uri").apply()
                    showSetup()
                }
            }
        }
    }

    private fun fetchPlaylist(url: String, restoreIndex: Int, showOptions: Boolean = true) {
        val parsedUrl = url.trim()
        if (!parsedUrl.startsWith("http://", true) && !parsedUrl.startsWith("https://", true)) {
            toast("Введите корректный адрес, начинающийся с http:// или https://")
            return
        }
        toast("Загрузка плейлиста…")
        val downloadSlot = activePlaylistSlot
        thread(name = "playlist-download") {
            try {
                val client = OkHttpClient.Builder()
                    .connectTimeout(45, java.util.concurrent.TimeUnit.SECONDS)
                    .readTimeout(180, java.util.concurrent.TimeUnit.SECONDS)
                    .callTimeout(300, java.util.concurrent.TimeUnit.SECONDS)
                    .build()
                val slotHeaders = slotDefaultHeaders(downloadSlot)
                val downloadRequest = Request.Builder().url(parsedUrl)
                    .header("User-Agent", slotHeaders["User-Agent"] ?: "IPTVLauncher/1.0")
                slotHeaders["Referer"]?.let { downloadRequest.header("Referer", it) }
                val data = client.newCall(downloadRequest.build()).execute().use { response ->
                    if (!response.isSuccessful) throw java.io.IOException("HTTP ${response.code}")
                    val body = response.body ?: throw java.io.IOException("Пустой ответ сервера")
                    if (body.contentLength() > 30L * 1024L * 1024L) throw java.io.IOException("Плейлист больше 30 МБ")
                    body.string()
                }
                val parsed = parsePlaylistForSlot(data, downloadSlot)
                runCatching { playlistCacheFile(downloadSlot).writeText(data) }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (parsed.isEmpty()) toast("В ответе сервера не найдены каналы M3U")
                    else {
                        allPlaylistChannels = parsed
                        prefs.edit().putString("playlist_url", parsedUrl).putString("playlist_${activePlaylistSlot}_url", parsedUrl).remove("playlist_uri").putBoolean("restored_local_playlist", false).apply()
                        prefs.edit().putLong("playlist_updated_at", System.currentTimeMillis()).apply()
                        if (showOptions) showPlaylistOptions(parsed, restoreIndex) else {
                            val hidden = prefs.getStringSet("hidden_groups_${activePlaylistSlot}", if (activePlaylistSlot == 1) prefs.getStringSet("hidden_groups", emptySet()) else emptySet()) ?: emptySet()
                            val visible = parsed.filter { it.group !in hidden }
                            applyPlaylist(visible.ifEmpty { parsed }, restoreIndex)
                        }
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) toast("Не удалось загрузить плейлист: ${e.message ?: "ошибка сети"}")
                }
            }
        }
    }

    private fun loadPlaylist(data: String) {
        runCatching { playlistCacheFile().writeText(data) }
        prefs.edit().putBoolean("restored_local_playlist", false).apply()
        thread(name = "playlist-parse") {
            val parsed = parsePlaylistForSlot(data, activePlaylistSlot)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (parsed.isEmpty()) toast("В плейлисте не найдены каналы")
                else { allPlaylistChannels = parsed; showPlaylistOptions(parsed, 0) }
            }
        }
    }

    private fun showPlaylistOptions(parsed: List<TvChannel>, restoreIndex: Int) {
        pendingPlaylist = parsed
        allPlaylistChannels = parsed
        pendingRestoreIndex = restoreIndex
        setupWrapper?.let { root.removeView(it) }
        setupWrapper = null
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(20), dp(24), dp(20))
            setBackgroundColor(0xFF10141D.toInt())
        }
        panel.addView(label("Настройки плейлиста", 26f))
        panel.addView(label("Выберите категории, которые нужно показывать", 17f))
        val hidden = (prefs.getStringSet("hidden_groups_${activePlaylistSlot}", if (activePlaylistSlot == 1) prefs.getStringSet("hidden_groups", emptySet()) else emptySet()) ?: emptySet()).toMutableSet()
        val categoryScroll = ScrollView(this).apply { isFillViewport = true }
        val categoryBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        parsed.map { it.group }.distinct().forEach { group ->
            val check = CheckBox(this).apply {
                text = group
                textSize = 18f
                setTextColor(0xFFFFFFFF.toInt())
                buttonTintList = android.content.res.ColorStateList.valueOf(0xFF39D7FF.toInt())
                isChecked = group !in hidden
                setPadding(dp(8), dp(5), dp(8), dp(5))
            }
            check.tag = group
            check.isFocusable = true
            check.isFocusableInTouchMode = true
            check.minHeight = dp(52)
            categoryBox.addView(check)
        }
        categoryScroll.addView(categoryBox)
        panel.addView(categoryScroll, LinearLayout.LayoutParams(dp(620), 0, 1f))
        panel.addView(label("Автообновление плейлиста", 17f))
        val interval = Spinner(this).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("Каждые 12 часов", "Каждые 24 часа", "Каждые 48 часов"))
            val saved = prefs.getInt("playlist_interval_hours", 24)
            setSelection(when (saved) { 12 -> 0; 48 -> 2; else -> 1 })
        }
        panel.addView(interval, LinearLayout.LayoutParams(dp(620), dp(56)))
        val start = button("Сохранить и запустить плеер", focusable = true) {
            val hiddenGroups = mutableSetOf<String>()
            for (i in 0 until categoryBox.childCount) {
                val cb = categoryBox.getChildAt(i) as CheckBox
                if (!cb.isChecked) hiddenGroups.add(cb.tag as String)
            }
            val filtered = pendingPlaylist.filter { it.group !in hiddenGroups }
            if (filtered.isEmpty()) {
                toast("Нельзя скрыть все категории — оставьте хотя бы одну")
                return@button
            }
            val hours = when (interval.selectedItemPosition) { 0 -> 12; 2 -> 48; else -> 24 }
            prefs.edit().putStringSet("hidden_groups", hiddenGroups).putStringSet("hidden_groups_${activePlaylistSlot}", hiddenGroups)
                .putInt("playlist_interval_hours", hours)
                .putLong("playlist_updated_at", System.currentTimeMillis()).apply()
            optionsWrapper?.let { root.removeView(it) }
            optionsWrapper = null
            applyPlaylist(filtered, pendingRestoreIndex)
        }
        panel.addView(start)
        val wrapper = FrameLayout(this)
        wrapper.addView(panel, FrameLayout.LayoutParams(
            minOf(resources.displayMetrics.widthPixels - dp(48), dp(760)),
            minOf(resources.displayMetrics.heightPixels - dp(48), dp(680)), Gravity.CENTER
        ))
        optionsWrapper = wrapper
        root.addView(wrapper, FrameLayout.LayoutParams(-1, -1))
        // На Android TV начинаем навигацию с первой категории, а не с кнопки запуска.
        categoryBox.post {
            val first = if (categoryBox.childCount > 0) categoryBox.getChildAt(0) else interval
            first.requestFocus()
        }
    }

    private fun applyPlaylist(parsed: List<TvChannel>, restoreIndex: Int, reloadEpg: Boolean = true) {
        if (parsed.isEmpty()) { toast("В плейлисте не найдены каналы"); return }
        setupWrapper?.let { root.removeView(it) }
        setupWrapper = null
        optionsWrapper?.let { root.removeView(it) }
        optionsWrapper = null
        setupLoadButton = null
        setupFileButton = null
        setupFocusIndex = 0
        channels.clear()
        channels.addAll(parsed)
        // Общее избранное доступно при просмотре независимо от активного плейлиста.
        // Каналы из других источников добавляются в общую категорию «Избранное».
        run {
            val parsedUrls = parsed.mapTo(HashSet()) { it.url }
            favoriteChannels().forEach { favorite ->
                if (favorite.group == "Избранное" && favorite.url !in parsedUrls) {
                    channels.add(favorite)
                    parsedUrls.add(favorite.url)
                }
            }
        }
        loadDeadUrls()
        if (prefs.getBoolean("hide_dead_$activePlaylistSlot", false) && deadUrls.isNotEmpty()) {
            val alive = channels.filter { it.url !in deadUrls }
            if (alive.isNotEmpty()) { channels.clear(); channels.addAll(alive) }
        }
        val currentUrls = channels.map { it.url }.toSet()
        val favs = favoriteChannels().map { it.url }.filter { it in currentUrls }.toSet()
        groups = (if (favs.isNotEmpty()) listOf("Избранное") else emptyList()) +
            channels.map { it.group }.distinct().filter { it != "Избранное" }
        if (prefs.getBoolean("only_favorites_${activePlaylistSlot}", false)) {
            channels.retainAll { it.url in favs }
            groups = if (channels.isNotEmpty()) listOf("Избранное") else emptyList()
        }
        if (groups.isEmpty()) groups = channels.map { it.group }.distinct().ifEmpty { listOf("Без категории") }
        rebuildChannelIndex()
        groupIndex = 0
        val index = resolveLastChannelIndex(channels, restoreIndex)
        selectedChannel = index
        playChannel(index)
        updatePlaybackBar()
        if (reloadEpg) loadEpgIfConfigured()
        toast("Загружено каналов: ${channels.size}")
    }

    private fun saveLastChannelIdentity() {
        val channel = channels.getOrNull(selectedChannel) ?: return
        prefs.edit()
            .putString("last_channel_url", channel.url)
            .putString("last_channel_tvg_id", channel.tvgId.orEmpty())
            .putString("last_channel_name", channel.name)
            .apply()
    }

    private fun resolveLastChannelIndex(list: List<TvChannel>, fallback: Int): Int {
        if (list.isEmpty()) return 0
        val savedId = prefs.getString("last_channel_tvg_id", null)?.takeIf { it.isNotBlank() }
        val savedUrl = prefs.getString("last_channel_url", null)?.takeIf { it.isNotBlank() }
        val savedName = prefs.getString("last_channel_name", null)?.takeIf { it.isNotBlank() }
        val byId = savedId?.let { id -> list.indexOfFirst { it.tvgId.equals(id, ignoreCase = true) } } ?: -1
        if (byId >= 0) return byId
        val byUrl = savedUrl?.let { url -> list.indexOfFirst { it.url == url } } ?: -1
        if (byUrl >= 0) return byUrl
        val byName = savedName?.let { name -> list.indexOfFirst { it.name.equals(name, ignoreCase = true) } } ?: -1
        if (byName >= 0) return byName
        return fallback.takeIf { it in list.indices } ?: 0
    }

    private fun playChannel(index: Int) {
        if (index !in channels.indices) return
        endedDialogShown = false
        endedRetryCount = 0
        recoveryCount = 0
        statusHandler.removeCallbacks(bufferingWatchdogRunnable)
        endedRetryChannelIndex = index
        logEvent("Запрос воспроизведения канала: ${channels[index].name}")
        channels.getOrNull(selectedChannel)?.url?.let { oldUrl ->
            if (oldUrl != channels[index].url) previousChannelUrl = oldUrl
        }
        selectedChannel = index
        applyAudioGain()
        groupIndex = groups.indexOf(channels[index].group).coerceAtLeast(0)
        prefs.edit().putInt("last_channel", index).apply()
        saveLastChannelIdentity()
        isChannelBuffering = true
        statusHandler.removeCallbacks(hideStatusRunnable)
        playbackBar.visibility = View.VISIBLE
        currentStreamHeaders = channels[index].headers
        player.setMediaItem(MediaItem.fromUri(channels[index].url))
        player.prepare()
        player.playWhenReady = true
        closeBrowser()
        updatePlaybackBar()
        showPlaybackBarForConfiguredDuration()
    }


    private fun handleStreamEnded() {
        if (isFinishing || channels.isEmpty()) return
        val index = selectedChannel
        val channelName = channels.getOrNull(index)?.name ?: "Текущий канал"
        if (endedRetryChannelIndex != index) {
            endedRetryChannelIndex = index
            endedRetryCount = 0
        }
        if (endedRetryCount < 2) {
            endedRetryCount++
            val attempt = endedRetryCount
            logEvent("Поток завершился (ENDED); автоматическая перезагрузка $attempt/2; канал=$channelName")
            statusHandler.postDelayed({
                if (!isFinishing && selectedChannel == index && channels.indices.contains(index)) {
                    logEvent("Автоматический повторный запуск $attempt/2; канал=$channelName")
                    endedDialogShown = false
                    player.stop()
                    player.clearMediaItems()
                    player.setMediaItem(MediaItem.fromUri(channels[index].url))
                    player.prepare()
                    player.playWhenReady = true
                }
            }, 1500L)
        } else {
            logEvent("Две автоматические попытки исчерпаны; требуется перезагрузить канал вручную; канал=$channelName")
            Toast.makeText(this, "Перезагрузите канал", Toast.LENGTH_LONG).show()
        }
    }

    /** 0 — нормально; 1 — нестабильный поток; 2 — выраженные проблемы соединения. */
    private fun networkWarningLevel(): Int {
        val now = android.os.SystemClock.elapsedRealtime()
        recentBufferingEvents.removeAll { now - it.first > 60_000L }
        val recentBufferedMs = recentBufferingEvents.sumOf { it.second }
        val currentBufferingMs = if (bufferingStartedAt != 0L) now - bufferingStartedAt else 0L
        if (now < networkProblemUntil || currentBufferingMs >= 12_000L || recentBufferedMs >= 12_000L) return 2
        if (currentBufferingMs >= 6_000L || recentBufferedMs >= 4_000L || recentBufferingEvents.size >= 3) return 1
        return 0
    }

    private fun updatePlaybackBar() {
        if (channels.isEmpty()) return
        playbackBar.removeAllViews()
        val category = groups.getOrNull(groupIndex) ?: "Без категории"
        val inGroup = channelIndicesByGroup[category].orEmpty()
        val position = inGroup.indexOf(selectedChannel).coerceAtLeast(0)
        val channel = channels.getOrNull(selectedChannel) ?: return

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        }
        val categoryColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP
        }
        categoryColumn.addView(statusText(category, 28f * statusSizeScale()).apply {
            setTextColor(currentPalette()[1])
        })
        categoryColumn.addView(statusText("Канал ${position + 1} из ${inGroup.size}", 24f * statusSizeScale()).apply {
            setTextColor(0xFFB8C0CC.toInt())
        })
        val warningLevel = networkWarningLevel()
        if (warningLevel > 0) {
            val warningText = if (warningLevel >= 2) "Проблемы с интернетом" else "Низкая скорость интернета"
            categoryColumn.addView(statusText("● $warningText", 15f * statusSizeScale()).apply {
                setTextColor(if (warningLevel >= 2) 0xFFFF5B55.toInt() else 0xFFFFC04D.toInt())
                maxLines = 1
            })
        }
        row.addView(categoryColumn, LinearLayout.LayoutParams(dp(250), -1))

        if (!channel.logo.isNullOrBlank()) {
            val logoView = ImageView(this).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                tag = channel.logo
            }
            row.addView(logoView, LinearLayout.LayoutParams(dp((104 * statusSizeScale()).toInt()), dp((104 * statusSizeScale()).toInt())).apply {
                rightMargin = dp(20)
            })
            val logoUrl = channel.logo!!
            thread(name = "channel-logo") {
                try {
                    val bitmap = OkHttpClient().newCall(Request.Builder().url(logoUrl).build()).execute().use { response ->
                        if (!response.isSuccessful) null else response.body?.byteStream()?.use { BitmapFactory.decodeStream(it) }
                    }
                    if (bitmap != null) runOnUiThread {
                        if (logoView.tag == logoUrl && !isFinishing && !isDestroyed) logoView.setImageBitmap(bitmap)
                    }
                } catch (_: Exception) { }
            }
        }

        val details = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP
        }
        details.addView(statusText(channel.name, 36f * statusSizeScale()).apply {
            maxLines = 1
            setTextColor(currentPalette()[0])
        })
        val programme = findCurrentAndNext(channel)?.first
        val programmeText = when {
            isChannelBuffering -> "Загрузка канала…"
            epgLoading -> "${epgProgressText.ifBlank { "Загрузка телепрограммы" }}"
            programme != null -> "${programme.title}  ${programme.timeRange()}"
            else -> "Телепрограмма недоступна"
        }
        details.addView(statusText(programmeText, 28f * statusSizeScale()).apply {
            setTextColor(0xFFD0D5DE.toInt())
            maxLines = 2
        })
        row.addView(details, LinearLayout.LayoutParams(0, dp((132 * statusSizeScale()).toInt()), 1f))
        playbackBar.addView(row, LinearLayout.LayoutParams(-1, 0, 1f))

        if (isChannelBuffering || epgLoading) {
            val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progress = epgProgress.coerceIn(0, 100)
                isIndeterminate = isChannelBuffering || epgProgress <= 0
            }
            playbackBar.addView(progress, LinearLayout.LayoutParams(-1, dp(10)).apply {
                topMargin = dp(4)
            })
        }
    }

    private fun statusBarDurationMs(): Long =
        prefs.getInt("status_bar_duration", 3).let { if (it in listOf(3, 5, 7)) it else 3 } * 1_000L

    private fun showPlaybackBarForConfiguredDuration() {
        statusHandler.removeCallbacks(hideStatusRunnable)
        if (!browserVisible && channels.isNotEmpty()) {
            playbackBar.visibility = View.VISIBLE
            if (!isChannelBuffering) statusHandler.postDelayed(hideStatusRunnable, statusBarDurationMs())
        }
    }

    /** У каждого URL XMLTV собственный исходный файл и собственные метаданные свежести. */
    private fun epgUrlToken(url: String): String = sha256Hex(url.trim()).take(32)
    private fun epgCacheFile(url: String): java.io.File = java.io.File(filesDir, "epg_cache_${epgUrlToken(url)}.xmltv")
    private fun epgTempFile(url: String): java.io.File = java.io.File(filesDir, "epg_cache_${epgUrlToken(url)}.tmp")
    private fun epgCachedUrlKey(url: String) = "epg_cached_url_${epgUrlToken(url)}"
    private fun epgUpdatedAtKey(url: String) = "epg_updated_at_${epgUrlToken(url)}"
    private fun epgParserRevisionKey(url: String) = "epg_parser_revision_${epgUrlToken(url)}"

    /**
     * Принудительно обновляет XMLTV всех настроенных плейлистов. После загрузки
     * строит отдельные быстрые индексы для каналов каждого слота, не меняя активный.
     */
    private fun refreshAllPlaylistsEpg() {
        if (epgBatchInProgress) {
            toast("Общее обновление EPG уже выполняется")
            return
        }
        epgBatchInProgress = true
        epgLoading = true
        epgProgress = 0
        epgProgressText = "Подготовка обновления EPG всех плейлистов…"
        statusHandler.removeCallbacks(hideStatusRunnable)
        if (::playbackBar.isInitialized) playbackBar.visibility = View.VISIBLE
        updatePlaybackBar()
        toast("Запущено принудительное обновление EPG плейлистов 1–3")

        thread(name = "epg-all-playlists-refresh") {
            val results = mutableListOf<String>()
            try {
                // Не допускаем одновременную запись в активный XMLTV-кэш обычным загрузчиком.
                while (epgRequestInProgress && !isFinishing && !isDestroyed) Thread.sleep(250L)
                val configured = (1..3).mapNotNull { slot ->
                    // Совместимость с адресом EPG, который в старых установках хранился только глобально.
                    val saved = prefs.getString("playlist_${slot}_epg", null)?.takeIf { it.isNotBlank() }
                    val source = (saved ?: if (slot == activePlaylistSlot) prefs.getString("epg_url", "") else "").orEmpty().trim()
                    if (source.isBlank()) {
                        results.add("Плейлист $slot: адрес EPG не задан — пропущен")
                        null
                    } else slot to source
                }
                if (configured.isEmpty()) throw java.io.IOException("Не настроены адреса EPG ни для одного плейлиста")

                val downloadedByUrl = HashMap<String, java.io.File>()
                val validatorsByUrl = HashMap<String, Pair<String?, String?>>()
                fun commitDownloadedEpg(url: String, downloadedFile: java.io.File) {
                    val cacheFile = epgCacheFile(url)
                    if (downloadedFile.absolutePath != cacheFile.absolutePath) {
                        if (!downloadedFile.renameTo(cacheFile)) {
                            downloadedFile.copyTo(cacheFile, overwrite = true)
                            downloadedFile.delete()
                        }
                    }
                    val token = epgUrlToken(url)
                    val validator = validatorsByUrl[url]
                    val editor = prefs.edit()
                        .putString(epgCachedUrlKey(url), url)
                        .putLong(epgUpdatedAtKey(url), System.currentTimeMillis())
                        .putInt(epgParserRevisionKey(url), 10)
                        .remove("epg_http_etag_$token")
                        .remove("epg_http_last_modified_$token")
                    validator?.first?.let { editor.putString("epg_http_etag_$token", it) }
                    validator?.second?.let { editor.putString("epg_http_last_modified_$token", it) }
                    editor.apply()
                    downloadedByUrl[url] = cacheFile
                    logEvent("EPG FORCE CACHE COMMIT: token=$token; bytes=${cacheFile.length()}")
                }
                val total = configured.size
                configured.forEachIndexed { index, (slot, url) ->
                    try {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            epgProgress = ((index * 100) / total).coerceIn(0, 99)
                            epgProgressText = "Принудительное обновление EPG: плейлист $slot (${index + 1}/$total)"
                            updatePlaybackBar()
                        }
                    }
                    if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) {
                        results.add("Плейлист $slot: некорректная ссылка EPG")
                        return@forEachIndexed
                    }

                    val rawFile = downloadedByUrl[url] ?: run {
                        val tempFile = epgTempFile(url)
                        val client = OkHttpClient.Builder()
                            .connectTimeout(45, java.util.concurrent.TimeUnit.SECONDS)
                            .readTimeout(300, java.util.concurrent.TimeUnit.SECONDS)
                            .callTimeout(600, java.util.concurrent.TimeUnit.SECONDS)
                            .build()
                        // Ручное обновление намеренно не отправляет If-None-Match/If-Modified-Since:
                        // пользователь запросил именно принудительную загрузку, а не проверку 304.
                        val request = Request.Builder().url(url)
                            .header("User-Agent", "IPTVLauncher/1.0").build()
                        var receivedEtag: String? = null
                        var receivedModified: String? = null
                        client.newCall(request).execute().use { response ->
                            if (!response.isSuccessful) throw java.io.IOException("HTTP ${response.code}")
                            receivedEtag = response.header("ETag")
                            receivedModified = response.header("Last-Modified")
                            val body = response.body ?: throw java.io.IOException("Пустой ответ EPG")
                            val length = body.contentLength()
                            var bytes = 0L
                            body.byteStream().use { input ->
                                tempFile.outputStream().buffered().use { output ->
                                    val buffer = ByteArray(64 * 1024)
                                    while (true) {
                                        val count = input.read(buffer)
                                        if (count < 0) break
                                        bytes += count
                                        if (bytes > 64L * 1024L * 1024L) throw java.io.IOException("Файл EPG больше 64 МБ")
                                        output.write(buffer, 0, count)
                                        if (length > 0L) {
                                            val percent = ((bytes * 100L) / length).toInt().coerceIn(0, 99)
                                            if (bytes % (512L * 1024L) < count) runOnUiThread {
                                                if (!isFinishing && !isDestroyed) {
                                                    epgProgress = ((index * 100 + percent) / total).coerceIn(0, 99)
                                                    epgProgressText = "Загрузка EPG плейлиста $slot: $percent%"
                                                    updatePlaybackBar()
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        if (tempFile.length() <= 0L) throw java.io.IOException("Получен пустой XMLTV")
                        validatorsByUrl[url] = receivedEtag to receivedModified
                        downloadedByUrl[url] = tempFile
                        logEvent("EPG FORCE DOWNLOAD: slot=$slot; urlToken=${epgUrlToken(url)}; bytes=${tempFile.length()}")
                        // Пока не заменяем рабочий кэш: сначала проверяем новый XMLTV разбором.
                        tempFile
                    }

                    // Разбираем именно каналы этого слота и записываем отдельный индекс.
                    val slotPlaylistFile = playlistCacheFile(slot)
                    val slotChannels = if (slotPlaylistFile.exists() && slotPlaylistFile.length() > 0L) {
                        runCatching { M3uParser.parse(slotPlaylistFile.readText()) }.getOrDefault(emptyList())
                    } else emptyList()
                    if (slotChannels.isEmpty()) {
                        commitDownloadedEpg(url, rawFile)
                        results.add("Плейлист $slot: XMLTV загружен, список каналов пока не найден")
                    } else {
                        val ids = slotChannels.flatMap { channel ->
                            listOfNotNull(channel.tvgId?.trim()?.takeIf { it.isNotEmpty() }, customEpgIdForSlot(channel, slot)?.takeIf { it.isNotEmpty() })
                        }.toSet()
                        val names = slotChannels.map { normalizeEpgName(it.name) }.filter { it.isNotBlank() }.toSet()
                        val signature = sha256Hex((ids.map { "id:$it" } + names.map { "name:$it" } + "parser:10").sorted().joinToString("|"))
                        val parsedFile = java.io.File(filesDir, "epg_cache_${signature}.parsed")
                        val programmes = parseEpgCache(rawFile, ids, names, parsedFile, reportProgress = false)
                        if (programmes.isEmpty()) throw java.io.IOException("В XMLTV плейлиста $slot не найдены передачи для его каналов")
                        val (byId, byName) = buildEpgIndexes(programmes)
                        val matchedChannels = slotChannels.count { channel ->
                            val id = (customEpgIdForSlot(channel, slot).takeIf { it.isNotBlank() } ?: channel.tvgId.orEmpty())
                            byId[normalizeEpgId(id)].orEmpty().isNotEmpty() ||
                                byName[normalizeEpgName(channel.name)].orEmpty().isNotEmpty()
                        }
                        val missingChannels = slotChannels.filter { channel ->
                            val id = (customEpgIdForSlot(channel, slot).takeIf { it.isNotBlank() } ?: channel.tvgId.orEmpty())
                            byId[normalizeEpgId(id)].orEmpty().isEmpty() &&
                                byName[normalizeEpgName(channel.name)].orEmpty().isEmpty()
                        }
                        val indexFile = java.io.File(filesDir, "epg_cache_${signature}.idx")
                        writeEpgIndexCache(indexFile, parsedFile, programmes, byId, byName)
                        commitDownloadedEpg(url, rawFile)
                        results.add("Плейлист $slot: ${programmes.size} передач; каналов с EPG ${matchedChannels}/${slotChannels.size}")
                        logEvent("EPG FORCE PARSE: slot=$slot; records=${programmes.size}; idGroups=${byId.size}; nameGroups=${byName.size}")
                        logEvent("EPG FORCE MATCH: slot=$slot; matched=$matchedChannels/${slotChannels.size}; missing=${missingChannels.size}; examples=${missingChannels.take(12).joinToString(" | ") { ch -> "${ch.name}[${ch.tvgId.orEmpty()}]" }}")
                    }
                    } catch (slotError: Exception) {
                        results.add("Плейлист $slot: ошибка — ${slotError.message ?: "сбой обновления"}")
                        logEvent("EPG FORCE SLOT ERROR: slot=$slot; ${slotError.javaClass.simpleName}:${slotError.message}")
                    }
                }
                // Если ни один слот не смог проверить новый XMLTV, временный файл удаляем,
                // а предыдущий подтверждённый кэш остаётся нетронутым.
                downloadedByUrl.forEach { (url, file) ->
                    if (file.absolutePath == epgTempFile(url).absolutePath) runCatching { file.delete() }
                }
            } catch (e: Exception) {
                logEvent("EPG ALL PLAYLISTS ERROR: ${e.javaClass.simpleName}:${e.message}")
                results.add("Общая ошибка: ${e.message ?: "ошибка обновления"}")
            } finally {
                epgBatchInProgress = false
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    epgLoading = false
                    epgProgress = 100
                    epgProgressText = "Обновление EPG всех плейлистов завершено"
                    updatePlaybackBar()
                    // Загружаем индекс активного плейлиста в интерфейс; другие два уже сохранены отдельно.
                    loadEpgIfConfigured(force = false)
                    val summary = results.joinToString("\n").ifBlank { "Нет результатов" }
                    android.app.AlertDialog.Builder(this)
                        .setTitle("Результат обновления EPG")
                        .setMessage(summary)
                        .setPositiveButton("ОК", null)
                        .show()
                }
            }
        }
    }

    /** Загружает сохранённый EPG сразу, а сеть использует только если кэш отсутствует,
     * адрес источника изменился или истёк выбранный интервал автообновления. */
    private fun loadEpgIfConfigured(force: Boolean = false) {
        if (epgBatchInProgress) return
        val url = prefs.getString("epg_url", "")?.trim().orEmpty()
        if (url.isBlank()) {
            epgProgrammes = emptyList()
            epgById = emptyMap()
            epgByName = emptyMap()
            epgLoading = false
            updatePlaybackBar()
            return
        }
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) {
            epgLoading = false
            toast("Ссылка EPG должна начинаться с http:// или https://")
            updatePlaybackBar()
            return
        }
        if (epgRequestInProgress) {
            // Плейлист или набор каналов мог измениться во время запроса. После него
            // повторно читаем EPG уже для актуального активного слота.
            epgReloadPending = true
            return
        }
        // Фильтруем XMLTV по полному исходному M3U активного слота, включая скрытые
        // категории и каналы вне режима «Только избранные».
        val epgChannels = allPlaylistChannels.ifEmpty { channels.toList() }
        val playlistEpgIds = epgChannels.flatMap { channel ->
            listOfNotNull(channel.tvgId?.trim()?.takeIf { it.isNotEmpty() }, customEpgId(channel)?.takeIf { it.isNotEmpty() })
        }.toSet()
        val playlistEpgNames = epgChannels.map { normalizeEpgName(it.name) }.filter { it.isNotBlank() }.toSet()
        // Версия парсера входит в ключ: после исправлений старый бинарный кэш
        // не должен повторно загружаться как будто он содержит полную телепрограмму.
        val parsedCacheSignature = sha256Hex(
            (playlistEpgIds.map { "id:$it" } + playlistEpgNames.map { "name:$it" } + "parser:10")
                .sorted().joinToString("|")
        )
        val requestSlot = activePlaylistSlot
        epgRequestInProgress = true
        epgLoading = true
        epgProgress = 0
        epgProgressText = "Проверка сохранённой телепрограммы…"
        statusHandler.removeCallbacks(hideStatusRunnable)
        if (::playbackBar.isInitialized) playbackBar.visibility = View.VISIBLE
        updatePlaybackBar()

        thread(name = "epg-cache-check") {
            // Фоновый приоритет: чтение/разбор EPG не должно отнимать CPU у декодера и интерфейса.
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
            val cacheFile = epgCacheFile(url)
            val cachedUrlKey = epgCachedUrlKey(url)
            val updatedAtKey = epgUpdatedAtKey(url)
            val parserRevisionKey = epgParserRevisionKey(url)
            // Однократный перенос старого общего кэша, только если он точно принадлежит этому URL.
            val legacyCache = java.io.File(filesDir, "epg_cache.xmltv")
            if (!cacheFile.exists() && legacyCache.exists() && prefs.getString("epg_cached_url", null) == url) {
                runCatching { legacyCache.copyTo(cacheFile, overwrite = true) }
                prefs.edit().putString(cachedUrlKey, url)
                    .putLong(updatedAtKey, prefs.getLong("epg_updated_at", 0L))
                    .putInt(parserRevisionKey, prefs.getInt("epg_parser_revision", 0)).apply()
            }
            val cachedUrl = prefs.getString(cachedUrlKey, null)
            val cacheExists = cacheFile.exists() && cacheFile.length() > 0L && cachedUrl == url
            val intervalHours = epgIntervalHours()
            val lastUpdate = prefs.getLong(updatedAtKey, 0L)
            val intervalMs = intervalHours * 60L * 60L * 1000L
            // После смены формата/логики EPG один раз принудительно обновляем
            // исходный XMLTV, чтобы не продолжать использовать устаревшую копию.
            val parserRevisionCurrent = prefs.getInt(parserRevisionKey, 0) == 10
            val cacheAgeMs = if (lastUpdate > 0L) (System.currentTimeMillis() - lastUpdate).coerceAtLeast(0L) else Long.MAX_VALUE
            val isFresh = cacheExists && parserRevisionCurrent && lastUpdate > 0L && cacheAgeMs < intervalMs
            logEvent("EPG CACHE CHECK: exists=$cacheExists; bytes=${if (cacheFile.exists()) cacheFile.length() else 0L}; urlMatch=${cachedUrl == url}; parserRevision=${prefs.getInt(parserRevisionKey, 0)}; ageMs=$cacheAgeMs; intervalMs=$intervalMs; fresh=$isFresh; force=$force; index=$parsedCacheSignature")

            // Сначала читаем локальную копию: телепрограмма доступна даже без интернета.
            if (cacheExists) {
                try {
                    // Быстрый индекс уже разобранного EPG. XML разбирается только при
                    // первом запуске после обновления или если бинарный кэш повреждён.
                    // Отдельный быстрый кэш на набор каналов: при переключении плейлиста
                    // данные другого списка не будут ошибочно считаться полными.
                    val parsedCache = java.io.File(filesDir, "epg_cache_$parsedCacheSignature.parsed")
                    val readStartedAt = System.currentTimeMillis()
                    val cachedProgrammes = try {
                        // Имя файла индекса содержит SHA-256 полного набора ID/названий
                        // плейлиста и версии парсера. Поэтому дополнительный полный проход
                        // по сотням тысяч передач для проверки пересечения каналов не нужен.
                        readParsedEpgCache(parsedCache).also {
                            logEvent("EPG CACHE READ: valid=true; records=${it.size}; bytes=${parsedCache.length()}; elapsedMs=${System.currentTimeMillis() - readStartedAt}")
                        }
                    } catch (cacheError: Exception) {
                        logEvent("EPG CACHE READ: invalid=${cacheError.javaClass.simpleName}:${cacheError.message}; elapsedMs=${System.currentTimeMillis() - readStartedAt}; rebuild=true")
                        parseEpgCache(cacheFile, playlistEpgIds, playlistEpgNames, parsedCache)
                    }
                    val indexFile = java.io.File(filesDir, "epg_cache_$parsedCacheSignature.idx")
                    val indexStartedAt = System.currentTimeMillis()
                    val (cachedById, cachedByName) = try {
                        readEpgIndexCache(indexFile, parsedCache, cachedProgrammes).also {
                            logEvent("EPG INDEX CACHE HIT: idGroups=${it.first.size}; nameGroups=${it.second.size}; bytes=${indexFile.length()}")
                        }
                    } catch (indexError: Exception) {
                        logEvent("EPG INDEX CACHE MISS: ${indexError.javaClass.simpleName}:${indexError.message}; rebuilding=true")
                        buildEpgIndexes(cachedProgrammes).also { indexes ->
                            runCatching { writeEpgIndexCache(indexFile, parsedCache, cachedProgrammes, indexes.first, indexes.second) }
                                .onFailure { logEvent("EPG INDEX CACHE WRITE ERROR: ${it.javaClass.simpleName}:${it.message}") }
                        }
                    }
                    logEvent("EPG CACHE INDEX: records=${cachedProgrammes.size}; idGroups=${cachedById.size}; nameGroups=${cachedByName.size}; elapsedMs=${System.currentTimeMillis() - indexStartedAt}")
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed && activePlaylistSlot == requestSlot && prefs.getString("epg_url", "").orEmpty().trim() == url) {
                            epgProgrammes = cachedProgrammes
                            epgById = cachedById
                            epgByName = cachedByName
                            epgLoading = false
                            epgProgress = 100
                            epgProgressText = if (isFresh) "Сохранённая телепрограмма актуальна" else "Сохранённая телепрограмма; требуется обновление"
                            updatePlaybackBar()
                            refreshProgrammeDetails()
                        }
                    }
                } catch (cacheError: Exception) {
                    logEvent("EPG CACHE ERROR: ${cacheError.javaClass.simpleName}: ${cacheError.message}")
                    // Повреждённый кэш не используем; ниже попробуем скачать новый.
                }
            } else {
                logEvent("EPG CACHE MISS: raw cache absent or URL changed")
            }

            if (!force && isFresh) {
                logEvent("EPG CACHE HIT: свежий индекс использован; сеть и XMLTV-парсер пропущены")
                epgRequestInProgress = false
                runOnUiThread {
                    if (!isFinishing && !isDestroyed && activePlaylistSlot == requestSlot && prefs.getString("epg_url", "").orEmpty().trim() == url) {
                        epgLoading = false
                        refreshProgrammeDetails()
                    }
                }
                if (epgReloadPending) {
                    epgReloadPending = false
                    runOnUiThread { if (!isFinishing && !isDestroyed) loadEpgIfConfigured(force = false) }
                }
                return@thread
            }

            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    epgLoading = true
                    epgProgress = 0
                    epgProgressText = if (cacheExists) "Обновление телепрограммы…" else "Загрузка телепрограммы…"
                    updatePlaybackBar()
                    refreshProgrammeDetails()
                }
            }

            try {
                val client = OkHttpClient.Builder()
                    .connectTimeout(45, java.util.concurrent.TimeUnit.SECONDS)
                    .readTimeout(300, java.util.concurrent.TimeUnit.SECONDS)
                    .callTimeout(600, java.util.concurrent.TimeUnit.SECONDS)
                    .build()
                val tempFile = epgTempFile(url)
                val etagKey = "epg_http_etag_${epgUrlToken(url)}"
                val modifiedKey = "epg_http_last_modified_${epgUrlToken(url)}"
                val legacyEtagKey = "epg_http_etag_${sha256Hex(url)}"
                val legacyModifiedKey = "epg_http_last_modified_${sha256Hex(url)}"
                val olderEtagKey = "epg_http_etag_${url.hashCode()}"
                val olderModifiedKey = "epg_http_last_modified_${url.hashCode()}"
                var notModified = false
                var receivedEtag: String? = null
                var receivedLastModified: String? = null
                val requestBuilder = Request.Builder().url(url).header("User-Agent", "IPTVLauncher/1.0")
                // Условный запрос: сервер может ответить 304, и тогда большой XMLTV не скачивается повторно.
                if (cacheExists) {
                    (prefs.getString(etagKey, null) ?: prefs.getString(legacyEtagKey, null) ?: prefs.getString(olderEtagKey, null))
                        ?.takeIf { it.isNotBlank() }?.let { requestBuilder.header("If-None-Match", it) }
                    (prefs.getString(modifiedKey, null) ?: prefs.getString(legacyModifiedKey, null) ?: prefs.getString(olderModifiedKey, null))
                        ?.takeIf { it.isNotBlank() }?.let { requestBuilder.header("If-Modified-Since", it) }
                }
                client.newCall(requestBuilder.build()).execute().use { response ->
                    if (response.code == 304 && cacheExists) {
                        logEvent("EPG NETWORK: HTTP 304; local XMLTV cache retained")
                        notModified = true
                        prefs.edit().putLong(updatedAtKey, System.currentTimeMillis()).putInt(parserRevisionKey, 9).apply()
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                epgLoading = false
                                epgProgress = 100
                                epgProgressText = "Телепрограмма не изменилась; используется кэш"
                                updatePlaybackBar()
                                refreshProgrammeDetails()
                                toast("EPG актуален, повторная загрузка не потребовалась")
                            }
                        }
                        return@use
                    }
                    if (!response.isSuccessful) throw java.io.IOException("HTTP ${response.code}")
                    logEvent("EPG NETWORK: HTTP ${response.code}; contentLength=${response.body?.contentLength() ?: -1L}")
                    receivedEtag = response.header("ETag")
                    receivedLastModified = response.header("Last-Modified")
                    val body = response.body ?: throw java.io.IOException("Пустой ответ EPG")
                    val contentLength = body.contentLength()
                    var bytes = 0L
                    body.byteStream().use { input ->
                        tempFile.outputStream().buffered().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                bytes += count
                                if (bytes > 64L * 1024L * 1024L) throw java.io.IOException("Файл EPG слишком большой (лимит 64 МБ)")
                                output.write(buffer, 0, count)
                                if (bytes % (512L * 1024L) < count) {
                                    val percent = if (contentLength > 0) ((bytes * 100L) / contentLength).toInt().coerceIn(0, 99) else 0
                                    runOnUiThread {
                                        if (!isFinishing && !isDestroyed && epgLoading) {
                                            epgProgress = percent
                                            epgProgressText = if (contentLength > 0) "Загрузка телепрограммы: $percent%" else "Загрузка телепрограммы: ${bytes / 1024} КБ"
                                            updatePlaybackBar()
                                            refreshProgrammeDetails()
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (notModified) return@thread
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        epgProgress = 0
                        epgProgressText = "Разбор телепрограммы…"
                        updatePlaybackBar()
                        refreshProgrammeDetails()
                    }
                }
                val parsedCache = java.io.File(filesDir, "epg_cache_$parsedCacheSignature.parsed")
                logEvent("EPG PARSE: started; xmlBytes=${tempFile.length()}; index=${parsedCache.name}")
                val programmes = parseEpgCache(tempFile, playlistEpgIds, playlistEpgNames, parsedCache)
                if (programmes.isEmpty()) throw java.io.IOException("В EPG не найдены передачи")
                val parsedIds = programmes.map { normalizeEpgId(it.channelId) }.toSet()
                val missingIds = playlistEpgIds.filter { normalizeEpgId(it) !in parsedIds }
                logEvent("EPG разобран: передач=${programmes.size}; каналов с данными=${parsedIds.size}; ID плейлиста без передач=${missingIds.size}" +
                    if (missingIds.isEmpty()) "" else "; отсутствуют: ${missingIds.take(20).joinToString(", ")}")
                // Разобранный индекс уже записан потоково во временный файл и атомарно опубликован.
                // При следующем запуске XMLTV не нужно разбирать повторно.
                if (!tempFile.renameTo(cacheFile)) {
                    tempFile.copyTo(cacheFile, overwrite = true)
                    tempFile.delete()
                }
                val (byId, byName) = buildEpgIndexes(programmes)
                val indexFile = java.io.File(filesDir, "epg_cache_$parsedCacheSignature.idx")
                runCatching { writeEpgIndexCache(indexFile, parsedCache, programmes, byId, byName) }
                    .onFailure { logEvent("EPG INDEX CACHE WRITE ERROR: ${it.javaClass.simpleName}:${it.message}") }
                prefs.edit().putString(cachedUrlKey, url)
                    .putLong(updatedAtKey, System.currentTimeMillis())
                    .putInt(parserRevisionKey, 9)
                    .also { editor ->
                        // Удаляем старые валидаторы, если сервер больше не присылает их.
                        editor.remove(etagKey).remove(modifiedKey)
                            .remove(legacyEtagKey).remove(legacyModifiedKey)
                            .remove(olderEtagKey).remove(olderModifiedKey)
                        receivedEtag?.let { editor.putString(etagKey, it) }
                        receivedLastModified?.let { editor.putString(modifiedKey, it) }
                    }.apply()
                runOnUiThread {
                    if (isFinishing || isDestroyed || activePlaylistSlot != requestSlot || prefs.getString("epg_url", "").orEmpty().trim() != url) return@runOnUiThread
                    epgProgrammes = programmes
                    epgById = byId
                    epgByName = byName
                    epgLoading = false
                    epgProgress = 100
                    epgProgressText = "Телепрограмма загружена и сохранена"
                    updatePlaybackBar()
                    refreshProgrammeDetails()
                            toast("EPG обновлён: ${programmes.size} передач")
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (isFinishing || isDestroyed || activePlaylistSlot != requestSlot || prefs.getString("epg_url", "").orEmpty().trim() != url) return@runOnUiThread
                    epgLoading = false
                    epgProgressText = if (cacheExists) "Не удалось обновить EPG; используется сохранённая копия" else "Ошибка загрузки телепрограммы"
                    updatePlaybackBar()
                    refreshProgrammeDetails()
                            toast(if (cacheExists) "Не удалось обновить EPG: ${e.message ?: "ошибка"}. Оставлена старая телепрограмма" else "Не удалось загрузить EPG: ${e.message ?: "ошибка"}")
                }
            } finally {
                epgRequestInProgress = false
                if (epgReloadPending) {
                    epgReloadPending = false
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) loadEpgIfConfigured(force = false)
                    }
                }
            }
        }
    }

    /** Читает компактный бинарный кэш разобранного XMLTV без повторного XML-парсинга. */
    private fun readParsedEpgCache(file: java.io.File): List<EpgProgramme> {
        if (!file.exists() || file.length() < 12L) throw java.io.IOException("Нет быстрого кэша EPG")
        java.io.DataInputStream(java.io.BufferedInputStream(file.inputStream(), 64 * 1024)).use { input ->
            if (input.readInt() != 0x45504743 || input.readInt() != 3) {
                throw java.io.IOException("Неизвестный формат кэша EPG")
            }
            val count = input.readInt()
            if (count !in 1..250000) throw java.io.IOException("Некорректный кэш EPG")
            val result = ArrayList<EpgProgramme>(count)
            // Идентификаторы каналов и списки названий повторяются в каждой передаче:
            // храним одну копию, чтобы не раздувать память и не нагружать сборщик мусора.
            val stringPool = HashMap<String, String>()
            val namesPool = HashMap<List<String>, List<String>>()
            repeat(count) {
                val channelId = readCacheString(input).let { stringPool.getOrPut(it) { it } }
                val title = readCacheString(input)
                val description = readCacheString(input)
                val start = input.readLong()
                val end = input.readLong()
                val namesCount = input.readInt()
                if (namesCount !in 0..100) throw java.io.IOException("Некорректные названия каналов EPG")
                val names = ArrayList<String>(namesCount)
                repeat(namesCount) { names.add(readCacheString(input).let { name -> stringPool.getOrPut(name) { name } }) }
                if (channelId.isNotBlank() && title.isNotBlank() && start > 0L && end > start) {
                    result.add(EpgProgramme(channelId, namesPool.getOrPut(names) { names }, title, description, start, end))
                }
            }
            if (result.isEmpty()) throw java.io.IOException("Пустой кэш EPG")
            return result
        }
    }

    private fun writeCacheString(output: java.io.DataOutputStream, value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        if (bytes.size > 1_000_000) throw java.io.IOException("Слишком длинное поле EPG")
        output.writeInt(bytes.size)
        output.write(bytes)
    }

    private fun readCacheString(input: java.io.DataInputStream): String {
        val size = input.readInt()
        if (size !in 0..1_000_000) throw java.io.IOException("Повреждённый кэш EPG")
        val bytes = ByteArray(size)
        input.readFully(bytes)
        return String(bytes, Charsets.UTF_8)
    }

    /** Returns the uncompressed XML size. For gzip, ISIZE is stored in the final 4 bytes. */
    private fun xmltvUncompressedSize(file: java.io.File): Long {
        return try {
            java.io.RandomAccessFile(file, "r").use { input ->
                if (input.length() < 4L) return@use file.length()
                input.seek(0L)
                val first = input.read()
                val second = input.read()
                if (first != 0x1f || second != 0x8b) return@use file.length()
                input.seek(input.length() - 4L)
                val b0 = input.read().toLong() and 0xffL
                val b1 = input.read().toLong() and 0xffL
                val b2 = input.read().toLong() and 0xffL
                val b3 = input.read().toLong() and 0xffL
                val size = b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
                if (size > 0L) size else 0L
            }
        } catch (_: Exception) { 0L }
    }

    /**
     * Разбирает XMLTV потоком и сразу записывает найденные передачи во временный бинарный индекс.
     * В оперативной памяти не накапливается весь список передач; готовый индекс публикуется
     * только после успешного завершения XML-разбора и проверки количества записей.
     */
    private fun parseEpgCache(
        file: java.io.File,
        wantedChannelIds: Set<String>,
        wantedChannelNames: Set<String>,
        parsedCacheFile: java.io.File,
        reportProgress: Boolean = true
    ): List<EpgProgramme> {
        val expectedBytes = xmltvUncompressedSize(file)
        var lastPercent = -1
        val progressCallback: ((Long) -> Unit)? = if (reportProgress) ({ bytes ->
            if (expectedBytes > 0L) {
                val percent = ((bytes * 100L) / expectedBytes).toInt().coerceIn(0, 99)
                if (percent != lastPercent && (percent == 0 || percent == 99 || percent / 5 != lastPercent / 5)) {
                    lastPercent = percent
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed && epgLoading) {
                            epgProgress = percent
                            epgProgressText = "Разбор телепрограммы: $percent%"
                            updatePlaybackBar()
                            refreshProgrammeDetails()
                        }
                    }
                }
            } else {
                val megabytes = bytes / (1024L * 1024L)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed && epgLoading) {
                        epgProgress = 0
                        epgProgressText = "Разбор телепрограммы: обработано $megabytes МБ"
                        updatePlaybackBar()
                        refreshProgrammeDetails()
                    }
                }
            }
        }) else null

        val tempIndex = java.io.File(parsedCacheFile.parentFile, parsedCacheFile.name + ".tmp")
        var parsedCount = 0
        var writtenCount = 0
        val parseStartedAt = System.currentTimeMillis()
        try {
            java.io.BufferedInputStream(file.inputStream()).use { source ->
                source.mark(2)
                val first = source.read()
                val second = source.read()
                source.reset()
                val stream: java.io.InputStream = if (first == 0x1f && second == 0x8b) {
                    java.util.zip.GZIPInputStream(LimitedInputStream(source, 64L * 1024L * 1024L))
                } else source

                java.io.DataOutputStream(java.io.BufferedOutputStream(tempIndex.outputStream())).use { output ->
                    output.writeInt(0x45504743) // EPGC
                    output.writeInt(3) // streaming index format
                    output.writeInt(0) // patched with the final record count after successful parsing
                    parsedCount = LimitedInputStream(stream, 256L * 1024L * 1024L).use { limited ->
                        EpgParser.parseTo(limited, wantedChannelIds, wantedChannelNames, progressCallback) { item ->
                            if (writtenCount >= 250000) throw java.io.IOException("Слишком много передач EPG для одного плейлиста")
                            writeEpgCacheRecord(output, item)
                            writtenCount++
                        }
                    }
                }
            }

            if (parsedCount <= 0 || parsedCount != writtenCount) throw java.io.IOException("Не удалось полностью записать индекс телепрограммы")
            java.io.RandomAccessFile(tempIndex, "rw").use { index ->
                index.seek(8L)
                index.writeInt(parsedCount)
                index.fd.sync()
            }
            if (parsedCacheFile.exists() && !parsedCacheFile.delete()) {
                throw java.io.IOException("Не удалось заменить быстрый кэш EPG")
            }
            if (!tempIndex.renameTo(parsedCacheFile)) {
                tempIndex.copyTo(parsedCacheFile, overwrite = true)
                tempIndex.delete()
            }
            logEvent("EPG XMLTV: потоковый разбор — передач=$parsedCount; время=${System.currentTimeMillis() - parseStartedAt} мс")
            return readParsedEpgCache(parsedCacheFile)
        } catch (error: Exception) {
            tempIndex.delete()
            throw error
        }
    }

    private fun writeEpgCacheRecord(output: java.io.DataOutputStream, item: EpgProgramme) {
        writeCacheString(output, item.channelId)
        writeCacheString(output, item.title)
        writeCacheString(output, item.description)
        output.writeLong(item.startMillis)
        output.writeLong(item.endMillis)
        val names = item.channelNames.take(100)
        output.writeInt(names.size)
        names.forEach { writeCacheString(output, it) }
    }

    private class LimitedInputStream(input: java.io.InputStream, private val maxBytes: Long) : java.io.FilterInputStream(input) {
        private var total = 0L
        override fun read(): Int {
            val value = super.read()
            if (value >= 0 && ++total > maxBytes) throw java.io.IOException(
                "Файл EPG слишком большой (лимит ${maxBytes / (1024 * 1024)} МБ)"
            )
            return value
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val allowed = minOf(length.toLong(), (maxBytes - total + 1L).coerceAtLeast(1L)).toInt()
            val count = super.read(buffer, offset, allowed)
            if (count > 0) {
                total += count
                if (total > maxBytes) throw java.io.IOException(
                    "Файл EPG слишком большой (лимит ${maxBytes / (1024 * 1024)} МБ)"
                )
            }
            return count
        }
    }

    private fun channelEpgBindingKey(channel: TvChannel): String =
        "epg_channel_custom_id_${activePlaylistSlot}_${sha256Hex(channel.url).take(24)}"

    private fun legacyChannelEpgBindingKey(channel: TvChannel): String =
        "epg_channel_custom_id_${activePlaylistSlot}_${channel.url.hashCode()}"

    private fun customEpgId(channel: TvChannel): String =
        (prefs.getString(channelEpgBindingKey(channel), null)
            ?: prefs.getString(legacyChannelEpgBindingKey(channel), ""))?.trim().orEmpty()

    private fun customEpgIdForSlot(channel: TvChannel, slot: Int): String =
        (prefs.getString("epg_channel_custom_id_${slot}_${sha256Hex(channel.url).take(24)}", null)
            ?: prefs.getString("epg_channel_custom_id_${slot}_${channel.url.hashCode()}", ""))?.trim().orEmpty()

    private fun channelEpgShiftKey(channel: TvChannel): String =
        "epg_channel_shift_${activePlaylistSlot}_${sha256Hex(channel.url).take(24)}"

    private fun legacyChannelEpgShiftKey(channel: TvChannel): String =
        "epg_channel_shift_${activePlaylistSlot}_${channel.url.hashCode()}"

    private fun channelEpgShiftMillis(channel: TvChannel): Long {
        val hours = prefs.getInt(channelEpgShiftKey(channel),
            prefs.getInt(legacyChannelEpgShiftKey(channel), 0)).coerceIn(-12, 12)
        return hours * 60L * 60L * 1000L
    }

    private fun sha256Hex(value: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun findCurrentAndNext(channel: TvChannel): Pair<EpgProgramme, EpgProgramme?>? {
        val now = System.currentTimeMillis()
        val shift = channelEpgShiftMillis(channel)

        // Сначала ищем по tvg-id. Если ID в M3U и XMLTV отличаются,
        // не прекращаем поиск: пробуем сопоставить канал по display-name.
        val mappedId = customEpgId(channel).takeIf { it.isNotBlank() } ?: channel.tvgId
        val idCandidates = mappedId
            ?.takeIf { it.isNotBlank() }
            ?.let { epgById[normalizeEpgId(it)].orEmpty() }
            .orEmpty()
        val nameCandidates = epgByName[normalizeEpgName(channel.name)].orEmpty()
        // Без копий и сортировки всех передач: выбираем текущую и следующую одним проходом.
        // Порядок выбора при равных началах совпадает с прежним (сначала tvg-id, затем имя).
        var current: EpgProgramme? = null
        var currentStart = 0L
        var currentEnd = 0L
        for (list in arrayOf(idCandidates, nameCandidates)) {
            for (item in list) {
                val start = item.startMillis + shift
                val end = item.endMillis + shift
                if (now >= start && now < end && (current == null || start < currentStart)) {
                    current = item; currentStart = start; currentEnd = end
                }
            }
        }
        val found = current ?: return null
        var next: EpgProgramme? = null
        var nextStart = 0L
        var nextEnd = 0L
        for (list in arrayOf(idCandidates, nameCandidates)) {
            for (item in list) {
                val start = item.startMillis + shift
                if (start >= currentEnd && (next == null || start < nextStart)) {
                    next = item; nextStart = start; nextEnd = item.endMillis + shift
                }
            }
        }
        return found.copy(startMillis = currentStart, endMillis = currentEnd) to
            next?.copy(startMillis = nextStart, endMillis = nextEnd)
    }


    /** Строит индексы EPG за один проход без промежуточного flatMap/groupBy-списка. */
    private fun buildEpgIndexes(programmes: List<EpgProgramme>): Pair<Map<String, List<EpgProgramme>>, Map<String, List<EpgProgramme>>> {
        val byId = LinkedHashMap<String, MutableList<EpgProgramme>>()
        val byName = LinkedHashMap<String, MutableList<EpgProgramme>>()
        // В XMLTV одно и то же имя канала повторяется в каждой передаче.
        // Нормализуем каждое уникальное исходное значение только один раз.
        val normalizedIds = HashMap<String, String>()
        val normalizedNames = HashMap<String, String>()
        for (programme in programmes) {
            val id = normalizedIds.getOrPut(programme.channelId) { normalizeEpgId(programme.channelId) }
            if (id.isNotBlank()) byId.getOrPut(id) { ArrayList() }.add(programme)
            for (name in programme.channelNames) {
                val normalizedName = normalizedNames.getOrPut(name) { normalizeEpgName(name) }
                if (normalizedName.isNotBlank()) {
                    byName.getOrPut(normalizedName) { ArrayList() }.add(programme)
                }
            }
        }
        return byId to byName
    }

    /** Сохраняет готовые группы ID/названий как ссылки на позиции записей в .parsed-файле. */
    private fun writeEpgIndexCache(
        file: java.io.File,
        parsedCacheFile: java.io.File,
        programmes: List<EpgProgramme>,
        byId: Map<String, List<EpgProgramme>>,
        byName: Map<String, List<EpgProgramme>>
    ) {
        val temp = java.io.File(file.parentFile, file.name + ".tmp")
        val positions = java.util.IdentityHashMap<EpgProgramme, Int>(programmes.size)
        programmes.forEachIndexed { index, programme -> positions[programme] = index }
        try {
            java.io.DataOutputStream(java.io.BufferedOutputStream(temp.outputStream())).use { output ->
                output.writeInt(0x45504749) // EPGI
                output.writeInt(2)
                output.writeInt(programmes.size)
                // Быстрая проверка, что индекс относится именно к текущему .parsed.
                // Имя файла зависит от плейлиста и версии парсера, а метаданные
                // защищают от повторного использования индекса после пересборки кэша.
                output.writeLong(parsedCacheFile.length())
                output.writeLong(parsedCacheFile.lastModified())
                fun writeMap(map: Map<String, List<EpgProgramme>>) {
                    output.writeInt(map.size)
                    for ((key, items) in map) {
                        writeCacheString(output, key)
                        output.writeInt(items.size)
                        for (item in items) {
                            val position = positions[item] ?: throw java.io.IOException("Запись отсутствует в EPG кэше")
                            output.writeInt(position)
                        }
                    }
                }
                writeMap(byId)
                writeMap(byName)
            }
            java.io.RandomAccessFile(temp, "rw").use { it.fd.sync() }
            if (file.exists() && !file.delete()) throw java.io.IOException("Не удалось заменить индекс EPG")
            if (!temp.renameTo(file)) {
                temp.copyTo(file, overwrite = true)
                temp.delete()
            }
        } catch (error: Exception) {
            temp.delete()
            throw error
        }
    }

    /** Загружает группы из компактного индекса без повторной нормализации и группировки передач. */
    private fun readEpgIndexCache(
        file: java.io.File,
        parsedCacheFile: java.io.File,
        programmes: List<EpgProgramme>
    ): Pair<Map<String, List<EpgProgramme>>, Map<String, List<EpgProgramme>>> {
        if (!file.exists() || file.length() < 32L) throw java.io.IOException("Индекс EPG отсутствует")
        java.io.DataInputStream(java.io.BufferedInputStream(file.inputStream(), 64 * 1024)).use { input ->
            if (input.readInt() != 0x45504749 || input.readInt() != 2) throw java.io.IOException("Неизвестный формат индекса EPG")
            if (input.readInt() != programmes.size) throw java.io.IOException("Индекс EPG не соответствует кэшу передач")
            if (input.readLong() != parsedCacheFile.length() || input.readLong() != parsedCacheFile.lastModified()) {
                throw java.io.IOException("Индекс EPG относится к другой версии кэша передач")
            }
            var totalReferences = 0L
            fun readMap(): Map<String, List<EpgProgramme>> {
                val groupCount = input.readInt()
                if (groupCount !in 0..100000) throw java.io.IOException("Некорректное число групп EPG")
                val result = LinkedHashMap<String, List<EpgProgramme>>(groupCount)
                repeat(groupCount) {
                    val key = readCacheString(input)
                    val itemCount = input.readInt()
                    if (key.isBlank() || itemCount !in 1..1_000_000 || itemCount.toLong() * 4L > file.length()) throw java.io.IOException("Повреждена группа индекса EPG")
                    totalReferences += itemCount.toLong()
                    if (totalReferences > 5_000_000L) throw java.io.IOException("Слишком большой индекс EPG")
                    val items = ArrayList<EpgProgramme>(itemCount)
                    repeat(itemCount) {
                        val position = input.readInt()
                        if (position !in programmes.indices) throw java.io.IOException("Некорректная ссылка в индексе EPG")
                        items.add(programmes[position])
                    }
                    if (result.put(key, items) != null) throw java.io.IOException("Повтор ключа в индексе EPG")
                }
                return result
            }
            val byId = readMap()
            val byName = readMap()
            if (input.read() != -1) throw java.io.IOException("Лишние данные в индексе EPG")
            return byId to byName
        }
    }

    private fun normalizeEpgId(value: String): String = value.trim().lowercase(Locale.ROOT)

    /**
     * Нормализация названий XMLTV/M3U. Для вариантов ТВЦ учитываем реальные
     * написания провайдеров: «ТВЦ +2» == «ТВ Центр (+2)»,
     * «ТВЦ HD orig» == «ТВ ЦЕНТР - Москва». Сдвиги +2/+4 не смешиваются.
     */
    private fun normalizeEpgName(value: String): String {
        val raw = buildString(value.length) {
            for (char in value.lowercase(Locale.ROOT)) {
                if (char.isLetterOrDigit()) append(char)
            }
        }
        val suffix = when {
            raw.startsWith("твцентр") -> raw.removePrefix("твцентр")
            raw.startsWith("твц") -> raw.removePrefix("твц")
            else -> return raw
        }
        // Сохраняем номер временного сдвига, чтобы +2 и +4 не смешивались.
        val offset = Regex("^(\\d+)").find(suffix)?.groupValues?.get(1)
        if (offset != null) return "твц$offset"
        // HD остаётся отдельной разновидностью; «orig» и «Москва» — служебные подписи.
        val cleaned = suffix.removeSuffix("original").removeSuffix("orig")
        if (cleaned.isEmpty() || cleaned == "москва" || cleaned == "moscow" ||
            cleaned == "московский") return "твц"
        if (cleaned.startsWith("москва") || cleaned.startsWith("moscow")) return "твц"
        return "твц$cleaned"
    }

    private fun rebuildChannelIndex() {
        val favorites = favoriteUrls()
        val favoritePosition = HashMap<String, Int>()
        favoriteEntries().forEachIndexed { i, entry -> favoritePosition.putIfAbsent(entry.channel.url, i) }
        channelIndicesByGroup = groups.associateWith { category ->
            val indices = channels.indices.filter { index ->
                val channel = channels[index]
                if (category == "Избранное") channel.url in favorites else channel.group == category
            }
            if (category == "Избранное") indices.sortedBy { favoritePosition[channels[it].url] ?: Int.MAX_VALUE } else indices
        }
    }

    private fun changeChannelInGroup(direction: Int) {
        if (channels.isEmpty()) return
        val category = groups.getOrNull(groupIndex) ?: return
        val indices = channelIndicesByGroup[category].orEmpty()
        if (indices.isEmpty()) return
        val position = indices.indexOf(selectedChannel).let { if (it < 0) 0 else it }
        val nextPosition = (position + direction).coerceIn(0, indices.lastIndex)
        playChannel(indices[nextPosition])
    }

    private fun changeGroup(direction: Int) {
        if (groups.isEmpty()) return
        val urlBefore = channels.getOrNull(selectedChannel)?.url
        groupIndex = (groupIndex + direction).coerceIn(0, groups.lastIndex)
        selectFirstChannelInGroup()
        val urlAfter = channels.getOrNull(selectedChannel)?.url
        if (urlBefore != null && urlBefore != urlAfter) previousChannelUrl = urlBefore
        playChannel(selectedChannel)
    }

    private fun showBrowser() {
        if (channels.isEmpty() || browserVisible) return
        browserVisible = true
        statusHandler.removeCallbacks(hideStatusRunnable)
        playbackBar.visibility = View.GONE
        browser = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(20), dp(16), dp(20), dp(16))
            setBackgroundColor(0xF00B0E14.toInt())
        }

        channelList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        channelScroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = true
            addView(channelList)
        }
        programmeDetails = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP
            setPadding(dp(28), dp(18), dp(18), dp(12))
            setBackgroundColor(0xFF111925.toInt())
        }
        // Список каналов занимает примерно половину прежней ширины,
        // освободившееся место отдаём описаниям текущей и следующей передач.
        browser.addView(channelScroll, LinearLayout.LayoutParams(0, -1, 0.24f).apply {
            rightMargin = dp(12)
        })
        val programmeScroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = true
            addView(programmeDetails)
        }
        browser.addView(programmeScroll, LinearLayout.LayoutParams(0, -1, 0.76f))
        root.addView(browser, FrameLayout.LayoutParams(-1, -1))
        applyInterfaceOpacity()
        refreshChannels()
        refreshProgrammeDetails()
    }

    // Строки текущего списка каналов: при движении вверх/вниз перекрашиваем только две строки,
    // а не пересоздаём весь список (на слабых приставках это задерживало кнопку «назад»).
    private val channelRows = HashMap<Int, Button>()

    private fun styleChannelRow(row: Button, index: Int) {
        val isSelected = index == selectedChannel
        val isDead = channels[index].url in deadUrls
        row.text = (if (isSelected) "▶  " else "   ") + (if (isDead) "✕ " else "") + channels[index].name
        row.apply {
            isAllCaps = false
            textSize = 17f
            minHeight = dp(62)
            gravity = android.view.Gravity.CENTER_VERTICAL
            if (isSelected) {
                setTextColor(0xFFFFFFFF.toInt())
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                backgroundTintList = null
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(uiPanelColor(currentPalette()[0]))
                    setCornerRadius(dp(9).toFloat())
                    setStroke(dp(3), currentPalette()[1])
                }
                elevation = dp(4).toFloat()
            } else {
                setTextColor(if (isDead) 0xFF7F8A99.toInt() else 0xFFE0E7F0.toInt())
                setTypeface(typeface, android.graphics.Typeface.NORMAL)
                // Возвращаем штатный фон кнопки, сохранённый при создании строки.
                (tag as? android.graphics.drawable.Drawable)?.let { background = it }
                setBackgroundTintList(android.content.res.ColorStateList.valueOf(uiPanelColor(currentPalette()[2])))
                elevation = 0f
            }
            // Padding задаём после смены фона: setBackground может его сбросить.
            setPadding(dp(18), dp(8), dp(14), dp(8))
        }
    }

    private fun scrollToChannelRow(row: View) {
        channelList.post {
            val target = (row.top - channelScroll.height / 2 + row.height / 2).coerceAtLeast(0)
            channelScroll.smoothScrollTo(0, target)
        }
    }

    private fun moveChannelSelection(newIndex: Int) {
        val oldIndex = selectedChannel
        if (newIndex == oldIndex) return
        val oldRow = channelRows[oldIndex]
        val newRow = channelRows[newIndex]
        selectedChannel = newIndex
        if (oldRow == null || newRow == null) {
            refreshChannels()
        } else {
            styleChannelRow(oldRow, oldIndex)
            styleChannelRow(newRow, newIndex)
            scrollToChannelRow(newRow)
        }
        refreshProgrammeDetails()
    }

    private fun refreshChannels() {
        if (!browserVisible) return
        channelList.removeAllViews()
        channelRows.clear()
        channelList.addView(label("${groups.getOrNull(groupIndex) ?: "КАНАЛЫ"}  •  КАНАЛЫ", 20f))
        val indices = channelIndicesByGroup[groups[groupIndex]].orEmpty()
        var selectedRow: View? = null
        indices.forEach { index ->
            val row = button("") {
                selectedChannel = index
                refreshChannels()
                refreshProgrammeDetails()
            }
            row.tag = row.background
            styleChannelRow(row, index)
            channelRows[index] = row
            channelList.addView(row)
            if (index == selectedChannel) selectedRow = row
        }
        selectedRow?.let { scrollToChannelRow(it) }
    }

    private fun refreshProgrammeDetails() {
        if (!browserVisible || !::programmeDetails.isInitialized) return
        programmeDetails.removeAllViews()
        val channel = channels.getOrNull(selectedChannel) ?: return
        programmeDetails.addView(label("ТЕЛЕПРОГРАММА", 16f))
        programmeDetails.addView(statusText(channel.name, 27f).apply {
            setPadding(0, dp(10), 0, dp(14))
        })
        val pair = findCurrentAndNext(channel)
        if (epgLoading) {
            programmeDetails.addView(statusText(epgProgressText.ifBlank { "Загрузка телепрограммы…" }, 20f))
            val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progress = epgProgress.coerceIn(0, 100)
                isIndeterminate = epgProgress <= 0
            }
            programmeDetails.addView(progress, LinearLayout.LayoutParams(-1, dp(10)).apply { topMargin = dp(12) })
        } else if (pair != null) {
            val current = pair.first
            programmeDetails.addView(label("СЕЙЧАС  ${current.timeRange()}", 16f))
            programmeDetails.addView(statusText(current.title, 24f).apply {
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(0, dp(6), 0, dp(10))
            })
            if (current.description.isNotBlank()) {
                programmeDetails.addView(statusText(current.description, 16f).apply {
                    setTextColor(0xFFD0D5DE.toInt())
                    setPadding(0, 0, 0, dp(12))
                })
            }
            pair.second?.let { next ->
                programmeDetails.addView(label("ДАЛЕЕ  ${next.timeRange()}", 16f))
                programmeDetails.addView(statusText(next.title, 20f).apply {
                    setPadding(0, dp(6), 0, dp(8))
                })
                if (next.description.isNotBlank()) programmeDetails.addView(statusText(next.description, 15f).apply {
                    setTextColor(0xFFB8C0CC.toInt())
                })
            }
        } else {
            programmeDetails.addView(statusText("Для этого канала сейчас нет данных телепрограммы.", 20f).apply {
                setTextColor(0xFFB8C0CC.toInt())
            })
        }
    }

    private fun closeBrowser() {
        if (browserVisible) root.removeView(browser)
        browserVisible = false
        updatePlaybackBar()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            // Сколько нажатие ждало в очереди главного потока до обработки.
            val keyLagMs = android.os.SystemClock.uptimeMillis() - event.eventTime
            if (keyLagMs >= 200L) {
                logEvent("ЗАДЕРЖКА КЛАВИШИ: ${KeyEvent.keyCodeToString(event.keyCode)}; ожидание=${keyLagMs} мс; браузер=${browserVisible}; EPG загружается=${epgLoading}")
            }
        }
        val rawKey = event.keyCode
        // Диагностика: какие клавиши реально приходят. Устройство «нет (виртуальное/CEC)» обычно значит HDMI-CEC.
        if (loggingEnabled && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && shouldLogKey(rawKey)) {
            val device = event.device
            logEvent("КЛАВИША: ${KeyEvent.keyCodeToString(rawKey)}; устройство=${device?.name ?: "нет (виртуальное/CEC)"}; " +
                "id=${event.deviceId}; источник=0x${Integer.toHexString(event.source)}; обработка=${keyHandlingNote(rawKey)}")
        }
        // Номер канала цифрами: число в текущей категории совпадает с «Канал N из M» в статус-баре.
        val digit = digitOfKey(rawKey)
        if (digit >= 0 && numberEntryAllowed()) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) onChannelDigit(digit)
            return true
        }
        if (numberBuffer.isNotEmpty()) {
            if (rawKey == KeyEvent.KEYCODE_DPAD_CENTER || rawKey == KeyEvent.KEYCODE_ENTER) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) commitChannelNumber()
                return true
            }
            if (rawKey == KeyEvent.KEYCODE_BACK || rawKey == KeyEvent.KEYCODE_ESCAPE) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) cancelChannelNumber()
                return true
            }
        }
        if (numberEntryAllowed()) {
            when (rawKey) {
                // На многих Bluetooth-пультах CH+ / CH− передаются как PageUp / PageDown.
                KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) changeChannelInGroup(channelKeyStep(1))
                    return true
                }
                KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) changeChannelInGroup(channelKeyStep(-1))
                    return true
                }
                KeyEvent.KEYCODE_LAST_CHANNEL -> {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) goToPreviousChannel()
                    return true
                }
            }
        }
        // На некоторых прошивках Android TV возврата volume key в super недостаточно.
        // Напрямую изменяем системную громкость STREAM_MUSIC, как это делают видеоплееры,
        // и показываем штатный индикатор громкости Android.
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
            event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                val direction = if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                    AudioManager.ADJUST_RAISE
                } else {
                    AudioManager.ADJUST_LOWER
                }
                runCatching {
                    val audioManager = getSystemService(android.content.Context.AUDIO_SERVICE) as AudioManager
                    val before = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                    audioManager.adjustStreamVolume(
                        AudioManager.STREAM_MUSIC,
                        direction,
                        AudioManager.FLAG_SHOW_UI
                    )
                    val after = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                    logEvent("СИСТЕМНАЯ ГРОМКОСТЬ: $before -> $after / ${audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}")
                }.onFailure {
                    logEvent("ОШИБКА РЕГУЛИРОВКИ ГРОМКОСТИ: ${it.javaClass.simpleName}: ${it.message}")
                }
            }
            return true
        }
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER) {
            if (!browserVisible && channels.isNotEmpty() && optionsWrapper == null) {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    if (event.repeatCount == 0) { okLongPressTriggered = false; statusHandler.postDelayed(longOkRunnable, 3000L) }
                    return true
                }
                if (event.action == KeyEvent.ACTION_UP) {
                    statusHandler.removeCallbacks(longOkRunnable)
                    if (okLongPressTriggered) { okLongPressTriggered = false; return true }
                    if (!prefs.getBoolean("back_opens_browser", true)) {
                        updatePlaybackBar()
                        showPlaybackBarForConfiguredDuration()
                    }
                    return true
                }
            }
        }
        if (event.action == KeyEvent.ACTION_DOWN) {
            val keyCode = event.keyCode
            // На экране первоначальной настройки явно переводим фокус между полем URL и кнопками.
            if (optionsWrapper != null) {
                // Отдельная навигация D-pad для экрана настроек плейлиста.
                // Фокус последовательно проходит категории, интервал обновления и кнопку запуска.
                if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN || keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                    val current = currentFocus
                    val direction = if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) View.FOCUS_DOWN else View.FOCUS_UP
                    val next = current?.focusSearch(direction)
                    if (next != null && optionsWrapper?.let { next === it || isDescendantOf(next, it) } == true) {
                        next.requestFocus()
                        next.post {
                            val rect = android.graphics.Rect(0, 0, next.width, next.height)
                            next.requestRectangleOnScreen(rect, true)
                        }
                    } else if (current == null) {
                        optionsWrapper?.requestFocus()
                    }
                    return true
                }
                // Влево/вправо и OK передаём самим элементам (галочкам и Spinner).
                if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ||
                    keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                    return super.dispatchKeyEvent(event)
                }
            }
            if (setupWrapper != null) {
                // На экране настройки вручную обрабатываем только стрелки.
                // OK/ENTER обязательно передаём активному EditText/Button,
                // иначе кнопка загрузки получает фокус, но не нажимается.
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        setupFocusIndex = (setupFocusIndex + 1).coerceAtMost(3)
                        when (setupFocusIndex) {
                            0 -> urlInput.requestFocus()
                            1 -> epgInput.requestFocus()
                            2 -> setupLoadButton?.requestFocus()
                            3 -> setupFileButton?.requestFocus()
                        }
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        setupFocusIndex = (setupFocusIndex - 1).coerceAtLeast(0)
                        when (setupFocusIndex) {
                            0 -> urlInput.requestFocus()
                            1 -> epgInput.requestFocus()
                            2 -> setupLoadButton?.requestFocus()
                            3 -> setupFileButton?.requestFocus()
                        }
                        return true
                    }
                    else -> return super.dispatchKeyEvent(event)
                }
            }
            if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE ||
                keyCode == KeyEvent.KEYCODE_BUTTON_B) {
                // Автоповтор удерживаемой кнопки не должен многократно открывать/закрывать список.
                if (channels.isNotEmpty() && event.repeatCount > 0) return true
                if (channels.isNotEmpty()) {
                    if (browserVisible) {
                        closeBrowser()
                        return true
                    }
                    if (prefs.getBoolean("back_opens_browser", true)) {
                        showBrowser()
                        return true
                    } else {
                        // При выключенной опции BACK показывает статус-бар
                        // на выбранное в настройках время (3, 5 или 7 секунд).
                        updatePlaybackBar()
                        showPlaybackBarForConfiguredDuration()
                        return true
                    }
                }
                return super.dispatchKeyEvent(event)
            }
            if (browserVisible) {
                val currentGroupName = groups[groupIndex]
                val visible = channelIndicesByGroup[currentGroupName].orEmpty()
                if (visible.isNotEmpty()) {
                    val position = visible.indexOf(selectedChannel).coerceAtLeast(0)
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_UP -> {
                            moveChannelSelection(visible[(position - 1).coerceAtLeast(0)]); return true
                        }
                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            moveChannelSelection(visible[(position + 1).coerceAtMost(visible.lastIndex)]); return true
                        }
                        KeyEvent.KEYCODE_DPAD_LEFT -> {
                            groupIndex = (groupIndex - 1).coerceAtLeast(0)
                            selectFirstChannelInGroup(); refreshChannels(); refreshProgrammeDetails(); return true
                        }
                        KeyEvent.KEYCODE_DPAD_RIGHT -> {
                            groupIndex = (groupIndex + 1).coerceAtMost(groups.lastIndex)
                            selectFirstChannelInGroup(); refreshChannels(); refreshProgrammeDetails(); return true
                        }
                        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                            playChannel(selectedChannel); return true
                        }
                    }
                }
            } else {
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> { changeChannelInGroup(-1); return true }
                    KeyEvent.KEYCODE_DPAD_DOWN -> { changeChannelInGroup(1); return true }
                    KeyEvent.KEYCODE_DPAD_LEFT -> { changeGroup(-1); return true }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> { changeGroup(1); return true }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    /** Усиление звука текущего канала: общее значение плюс добавка канала. */
    /** Возвращает true, если процессор усиления включился или выключился (тогда нужен перезапуск потока). */
    private fun applyAudioGain(): Boolean =
        gainProcessor.setGainDb(AudioGainSettings.effective(prefs, channels.getOrNull(selectedChannel)?.url))

    /** CH+ переключает на следующий канал; в настройках направление можно инвертировать. */
    private fun channelKeyStep(step: Int): Int = if (prefs.getBoolean("invert_channel_keys", false)) -step else step

    private fun digitOfKey(keyCode: Int): Int = when (keyCode) {
        in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> keyCode - KeyEvent.KEYCODE_0
        in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> keyCode - KeyEvent.KEYCODE_NUMPAD_0
        else -> -1
    }

    /** Цифры и CH± обрабатываются только при просмотре: не в списке каналов и не на экранах настройки. */
    private fun numberEntryAllowed(): Boolean =
        channels.isNotEmpty() && !browserVisible && setupWrapper == null && optionsWrapper == null

    /** Частые навигационные клавиши в журнал не пишем, чтобы не засорять его. */
    private fun shouldLogKey(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT,
        KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
        KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_BUTTON_B,
        KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN -> false
        else -> true
    }

    private fun keyHandlingNote(keyCode: Int): String = when {
        digitOfKey(keyCode) >= 0 -> "ввод номера канала"
        keyCode == KeyEvent.KEYCODE_CHANNEL_UP || keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN ||
            keyCode == KeyEvent.KEYCODE_PAGE_UP || keyCode == KeyEvent.KEYCODE_PAGE_DOWN -> "переключение канала (CH+/CH−)"
        keyCode == KeyEvent.KEYCODE_LAST_CHANNEL -> "предыдущий канал"
        else -> "действие не назначено"
    }

    private fun showNumberOverlay(text: String) {
        val existing = numberOverlay
        val overlay: TextView = if (existing != null && existing.parent === root) existing else {
            TextView(this).apply {
                textSize = 32f
                setTextColor(0xFFFFFFFF.toInt())
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(dp(22), dp(12), dp(22), dp(12))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(0xCC000000.toInt())
                    cornerRadius = dp(10).toFloat()
                }
            }.also { view ->
                root.addView(view, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply {
                    topMargin = dp(36)
                    rightMargin = dp(48)
                })
                numberOverlay = view
            }
        }
        overlay.text = text
        overlay.visibility = View.VISIBLE
        overlay.bringToFront()
    }

    private fun hideNumberOverlay() {
        numberOverlay?.visibility = View.GONE
    }

    private fun onChannelDigit(digit: Int) {
        val category = groups.getOrNull(groupIndex) ?: return
        val indices = channelIndicesByGroup[category].orEmpty()
        if (indices.isEmpty()) return
        val maxDigits = indices.size.toString().length.coerceIn(1, 4)
        numberBuffer.append(digit)
        val typed = numberBuffer.toString()
        val number = typed.toIntOrNull() ?: 0
        val preview = when {
            number == 0 -> "предыдущий канал"
            number in 1..indices.size -> channels[indices[number - 1]].name
            else -> "нет такого канала"
        }
        showNumberOverlay("$typed  ·  $preview")
        statusHandler.removeCallbacks(commitNumberRunnable)
        // Число нужной длины переключается сразу, иначе ждём следующую цифру 2 секунды или нажатия OK.
        if (typed.length >= maxDigits) commitChannelNumber() else statusHandler.postDelayed(commitNumberRunnable, 2000L)
    }

    private fun commitChannelNumber() {
        statusHandler.removeCallbacks(commitNumberRunnable)
        val typed = numberBuffer.toString()
        numberBuffer.setLength(0)
        hideNumberOverlay()
        val number = typed.toIntOrNull() ?: return
        if (number == 0) { goToPreviousChannel(); return }
        val category = groups.getOrNull(groupIndex) ?: return
        val target = channelIndicesByGroup[category].orEmpty().getOrNull(number - 1)
        if (target == null) {
            toast("Нет канала $number в категории «$category»")
            return
        }
        logEvent("Переключение по номеру: $number; категория=$category; канал=${channels[target].name}")
        playChannel(target)
    }

    private fun cancelChannelNumber() {
        statusHandler.removeCallbacks(commitNumberRunnable)
        numberBuffer.setLength(0)
        hideNumberOverlay()
    }

    private fun goToPreviousChannel() {
        val url = previousChannelUrl
        val index = if (url == null) -1 else channels.indexOfFirst { it.url == url }
        if (index < 0) {
            toast("Предыдущего канала пока нет")
            return
        }
        logEvent("Предыдущий канал: ${channels[index].name}")
        playChannel(index)
    }

    private fun statusAtTop() = prefs.getBoolean("status_top", false)
    private fun statusSizeScale() = when (prefs.getString("status_size", "large")) { "medium" -> 0.8f; "small" -> 0.5f; else -> 1f }
    private fun statusAlpha() = prefs.getInt("status_alpha", 85).coerceIn(20, 100)
    private fun statusBackgroundColor(): Int {
        // Независимый цвет статус-бара: не зависит от общей палитры интерфейса.
        val base = statusBarColors[prefs.getInt("status_bar_color", 0).mod(statusBarColors.size)]
        val alpha = (statusAlpha() * 255f / 100f).toInt().coerceIn(0, 255)
        return (alpha shl 24) or (base and 0x00FFFFFF)
    }
    private fun statusGravity() = if (statusAtTop()) Gravity.TOP else Gravity.BOTTOM
    private fun uiPanelColor(color: Int): Int {
        val factor = 1f - prefs.getInt("ui_transparency", 55).coerceIn(0, 80) / 100f
        val alpha = (android.graphics.Color.alpha(color) * factor).toInt().coerceIn(0, 255)
        return (color and 0x00FFFFFF) or (alpha shl 24)
    }

    private fun applyInterfaceOpacity() {
        // Эти параметры относятся к экранному меню каналов, открываемому BACK,
        // и не должны менять системный статус-бар или окно воспроизведения.
        if (::browser.isInitialized) {
            browser.background = android.graphics.drawable.ColorDrawable(uiPanelColor(0xF00B0E14.toInt()))
        }
        if (::channelList.isInitialized) {
            channelList.setBackgroundColor(uiPanelColor(currentPalette()[2]))
        }
        if (::programmeDetails.isInitialized) {
            programmeDetails.setBackgroundColor(uiPanelColor(0xFF111925.toInt()))
        }
        if (browserVisible) {
            if (::channelList.isInitialized) refreshChannels()
            if (::programmeDetails.isInitialized) refreshProgrammeDetails()
        }
    }

    /** Устарел ли сохранённый XMLTV этого адреса (кэш есть, но старше общего интервала). */
    private fun isEpgStale(url: String): Boolean {
        if (!epgCacheFile(url).let { it.exists() && it.length() > 0L }) return false
        val updated = prefs.getLong(epgUpdatedAtKey(url), 0L)
        if (updated <= 0L) return false
        return System.currentTimeMillis() - updated >= epgIntervalHours() * 3_600_000L
    }

    // Раз в 30 минут проверяем срок EPG активного плейлиста и обновляем его, когда интервал истёк.
    private val epgStaleCheckRunnable = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            val nowWall = System.currentTimeMillis()
            if (lastEpgCheckWall > 0L) {
                val gapMinutes = (nowWall - lastEpgCheckWall) / 60_000L
                if (gapMinutes >= 45L) logEvent("ПАУЗА: с прошлой плановой проверки прошло $gapMinutes мин (ожидалось около 30) — устройство спало или процесс был заморожен")
            }
            lastEpgCheckWall = nowWall
            val url = prefs.getString("epg_url", "")?.trim().orEmpty()
            if (url.startsWith("http", ignoreCase = true) && channels.isNotEmpty() &&
                !epgLoading && !epgRequestInProgress && !epgBatchInProgress && isEpgStale(url)) {
                logEvent("EPG: интервал ${epgIntervalHours()} ч истёк; плановое обновление активного плейлиста")
                loadEpgIfConfigured(force = false)
            }
            statusHandler.postDelayed(this, 30L * 60L * 1000L)
        }
    }

    /** Состояние EPG всех трёх плейлистов: когда обновлён и когда наступит срок. */
    private fun showEpgSlotStatus() {
        val intervalHours = epgIntervalHours()
        val intervalMs = intervalHours * 3_600_000L
        val now = System.currentTimeMillis()
        val formatter = java.text.SimpleDateFormat("dd.MM HH:mm", Locale.getDefault())
        val message = buildString {
            append("Общий интервал: каждые $intervalHours ч\n")
            append("Активный плейлист проверяется при запуске, при смене плейлиста и раз в 30 минут. ")
            append("Неактивные обновляются при переключении на них или кнопкой принудительного обновления.\n\n")
            for (slot in 1..3) {
                val saved = prefs.getString("playlist_${slot}_epg", null)?.takeIf { it.isNotBlank() }
                val url = (saved ?: if (slot == activePlaylistSlot) prefs.getString("epg_url", "") else "").orEmpty().trim()
                append("Плейлист $slot${if (slot == activePlaylistSlot) " (активный)" else ""}\n")
                if (url.isBlank()) { append("  адрес EPG не задан\n\n"); continue }
                val file = epgCacheFile(url)
                val updated = prefs.getLong(epgUpdatedAtKey(url), 0L)
                if (!file.exists() || file.length() == 0L || updated <= 0L) {
                    append("  сохранённой копии нет — загрузится при открытии плейлиста\n\n")
                    continue
                }
                val ageHours = (now - updated) / 3_600_000L
                append("  обновлён: ${formatter.format(java.util.Date(updated))} ($ageHours ч назад), ${file.length() / (1024 * 1024)} МБ\n")
                val due = updated + intervalMs
                if (prefs.getInt(epgParserRevisionKey(url), 0) != 10) {
                    append("  будет обновлён после смены версии разбора EPG\n\n")
                } else if (now >= due) {
                    append("  срок истёк — обновится при ближайшей проверке\n\n")
                } else {
                    append("  следующее обновление не раньше ${formatter.format(java.util.Date(due))}\n\n")
                }
            }
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Состояние EPG по плейлистам")
            .setMessage(message.trim())
            .setPositiveButton("Закрыть", null)
            .show()
    }

    /** Единый интервал проверки/обновления EPG для всех трёх плейлистов. */
    private fun epgIntervalHours(): Int {
        val legacyValue = prefs.getInt("playlist_${activePlaylistSlot}_epg_interval_hours", 24)
        return prefs.getInt("epg_refresh_interval_hours", legacyValue).coerceIn(24, 72)
    }
    private fun currentPalette(): IntArray =
        palettes[prefs.getInt("channel_palette", 0).mod(palettes.size)]

    private fun paletteName(index: Int): String = when (index.mod(palettes.size)) {
        0 -> "Чёрно-белая"
        1 -> "Океан"
        2 -> "Изумруд"
        3 -> "Аметист"
        4 -> "Янтарь"
        else -> "Рубин"
    }

    private data class FavoriteEntry(val slot: Int, val channel: TvChannel) {
        val key: String get() = "$slot\u001F${channel.url}"
    }

    private fun favoriteKey() = "favorites_all"
    private fun favoriteOrderKey() = "favorite_order_all"
    private fun favoriteIdentity(slot: Int, url: String) = "$slot\u001F$url"

    /**
     * Мигрирует старые раздельные отметки в единое избранное. Слот остаётся частью
     * идентификатора: одинаковый URL в двух плейлистах можно различать и подписывать.
     */
    private fun ensureGlobalFavoritesMigrated() {
        if (prefs.contains(favoriteKey())) return
        val migrated = LinkedHashSet<String>()
        val oldBySlot = (1..3).associateWith { slot ->
            (prefs.getStringSet("favorites_$slot", emptySet()) ?: emptySet()).toSet()
        }
        oldBySlot.forEach { (slot, urls) -> urls.forEach { migrated.add(favoriteIdentity(slot, it)) } }
        // Поддержка старого формата до появления трёх плейлистов.
        (prefs.getStringSet("favorites", emptySet()) ?: emptySet()).forEach {
            migrated.add(favoriteIdentity(1, it))
        }

        val ordered = mutableListOf<String>()
        fun readOrder(key: String): List<String> = runCatching {
            val json = JSONArray(prefs.getString(key, "[]") ?: "[]")
            (0 until json.length()).mapNotNull { json.optString(it).takeIf(String::isNotBlank) }
        }.getOrDefault(emptyList())
        // Сначала учитываем порядок, который был у каждого старого списка.
        (1..3).forEach { slot ->
            readOrder("favorite_order_$slot").forEach { url ->
                val id = favoriteIdentity(slot, url)
                if (id in migrated && id !in ordered) ordered.add(id)
            }
        }
        // Старый общий порядок содержал только URL — сопоставляем его со всеми слотами.
        readOrder("favorite_order_all").forEach { url ->
            (1..3).forEach { slot ->
                val id = favoriteIdentity(slot, url)
                if (id in migrated && id !in ordered) ordered.add(id)
            }
        }
        migrated.forEach { if (it !in ordered) ordered.add(it) }
        val json = JSONArray().apply { ordered.forEach { put(it) } }
        prefs.edit().putStringSet(favoriteKey(), migrated).putString(favoriteOrderKey(), json.toString()).apply()
    }

    private fun favoriteIds(): MutableSet<String> {
        ensureGlobalFavoritesMigrated()
        return (prefs.getStringSet(favoriteKey(), emptySet()) ?: emptySet()).toMutableSet()
    }

    private fun favoriteUrlsOf(slot: Int): MutableSet<String> = favoriteIds()
        .filter { it.startsWith("$slot\u001F") }
        .map { it.substringAfter('\u001F') }
        .toMutableSet()

    /** URL всех каналов общего избранного из плейлистов 1–3. */
    private fun favoriteUrls(): MutableSet<String> = favoriteIds()
        .mapNotNull { it.substringAfter('\u001F', "").takeIf(String::isNotBlank) }
        .toMutableSet()

    /** User-Agent и Referer, заданные для плейлиста в его настройках (необязательные). */
    private fun slotDefaultHeaders(slot: Int): Map<String, String> {
        val headers = LinkedHashMap<String, String>()
        prefs.getString("playlist_${slot}_user_agent", "")?.trim()?.takeIf { it.isNotEmpty() }?.let { headers["User-Agent"] = it }
        prefs.getString("playlist_${slot}_referer", "")?.trim()?.takeIf { it.isNotEmpty() }?.let { headers["Referer"] = it }
        return headers
    }

    /** Разбор плейлиста слота: заголовки плейлиста подставляются каналам, у которых свои заголовки приоритетнее. */
    private fun parsePlaylistForSlot(text: String, slot: Int): List<TvChannel> {
        val parsed = M3uParser.parse(text)
        val defaults = slotDefaultHeaders(slot)
        if (defaults.isEmpty()) return parsed
        return parsed.map { it.copy(headers = defaults + it.headers) }
    }

    /** Отдельный кэш M3U для каждого слота; старый общий файл переносится в активный слот один раз. */
    private fun playlistCacheFile(slot: Int = activePlaylistSlot): java.io.File {
        val file = java.io.File(filesDir, "playlist_cache_$slot.m3u")
        if (!file.exists()) {
            val legacy = java.io.File(filesDir, "playlist_cache.m3u")
            if (legacy.exists() && legacy.length() > 0L && slot == prefs.getInt("active_playlist_slot", 1).coerceIn(1, 3)) {
                runCatching { legacy.copyTo(file, overwrite = true) }
            }
        }
        return file
    }

    /** Каналы указанного слота: активный берётся из памяти, второй читается из своего кэша. */
    private fun channelsOfSlot(slot: Int): List<TvChannel> {
        if (slot == activePlaylistSlot && allPlaylistChannels.isNotEmpty()) return allPlaylistChannels
        val file = playlistCacheFile(slot)
        if (!file.exists() || file.length() == 0L) return emptyList()
        val memo = slotChannelMemo[slot]
        if (memo != null && memo.first == file.lastModified() && memo.second == file.length()) return memo.third
        val parsed = runCatching { parsePlaylistForSlot(file.readText(), slot) }.getOrDefault(emptyList())
        slotChannelMemo[slot] = Triple(file.lastModified(), file.length(), parsed)
        return parsed
    }

    /** Скрытые категории хранятся отдельно для каждого плейлиста. */
    private fun hiddenGroupsOfSlot(slot: Int): Set<String> =
        prefs.getStringSet(
            "hidden_groups_$slot",
            if (slot == 1) prefs.getStringSet("hidden_groups", emptySet()) else emptySet()
        ) ?: emptySet()

    /** Каналы только из отображаемых категорий конкретного плейлиста. */
    private fun visibleChannelsOfSlot(slot: Int): List<TvChannel> {
        val hidden = hiddenGroupsOfSlot(slot)
        return channelsOfSlot(slot).filter { it.group !in hidden }
    }

    private fun savedFavoriteOrder(): List<String> {
        ensureGlobalFavoritesMigrated()
        return runCatching {
            val json = JSONArray(prefs.getString(favoriteOrderKey(), "[]") ?: "[]")
            (0 until json.length()).mapNotNull { json.optString(it).takeIf(String::isNotBlank) }
        }.getOrDefault(emptyList())
    }

    private fun saveFavoriteIds(ids: Collection<String>) {
        val unique = ids.distinct()
        val json = JSONArray().apply { unique.forEach { put(it) } }
        prefs.edit().putStringSet(favoriteKey(), unique.toSet())
            .putString(favoriteOrderKey(), json.toString()).apply()
    }

    private fun saveFavoriteOrder(order: Collection<String>) {
        val currentIds = favoriteIds()
        val ordered = order.filter { it in currentIds }.distinct().toMutableList()
        savedFavoriteOrder().forEach { if (it in currentIds && it !in ordered) ordered.add(it) }
        currentIds.forEach { if (it !in ordered) ordered.add(it) }
        val json = JSONArray().apply { ordered.forEach { put(it) } }
        prefs.edit().putString(favoriteOrderKey(), json.toString()).apply()
    }

    private fun favoriteEntries(): List<FavoriteEntry> {
        val ids = favoriteIds()
        if (ids.isEmpty()) return emptyList()
        val byId = LinkedHashMap<String, FavoriteEntry>()
        (1..3).forEach { slot ->
            channelsOfSlot(slot).forEach { channel ->
                val id = favoriteIdentity(slot, channel.url)
                if (id in ids) byId.putIfAbsent(id, FavoriteEntry(slot, channel))
            }
        }
        val order = savedFavoriteOrder()
        val position = order.withIndex().associate { it.value to it.index }
        return byId.values.sortedBy { position[it.key] ?: Int.MAX_VALUE }
    }

    /** Все избранные каналы из трёх плейлистов в едином сохранённом порядке. */
    private fun favoriteChannels(): List<TvChannel> {
        val ids = favoriteIds()
        if (ids.isEmpty()) return emptyList()
        val byUrl = LinkedHashMap<String, TvChannel>()
        (1..3).forEach { slot ->
            channelsOfSlot(slot).forEach { channel ->
                val id = favoriteIdentity(slot, channel.url)
                if (id in ids && channel.url !in byUrl) {
                    byUrl[channel.url] = if (slot == activePlaylistSlot) channel
                    else channel.copy(group = "Избранное")
                }
            }
        }
        val position = HashMap<String, Int>()
        favoriteEntries().forEachIndexed { index, entry -> position.putIfAbsent(entry.channel.url, index) }
        return byUrl.values.sortedBy { position[it.url] ?: Int.MAX_VALUE }
    }

    private fun visiblePlaylistChannels(source: List<TvChannel>): List<TvChannel> {
        val hidden = prefs.getStringSet("hidden_groups_${activePlaylistSlot}", if (activePlaylistSlot == 1) prefs.getStringSet("hidden_groups", emptySet()) else emptySet()) ?: emptySet()
        val categoryFiltered = source.filter { it.group !in hidden }
        return if (prefs.getBoolean("only_favorites_${activePlaylistSlot}", false)) favoriteChannels()
        else (categoryFiltered + favoriteChannels().filter { fav -> categoryFiltered.none { it.url == fav.url } }).distinctBy { it.url }
    }

    private fun applyStatusAppearance() {
        if (!::playbackBar.isInitialized) return
        playbackBar.setBackgroundColor(statusBackgroundColor())
        val lp = playbackBar.layoutParams as? FrameLayout.LayoutParams ?: return
        lp.height = dp((176 * statusSizeScale()).toInt())
        lp.gravity = statusGravity()
        lp.topMargin = if (statusAtTop()) dp(28) else 0
        lp.bottomMargin = if (statusAtTop()) 0 else dp(28)
        playbackBar.layoutParams = lp
        if (channels.isNotEmpty()) updatePlaybackBar()
    }

    private fun showDiagnosticLog() {
        if (!loggingEnabled) {
            toast("Запись журнала выключена. Включите её пунктом «Запись журнала» в настройках")
            return
        }
        val snapshot = synchronized(diagnosticLog) { diagnosticLog.toList() }
        val content = if (snapshot.isEmpty()) "Журнал пока пуст. Ошибки и события появятся во время воспроизведения." else snapshot.joinToString("\n")
        val textView = TextView(this).apply {
            text = content
            textSize = 13f
            setTextColor(0xFFE3E8EF.toInt())
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setTextIsSelectable(true)
        }
        val scroll = ScrollView(this).apply {
            addView(textView)
            isFillViewport = true
        }
        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle("Журнал ошибок и событий (${snapshot.size})")
            .setView(scroll)
            .setPositiveButton("Закрыть", null)
            .setNeutralButton("Сохранить файл") { _, _ ->
                pendingDiagnosticContent = content
                val fileName = "IPTVLauncher-log-${java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(java.util.Date())}.txt"
                createDiagnosticFile.launch(fileName)
            }
            .setNegativeButton("Очистить") { _, _ ->
                synchronized(diagnosticLog) { diagnosticLog.clear() }
                logEvent("Журнал очищен пользователем")
                toast("Журнал очищен")
            }
            .create()
        dialog.show()
        dialog.window?.setLayout((resources.displayMetrics.widthPixels * 0.82f).toInt(), (resources.displayMetrics.heightPixels * 0.78f).toInt())
    }

    private fun setLoggingEnabled(enabled: Boolean) {
        if (enabled) {
            loggingEnabled = true
            prefs.edit().putBoolean("logging_enabled", true).apply()
            logEvent("Запись журнала включена пользователем")
            toast("Запись журнала включена")
        } else {
            logEvent("Запись журнала выключена пользователем")
            loggingEnabled = false
            synchronized(diagnosticLog) { diagnosticLog.clear() }
            prefs.edit().putBoolean("logging_enabled", false).remove("diagnostic_log").apply()
            toast("Запись журнала выключена, сохранённый журнал удалён")
        }
    }

    private fun showDecoderSettings() {
        val options = arrayOf(
            "Автоматический — выбор Android (рекомендуется)",
            "Аппаратный — аппаратные декодеры в приоритете",
            "Только аппаратный — без программных декодеров",
            "Программный — программные декодеры в приоритете",
            "Только программный — без аппаратных декодеров",
            "Аппаратный с резервным — разрешить fallback Media3",
            "Программный приоритет только для звука (видео аппаратное)"
        )
        val descriptions = arrayOf(
            "Android сам выбирает подходящий декодер.",
            "Сначала предлагаются аппаратные декодеры; программные остаются запасным вариантом.",
            "Оставляются только декодеры, которые Android пометил как аппаратные. Если подходящего нет, канал может не запуститься.",
            "Сначала предлагаются программные декодеры; аппаратные остаются запасным вариантом.",
            "Оставляются только декодеры, которые Android пометил как программные. Если подходящего нет, канал может не запуститься.",
            "Используется обычный список Android и разрешается резервный декодер при ошибке инициализации. Этот режим не гарантирует восстановление зависшей картинки.",
            "Программные декодеры ставятся первыми только для аудиодорожек (например, AC3). Для видео сохраняется аппаратный приоритет, чтобы не вызывать торможение изображения. Если программного аудиодекодера нет, используется аппаратный."
        )
        val current = prefs.getInt("video_decoder_mode", 0).coerceIn(0, 6)
        android.app.AlertDialog.Builder(this)
            .setTitle("Режим видеодекодера")
            .setSingleChoiceItems(options, current) { dialog, which ->
                prefs.edit().putInt("video_decoder_mode", which).apply()
                dialog.dismiss()
                android.app.AlertDialog.Builder(this)
                    .setTitle("Режим сохранён")
                    .setMessage(descriptions[which] + "\n\nДля применения полностью закройте IPTVLauncher и запустите его снова. Если канал не запускается, вернитесь в автоматический режим.")
                    .setPositiveButton("Понятно", null)
                    .show()
            }
            .setNeutralButton("Информация о декодерах") { _, _ -> showDecoderInfo() }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun showDecoderInfo() {
        val names = synchronized(decoderNames) { decoderNames.toList().sorted() }
        val device = "Устройство: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}\nAndroid: ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT})"
        val list = if (names.isEmpty()) "Список ещё не получен. Перезапустите приложение после выбора режима." else names.joinToString("\n")
        android.app.AlertDialog.Builder(this)
            .setTitle("Информация о декодерах")
            .setMessage("$device\n\nДекодеры, обнаруженные Android:\n$list\n\nЭто список доступных декодеров, а не подтверждение того, какой из них сейчас обрабатывает канал.")
            .setPositiveButton("Понятно", null)
            .show()
    }

    /** Показывает фактическое состояние сопоставления M3U -> XMLTV для выбранного канала. */
    private fun showEpgDiagnostics() {
        if (channels.isEmpty()) {
            toast("Сначала загрузите плейлист")
            return
        }
        val rows = channels.map { channel ->
            val effectiveId = customEpgId(channel).takeIf { it.isNotBlank() } ?: channel.tvgId.orEmpty()
            val byId = epgById[normalizeEpgId(effectiveId)].orEmpty()
            val byName = epgByName[normalizeEpgName(channel.name)].orEmpty()
            val count = (byId + byName).distinctBy { "${it.channelId}|${it.startMillis}|${it.endMillis}|${it.title}" }.size
            "${channel.name}  ·  ID ${effectiveId.ifBlank { "—" }}  ·  $count"
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Диагностика EPG · выберите канал")
            .setItems(rows.toTypedArray()) { _, index ->
                val channel = channels.getOrNull(index) ?: return@setItems
                val playlistId = channel.tvgId?.trim().orEmpty()
                val customId = customEpgId(channel)
                val effectiveId = customId.takeIf { it.isNotBlank() } ?: playlistId
                val byId = epgById[normalizeEpgId(effectiveId)].orEmpty().sortedBy { it.startMillis }
                val byName = epgByName[normalizeEpgName(channel.name)].orEmpty()
                val combined = (byId + byName).distinctBy { "${it.channelId}|${it.startMillis}|${it.endMillis}|${it.title}" }.sortedBy { it.startMillis }
                val current = findCurrentAndNext(channel)
                val channelNames = combined.flatMap { it.channelNames }.distinct().take(8)
                val formatter = java.text.SimpleDateFormat("dd.MM HH:mm", Locale.getDefault())
                val timeRange = if (combined.isEmpty()) "нет диапазона" else
                    "${formatter.format(java.util.Date(combined.first().startMillis))} — ${formatter.format(java.util.Date(combined.last().endMillis))}"
                val currentText = current?.let { "Сейчас: ${it.first.timeRange()} · ${it.first.title}\nДалее: ${it.second?.let { n -> "${n.timeRange()} · ${n.title}" } ?: "нет данных"}" }
                    ?: "Сейчас: текущая передача не найдена"
                val message = buildString {
                    append("Канал плейлиста: ${channel.name}\n")
                    append("tvg-id в M3U: ${playlistId.ifBlank { "не задан" }}\n")
                    append("Ручной XMLTV ID: ${customId.ifBlank { "не задан" }}\n")
                    append("Используемый ID: ${effectiveId.ifBlank { "не задан" }}\n\n")
                    append("Передач по ID: ${byId.size}\n")
                    append("Передач по названию: ${byName.size}\n")
                    append("Всего уникальных передач: ${combined.size}\n")
                    append("Диапазон расписания: $timeRange\n")
                    if (channelNames.isNotEmpty()) append("Названия в XMLTV: ${channelNames.joinToString("; ")}\n")
                    append("\n$currentText\n\n")
                    append("Всего загружено передач в индекс: ${epgProgrammes.size}\n")
                    append("Состояние: ${if (epgLoading) epgProgressText.ifBlank { "идёт загрузка" } else "загрузка не выполняется"}")
                }
                android.app.AlertDialog.Builder(this)
                    .setTitle("EPG: ${channel.name}")
                    .setMessage(message)
                    .setPositiveButton("Обновить EPG") { _, _ ->
                        loadEpgIfConfigured(force = true)
                        toast("Запущено обновление EPG")
                    }
                    .setNeutralButton("Закрыть", null)
                    .show()
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun showChannelEpgBindingSettings() {
        if (channels.isEmpty()) {
            toast("Сначала загрузите плейлист")
            return
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Выберите канал для сопоставления")
            .setItems(channels.map { it.name }.toTypedArray()) { _, index ->
                val channel = channels.getOrNull(index) ?: return@setItems
                val editor = EditText(this).apply {
                    hint = "XMLTV channel id"
                    setSingleLine(true)
                    setText(customEpgId(channel))
                    setSelection(text.length)
                }
                android.app.AlertDialog.Builder(this)
                    .setTitle("XMLTV ID: ${channel.name}")
                    .setMessage("Укажите точный id из XMLTV. Пустое значение вернёт автоматическое сопоставление по tvg-id и названию.")
                    .setView(editor)
                    .setPositiveButton("Сохранить") { _, _ ->
                        prefs.edit()
                            .putString(channelEpgBindingKey(channel), editor.text.toString().trim())
                            .remove(legacyChannelEpgBindingKey(channel))
                            .apply()
                        // Новый ID должен попасть в фильтр парсера, поэтому обновляем EPG.
                        loadEpgIfConfigured(force = true)
                        toast("Сопоставление сохранено")
                    }
                    .setNegativeButton("Отмена", null)
                    .show()
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun showChannelEpgShiftSettings() {
        if (channels.isEmpty()) {
            toast("Сначала загрузите плейлист")
            return
        }
        val channelNames = channels.map { it.name }.toTypedArray()
        android.app.AlertDialog.Builder(this)
            .setTitle("Выберите канал для коррекции EPG")
            .setItems(channelNames) { _, index ->
                val channel = channels.getOrNull(index) ?: return@setItems
                val key = channelEpgShiftKey(channel)
                val values = (-12..12).toList().toIntArray()
                val labels = values.map { hours ->
                    when {
                        hours == 0 -> "Без смещения"
                        hours < 0 -> "−${-hours} ч"
                        else -> "+${hours} ч"
                    }
                }.toTypedArray()
                val current = prefs.getInt(key, prefs.getInt(legacyChannelEpgShiftKey(channel), 0)).coerceIn(-12, 12)
                android.app.AlertDialog.Builder(this)
                    .setTitle("Смещение EPG: ${channel.name}")
                    .setSingleChoiceItems(labels, values.indexOf(current)) { dialog, which ->
                        prefs.edit().putInt(key, values[which]).remove(legacyChannelEpgShiftKey(channel)).apply()
                        dialog.dismiss()
                        updatePlaybackBar()
                        refreshProgrammeDetails()
                        toast("Смещение EPG для канала сохранено")
                    }
                    .setNegativeButton("Отмена", null)
                    .show()
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun showAppearanceSettings() {
        val accent = currentPalette()[1]
        val bg = 0xFF080B12.toInt()
        val card = 0xFF151B26.toInt()
        val muted = 0xFFAAB5C5.toInt()
        lateinit var dialog: android.app.AlertDialog

        fun applyFocusStyle(view: View, selected: Boolean = false) {
            val normal = android.graphics.drawable.GradientDrawable().apply {
                setColor(if (selected) currentPalette()[2] else 0xFF151B26.toInt())
                cornerRadius = dp(11).toFloat()
                setStroke(dp(if (selected) 2 else 1), if (selected) currentPalette()[1] else 0xFF293648.toInt())
            }
            val focused = android.graphics.drawable.GradientDrawable().apply {
                setColor(currentPalette()[0])
                cornerRadius = dp(11).toFloat()
                setStroke(dp(3), currentPalette()[1])
            }
            val states = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), focused)
                addState(intArrayOf(android.R.attr.state_pressed), focused)
                addState(intArrayOf(), normal)
            }
            view.background = states
            view.isFocusable = true
            view.isFocusableInTouchMode = true
            if (android.os.Build.VERSION.SDK_INT >= 21 && view is Button) {
                view.backgroundTintList = null
            }
            view.onFocusChangeListener = View.OnFocusChangeListener { v, hasFocus ->
                v.invalidate()
                if (v is TextView) v.setTextColor(if (hasFocus || selected) 0xFFFFFFFF.toInt() else 0xFFE5EAF2.toInt())
            }
        }

        val shell = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
            setBackgroundColor(bg)
        }

        // Левая часть — живая визуальная демонстрация выбранных настроек.
        val previewColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xFF101722.toInt())
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), 0xFF263448.toInt())
            }
        }
        previewColumn.addView(TextView(this).apply {
            text = "ПРЕДПРОСМОТР"
            textSize = 12f
            letterSpacing = 0.14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(muted)
        })
        previewColumn.addView(TextView(this).apply {
            text = "Так будет выглядеть эфир"
            textSize = 17f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(-1)
            setPadding(0, dp(5), 0, dp(12))
        })
        val previewStage = FrameLayout(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                colors = intArrayOf(currentPalette()[0], currentPalette()[2])
                orientation = android.graphics.drawable.GradientDrawable.Orientation.TL_BR
                cornerRadius = dp(14).toFloat()
            }
        }
        val fakeScene = FrameLayout(this).apply {
            addView(android.widget.ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.channel_preview)
                scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                contentDescription = "Иллюстрация телестудии для предпросмотра прозрачности"
            }, FrameLayout.LayoutParams(-1, -1))
            addView(TextView(this@MainActivity).apply {
                text = "ПЕРВЫЙ\nКАНАЛ"
                textSize = 10f
                setTypeface(null, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER
                setTextColor(0xFFFFFFFF.toInt())
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(0xAA182536.toInt())
                    cornerRadius = dp(8).toFloat()
                }
                setPadding(dp(8), dp(5), dp(8), dp(5))
            }, FrameLayout.LayoutParams(dp(58), dp(48), Gravity.TOP or Gravity.END).apply {
                topMargin = dp(10); rightMargin = dp(10)
            })
            addView(TextView(this@MainActivity).apply {
                text = "НОВОСТИ  ·  СЕЙЧАС В ЭФИРЕ"
                textSize = 10f
                setTextColor(0xFFEAF4FF.toInt())
                setPadding(dp(10), dp(5), dp(10), dp(5))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(0x99000000.toInt())
                    cornerRadius = dp(6).toFloat()
                }
            }, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
                topMargin = dp(10); leftMargin = dp(10)
            })
        }
        previewStage.addView(fakeScene, FrameLayout.LayoutParams(-1, -1))
        val previewStatus = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(7), dp(10), dp(7))
        }
        val previewText = TextView(this).apply {
            text = "●  ФИЛЬМЫ     1/24   Первый канал"
            textSize = 11f
            setTextColor(-1)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        previewStatus.addView(previewText, LinearLayout.LayoutParams(0, -2, 1f))
        previewStatus.addView(TextView(this).apply {
            text = "16:00"
            textSize = 10f
            setTextColor(-1)
        })
        val previewParams = FrameLayout.LayoutParams(-1, dp(54), Gravity.BOTTOM)
        previewStage.addView(previewStatus, previewParams)
        previewStage.minimumHeight = dp(190)
        previewColumn.addView(previewStage, LinearLayout.LayoutParams(-1, 0, 1f))
        val previewCaption = TextView(this).apply {
            text = "Изменения отображаются сразу"
            textSize = 12f
            setTextColor(muted)
            setPadding(0, dp(10), 0, 0)
        }
        previewColumn.addView(previewCaption)

        fun refreshPreview() {
            val colors = currentPalette()
            val opacity = statusAlpha()
            val base = statusBarColors[prefs.getInt("status_bar_color", 0).mod(statusBarColors.size)]
            val translucent = android.graphics.Color.argb(
                (opacity * 255 / 100).coerceIn(0, 255),
                android.graphics.Color.red(base),
                android.graphics.Color.green(base),
                android.graphics.Color.blue(base)
            )
            previewText.text = "●  ФИЛЬМЫ     1/24   Первый канал"
            previewText.setTextColor(0xFFFFFFFF.toInt())
            previewText.setCompoundDrawablePadding(dp(5))
            val h = (54 * statusSizeScale()).toInt().coerceAtLeast(26)
            val lp = previewStatus.layoutParams as? FrameLayout.LayoutParams
                ?: FrameLayout.LayoutParams(-1, dp(h), if (statusAtTop()) Gravity.TOP else Gravity.BOTTOM)
            lp.width = -1
            lp.height = dp(h)
            lp.gravity = if (statusAtTop()) Gravity.TOP else Gravity.BOTTOM
            previewStatus.layoutParams = lp
            previewStatus.setPadding(dp(10), dp(if (h < 40) 3 else 7), dp(10), dp(if (h < 40) 3 else 7))
            previewStage.background = android.graphics.drawable.GradientDrawable().apply {
                setColors(intArrayOf(colors[0], colors[2]))
                orientation = android.graphics.drawable.GradientDrawable.Orientation.TL_BR
                cornerRadius = dp(14).toFloat()
            }
            previewCaption.text = "Схема: ${paletteName(prefs.getInt("channel_palette", 0))}  ·  " +
                "Статус-бар: ${statusBarColorNames[prefs.getInt("status_bar_color", 0).mod(statusBarColors.size)]}  ·  " +
                "Прозрачность ${statusAlpha()}%"
            // Цветовая схема видна сразу: фон сцены, статус-бар и акцентная рамка.
            previewStatus.background = android.graphics.drawable.GradientDrawable().apply {
                setColor(translucent)
                setStroke(dp(2), colors[1])
                cornerRadius = dp(7).toFloat()
            }
            // Не задаём alpha всей плашке: текст остаётся контрастным,
            // а меняется именно прозрачность её фона.
            previewStatus.alpha = 1f
        }

        val rightColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(8), dp(8))
        }
        rightColumn.addView(TextView(this).apply {
            text = "Настройки просмотра"
            textSize = 25f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(-1)
        })
        rightColumn.addView(TextView(this).apply {
            text = "Настройте интерфейс под себя"
            textSize = 13f
            setTextColor(muted)
            setPadding(0, dp(3), 0, dp(12))
        })
        val settingsScroll = ScrollView(this).apply { isFillViewport = true }
        val settings = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        settingsScroll.addView(settings)
        rightColumn.addView(settingsScroll, LinearLayout.LayoutParams(-1, 0, 1f))

        fun section(title: String) {
            settings.addView(TextView(this).apply {
                text = title
                textSize = 13f
                letterSpacing = 0.08f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(accent)
                setPadding(0, dp(14), 0, dp(7))
            })
        }
        fun settingButton(title: String, selected: Boolean = false, onClick: () -> Unit): Button {
            val button = Button(this).apply {
                text = title
                isAllCaps = false
                textSize = 14f
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), 0, dp(12), 0)
                minHeight = dp(44)
                isFocusable = true
                isFocusableInTouchMode = true
                if (settings.childCount == 0) tag = "first_menu_action"
                setTextColor(if (selected) 0xFFFFFFFF.toInt() else 0xFFE5EAF2.toInt())
                applyFocusStyle(this, selected)
                setOnClickListener { onClick(); refreshPreview() }
            }
            settings.addView(button, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(5) })
            return button
        }

        section("РАЗМЕР СТАТУС-БАРА")
        settingButton("Большой  ·  100%", statusSizeScale() == 1f) {
            prefs.edit().putString("status_size", "large").apply(); applyStatusAppearance()
        }
        settingButton("Средний  ·  80%", statusSizeScale() == 0.8f) {
            prefs.edit().putString("status_size", "medium").apply(); applyStatusAppearance()
        }
        settingButton("Компактный  ·  50%", statusSizeScale() == 0.5f) {
            prefs.edit().putString("status_size", "small").apply(); applyStatusAppearance()
        }

        val currentStatusDuration = prefs.getInt("status_bar_duration", 3)
            .takeIf { it in listOf(3, 5, 7) } ?: 3
        section("ВРЕМЯ ПОКАЗА СТАТУС-БАРА")
        lateinit var duration3Button: Button
        lateinit var duration5Button: Button
        lateinit var duration7Button: Button
        fun refreshDurationSelection(selectedSeconds: Int) {
            listOf(3 to duration3Button, 5 to duration5Button, 7 to duration7Button).forEach { (seconds, button) ->
                val selected = seconds == selectedSeconds
                button.setTextColor(if (selected) 0xFFFFFFFF.toInt() else 0xFFE5EAF2.toInt())
                applyFocusStyle(button, selected)
            }
        }
        duration3Button = settingButton("3 секунды", currentStatusDuration == 3) {
            prefs.edit().putInt("status_bar_duration", 3).apply()
            refreshDurationSelection(3)
            toast("Время показа статус-бара: 3 сек.")
        }
        duration5Button = settingButton("5 секунд", currentStatusDuration == 5) {
            prefs.edit().putInt("status_bar_duration", 5).apply()
            refreshDurationSelection(5)
            toast("Время показа статус-бара: 5 сек.")
        }
        duration7Button = settingButton("7 секунд", currentStatusDuration == 8) {
            prefs.edit().putInt("status_bar_duration", 7).apply()
            refreshDurationSelection(7)
            toast("Время показа статус-бара: 7 сек.")
        }

        section("ПРОЗРАЧНОСТЬ  ·  ${statusAlpha()}%")
        val alphaValue = TextView(this).apply {
            text = "Непрозрачность фона: ${statusAlpha()}%"
            textSize = 13f
            setTextColor(0xFFE5EAF2.toInt())
        }
        settings.addView(alphaValue)
        settings.addView(SeekBar(this).apply {
            max = 80
            progress = statusAlpha() - 20
            isFocusable = true
            isFocusableInTouchMode = true
            progressTintList = android.content.res.ColorStateList.valueOf(accent)
            thumbTintList = android.content.res.ColorStateList.valueOf(0xFFEAF4FF.toInt())
            setOnFocusChangeListener { v, focused ->
                v.scaleX = if (focused) 1.05f else 1f
                v.scaleY = if (focused) 1.18f else 1f
                v.alpha = if (focused) 1f else 0.78f
            }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        val value = progress + 20
                        prefs.edit().putInt("status_alpha", value).apply()
                        alphaValue.text = "Непрозрачность фона: $value%"
                        applyStatusAppearance()
                        refreshPreview()
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        })

        section("ПРОЗРАЧНОСТЬ МЕНЮ КАНАЛОВ  ·  ${prefs.getInt("ui_transparency", 55).coerceIn(0, 80)}%")
        val menuTransparencyValue = TextView(this).apply {
            text = "Прозрачность фона меню: ${prefs.getInt("ui_transparency", 55).coerceIn(0, 80)}%"
            textSize = 13f
            setTextColor(0xFFE5EAF2.toInt())
        }
        settings.addView(menuTransparencyValue)
        settings.addView(SeekBar(this).apply {
            max = 80
            progress = prefs.getInt("ui_transparency", 55).coerceIn(0, 80)
            isFocusable = true
            isFocusableInTouchMode = true
            progressTintList = android.content.res.ColorStateList.valueOf(accent)
            thumbTintList = android.content.res.ColorStateList.valueOf(0xFFEAF4FF.toInt())
            setOnFocusChangeListener { v, focused ->
                v.scaleX = if (focused) 1.05f else 1f
                v.scaleY = if (focused) 1.18f else 1f
                v.alpha = if (focused) 1f else 0.78f
            }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        prefs.edit().putInt("ui_transparency", progress).apply()
                        menuTransparencyValue.text = "Прозрачность фона меню: ${progress}%"
                        applyInterfaceOpacity()
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        })

        section("ЦВЕТ СТАТУС-БАРА")
        settingButton("Цвет статус-бара: ${statusBarColorNames[prefs.getInt("status_bar_color", 0).mod(statusBarColors.size)]}  ›") {
            val next = (prefs.getInt("status_bar_color", 0) + 1).mod(statusBarColors.size)
            prefs.edit().putInt("status_bar_color", next).apply()
            applyStatusAppearance()
            refreshPreview()
            (settings.getChildAt(settings.childCount - 1) as? Button)?.text =
                "Цвет статус-бара: ${statusBarColorNames[next]}  ›"
            toast("Цвет статус-бара: ${statusBarColorNames[next]}")
        }

        section("ЦВЕТОВАЯ СХЕМА")
        settingButton("Цветовая схема: ${paletteName(prefs.getInt("channel_palette", 0))}  ›") {
            val next = (prefs.getInt("channel_palette", 0) + 1).mod(palettes.size)
            prefs.edit().putInt("channel_palette", next).apply()
            refreshPreview()
            if (browserVisible) {
                refreshChannels()
                refreshProgrammeDetails()
                applyInterfaceOpacity()
            }
            if (::playbackBar.isInitialized && playbackBar.visibility == View.VISIBLE) updatePlaybackBar()
            toast("Цветовая схема: ${paletteName(next)}")
            // Обновляем подпись пункта, чтобы выбранная схема была видна сразу.
            (settings.getChildAt(settings.childCount - 1) as? Button)?.text =
                "Цветовая схема: ${paletteName(next)}  ›"
        }

        section("ПОВЕДЕНИЕ КНОПКИ НАЗАД")
        val backOption = CheckBox(this).apply {
            text = "Открывать список каналов кнопкой BACK"
            textSize = 14f
            setTextColor(0xFFE5EAF2.toInt())
            buttonTintList = android.content.res.ColorStateList.valueOf(accent)
            isChecked = prefs.getBoolean("back_opens_browser", true)
            minHeight = dp(48)
            isFocusable = true
            isFocusableInTouchMode = true
            setPadding(dp(10), dp(4), dp(10), dp(4))
            applyFocusStyle(this)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean("back_opens_browser", checked).apply()
            }
        }
        settings.addView(backOption)

        section("ПЛЕЙЛИСТЫ")
        settingButton("Активный плейлист: ${activePlaylistSlot}") {
            val choices = arrayOf("Плейлист 1", "Плейлист 2", "Плейлист 3")
            android.app.AlertDialog.Builder(this).setTitle("Выберите активный плейлист")
                .setSingleChoiceItems(choices, activePlaylistSlot - 1) { d, which ->
                    activePlaylistSlot = which + 1
                    val selectedEpgUrl = prefs.getString("playlist_${activePlaylistSlot}_epg", "").orEmpty()
                    prefs.edit().putInt("active_playlist_slot", activePlaylistSlot)
                        .putString("epg_url", selectedEpgUrl).apply()
                    val url = prefs.getString("playlist_${activePlaylistSlot}_url", null)
                    d.dismiss()
                    if (!url.isNullOrBlank()) fetchPlaylist(url, 0, false)
                    else toast("Укажите адрес плейлиста ${activePlaylistSlot}")
                    dialog.dismiss()
                }.setNegativeButton("Отмена", null).show()
        }
        settingButton("Настройка плейлиста 1") { showPlaylistSourceEditor(1) }
        settingButton("Настройка плейлиста 2") { showPlaylistSourceEditor(2) }
        settingButton("Настройка плейлиста 3") { showPlaylistSourceEditor(3) }
        settingButton("Единый интервал обновления EPG: ${epgIntervalHours()} ч") {
            val values = intArrayOf(24, 48, 72)
            val labels = arrayOf("Каждые 24 часа", "Каждые 48 часов", "Каждые 72 часа")
            android.app.AlertDialog.Builder(this)
                .setTitle("Обновление EPG для всех плейлистов")
                .setSingleChoiceItems(labels, values.indexOf(epgIntervalHours()).coerceAtLeast(0)) { d, which ->
                    prefs.edit().putInt("epg_refresh_interval_hours", values[which]).apply()
                    d.dismiss()
                    dialog.dismiss()
                    showAppearanceSettings()
                }
                .setNegativeButton("Отмена", null)
                .show()
        }
        val onlyFav = CheckBox(this).apply {
            text = "Только избранные каналы"
            textSize = 14f; setTextColor(0xFFE5EAF2.toInt())
            buttonTintList = android.content.res.ColorStateList.valueOf(accent)
            isChecked = prefs.getBoolean("only_favorites_${activePlaylistSlot}", false)
            isFocusable = true; isFocusableInTouchMode = true; minHeight = dp(48)
            setOnCheckedChangeListener { _, checked ->
                val source = allPlaylistChannels.ifEmpty { channels.toList() }
                if (checked && favoriteChannels().isEmpty()) {
                    toast("Сначала добавьте каналы в избранное")
                    isChecked = false
                    return@setOnCheckedChangeListener
                }
                prefs.edit().putBoolean("only_favorites_${activePlaylistSlot}", checked).apply()
                val filtered = visiblePlaylistChannels(source)
                if (filtered.isNotEmpty()) applyPlaylist(filtered, selectedChannel, reloadEpg = false)
            }
        }
        settings.addView(onlyFav)

        section("РЕЗЕРВНОЕ КОПИРОВАНИЕ")
        settingButton("Создать резервную копию настроек (JSON)") { createSettingsBackup() }
        settingButton("Восстановить настройки из копии") { chooseBackupToRestore() }

        section("ДОПОЛНИТЕЛЬНО")
        settingButton("Обновить EPG вручную (все плейлисты)") {
            refreshAllPlaylistsEpg()
        }
        settingButton("Диагностика телепрограммы по каналам") {
            showEpgDiagnostics()
        }
        settingButton("Состояние EPG по плейлистам") { showEpgSlotStatus() }
        settingButton("Диагностика звука PCM в журнале: " + if (prefs.getBoolean("pcm_diagnostics", false)) "включена" else "выключена") {
            val pcmEnabled = !prefs.getBoolean("pcm_diagnostics", false)
            prefs.edit().putBoolean("pcm_diagnostics", pcmEnabled).apply()
            toast(if (pcmEnabled) "Диагностика PCM включена (применится при смене канала)" else "Диагностика PCM выключена (применится при смене канала)")
        }
        settingButton("Усиление звука (все каналы): " + AudioGainSettings.format(AudioGainSettings.global(prefs))) {
            AudioGainSettings.showPicker(this, "Усиление звука для всех каналов",
                AudioGainSettings.GLOBAL_OPTIONS, AudioGainSettings.global(prefs)) { db ->
                prefs.edit().putInt("audio_gain_db", db).apply()
                if (applyAudioGain() && player.playbackState != androidx.media3.common.Player.STATE_IDLE) restartCurrentStream("усиление звука")
                logEvent("ЗВУК: общее усиление ${AudioGainSettings.format(db)}")
                toast("Усиление для всех каналов: ${AudioGainSettings.format(db)}")
            }
        }
        settingButton("Усиление звука (этот канал): " +
            AudioGainSettings.format(AudioGainSettings.channel(prefs, channels.getOrNull(selectedChannel)?.url))) {
            val gainUrl = channels.getOrNull(selectedChannel)?.url
            if (gainUrl == null) {
                toast("Сначала выберите канал")
            } else {
                AudioGainSettings.showPicker(this, "Усиление звука для этого канала",
                    AudioGainSettings.CHANNEL_OPTIONS, AudioGainSettings.channel(prefs, gainUrl)) { db ->
                    AudioGainSettings.setChannel(prefs, gainUrl, db)
                    if (applyAudioGain() && player.playbackState != androidx.media3.common.Player.STATE_IDLE) restartCurrentStream("усиление звука")
                    logEvent("ЗВУК: усиление канала ${channels.getOrNull(selectedChannel)?.name}: ${AudioGainSettings.format(db)}")
                    toast("Усиление этого канала: ${AudioGainSettings.format(db)}")
                }
            }
        }
        settingButton("Кнопки CH+/CH−: " + if (prefs.getBoolean("invert_channel_keys", false)) "обратное направление" else "обычное направление") {
            val inverted = !prefs.getBoolean("invert_channel_keys", false)
            prefs.edit().putBoolean("invert_channel_keys", inverted).apply()
            toast(if (inverted) "CH+ / PageUp теперь переключает на предыдущий канал" else "CH+ / PageUp переключает на следующий канал")
        }
        settingButton("Проверка каналов (найти нерабочие)") { showChannelCheckMenu() }
        settingButton("Выбор категорий плейлиста") {
            val source = allPlaylistChannels.ifEmpty { channels.toList() }
            if (source.isNotEmpty()) showCategorySettings(source)
        }
        settingButton("Настройка общего избранного (плейлисты 1–3)") { showFavoritesSettings() }
        settingButton("Сортировка общего избранного") { showFavoritesSorting() }
        settingButton("Очистить общее избранное") {
            android.app.AlertDialog.Builder(this)
                .setTitle("Очистить общее избранное")
                .setMessage("Удалить все отметки избранного из плейлистов 1, 2 и 3?")
                .setPositiveButton("Очистить") { _, _ ->
                    saveFavoriteIds(emptyList())
                    (1..3).forEach { prefs.edit().putBoolean("only_favorites_$it", false).apply() }
                    reapplyCurrentPlaylist()
                    toast("Общее избранное очищено")
                }
                .setNegativeButton("Отмена", null)
                .show()
        }
        settingButton("Режим видеодекодера") { showDecoderSettings() }
        settingButton("Звуковой декодер: " + if (prefs.getInt("audio_engine", 0) == 0) "FFmpeg (программный)" else "системный (FFmpeg — запасной)") {
            val options = arrayOf(
                "FFmpeg (программный) — как в версиях 1.2.25+",
                "Системный — стандартные декодеры Android, FFmpeg только если системного нет"
            )
            android.app.AlertDialog.Builder(this)
                .setTitle("Звуковой декодер")
                .setSingleChoiceItems(options, prefs.getInt("audio_engine", 0).coerceIn(0, 1)) { dialog, which ->
                    prefs.edit().putInt("audio_engine", which).apply()
                    logEvent("Звуковой декодер: ${if (which == 0) "FFmpeg" else "системный"} (применится после перезапуска)")
                    dialog.dismiss()
                    android.app.AlertDialog.Builder(this)
                        .setTitle("Режим сохранён")
                        .setMessage("Чтобы применить, полностью закройте IPTVLauncher и запустите его снова. Если со звуком возникнут проблемы, вернитесь к варианту FFmpeg.")
                        .setPositiveButton("Понятно", null)
                        .show()
                }
                .setNegativeButton("Закрыть", null)
                .show()
        }
        settingButton("Запись журнала: " + if (loggingEnabled) "включена" else "выключена") { setLoggingEnabled(!loggingEnabled) }
        settingButton("Журнал ошибок и событий") { showDiagnosticLog() }
        settingButton("Открыть настройки приставки") {
            runCatching { startActivity(Intent(android.provider.Settings.ACTION_SETTINGS)) }
                .onFailure { toast("Не удалось открыть настройки приставки") }
        }
        section("СПРАВКА")
        settingButton("Как управлять приложением") {
            android.app.AlertDialog.Builder(this)
                .setTitle("Управление с пульта")
                .setMessage(
                    "Во время просмотра:\n" +
                    "• Вверх / Вниз — переключение каналов.\n" +
                    "• Влево / Вправо — смена категории.\n" +
                    "• Цифры пульта — номер канала в категории («Канал N из M»): 2 секунды или OK; 0 — предыдущий канал.\n" +
                    "• CH+ / CH− (на Bluetooth-пультах это PageUp / PageDown) и «предыдущий канал» — если пульт их передаёт.\n" +
                    "• OK (удерживать 3 секунды) — настройки.\n" +
                    "• BACK — список каналов, если включена соответствующая галочка; если выключена — показать статус-бар на 3 секунды.\n\n" +
                    "В списке каналов:\n" +
                    "• Вверх / Вниз — выбор канала.\n" +
                    "• Влево / Вправо — категории.\n" +
                    "• OK — включить выбранный канал.\n" +
                    "• BACK — вернуться к просмотру.\n\n" +
                    "Избранное:\n" +
                    "• В меню настроек откройте «Настройка избранного».\n" +
                    "• Вверх / Вниз — выбор канала, OK — поставить или снять галочку.\n" +
                    "• Изменения сохраняются сразу, BACK — выход. В списке показаны каналы всех трёх плейлистов с их номерами.\n\n" +
                    "Настройки приложения: удерживайте OK 3 секунды во время просмотра.\n" +
                    "Главное меню приставки: нажмите и удерживайте кнопку OK на пульте 3 секунды. При возвращении приложение пытается продолжить последний канал."
                )
                .setPositiveButton("Понятно", null)
                .show()
        }

        shell.addView(previewColumn, LinearLayout.LayoutParams(0, -1, 0.43f).apply { rightMargin = dp(14) })
        shell.addView(rightColumn, LinearLayout.LayoutParams(0, -1, 0.57f))
        dialog = android.app.AlertDialog.Builder(this).setView(shell).create()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setOnKeyListener { dlg, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK) {
                if (event.action == KeyEvent.ACTION_UP) {
                    dialog.dismiss()
                    window?.decorView?.requestFocus()
                }
                true
            } else {
                false
            }
        }
        dialog.setCancelable(true)
        dialog.setCanceledOnTouchOutside(false)
        dialog.show()
        dialog.window?.setLayout((resources.displayMetrics.widthPixels * 0.94f).toInt(),
            (resources.displayMetrics.heightPixels * 0.90f).toInt())
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.GradientDrawable().apply {
            setColor(bg); cornerRadius = dp(22).toFloat()
            setStroke(dp(1), 0xFF2B3A4D.toInt())
        })
        refreshPreview()
        settingsScroll.post {
            settingsScroll.scrollTo(0, 0)
            val firstAction = settings.findViewWithTag<View>("first_menu_action")
            firstAction?.isFocusable = true
            firstAction?.requestFocus()
        }
    }

    private fun showPlaylistSourceEditor(slot: Int) {
        val url = EditText(this).apply {
            id = View.generateViewId()
            hint = "Ссылка M3U / M3U8"
            setSingleLine(true)
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_NEXT
            isFocusable = true
            isFocusableInTouchMode = true
            setText(prefs.getString("playlist_${slot}_url", if (slot == 1) prefs.getString("playlist_url", "") else ""))
        }
        val epg = EditText(this).apply {
            id = View.generateViewId()
            hint = "Ссылка EPG XMLTV (необязательно)"
            setSingleLine(true)
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_NEXT
            isFocusable = true
            isFocusableInTouchMode = true
            setText(prefs.getString("playlist_${slot}_epg", ""))
        }
        val userAgent = EditText(this).apply {
            id = View.generateViewId()
            hint = "User-Agent для потоков (необязательно)"
            setSingleLine(true)
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_NEXT
            isFocusable = true
            isFocusableInTouchMode = true
            setText(prefs.getString("playlist_${slot}_user_agent", ""))
        }
        val referer = EditText(this).apply {
            id = View.generateViewId()
            hint = "Referer для потоков (необязательно)"
            setSingleLine(true)
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
            isFocusable = true
            isFocusableInTouchMode = true
            setText(prefs.getString("playlist_${slot}_referer", ""))
        }

        // На Android TV задаём явный маршрут фокуса для D-pad: ссылка → EPG → User-Agent → Referer.
        // На крайних полях стрелка не перехватывается, чтобы фокус мог перейти к кнопкам диалога.
        val fieldOrder = listOf(url, epg, userAgent, referer)
        fieldOrder.forEachIndexed { position, field ->
            field.setOnKeyListener { _, keyCode, event ->
                val target = when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_DOWN -> fieldOrder.getOrNull(position + 1)
                    KeyEvent.KEYCODE_DPAD_UP -> fieldOrder.getOrNull(position - 1)
                    else -> return@setOnKeyListener false
                } ?: return@setOnKeyListener false
                if (event.action == KeyEvent.ACTION_DOWN) target.requestFocus()
                true
            }
            if (position < fieldOrder.lastIndex) {
                field.setOnEditorActionListener { _, actionId, _ ->
                    if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_NEXT) {
                        fieldOrder[position + 1].requestFocus()
                        true
                    } else false
                }
            }
        }

        val fields = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
            fieldOrder.forEach { addView(it, LinearLayout.LayoutParams(-1, dp(56))) }
        }
        val editorDialog = android.app.AlertDialog.Builder(this)
            .setTitle("Настройка плейлиста $slot")
            .setView(ScrollView(this).apply { addView(fields) })
            .setNegativeButton("Отмена", null)
            .setNeutralButton("С телефона", null)
            .setPositiveButton("Сохранить") { _, _ ->
                val address = url.text.toString().trim()
                val epgAddress = epg.text.toString().trim()
                prefs.edit().putString("playlist_${slot}_url", address)
                    .putString("playlist_${slot}_epg", epgAddress)
                    .putString("playlist_${slot}_user_agent", userAgent.text.toString().trim())
                    .putString("playlist_${slot}_referer", referer.text.toString().trim()).apply()
                slotChannelMemo.remove(slot)
                if (address.startsWith("http://") || address.startsWith("https://")) {
                    activePlaylistSlot = slot
                    prefs.edit().putInt("active_playlist_slot", slot)
                        .putString("playlist_url", address).putString("epg_url", epgAddress).apply()
                    fetchPlaylist(address, 0, false)
                } else toast("Настройки плейлиста сохранены; заголовки применятся после его обновления")
            }
            .create()
        editorDialog.setOnShowListener {
            url.requestFocus()
            // Кнопка «С телефона» не закрывает редактор: показывает QR-код, данные подставляются в поля.
            editorDialog.getButton(android.app.AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                PhoneInput.showDialog(this, slot) { fields ->
                    fields["url"]?.let { url.setText(it) }
                    fields["epg"]?.let { epg.setText(it) }
                    fields["ua"]?.let { userAgent.setText(it) }
                    fields["referer"]?.let { referer.setText(it) }
                    toast("Данные получены с телефона. Нажмите «Сохранить»")
                }
            }
        }
        editorDialog.show()
    }

    /** Предпросмотр канала, которого нет в текущем списке (например, из второго плейлиста). */
    private fun previewExternalChannel(channel: TvChannel) {
        logEvent("Предпросмотр канала другого плейлиста: ${channel.name}")
        currentStreamHeaders = channel.headers
        player.setMediaItem(MediaItem.fromUri(channel.url))
        player.prepare()
        player.playWhenReady = true
    }

    private fun loadDeadUrls() {
        deadUrls = (prefs.getStringSet("dead_channels_$activePlaylistSlot", emptySet()) ?: emptySet()).toHashSet()
    }

    private fun reapplyCurrentPlaylist() {
        val source = allPlaylistChannels.ifEmpty { channels.toList() }
        val filtered = visiblePlaylistChannels(source)
        if (filtered.isNotEmpty()) applyPlaylist(filtered, selectedChannel, reloadEpg = false)
    }

    private fun showChannelCheckMenu() {
        if (channels.isEmpty()) { toast("Сначала загрузите плейлист"); return }
        val category = groups.getOrNull(groupIndex)
        val favorites = favoriteUrls()
        val categoryList = if (category == "Избранное") channels.filter { it.url in favorites } else channels.filter { it.group == category }
        val favoriteList = channels.filter { it.url in favorites }
        val allList = channels.toList()
        val options = arrayOf(
            "Текущая категория (${categoryList.size})",
            "Избранное (${favoriteList.size})",
            "Весь список (${allList.size})"
        )
        android.app.AlertDialog.Builder(this)
            .setTitle("Проверка каналов")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> runChannelCheck(categoryList, "категория")
                    1 -> runChannelCheck(favoriteList, "избранное")
                    else -> runChannelCheck(allList, "весь список")
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    /** Один запрос к потоку: канал считается рабочим, если сервер ответил 2xx и отдал хотя бы байт данных. */
    private fun probeStream(client: OkHttpClient, channel: TvChannel): Boolean {
        if (!channel.url.startsWith("http", ignoreCase = true)) return true
        return try {
            val builder = Request.Builder().url(channel.url)
            channel.headers.forEach { (key, value) -> builder.header(key, value) }
            client.newCall(builder.build()).execute().use { response ->
                if (!response.isSuccessful) return@use false
                val body = response.body ?: return@use false
                val buffer = okio.Buffer()
                body.source().read(buffer, 1024L) > 0L
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun runChannelCheck(list: List<TvChannel>, scope: String) {
        if (list.isEmpty()) { toast("Нет каналов для проверки"); return }
        if (channelCheckRunning) { toast("Проверка уже выполняется"); return }
        channelCheckRunning = true
        val slot = activePlaylistSlot
        val total = list.size
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val progress = TextView(this).apply {
            text = "Проверено 0 из $total\n\nПроверка открывает соединения с сервером провайдера. " +
                "Если тариф ограничивает число потоков, часть рабочих каналов может ошибочно отметиться — отметки можно сбросить."
            textSize = 16f
            setTextColor(0xFFE5EAF2.toInt())
            setPadding(dp(24), dp(16), dp(24), dp(8))
        }
        val progressDialog = android.app.AlertDialog.Builder(this)
            .setTitle("Проверка каналов: $scope")
            .setView(progress)
            .setCancelable(false)
            .setNegativeButton("Остановить") { _, _ -> cancelled.set(true) }
            .create()
        progressDialog.show()
        logEvent("ПРОВЕРКА КАНАЛОВ: начало; область=$scope; каналов=$total")
        thread(name = "channel-check") {
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
            val client = OkHttpClient.Builder()
                .connectTimeout(6, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(6, java.util.concurrent.TimeUnit.SECONDS)
                .callTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
                .build()
            val deadNow = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
            val aliveNow = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
            val done = java.util.concurrent.atomic.AtomicInteger(0)
            val latch = java.util.concurrent.CountDownLatch(total)
            // Два параллельных запроса: больше может превысить лимит подключений у провайдера.
            val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
            list.forEach { channel ->
                pool.execute {
                    try {
                        if (!cancelled.get()) {
                            var ok = probeStream(client, channel)
                            if (!ok && !cancelled.get()) {
                                Thread.sleep(600L)
                                ok = probeStream(client, channel)
                            }
                            if (ok) aliveNow.add(channel.url) else if (!cancelled.get()) deadNow.add(channel.url)
                        }
                    } catch (_: Exception) {
                    } finally {
                        val n = done.incrementAndGet()
                        latch.countDown()
                        if (n % 4 == 0 || n == total) runOnUiThread {
                            if (!isFinishing && progressDialog.isShowing) {
                                progress.text = "Проверено $n из $total\nНе отвечают: ${deadNow.size}"
                            }
                        }
                    }
                }
            }
            latch.await()
            pool.shutdown()
            runOnUiThread {
                channelCheckRunning = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                runCatching { progressDialog.dismiss() }
                val merged = HashSet<String>(prefs.getStringSet("dead_channels_$slot", emptySet()) ?: emptySet())
                merged.removeAll(aliveNow)
                merged.addAll(deadNow)
                prefs.edit().putStringSet("dead_channels_$slot", merged).apply()
                if (slot == activePlaylistSlot) deadUrls = merged
                val checked = aliveNow.size + deadNow.size
                logEvent("ПРОВЕРКА КАНАЛОВ: завершена; проверено=$checked из $total; не отвечают=${deadNow.size}; остановлена=${cancelled.get()}")
                android.app.AlertDialog.Builder(this)
                    .setTitle("Результат проверки")
                    .setMessage("Проверено: $checked из $total\nРаботают: ${aliveNow.size}\nНе отвечают: ${deadNow.size}\n\nНеотвечающие каналы помечены ✕ в списке.")
                    .setPositiveButton("Скрыть нерабочие") { _, _ ->
                        prefs.edit().putBoolean("hide_dead_$slot", true).apply()
                        if (slot == activePlaylistSlot) reapplyCurrentPlaylist()
                    }
                    .setNeutralButton("Сбросить отметки") { _, _ ->
                        prefs.edit().remove("dead_channels_$slot").putBoolean("hide_dead_$slot", false).apply()
                        if (slot == activePlaylistSlot) {
                            deadUrls = emptySet()
                            reapplyCurrentPlaylist()
                        }
                    }
                    .setNegativeButton("Закрыть", null)
                    .show()
            }
        }
    }

    private fun showFavoritesSettings() {
        // В настройках общего избранного показываем только каналы из видимых
        // категорий каждого плейлиста. Фильтр нельзя брать только для активного слота:
        // у плейлистов 1–3 независимые наборы скрытых категорий.
        val visibleSource = (1..3).flatMap { slot -> visibleChannelsOfSlot(slot).map { FavoriteEntry(slot, it) } }
            .distinctBy { it.key }
        if (visibleSource.isEmpty()) { toast("Сначала загрузите хотя бы один плейлист"); return }
        val source = allPlaylistChannels.ifEmpty { channels.toList() }

        val previousChannel = selectedChannel
        val dialog = android.app.Dialog(this)
        val screen = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(0xFF090D15.toInt())
            setPadding(dp(18), dp(14), dp(18), dp(14))
        }
        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF111925.toInt())
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        left.addView(TextView(this).apply {
            text = "ОБЩЕЕ ИЗБРАННОЕ  •  ВСЕ ПЛЕЙЛИСТЫ"
            textSize = 20f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(dp(8), dp(8), dp(8), dp(14))
        })
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = true
            addView(list)
        }
        left.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        val preview = FrameLayout(this).apply {
            setBackgroundColor(0xFF000000.toInt())
        }
        val right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(4), dp(8))
            addView(TextView(this@MainActivity).apply {
                text = "ПРЕДПРОСМОТР КАНАЛА"
                textSize = 20f
                setTextColor(0xFFFFFFFF.toInt())
                setPadding(dp(8), dp(8), dp(8), dp(14))
            })
            addView(preview, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(TextView(this@MainActivity).apply {
                text = "OK — изменить избранное    BACK — возврат"
                textSize = 14f
                setTextColor(0xFFB8C4D4.toInt())
                setPadding(dp(8), dp(12), dp(8), dp(4))
            })
        }
        screen.addView(left, LinearLayout.LayoutParams(0, -1, 0.43f).apply { rightMargin = dp(10) })
        screen.addView(right, LinearLayout.LayoutParams(0, -1, 0.57f))

        // Переносим тот же PlayerView в правую часть, чтобы эфир продолжал отображаться без второго плеера.
        (playerView.parent as? android.view.ViewGroup)?.removeView(playerView)
        preview.addView(playerView, FrameLayout.LayoutParams(-1, -1))

        var firstRow: View? = null
        // Единый список каналов из всех трёх источников; слот входит в ID записи.
        visibleSource.forEach { entry ->
            val channel = entry.channel
            val checkBox = CheckBox(this).apply {
                text = "[ПЛЕЙЛИСТ ${entry.slot}] ${channel.name}"
                textSize = 17f
                setTextColor(0xFFFFFFFF.toInt())
                buttonTintList = android.content.res.ColorStateList.valueOf(currentPalette()[1])
                isChecked = entry.key in favoriteIds()
                isFocusable = true
                isFocusableInTouchMode = true
                minHeight = dp(48)
                setPadding(dp(8), dp(2), dp(8), dp(2))
                id = View.generateViewId()
                tag = entry.key
                setOnFocusChangeListener { _, hasFocus ->
                    if (hasFocus) {
                        if (entry.slot == activePlaylistSlot) {
                            val index = channels.indexOfFirst { it.url == channel.url }
                            if (index >= 0) {
                                if (index != selectedChannel) playChannel(index)
                            } else previewExternalChannel(channel)
                        } else previewExternalChannel(channel)
                    }
                }
            }
            checkBox.setOnCheckedChangeListener { _, checked ->
                val ids = favoriteIds()
                val order = savedFavoriteOrder().toMutableList()
                if (checked) {
                    ids.add(entry.key)
                    if (entry.key !in order) order.add(entry.key)
                } else {
                    ids.remove(entry.key)
                    order.remove(entry.key)
                }
                val orderedIds = order.filter { it in ids } + ids.filter { it !in order }
                saveFavoriteIds(orderedIds)
            }
            list.addView(checkBox)
            if (firstRow == null) firstRow = checkBox
        }

        dialog.setContentView(screen)
        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnDismissListener {
            // Возвращаем PlayerView на основной экран; выбранный для предпросмотра канал остаётся текущим.
            (playerView.parent as? android.view.ViewGroup)?.removeView(playerView)
            root.addView(playerView, 0, FrameLayout.LayoutParams(-1, -1))
            val currentSource = allPlaylistChannels.ifEmpty { source }
            val filtered = visiblePlaylistChannels(currentSource)
            if (filtered.isNotEmpty()) {
                val current = channels.indexOfFirst { it.url == channels.getOrNull(selectedChannel)?.url }
                applyPlaylist(filtered, current.coerceIn(0, filtered.lastIndex), reloadEpg = false)
            } else if (prefs.getBoolean("only_favorites_${activePlaylistSlot}", false)) {
                toast("Избранное пусто — отключите фильтр избранного")
            }
            if (selectedChannel == previousChannel) updatePlaybackBar()
        }
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.show()
        dialog.window?.setLayout(-1, -1)
        firstRow?.requestFocus()
    }

    private fun showFavoritesSorting() {
        val ordered = favoriteEntries().toMutableList()
        if (ordered.isEmpty()) {
            toast("Сначала добавьте каналы в избранное")
            return
        }

        val dialog = android.app.Dialog(this)
        val screen = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(18), dp(14), dp(18), dp(14))
            setBackgroundColor(0xFF090D15.toInt())
        }
        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setBackgroundColor(0xFF111925.toInt())
        }
        left.addView(TextView(this).apply {
            text = "СОРТИРОВКА ОБЩЕГО ИЗБРАННОГО"
            textSize = 20f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(dp(8), dp(8), dp(8), dp(14))
        })
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = true
            addView(list)
        }
        left.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        val right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP
            setPadding(dp(20), dp(18), dp(12), dp(12))
            setBackgroundColor(0xFF151E2B.toInt())
        }
        right.addView(TextView(this@MainActivity).apply {
            text = "КАК ПОЛЬЗОВАТЬСЯ"
            textSize = 19f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(0, 0, 0, dp(18))
        })
        right.addView(TextView(this@MainActivity).apply {
            text = "ВВЕРХ / ВНИЗ — выбрать канал\n\nОК — начать перемещение\n\nВВЕРХ / ВНИЗ — изменить его позицию\n\nОК — завершить перемещение\n\nНАЗАД — сохранить и выйти"
            textSize = 17f
            setTextColor(0xFFD5DFEC.toInt())
            setLineSpacing(dp(3).toFloat(), 1f)
        })
        screen.addView(left, LinearLayout.LayoutParams(0, -1, 0.58f).apply { rightMargin = dp(12) })
        screen.addView(right, LinearLayout.LayoutParams(0, -1, 0.42f))

        var focusedIndex = 0
        var locked = false
        val rows = mutableListOf<TextView>()
        val movementStatus = TextView(this).apply {
            textSize = 16f
            setTextColor(0xFF7FE0A3.toInt())
            setPadding(0, dp(20), 0, 0)
        }
        right.addView(movementStatus)
        fun renderRows(focusIndex: Int) {
            list.removeAllViews()
            rows.clear()
            movementStatus.text = if (locked) {
                "● ПЕРЕМЕЩЕНИЕ ВКЛЮЧЕНО\n${ordered[focusedIndex].channel.name}\nПозиция: ${focusedIndex + 1} из ${ordered.size}\n\nИспользуйте ↑ / ↓"
            } else {
                "● РЕЖИМ ВЫБОРА\nНажмите ОК на канале, чтобы начать его перемещение."
            }
            ordered.forEachIndexed { index, channel ->
                val isMoving = locked && index == focusedIndex
                val isFocusedRow = index == focusIndex
                val row = TextView(this).apply {
                    text = when {
                        isMoving -> "⬆  ПЕРЕМЕЩАЕТСЯ  ⬇\n${index + 1}. [ПЛЕЙЛИСТ ${channel.slot}] ${channel.channel.name}"
                        isFocusedRow -> "➤  ВЫБРАНО\n${index + 1}. [ПЛЕЙЛИСТ ${channel.slot}] ${channel.channel.name}"
                        else -> "     ${index + 1}. [ПЛЕЙЛИСТ ${channel.slot}] ${channel.channel.name}"
                    }
                    textSize = if (isMoving) 17f else 16f
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(8), dp(10), dp(8))
                    minHeight = dp(if (isMoving) 66 else 54)
                    setTextColor(0xFFFFFFFF.toInt())
                    isFocusable = true
                    isFocusableInTouchMode = true
                    background = android.graphics.drawable.GradientDrawable().apply {
                        cornerRadius = dp(8).toFloat()
                        setColor(when {
                            isMoving -> 0xFF075D3A.toInt()
                            isFocusedRow -> 0xFF174F83.toInt()
                            else -> 0xFF1B2635.toInt()
                        })
                        setStroke(dp(if (isMoving) 4 else if (isFocusedRow) 3 else 1),
                            when {
                                isMoving -> 0xFF72FFB0.toInt()
                                isFocusedRow -> 0xFF62B6FF.toInt()
                                else -> 0xFF34445A.toInt()
                            })
                    }
                    setOnClickListener {
                        focusedIndex = index
                        locked = !locked
                        renderRows(index)
                    }
                    setOnKeyListener { _, keyCode, event ->
                        if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                        when (keyCode) {
                            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                                focusedIndex = index
                                locked = !locked
                                renderRows(index)
                                true
                            }
                            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                                val delta = if (keyCode == KeyEvent.KEYCODE_DPAD_UP) -1 else 1

                                if (!locked) {
                                    // Обычная навигация по списку: курсор явно перемещается
                                    // по каналам ещё до выбора канала для сортировки.
                                    val target = (index + delta).coerceIn(0, ordered.lastIndex)
                                    if (target != index) {
                                        focusedIndex = target
                                        renderRows(target)
                                    }
                                    true
                                } else {
                                    if (index != focusedIndex) return@setOnKeyListener false
                                    // Режим перемещения: меняем позицию зафиксированного канала.
                                    val target = (focusedIndex + delta).coerceIn(0, ordered.lastIndex)
                                    if (target != focusedIndex) {
                                        val item = ordered.removeAt(focusedIndex)
                                        ordered.add(target, item)
                                        focusedIndex = target
                                        renderRows(target)
                                    }
                                    true
                                }
                            }
                            else -> false
                        }
                    }
                }
                rows.add(row)
                list.addView(row)
            }
            rows.getOrNull(focusIndex.coerceIn(0, rows.lastIndex))?.requestFocus()
        }
        renderRows(0)

        dialog.setContentView(screen)
        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                saveFavoriteOrder(ordered.map { it.key })
                dialog.dismiss()
                true
            } else false
        }
        dialog.setOnDismissListener {
            saveFavoriteOrder(ordered.map { it.key })
        }
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.show()
        dialog.window?.setLayout(-1, -1)
        rows.firstOrNull()?.requestFocus()
    }

    private fun showCategorySettings(source: List<TvChannel>) {
        val allGroups = source.map { it.group }.distinct()
        val hidden = (prefs.getStringSet(
            "hidden_groups_${activePlaylistSlot}",
            if (activePlaylistSlot == 1) prefs.getStringSet("hidden_groups", emptySet()) else emptySet()
        ) ?: emptySet()).toMutableSet()
        val groupsToShow = (allGroups + hidden).distinct()
        if (groupsToShow.isEmpty()) {
            toast("В плейлисте нет категорий")
            return
        }

        // Отдельное стандартное диалоговое окно поверх меню OK.
        // Категории прокручиваются в ScrollView, кнопки остаются внизу окна.
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(12))
            setBackgroundColor(0xFF10141D.toInt())
        }
        panel.addView(label("Выберите категории, которые нужно показывать", 17f))

        val categoryScroll = ScrollView(this).apply {
            isFillViewport = true
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            isFocusable = false
        }
        val categoryBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val checks = linkedMapOf<String, CheckBox>()
        groupsToShow.forEach { group ->
            val check = CheckBox(this).apply {
                text = group
                textSize = 18f
                setTextColor(0xFFFFFFFF.toInt())
                buttonTintList = android.content.res.ColorStateList.valueOf(0xFF39D7FF.toInt())
                isChecked = group !in hidden
                setPadding(dp(8), dp(5), dp(8), dp(5))
                isFocusable = true
                isFocusableInTouchMode = true
                id = View.generateViewId()
                minHeight = dp(52)
            }
            checks[group] = check
            categoryBox.addView(check)
        }
        categoryScroll.addView(categoryBox)
        // Ограничиваем высоту списка по реальной высоте экрана,
        // чтобы заголовок и кнопки всегда оставались видимыми.
        val screenHeightDp = (resources.displayMetrics.heightPixels /
            resources.displayMetrics.density).toInt()
        val categoryListHeightDp = (screenHeightDp - 300).coerceIn(180, 440)
        panel.addView(categoryScroll, LinearLayout.LayoutParams(dp(620), dp(categoryListHeightDp)))

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, 0)
        }
        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle("Настройка категорий плейлиста")
            .setView(panel)
            .create()
        val cancel = button("Отмена", focusable = true) { dialog.dismiss() }
        val save = button("Сохранить", focusable = true) {
            val newHidden = checks.filterValues { !it.isChecked }.keys.toMutableSet()
            val filtered = source.filter { it.group !in newHidden }
            if (filtered.isEmpty()) {
                toast("Оставьте включённой хотя бы одну категорию")
                return@button
            }
            prefs.edit()
                .putStringSet("hidden_groups", newHidden)
                .putStringSet("hidden_groups_${activePlaylistSlot}", newHidden)
                .apply()
            dialog.dismiss()
            applyPlaylist(filtered, selectedChannel, reloadEpg = false)
        }
        actions.addView(cancel, LinearLayout.LayoutParams(0, dp(54), 1f).apply { marginEnd = dp(12) })
        actions.addView(save, LinearLayout.LayoutParams(0, dp(54), 1f))
        panel.addView(actions, LinearLayout.LayoutParams(dp(620), dp(66)))

        dialog.setOnShowListener {
            dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
            dialog.window?.setLayout(dp(700), android.view.WindowManager.LayoutParams.WRAP_CONTENT)
            categoryBox.post { checks.values.firstOrNull()?.requestFocus() ?: cancel.requestFocus() }
        }
        dialog.show()
        dialog.window?.setLayout(dp(700), android.view.WindowManager.LayoutParams.WRAP_CONTENT)
    }

    @Deprecated("Deprecated in Android")
    override fun onBackPressed() {
        if (channels.isNotEmpty() && browserVisible) {
            closeBrowser()
        } else if (channels.isNotEmpty() && prefs.getBoolean("back_opens_browser", true)) {
            showBrowser()
        } else if (channels.isNotEmpty()) {
            // При выключенной опции BACK оставляет эфир и показывает статус-бар
            // на выбранное в настройках время (3, 5 или 7 секунд).
            updatePlaybackBar()
            showPlaybackBarForConfiguredDuration()
        } else {
            super.onBackPressed()
        }
    }

    private fun selectFirstChannelInGroup() {
        selectedChannel = channelIndicesByGroup[groups.getOrNull(groupIndex)].orEmpty().firstOrNull() ?: 0
    }

    private fun statusText(value: String, size: Float) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(0xFFFFFFFF.toInt())
        setPadding(0, dp(2), dp(4), dp(2))
        gravity = Gravity.CENTER_VERTICAL
        includeFontPadding = false
    }

    private fun label(value: String, size: Float) = TextView(this).apply {
        text = value; textSize = size; setTextColor(-1); setPadding(12, 12, 12, 12)
    }

    private fun isDescendantOf(view: View, parent: android.view.ViewGroup): Boolean {
        var node: android.view.ViewParent? = view.parent
        while (node != null) {
            if (node === parent) return true
            node = node.parent
        }
        return false
    }

    private fun button(value: String, focusable: Boolean = false, action: () -> Unit) = Button(this).apply {
        text = value; isFocusable = focusable; isFocusableInTouchMode = focusable
        minHeight = dp(54); setTextColor(-1)
        setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xFF202A3A.toInt()))
        setOnClickListener { action() }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun toast(value: String) = Toast.makeText(this, value, Toast.LENGTH_LONG).show()

    override fun onStop() {
        super.onStop()
        persistLogNow()
    }

    override fun onDestroy() {
        statusHandler.removeCallbacks(hideStatusRunnable)
        statusHandler.removeCallbacks(longOkRunnable)
        statusHandler.removeCallbacks(bufferingWatchdogRunnable)
        statusHandler.removeCallbacks(epgStaleCheckRunnable)
        statusHandler.removeCallbacks(memoryLogRunnable)
        logEvent("Завершение приложения")
        persistLogNow()
        if (::player.isInitialized) player.release()
        super.onDestroy()
    }

}
