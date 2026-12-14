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
     * Потоково разбирает XMLTV и передаёт каждую подходящую передачу вызывающему коду.
     * Ненужные programme-элементы пропускаются целиком: для них не создаются строки,
     * не разбираются даты и не выделяются объекты EpgProgramme.
     */
    fun parseTo(
        xml: InputStream,
        wantedChannelIds: Set<String>? = null,
        wantedChannelNames: Set<String>? = null,
        onProgress: ((Long) -> Unit)? = null,
        onProgramme: (EpgProgramme) -> Unit
    ): Int {
        val progressInput = if (onProgress != null) CountingInputStream(xml, onProgress) else xml
        val parser = Xml.newPullParser()
        runCatching { parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false) }
        // XMLTV из реальных источников иногда содержит отдельные некорректные элементы.
        runCatching { parser.setFeature("http://xmlpull.org/v1/doc/features.html#relaxed", true) }
        parser.setInput(progressInput, null)
        val names = HashMap<String, MutableList<String>>()
        val wantedIds = wantedChannelIds.orEmpty().map { normalizeId(it) }.filter { it.isNotBlank() }.toSet()
        val wantedNames = wantedChannelNames.orEmpty().map { normalizeName(it) }.filter { it.isNotBlank() }.toSet()
        val filterEnabled = wantedIds.isNotEmpty() || wantedNames.isNotEmpty()
        val selectedChannelIds = wantedIds.toMutableSet()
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
        var count = 0

        while (parser.eventType != XmlPullParser.END_DOCUMENT && count < 750000) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "channel" -> {
                        event = "channel"
                        channelId = parser.getAttributeValue(null, "id") ?: ""
                    }
                    "programme" -> {
                        event = "programme"
                        channelId = parser.getAttributeValue(null, "channel") ?: ""
                        includeCurrentProgramme = !filterEnabled || normalizeId(channelId) in selectedChannelIds
                        if (!includeCurrentProgramme) {
                            // Быстро пролистываем весь элемент, не создавая текстовых буферов и дат.
                            skipElement(parser)
                            event = ""
                        } else {
                            start = parseXmltvTime(parser.getAttributeValue(null, "start"))
                            stop = parseXmltvTime(parser.getAttributeValue(null, "stop"))
                            title = ""
                            description = ""
                            inTitle = false
                            inDescription = false
                        }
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
                XmlPullParser.TEXT, XmlPullParser.CDSECT, XmlPullParser.ENTITY_REF -> {
                    val chunk = parser.text.orEmpty()
                    if (inDisplayName) displayName.append(chunk)
                    if (inTitle) titleText.append(chunk)
                    if (inDescription) descriptionText.append(chunk)
                }
                XmlPullParser.END_TAG -> when (parser.name) {
                    "display-name" -> if (inDisplayName) {
                        val name = displayName.toString().trim()
                        if (name.isNotEmpty()) {
                            names.getOrPut(channelId) { ArrayList(2) }.add(name)
                            if (normalizeName(name) in wantedNames) selectedChannelIds.add(normalizeId(channelId))
                        }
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
                    "channel" -> {
                        event = ""
                        inDisplayName = false
                    }
                    "programme" -> {
                        if (includeCurrentProgramme && channelId.isNotBlank() && title.isNotBlank() && start > 0L && stop > start) {
                            onProgramme(EpgProgramme(channelId, names[channelId]?.toList().orEmpty(), title, description, start, stop))
                            count++
                        }
                        event = ""
                        inTitle = false
                        inDescription = false
                    }
                }
            }
            parser.next()
        }
        return count
    }

    /** Совместимая обёртка для небольших тестов и вспомогательных вызовов. */
    fun parse(
        xml: InputStream,
        wantedChannelIds: Set<String>? = null,
        wantedChannelNames: Set<String>? = null,
        onProgress: ((Long) -> Unit)? = null
    ): List<EpgProgramme> {
        val result = ArrayList<EpgProgramme>()
        parseTo(xml, wantedChannelIds, wantedChannelNames, onProgress) { result.add(it) }
        return result
    }

    private fun skipElement(parser: XmlPullParser) {
        var currentDepth = 1
        while (currentDepth > 0) {
            when (parser.next()) {
                XmlPullParser.START_TAG -> currentDepth++
                XmlPullParser.END_TAG -> currentDepth--
                XmlPullParser.END_DOCUMENT -> return
            }
        }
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

    private fun normalizeName(value: String): String {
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
