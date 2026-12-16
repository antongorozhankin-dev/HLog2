package net.slvrprojects.hlog2.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Collections
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Tiny HTTP server for downloading recorded samples from a PC over a local
 * network (same Wi-Fi, phone hotspot or USB tethering). No internet is used.
 */
class LocalSampleServer(
    private val dir: File,
) {

    data class Status(
        val running: Boolean = false,
        val urls: List<String> = emptyList(),
        val port: Int = 0,
        val error: String? = null,
    )

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    private val lock = Any()
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    @Volatile
    private var active = false

    fun start() {
        synchronized(lock) {
            if (active) return
            try {
                val socket = bindSocket()
                serverSocket = socket
                active = true
                val port = socket.localPort
                _status.value = Status(
                    running = true,
                    urls = buildUrls(port),
                    port = port,
                )
                acceptThread = Thread(
                    { acceptLoop(socket) },
                    "hlog2-local-export",
                ).apply {
                    isDaemon = true
                    start()
                }
            } catch (error: Throwable) {
                closeQuietly(serverSocket)
                serverSocket = null
                acceptThread = null
                active = false
                _status.value = Status(
                    running = false,
                    error = error.message?.takeIf { it.isNotBlank() }
                        ?: error.javaClass.simpleName,
                )
            }
        }
    }

    fun refreshAddresses() {
        synchronized(lock) {
            val socket = serverSocket ?: return
            if (!active) return
            _status.value = Status(
                running = true,
                urls = buildUrls(socket.localPort),
                port = socket.localPort,
            )
        }
    }

    fun stop() {
        val socket: ServerSocket?
        val worker: Thread?
        synchronized(lock) {
            if (!active && serverSocket == null) return
            active = false
            socket = serverSocket
            worker = acceptThread
            serverSocket = null
            acceptThread = null
        }
        closeQuietly(socket)
        worker?.interrupt()
        _status.value = Status()
    }

    private fun bindSocket(): ServerSocket {
        var lastError: Throwable? = null
        for (port in PREFERRED_PORTS) {
            val socket = ServerSocket()
            try {
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(port))
                return socket
            } catch (error: Throwable) {
                closeQuietly(socket)
                lastError = error
            }
        }
        throw lastError ?: IOException("No available port")
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (active && !socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (_: SocketException) {
                break
            } catch (_: Throwable) {
                if (!active) break
                continue
            }
            try {
                handleClient(client)
            } catch (_: Throwable) {
                // A broken client connection must not stop the export server.
            } finally {
                closeQuietly(client)
            }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.soTimeout = SOCKET_TIMEOUT_MS
        val input = BufferedInputStream(socket.getInputStream())
        val requestLine = readLine(input) ?: return
        while (true) {
            val header = readLine(input) ?: break
            if (header.isEmpty()) break
        }
        val parts = requestLine.split(' ')
        if (parts.size < 2) {
            sendText(socket, 400, "Bad Request")
            return
        }
        val method = parts[0].uppercase(Locale.US)
        if (method != "GET" && method != "HEAD") {
            sendText(socket, 405, "Method Not Allowed")
            return
        }
        val headOnly = method == "HEAD"
        val path = parts[1].substringBefore('?').substringBefore('#')
        when {
            path == "/" || path == "/index.html" -> sendHtml(socket, buildPage(), headOnly)
            path == "/all.zip" -> sendZip(socket, headOnly)
            path.startsWith("/file/") -> {
                val rawName = path.removePrefix("/file/")
                val name = runCatching { URLDecoder.decode(rawName, "UTF-8") }.getOrNull()
                if (name == null) {
                    sendText(socket, 404, "Not Found")
                } else {
                    sendFile(socket, name, headOnly)
                }
            }

            else -> sendText(socket, 404, "Not Found")
        }
    }

    private fun buildPage(): String {
        val files = exportFiles()
        val wavs = files.filter { it.extension.equals("wav", ignoreCase = true) }
        val totalBytes = files.sumOf { it.length() }
        val rows = if (wavs.isEmpty()) {
            "<p class=\"empty\">Семплов пока нет.</p>"
        } else {
            wavs.joinToString("\n") { wav ->
                val sidecar = File(dir, wav.nameWithoutExtension + ".json")
                    .takeIf { it.isFile && isSafeExportFileName(it.name) }
                val jsonLink = sidecar?.let {
                    " · <a href=\"file/${encodeSegment(it.name)}\">JSON</a>"
                }.orEmpty()
                """
                <div class="row">
                  <div class="name">${htmlEscape(wav.name)}</div>
                  <div class="meta">${formatBytes(wav.length())}</div>
                  <div class="links">
                    <a class="button" href="file/${encodeSegment(wav.name)}">Скачать WAV</a>$jsonLink
                  </div>
                </div>
                """.trimIndent()
            }
        }
        val allZip = if (wavs.isEmpty()) {
            ""
        } else {
            """
            <div class="top">
              <a class="button primary" href="all.zip">Скачать все семплы одним ZIP</a>
              <div class="summary">Файлов: ${files.size} · всего ${formatBytes(totalBytes)}</div>
            </div>
            """.trimIndent()
        }
        return """
            <!DOCTYPE html>
            <html lang="ru">
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width, initial-scale=1">
              <title>Hlog2 — семплы на ПК</title>
              <style>
                body { font-family: system-ui, sans-serif; margin: 0; padding: 20px; background: #111; color: #eee; }
                h1 { font-size: 22px; margin: 0 0 6px; }
                .hint { color: #aaa; font-size: 14px; margin-bottom: 18px; }
                .top { margin-bottom: 18px; padding: 14px; border-radius: 10px; background: #1c1c1c; }
                .button { display: inline-block; padding: 8px 12px; border-radius: 8px; background: #2a2a2a; color: #8fc8ff; text-decoration: none; }
                .button.primary { background: #246b4a; color: #fff; margin-bottom: 8px; }
                .summary { color: #aaa; font-size: 13px; }
                .row { padding: 12px; border-radius: 10px; background: #1c1c1c; margin-bottom: 10px; }
                .name { font-family: ui-monospace, monospace; word-break: break-all; }
                .meta { color: #aaa; font-size: 13px; margin: 4px 0 8px; }
                .links a:not(.button) { color: #8fc8ff; margin-left: 6px; }
                .empty { color: #aaa; }
              </style>
            </head>
            <body>
              <h1>Hlog2 — семплы на ПК</h1>
              <div class="hint">Локальная передача без интернета. Не закрывайте приложение на телефоне до окончания скачивания.</div>
              $allZip
              $rows
            </body>
            </html>
        """.trimIndent()
    }

    private fun exportFiles(): List<File> = dir.listFiles()
        ?.filter { it.isFile && isSafeExportFileName(it.name) }
        ?.sortedWith(compareByDescending<File> { it.extension.equals("wav", ignoreCase = true) }
            .thenBy { it.name })
        ?: emptyList()

    private fun sendHtml(socket: Socket, html: String, headOnly: Boolean) {
        val body = html.toByteArray(Charsets.UTF_8)
        val output = socket.getOutputStream()
        writeHeaders(
            output = output,
            code = 200,
            contentType = "text/html; charset=utf-8",
            contentLength = body.size.toLong(),
        )
        if (!headOnly) output.write(body)
        output.flush()
    }

    private fun sendText(socket: Socket, code: Int, message: String) {
        val body = message.toByteArray(Charsets.UTF_8)
        val output = socket.getOutputStream()
        writeHeaders(
            output = output,
            code = code,
            contentType = "text/plain; charset=utf-8",
            contentLength = body.size.toLong(),
        )
        output.write(body)
        output.flush()
    }

    private fun sendFile(socket: Socket, name: String, headOnly: Boolean) {
        if (!isSafeExportFileName(name)) {
            sendText(socket, 404, "Not Found")
            return
        }
        val file = File(dir, name)
        val expectedParent = dir.canonicalFile
        if (!file.isFile || file.canonicalFile.parentFile != expectedParent) {
            sendText(socket, 404, "Not Found")
            return
        }
        val contentType = if (name.endsWith(".wav", ignoreCase = true)) {
            "audio/wav"
        } else {
            "application/json; charset=utf-8"
        }
        val output = socket.getOutputStream()
        writeHeaders(
            output = output,
            code = 200,
            contentType = contentType,
            contentLength = file.length(),
            extra = "Content-Disposition: attachment; filename=\"$name\"\r\n",
        )
        if (!headOnly) {
            file.inputStream().use { input -> input.copyTo(output) }
        }
        output.flush()
    }

    private fun sendZip(socket: Socket, headOnly: Boolean) {
        val wavs = exportFiles().filter { it.extension.equals("wav", ignoreCase = true) }
        if (wavs.isEmpty()) {
            sendText(socket, 404, "No samples")
            return
        }
        val files = exportFiles()
        val zipName = "hlog2_samples_${System.currentTimeMillis()}.zip"
        val output = socket.getOutputStream()
        writeHeaders(
            output = output,
            code = 200,
            contentType = "application/zip",
            contentLength = null,
            extra = "Content-Disposition: attachment; filename=\"$zipName\"\r\n",
        )
        if (headOnly) {
            output.flush()
            return
        }
        ZipOutputStream(BufferedOutputStream(output)).use { zip ->
            for (file in files) {
                zip.putNextEntry(ZipEntry(file.name))
                file.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
            zip.finish()
        }
        output.flush()
    }

    private fun writeHeaders(
        output: OutputStream,
        code: Int,
        contentType: String,
        contentLength: Long?,
        extra: String = "",
    ) {
        val reason = when (code) {
            200 -> "OK"
            400 -> "Bad Request"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            else -> "Error"
        }
        val headers = buildString {
            append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            if (contentLength != null) {
                append("Content-Length: ").append(contentLength).append("\r\n")
            }
            append("Connection: close\r\n")
            append("Cache-Control: no-store\r\n")
            append(extra)
            append("\r\n")
        }
        output.write(headers.toByteArray(Charsets.US_ASCII))
    }

    private fun readLine(input: InputStream): String? {
        val builder = StringBuilder()
        while (true) {
            val byte = input.read()
            if (byte == -1) return if (builder.isEmpty()) null else builder.toString()
            if (byte == '\n'.code) {
                if (builder.isNotEmpty() && builder.last() == '\r') {
                    builder.setLength(builder.length - 1)
                }
                return builder.toString()
            }
            if (builder.length >= MAX_LINE_LENGTH) return null
            builder.append(byte.toChar())
        }
    }

    private fun buildUrls(port: Int): List<String> =
        localIpv4Addresses().map { "http://$it:$port" }

    private fun formatBytes(bytes: Long): String = when {
        bytes < 1024 -> "$bytes Б"
        bytes < 1024 * 1024 -> String.format(Locale.US, "%.1f КБ", bytes / 1024.0)
        else -> String.format(Locale.US, "%.1f МБ", bytes / (1024.0 * 1024.0))
    }

    companion object {
        private val PREFERRED_PORTS = listOf(8080, 8081, 8088, 0)
        private const val MAX_LINE_LENGTH = 4096
        private const val SOCKET_TIMEOUT_MS = 15_000

        internal fun isSafeExportFileName(name: String): Boolean {
            if (name.isEmpty() || name.length > 180) return false
            if (name == "." || name == "..") return false
            if (name.any {
                    it == '/' || it == '\\' || it == '"' || it.isISOControl()
                }
            ) {
                return false
            }
            val lower = name.lowercase(Locale.US)
            return lower.endsWith(".wav") || lower.endsWith(".json")
        }

        private fun encodeSegment(name: String): String =
            URLEncoder.encode(name, "UTF-8").replace("+", "%20")

        private fun htmlEscape(value: String): String = value
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")

        private fun localIpv4Addresses(): List<String> {
            val candidates = mutableListOf<Pair<Int, String>>()
            val interfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull()
                ?: return emptyList()
            for (iface in Collections.list(interfaces)) {
                val ifaceName = iface.name.lowercase(Locale.US)
                if (!iface.isUp || iface.isLoopback) continue
                if (ifaceName.startsWith("rmnet") ||
                    ifaceName.startsWith("ccmni") ||
                    ifaceName.startsWith("pdp") ||
                    ifaceName.startsWith("tun") ||
                    ifaceName.startsWith("ppp") ||
                    ifaceName.startsWith("dummy")
                ) {
                    continue
                }
                val priority = when {
                    ifaceName.startsWith("wlan") || ifaceName.startsWith("wifi") -> 0
                    ifaceName.startsWith("ap") || ifaceName.startsWith("swlan") -> 1
                    ifaceName.startsWith("rndis") || ifaceName.startsWith("usb") -> 2
                    ifaceName.startsWith("eth") -> 3
                    else -> 4
                }
                for (address in Collections.list(iface.inetAddresses)) {
                    if (address !is Inet4Address) continue
                    if (address.isLoopbackAddress || address.isLinkLocalAddress) continue
                    if (!address.isSiteLocalAddress) continue
                    val ip = address.hostAddress ?: continue
                    candidates += priority to ip
                }
            }
            return candidates
                .distinctBy { it.second }
                .sortedWith(compareBy<Pair<Int, String>> { it.first }.thenBy { it.second })
                .map { it.second }
        }

        private fun closeQuietly(closeable: java.io.Closeable?) {
            try {
                closeable?.close()
            } catch (_: Throwable) {
                // Ignore cleanup errors.
            }
        }
    }
}
