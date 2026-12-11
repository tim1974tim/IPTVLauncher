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
    /**
     * Разбирает XMLTV, сохраняя передачи только для каналов текущего плейлиста.
     * XMLTV может содержать сотни тысяч передач для тысяч каналов; глобальный
     * лимит без фильтрации обрезал файл до того, как парсер доходил до нужных ID.
     */
    fun parse(
        xml: InputStream,
        wantedChannelIds: Set<String>? = null,
        wantedChannelNames: Set<String>? = null
    ): List<EpgProgramme> {
        val parser = Xml.newPullParser()
        parser.setInput(xml, null)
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
                            start = parseXmltvTime(parser.getAttributeValue(null, "start"))
                            stop = parseXmltvTime(parser.getAttributeValue(null, "stop"))
                            title = ""
                            description = ""
                        }
                        "display-name" -> if (event == "channel") {
                            inDisplayName = true
                            displayName = StringBuilder()
                        }
                        "title" -> if (event == "programme") {
                            inTitle = true
                            titleText = StringBuilder()
                        }
                        "desc" -> if (event == "programme") {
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

    private fun normalizeId(value: String): String = value
        .replace("\uFEFF", "")
        .replace(Regex("[\u200B-\u200D\u2060\u00A0\\s]"), "")
        .trim().lowercase(Locale.ROOT)

    private fun normalizeName(value: String): String = value.lowercase(Locale.ROOT)
        .replace(Regex("[^\\p{L}\\p{N}]"), "")

    private fun parseXmltvTime(value: String?): Long {
        if (value.isNullOrBlank()) return 0L
        // XMLTV встречается как с классическим смещением +0300, так и с ISO-формой +03:00.
        // SimpleDateFormat ожидает для Z формат +0300, поэтому двоеточие удаляется.
        val text = value.trim().replace(Regex("([+-]\\d{2}):(\\d{2})$"), "$1$2")
        if (text.endsWith("Z", ignoreCase = true)) {
            val utcText = text.dropLast(1).trim()
            for (pattern in listOf("yyyyMMddHHmmss", "yyyyMMddHHmm")) {
                try {
                    val formatter = SimpleDateFormat(pattern, Locale.US).apply {
                        isLenient = false
                        timeZone = TimeZone.getTimeZone("UTC")
                    }
                    formatter.parse(utcText)?.let { return it.time }
                } catch (_: Exception) { }
            }
        }
        val patterns = listOf("yyyyMMddHHmmss Z", "yyyyMMddHHmm Z", "yyyyMMddHHmmss", "yyyyMMddHHmm")
        for (pattern in patterns) {
            try {
                val formatter = SimpleDateFormat(pattern, Locale.US).apply {
                    isLenient = false
                    if (!pattern.contains("Z")) timeZone = TimeZone.getDefault()
                }
                val parsed = formatter.parse(text) ?: continue
                return parsed.time
            } catch (_: Exception) { }
        }
        return 0L
    }
}
