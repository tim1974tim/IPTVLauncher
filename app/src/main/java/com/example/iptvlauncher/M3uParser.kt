package com.example.iptvlauncher

import java.net.URLDecoder

data class TvChannel(
    val name: String,
    val url: String,
    val group: String = "Без категории",
    val logo: String? = null,
    val tvgId: String? = null,
    /** HTTP-заголовки потока (User-Agent, Referer…) из #EXTVLCOPT, #KODIPROP или суффикса URL |Name=value. */
    val headers: Map<String, String> = emptyMap()
)

object M3uParser {
    private const val DEFAULT_GROUP = "Без категории"

    fun parse(text: String): List<TvChannel> {
        val result = ArrayList<TvChannel>()
        var name: String? = null
        var group: String? = null
        var extGroup: String? = null
        var logo: String? = null
        var tvgId: String? = null
        val pendingHeaders = LinkedHashMap<String, String>()

        text.removePrefix("\uFEFF").lineSequence().forEach { raw ->
            val line = raw.trim().removePrefix("\uFEFF")
            when {
                line.startsWith("#EXTINF", ignoreCase = true) -> {
                    val comma = findTitleSeparator(line)
                    val info = if (comma >= 0) line.substring(0, comma) else line
                    name = if (comma >= 0) line.substring(comma + 1).trim() else null
                    group = attr(info, "group-title")?.takeIf { it.isNotBlank() }
                    logo = attr(info, "tvg-logo")
                    tvgId = attr(info, "tvg-id")
                    extGroup = null
                    pendingHeaders.clear()
                }
                line.startsWith("#EXTGRP", ignoreCase = true) -> {
                    extGroup = line.substringAfter(':', "").trim().takeIf { it.isNotEmpty() }
                }
                line.startsWith("#EXTVLCOPT", ignoreCase = true) -> parseVlcOption(line, pendingHeaders)
                line.startsWith("#KODIPROP", ignoreCase = true) -> parseKodiProp(line, pendingHeaders)
                line.isNotEmpty() && !line.startsWith("#") -> {
                    // Формат Kodi/TiviMate: URL|User-Agent=...&Referer=...
                    val pipe = line.indexOf('|')
                    val hasInlineHeaders = pipe > 0 && line.indexOf('=', pipe) > pipe
                    val url = if (hasInlineHeaders) line.substring(0, pipe) else line
                    if (isStreamUrl(url)) {
                        val headers = LinkedHashMap<String, String>(pendingHeaders)
                        if (hasInlineHeaders) parseHeaderPairs(line.substring(pipe + 1), headers)
                        result += TvChannel(
                            name = name?.takeIf { it.isNotBlank() } ?: "Канал ${result.size + 1}",
                            url = url,
                            group = group ?: extGroup ?: DEFAULT_GROUP,
                            logo = logo,
                            tvgId = tvgId,
                            headers = if (headers.isEmpty()) emptyMap() else headers
                        )
                    }
                    name = null
                    group = null
                    extGroup = null
                    logo = null
                    tvgId = null
                    pendingHeaders.clear()
                }
            }
        }
        return result
    }

    private fun isStreamUrl(url: String): Boolean =
        url.startsWith("http://", true) || url.startsWith("https://", true) ||
            url.startsWith("rtmp://", true) || url.startsWith("rtsp://", true)

    private fun canonicalHeaderName(name: String): String = when (name.trim().lowercase()) {
        "user-agent", "useragent", "http-user-agent" -> "User-Agent"
        "referer", "referrer", "http-referer", "http-referrer" -> "Referer"
        "origin", "http-origin" -> "Origin"
        "cookie", "http-cookie" -> "Cookie"
        else -> name.trim()
    }

    /** #EXTVLCOPT:http-user-agent=... / http-referrer=... */
    private fun parseVlcOption(line: String, out: MutableMap<String, String>) {
        val body = line.substringAfter(':', "")
        val eq = body.indexOf('=')
        if (eq <= 0) return
        val key = body.substring(0, eq).trim().lowercase()
        val value = body.substring(eq + 1).trim()
        if (value.isEmpty()) return
        when (key) {
            "http-user-agent", "http-referrer", "http-referer", "http-origin", "http-cookie" ->
                out[canonicalHeaderName(key)] = value
        }
    }

    /** #KODIPROP:inputstream.adaptive.stream_headers=User-Agent=...&Referer=... */
    private fun parseKodiProp(line: String, out: MutableMap<String, String>) {
        val body = line.substringAfter(':', "")
        val eq = body.indexOf('=')
        if (eq <= 0) return
        val key = body.substring(0, eq).trim().lowercase()
        if (key.endsWith("stream_headers") || key.endsWith("manifest_headers")) {
            parseHeaderPairs(body.substring(eq + 1), out)
        }
    }

    /** Разбор строки вида Name=value&Name2=value2 (значения могут быть percent-encoded). */
    private fun parseHeaderPairs(text: String, out: MutableMap<String, String>) {
        for (piece in text.split('&')) {
            val eq = piece.indexOf('=')
            if (eq <= 0) continue
            val name = canonicalHeaderName(decode(piece.substring(0, eq)))
            val value = decode(piece.substring(eq + 1)).trim()
            if (name.isNotEmpty() && value.isNotEmpty()) out[name] = value
        }
    }

    private fun decode(value: String): String =
        try { URLDecoder.decode(value.replace("+", "%2B"), "UTF-8") } catch (_: Exception) { value }

    private fun findTitleSeparator(line: String): Int {
        var quoted = false
        var quote = ' '
        for (i in line.indices) {
            val c = line[i]
            if ((c == '"' || c == '\'') && (!quoted || c == quote)) {
                if (quoted) quoted = false else { quoted = true; quote = c }
            } else if (c == ',' && !quoted) return i
        }
        return -1
    }

    /** Значение атрибута key="..." без создания Regex на каждый вызов. */
    private fun attr(line: String, key: String): String? {
        var from = 0
        while (true) {
            val i = line.indexOf(key, from, ignoreCase = true)
            if (i < 0) return null
            from = i + key.length
            if (i > 0 && !line[i - 1].isWhitespace()) continue
            var j = from
            while (j < line.length && line[j].isWhitespace()) j++
            if (j >= line.length || line[j] != '=') continue
            j++
            while (j < line.length && line[j].isWhitespace()) j++
            if (j >= line.length) return null
            val quote = line[j]
            if (quote != '"' && quote != '\'') continue
            val end = line.indexOf(quote, j + 1)
            if (end < 0) return null
            return line.substring(j + 1, end)
        }
    }
}
