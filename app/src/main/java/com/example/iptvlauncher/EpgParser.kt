package com.example.iptvlauncher

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.io.InputStream

data class EpgProgramme(
    val channelId: String,
    val channelNames: List<String>,
    val title: String,
    val description: String = "",
    val startMillis: Long,
    val endMillis: Long
) {
    fun timeRange(): String {
        val formatter = SimpleDateFormat("HH:mm", Locale.getDefault())
        return "${formatter.format(startMillis)}–${formatter.format(endMillis)}"
    }
}

object EpgParser {
    // XMLTV files can contain hundreds of thousands of programme timestamps.
    // Reusing formatters avoids creating several SimpleDateFormat instances and
    // regex objects for every start/stop value on low-powered TV boxes.
    private val timestampFormatters = ThreadLocal.withInitial {
        arrayOf(
            SimpleDateFormat("yyyyMMddHHmmss Z", Locale.US),
            SimpleDateFormat("yyyyMMddHHmm Z", Locale.US),
            SimpleDateFormat("yyyyMMddHHmmss", Locale.US),
            SimpleDateFormat("yyyyMMddHHmm", Locale.US),
            SimpleDateFormat("yyyyMMddHHmmss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") },
            SimpleDateFormat("yyyyMMddHHmm", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        ).onEach { it.isLenient = false }
    }

    /**
     * Разбирает XMLTV, сохраняя передачи только для каналов текущего плейлиста.
     * XMLTV может содержать сотни тысяч передач для тысяч каналов; глобальный
     * лимит без фильтрации обрезал файл до того, как парсер доходил до нужных ID.
     */
    fun parse(
        xml: InputStream,
        wantedChannelIds: Set<String>? = null,
        wantedChannelNames: Set<String>? = null,
        onProgress: ((Long) -> Unit)? = null
    ): List<EpgProgramme> {
        val progressInput = if (onProgress != null) CountingInputStream(xml, onProgress) else xml
        val parser = Xml.newPullParser()
        parser.setInput(progressInput, null)
        val names = mutableMapOf<String, MutableList<String>>()
        val wantedIds = wantedChannelIds.orEmpty().map { normalizeId(it) }.filter { it.isNotBlank() }.toSet()
        val wantedNames = wantedChannelNames.orEmpty().map { normalizeName(it) }.filter { it.isNotBlank() }.toSet()
        val filterEnabled = wantedIds.isNotEmpty() || wantedNames.isNotEmpty()
        val selectedChannelIds = wantedIds.toMutableSet()
        val result = mutableListOf<EpgProgramme>()
        var event = ""
        var channelId = ""
        var start = 0L
        var stop = 0L
        var title = ""
        var description = ""
        var inDescription = false
        var descriptionText = StringBuilder()
        var inDisplayName = false
        var inTitle = false
        var includeCurrentProgramme = true
        var displayName = StringBuilder()
        var titleText = StringBuilder()
        // После фильтрации сохраняются только передачи каналов активного плейлиста.
        while (parser.eventType != XmlPullParser.END_DOCUMENT && result.size < 750000) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "channel" -> {
                            event = "channel"
                            channelId = parser.getAttributeValue(null, "id") ?: ""
                        }
                        "programme" -> {
                            event = "programme"
                            channelId = parser.getAttributeValue(null, "channel") ?: ""
                            includeCurrentProgramme = !filterEnabled || normalizeId(channelId) in selectedChannelIds
                            // Не разбираем даты у передач каналов, которых нет в плейлисте.
                            // На больших XMLTV это экономит сотни тысяч операций форматирования.
                            if (includeCurrentProgramme) {
                                start = parseXmltvTime(parser.getAttributeValue(null, "start"))
                                stop = parseXmltvTime(parser.getAttributeValue(null, "stop"))
                            } else {
                                start = 0L
                                stop = 0L
                            }
                            title = ""
                            description = ""
                        }
                        "display-name" -> if (event == "channel") {
                            inDisplayName = true
                            displayName = StringBuilder()
                        }
                        "title" -> if (event == "programme" && includeCurrentProgramme) {
                            inTitle = true
                            titleText = StringBuilder()
                        }
                        "desc" -> if (event == "programme" && includeCurrentProgramme) {
                            inDescription = true
                            descriptionText = StringBuilder()
                        }
                    }
                }
                XmlPullParser.TEXT, XmlPullParser.CDSECT, XmlPullParser.ENTITY_REF -> {
                    val chunk = parser.text.orEmpty()
                    if (inDisplayName) displayName.append(chunk)
                    if (inTitle) titleText.append(chunk)
                    if (inDescription) descriptionText.append(chunk)
                }
                XmlPullParser.END_TAG -> {
                    when (parser.name) {
                        "display-name" -> if (inDisplayName) {
                            val name = displayName.toString().trim()
                            names.getOrPut(channelId) { mutableListOf() }.add(name)
                            if (normalizeName(name) in wantedNames) selectedChannelIds.add(normalizeId(channelId))
                            inDisplayName = false
                        }
                        "title" -> if (inTitle) {
                            title = titleText.toString().trim()
                            inTitle = false
                        }
                        "desc" -> if (inDescription) {
                            description = descriptionText.toString().trim()
                            inDescription = false
                        }
                        "channel" -> event = ""
                        "programme" -> {
                            if (includeCurrentProgramme && channelId.isNotBlank() && title.isNotBlank() && start > 0L && stop > start) {
                                result += EpgProgramme(channelId, names[channelId]?.toList().orEmpty(), title, description, start, stop)
                            }
                            event = ""
                        }
                    }
                }
            }
            parser.next()
        }
        return result
    }

    /** Counts decompressed XML bytes consumed by XmlPullParser and reports in 1 MiB steps. */
    private class CountingInputStream(
        input: InputStream,
        private val onProgress: (Long) -> Unit
    ) : java.io.FilterInputStream(input) {
        private var total = 0L
        private var lastReported = 0L

        override fun read(): Int {
            val value = super.read()
            if (value >= 0) report(1)
            return value
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val count = super.read(buffer, offset, length)
            if (count > 0) report(count.toLong())
            return count
        }

        private fun report(count: Long) {
            total += count
            if (total - lastReported >= 1024L * 1024L) {
                lastReported = total
                onProgress(total)
            }
        }
    }

    private fun normalizeId(value: String): String = buildString(value.length) {
        for (char in value) {
            if (char != '\uFEFF' && char != '\u200B' && char != '\u200C' &&
                char != '\u200D' && char != '\u2060' && char != '\u00A0' && !char.isWhitespace()) {
                append(char.lowercaseChar())
            }
        }
    }

    private fun normalizeName(value: String): String = buildString(value.length) {
        for (char in value.lowercase(Locale.ROOT)) {
            if (char.isLetterOrDigit()) append(char)
        }
    }

    private fun parseXmltvTime(value: String?): Long {
        if (value.isNullOrBlank()) return 0L
        var text = value.trim()
        val utc = text.endsWith("Z", ignoreCase = true)
        if (utc) text = text.dropLast(1)
        // XMLTV commonly uses +0300; some sources use ISO +03:00.
        if (text.length >= 6 && text[text.length - 3] == ':' &&
            (text[text.length - 6] == '+' || text[text.length - 6] == '-')) {
            text = text.removeRange(text.length - 3, text.length - 2)
        }
        val formatters = timestampFormatters.get()
        val candidates = when {
            utc -> if (text.length == 14) intArrayOf(4) else intArrayOf(5)
            text.length >= 16 && (text[text.length - 5] == '+' || text[text.length - 5] == '-') ->
                if (text.length >= 20) intArrayOf(0) else intArrayOf(1)
            else -> if (text.length >= 14) intArrayOf(2, 0) else intArrayOf(3, 1)
        }
        for (index in candidates) {
            try {
                formatters[index].parse(text)?.let { return it.time }
            } catch (_: Exception) { }
        }
        return 0L
    }
}
