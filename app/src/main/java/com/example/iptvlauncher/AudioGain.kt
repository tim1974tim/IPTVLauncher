package com.example.iptvlauncher

import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.pow

/**
 * Усиление PCM-звука в децибелах. Работает для 16-битного и float PCM (после FFmpeg-декодера AC3/AAC).
 * Пики, выходящие за 85 % шкалы, сглаживаются, чтобы усиление не давало резкого «клиппинга».
 * Другие форматы проходят без изменений (процессор неактивен).
 */
@UnstableApi
class GainAudioProcessor : BaseAudioProcessor() {
    @Volatile private var gainLinear = 1f
    @Volatile private var enabled = false
    private var encoding = C.ENCODING_INVALID

    /**
     * Задаёт усиление. При 0 дБ процессор выключен (не участвует в тракте и не нагружает процессор).
     * Возвращает true, если он включился или выключился: это вступает в силу при следующей настройке
     * звукового тракта (смена канала или перезапуск потока).
     */
    fun setGainDb(db: Float): Boolean {
        gainLinear = 10f.pow(db / 20f)
        val shouldBeEnabled = db != 0f
        val changed = shouldBeEnabled != enabled
        enabled = shouldBeEnabled
        return changed
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        encoding = inputAudioFormat.encoding
        if (!enabled) return AudioProcessor.AudioFormat.NOT_SET
        return if (encoding == C.ENCODING_PCM_16BIT || encoding == C.ENCODING_PCM_FLOAT) {
            inputAudioFormat
        } else {
            AudioProcessor.AudioFormat.NOT_SET
        }
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val size = inputBuffer.remaining()
        if (size == 0) return
        val output = replaceOutputBuffer(size)
        val gain = gainLinear
        if (gain == 1f) {
            output.put(inputBuffer)
        } else {
            val input = inputBuffer.duplicate().order(ByteOrder.nativeOrder())
            output.order(ByteOrder.nativeOrder())
            if (encoding == C.ENCODING_PCM_16BIT) {
                while (input.remaining() >= 2) output.putShort(scale16(input.short, gain))
            } else {
                while (input.remaining() >= 4) output.putFloat(softLimit(input.float * gain, 1f))
            }
            inputBuffer.position(inputBuffer.limit())
        }
        output.flip()
    }

    private fun scale16(sample: Short, gain: Float): Short {
        val limited = softLimit(sample * gain, 32767f)
        return limited.toInt().coerceIn(-32768, 32767).toShort()
    }

    private fun softLimit(value: Float, full: Float): Float {
        val knee = full * 0.85f
        val magnitude = abs(value)
        if (magnitude <= knee) return value
        val over = (magnitude - knee) / (full - knee)
        val limited = knee + (full - knee) * (over / (1f + over))
        return if (value < 0f) -limited else limited
    }
}

/** Настройки усиления: общее для всех каналов и добавка для отдельного канала. */
object AudioGainSettings {
    val GLOBAL_OPTIONS = intArrayOf(0, 3, 6, 9, 12)
    val CHANNEL_OPTIONS = intArrayOf(-6, -3, 0, 3, 6, 9)
    private const val MAX_TOTAL_DB = 18

    fun global(prefs: SharedPreferences): Int = prefs.getInt("audio_gain_db", 0).coerceIn(0, 12)

    private fun channelKey(url: String) = "audio_gain_ch_" + Integer.toHexString(url.hashCode())

    fun channel(prefs: SharedPreferences, url: String?): Int =
        if (url == null) 0 else prefs.getInt(channelKey(url), 0).coerceIn(-6, 9)

    fun setChannel(prefs: SharedPreferences, url: String, db: Int) {
        val editor = prefs.edit()
        if (db == 0) editor.remove(channelKey(url)) else editor.putInt(channelKey(url), db)
        editor.apply()
    }

    /** Итоговое усиление канала: общее + добавка канала, не больше +18 дБ. */
    fun effective(prefs: SharedPreferences, url: String?): Float =
        (global(prefs) + channel(prefs, url)).coerceIn(-12, MAX_TOTAL_DB).toFloat()

    fun format(db: Int): String = when {
        db > 0 -> "+$db дБ"
        db < 0 -> "$db дБ"
        else -> "0 дБ"
    }

    fun showPicker(context: Context, title: String, options: IntArray, current: Int, onPick: (Int) -> Unit) {
        val labels = options.map { format(it) }.toTypedArray()
        val checked = options.indexOf(current).coerceAtLeast(0)
        AlertDialog.Builder(context)
            .setTitle(title)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                dialog.dismiss()
                onPick(options[which])
            }
            .setNegativeButton("Отмена", null)
            .show()
    }
}
