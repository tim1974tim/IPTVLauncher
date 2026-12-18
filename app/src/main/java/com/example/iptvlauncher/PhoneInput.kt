package com.example.iptvlauncher

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.Collections

/**
 * Временный HTTP-сервер в локальной сети. Телефон открывает страницу по QR-коду и вводит адреса плейлиста.
 * Адрес содержит случайный токен, сервер одноразовый (после отправки формы закрывается) и работает,
 * только пока открыт диалог. Данные идут по обычному HTTP внутри домашней сети.
 */
class PhoneInputServer(
    private val slot: Int,
    private val onResult: (Map<String, String>) -> Unit
) {
    @Volatile private var server: ServerSocket? = null
    @Volatile private var running = false
    val token: String = ByteArray(8).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    var port: Int = 0
        private set

    fun start(): Boolean = try {
        val socket = ServerSocket(0)
        server = socket
        port = socket.localPort
        running = true
        Thread({ acceptLoop(socket) }, "phone-input-server").apply { isDaemon = true }.start()
        true
    } catch (_: Exception) {
        false
    }

    fun stop() {
        running = false
        runCatching { server?.close() }
        server = null
    }

    /** Адрес приставки в домашней сети (Ethernet предпочтительнее Wi-Fi). */
    fun localAddress(): String? {
        val candidates = ArrayList<Pair<String, String>>()
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
        for (nif in Collections.list(interfaces)) {
            if (!nif.isUp || nif.isLoopback) continue
            for (address in Collections.list(nif.inetAddresses)) {
                if (address is Inet4Address && !address.isLoopbackAddress && address.isSiteLocalAddress) {
                    val host = address.hostAddress ?: continue
                    candidates.add(nif.name to host)
                }
            }
        }
        return (candidates.firstOrNull { it.first.startsWith("eth") }
            ?: candidates.firstOrNull { it.first.startsWith("wlan") }
            ?: candidates.firstOrNull())?.second
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running) {
            val client = try { socket.accept() } catch (_: Exception) { break }
            try {
                client.soTimeout = 5_000
                handle(client)
            } catch (_: Exception) {
            } finally {
                runCatching { client.close() }
            }
        }
    }

    private fun handle(client: Socket) {
        val input = BufferedInputStream(client.getInputStream())
        val head = ByteArrayOutputStream()
        var state = 0
        while (head.size() < 16 * 1024) {
            val b = input.read()
            if (b < 0) break
            head.write(b)
            state = when {
                b == '\r'.code && (state == 0 || state == 2) -> state + 1
                b == '\n'.code && (state == 1 || state == 3) -> state + 1
                else -> 0
            }
            if (state == 4) break
        }
        val headerText = head.toString(Charsets.ISO_8859_1.name())
        val parts = headerText.lineSequence().firstOrNull().orEmpty().split(' ')
        if (parts.size < 2) return
        val method = parts[0]
        val path = parts[1].substringBefore('?')
        if (path != "/$token") {
            respond(client, "404 Not Found", "<h3>Не найдено</h3>")
            return
        }
        if (method == "GET") {
            respond(client, "200 OK", formPage())
            return
        }
        if (method == "POST") {
            val length = Regex("(?im)^content-length:\\s*(\\d+)").find(headerText)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val body = ByteArray(length.coerceIn(0, 32 * 1024))
            var read = 0
            while (read < body.size) {
                val n = input.read(body, read, body.size - read)
                if (n < 0) break
                read += n
            }
            val fields = parseForm(String(body, 0, read, Charsets.UTF_8))
            respond(client, "200 OK", "<meta name=viewport content='width=device-width,initial-scale=1'>" +
                "<body style='font-family:sans-serif;margin:24px'><h2>Готово</h2>" +
                "<p>Данные отправлены на приставку. Страницу можно закрыть.</p></body>")
            stop()
            onResult(fields)
            return
        }
        respond(client, "405 Method Not Allowed", "")
    }

    private fun parseForm(body: String): Map<String, String> {
        val allowed = setOf("url", "epg", "ua", "referer")
        val result = LinkedHashMap<String, String>()
        for (pair in body.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val key = URLDecoder.decode(pair.substring(0, eq), "UTF-8")
            val value = URLDecoder.decode(pair.substring(eq + 1), "UTF-8").trim()
            if (key in allowed && value.isNotEmpty()) result[key] = value
        }
        return result
    }

    private fun respond(client: Socket, status: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 $status\r\nContent-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\nConnection: close\r\nCache-Control: no-store\r\n\r\n"
        val out = client.getOutputStream()
        out.write(header.toByteArray(Charsets.ISO_8859_1))
        out.write(bytes)
        out.flush()
    }

    private fun formPage(): String = """
        <!doctype html><html lang="ru"><head><meta charset="utf-8">
        <meta name="viewport" content="width=device-width,initial-scale=1"><title>IPTV Launcher</title>
        <style>body{font-family:sans-serif;margin:16px;max-width:640px}label{display:block;margin-top:14px;font-weight:600}
        input{width:100%;box-sizing:border-box;padding:10px;font-size:16px;margin-top:4px}
        button{margin-top:22px;padding:12px 20px;font-size:17px}small{color:#666}</style></head><body>
        <h2>Плейлист $slot</h2>
        <form method="post" action="/$token">
        <label>Ссылка на плейлист (M3U)<input name="url" autocomplete="off" autocapitalize="off" inputmode="url"></label>
        <label>Ссылка на EPG (необязательно)<input name="epg" autocomplete="off" autocapitalize="off" inputmode="url"></label>
        <label>User-Agent (необязательно)<input name="ua" autocomplete="off" autocapitalize="off"></label>
        <label>Referer (необязательно)<input name="referer" autocomplete="off" autocapitalize="off" inputmode="url"></label>
        <button type="submit">Отправить на приставку</button></form>
        <p><small>Пустые поля не изменяют текущие значения.</small></p></body></html>
    """.trimIndent()
}

object PhoneInput {
    /** Показывает QR-код со ссылкой на страницу ввода; после отправки формы вызывает [onFields] в главном потоке. */
    fun showDialog(activity: Activity, slot: Int, onFields: (Map<String, String>) -> Unit) {
        val holder = arrayOfNulls<AlertDialog>(1)
        val server = PhoneInputServer(slot) { fields ->
            activity.runOnUiThread {
                holder[0]?.dismiss()
                onFields(fields)
            }
        }
        if (!server.start()) {
            android.widget.Toast.makeText(activity, "Не удалось запустить приём с телефона", android.widget.Toast.LENGTH_LONG).show()
            return
        }
        val address = server.localAddress()
        if (address == null) {
            server.stop()
            android.widget.Toast.makeText(activity, "Нет подключения к домашней сети (Wi-Fi или Ethernet)", android.widget.Toast.LENGTH_LONG).show()
            return
        }
        val link = "http://$address:${server.port}/${server.token}"
        val density = activity.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val qr = ImageView(activity).apply {
            setImageBitmap(qrBitmap(link, 560))
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.WHITE)
        }
        val hint = TextView(activity).apply {
            text = "Наведите камеру телефона на QR-код (телефон и приставка должны быть в одной сети).\n" +
                "Или откройте в браузере телефона:\n$link"
            textSize = 15f
            setTextColor(0xFFE5EAF2.toInt())
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, 0)
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(16), dp(24), dp(8))
            addView(qr, LinearLayout.LayoutParams(dp(260), dp(260)))
            addView(hint, LinearLayout.LayoutParams(-1, -2))
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle("Ввод с телефона: плейлист $slot")
            .setView(box)
            .setNegativeButton("Отмена", null)
            .setOnDismissListener { server.stop() }
            .create()
        holder[0] = dialog
        dialog.show()
        Handler(Looper.getMainLooper()).postDelayed({
            if (dialog.isShowing) dialog.dismiss()
        }, 10 * 60 * 1000L)
    }

    private fun qrBitmap(text: String, size: Int): Bitmap {
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 2))
        val pixels = IntArray(size * size)
        for (y in 0 until size) {
            for (x in 0 until size) {
                pixels[y * size + x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
            }
        }
        return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
    }
}
