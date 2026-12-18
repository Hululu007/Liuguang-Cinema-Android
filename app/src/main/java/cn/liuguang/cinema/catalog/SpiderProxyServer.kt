package cn.liuguang.cinema.catalog

import cn.liuguang.cinema.data.absolute
import cn.liuguang.cinema.data.web
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLDecoder
import java.util.concurrent.Executors

data class ProxyReply(
    val status: Int = 200,
    val contentType: String = "application/octet-stream",
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray = ByteArray(0)
)

/** Loopback HTTP proxy for CatVod proxy:// URLs. It forwards requests to the verified
 * spider and rewrites HLS playlists so relative segments resolve against the upstream. */
class SpiderProxyServer(private val handler: (Map<String, String>, Map<String, String>) -> ProxyReply?) : Closeable {
    @Volatile private var server: ServerSocket? = null
    @Volatile var port: Int = 0
        private set
    private val workers = Executors.newFixedThreadPool(16) { runnable ->
        Thread(runnable, "spider-proxy").apply { isDaemon = true }
    }

    @Synchronized fun start(): Int {
        server?.let { return port }
        val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        port = socket.localPort
        server = socket
        Thread({ acceptLoop(socket) }, "spider-proxy-accept").apply { isDaemon = true }.start()
        return port
    }

    fun map(url: String): String = map(url, start())

    private fun acceptLoop(socket: ServerSocket) {
        while (!socket.isClosed) {
            val client = try { socket.accept() } catch (_: Exception) { break }
            if (!client.inetAddress.isLoopbackAddress) { runCatching { client.close() }; continue }
            try { workers.execute { handle(client) } } catch (_: Exception) { runCatching { client.close() } }
        }
    }

    private fun handle(client: java.net.Socket) {
        client.use { socket ->
            socket.soTimeout = 8000
            val input = BufferedInputStream(socket.getInputStream())
            val requestLine = readLine(input, 8192) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val target = parts[1]
            val headers = linkedMapOf<String, String>()
            var total = 0
            while (true) {
                val line = readLine(input, 8192) ?: break
                if (line.isEmpty()) break
                total += line.length
                if (total > 32768) return
                val at = line.indexOf(':')
                if (at > 0) headers[line.substring(0, at).trim().lowercase()] = line.substring(at + 1).trim()
            }
            if (method !in setOf("GET", "HEAD")) {
                writeResponse(socket.getOutputStream(), ProxyReply(405, "text/plain; charset=utf-8", body = "Method Not Allowed".toByteArray()), false)
                return
            }
            val path = target.substringBefore('?').substringBefore('#')
            if (path != "/proxy" && !path.startsWith("/proxy/")) {
                writeResponse(socket.getOutputStream(), ProxyReply(404, "text/plain; charset=utf-8", body = "Not Found".toByteArray()), method == "HEAD")
                return
            }
            val query = target.substringAfter('?', "")
            if (query.length > 16384) {
                writeResponse(socket.getOutputStream(), ProxyReply(414, "text/plain; charset=utf-8", body = "URI Too Long".toByteArray()), method == "HEAD")
                return
            }
            val params = parseQuery(query)
            val reply = try { handler(params, headers) } catch (_: Exception) { null }
                ?: ProxyReply(404, "text/plain; charset=utf-8", body = "Not Found".toByteArray())
            val body = rewriteBody(reply, params)
            val adjusted = if (body === reply.body) reply else reply.copy(body = body)
            writeResponse(socket.getOutputStream(), adjusted, method == "HEAD")
        }
    }

    private fun rewriteBody(reply: ProxyReply, params: Map<String, String>): ByteArray {
        val isPlaylist = reply.contentType.contains("mpegurl", true) ||
            reply.body.size >= 7 && String(reply.body, 0, minOf(7, reply.body.size), Charsets.ISO_8859_1) == "#EXTM3U"
        if (!isPlaylist) return reply.body
        val text = String(reply.body, Charsets.UTF_8)
        val base = params["url"] ?: params["base"] ?: params["ext"] ?: ""
        return rewriteM3u8(text, base, port, params["site"].orEmpty()).toByteArray(Charsets.UTF_8)
    }

    private fun writeResponse(out: OutputStream, reply: ProxyReply, headOnly: Boolean) {
        val status = reply.status.coerceIn(100, 599)
        val builder = StringBuilder("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n")
        val contentType = reply.contentType.takeIf { safeValue(it) && it.isNotBlank() } ?: "application/octet-stream"
        builder.append("Content-Type: ").append(contentType).append("\r\n")
        for ((name, value) in reply.headers) {
            val lower = name.lowercase()
            if (lower in setOf("connection", "content-length", "transfer-encoding", "content-type")) continue
            if (!safeName(name) || !safeValue(value)) continue
            builder.append(name).append(": ").append(value).append("\r\n")
        }
        builder.append("Content-Length: ").append(reply.body.size).append("\r\n")
        builder.append("Connection: close\r\n\r\n")
        out.write(builder.toString().toByteArray(Charsets.ISO_8859_1))
        if (!headOnly && reply.body.isNotEmpty()) out.write(reply.body)
        out.flush()
    }

    private fun readLine(input: BufferedInputStream, limit: Int): String? {
        val buffer = StringBuilder()
        while (true) {
            val value = input.read()
            if (value < 0) return if (buffer.isEmpty()) null else buffer.toString()
            val c = value.toChar()
            if (c == '\n') return buffer.toString().trimEnd('\r')
            if (c == '\r') continue
            if (buffer.length >= limit) return null
            buffer.append(c)
        }
    }

    private fun parseQuery(query: String): Map<String, String> {
        val out = linkedMapOf<String, String>()
        if (query.isEmpty()) return out
        for (entry in query.split('&')) {
            if (entry.isEmpty()) continue
            val at = entry.indexOf('=')
            val key = if (at < 0) entry else entry.substring(0, at)
            val value = if (at < 0) "" else entry.substring(at + 1)
            runCatching {
                val name = URLDecoder.decode(key.replace("+", "%2B"), "UTF-8")
                val decoded = URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")
                if (out.size < 128 && name.isNotEmpty()) out[name] = decoded
            }
        }
        return out
    }

    override fun close() {
        runCatching { server?.close() }
        server = null
        workers.shutdownNow()
    }

    companion object {
        fun map(url: String, port: Int): String {
            val raw = url.trim()
            if (!raw.startsWith("proxy://", true)) return raw
            val rest = raw.substring(8).trimStart('?')
            return "http://127.0.0.1:$port/proxy" + if (rest.isEmpty()) "" else "?$rest"
        }

        fun rewriteM3u8(text: String, baseUrl: String, port: Int, siteHash: String = ""): String {
            fun mappedProxy(raw: String): String {
                val base = map(raw, port)
                return if (siteHash.isBlank() || base.contains("site=")) base
                    else base + (if (base.contains('?')) "&" else "?") + "site=" + siteHash
            }
            val lines = text.lineSequence().map { line ->
                val trimmed = line.trim()
                when {
                    trimmed.isEmpty() -> line
                    trimmed.startsWith("#") -> {
                        val resolved = Regex("""URI="([^"]+)"""").replace(line) { match ->
                            val value = match.groupValues[1]
                            val next = if (value.startsWith("proxy://", true)) mappedProxy(value)
                            else if (baseUrl.web() && !value.web()) absolute(baseUrl, value) else value
                            "URI=\"$next\""
                        }
                        resolved
                    }
                    trimmed.startsWith("proxy://", true) -> mappedProxy(trimmed)
                    trimmed.web() -> trimmed
                    baseUrl.web() -> absolute(baseUrl, trimmed)
                    else -> trimmed
                }
            }
            return lines.joinToString("\n")
        }

        private fun reason(code: Int): String = when (code) {
            200 -> "OK"
            206 -> "Partial Content"
            301 -> "Moved Permanently"
            302 -> "Found"
            304 -> "Not Modified"
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            414 -> "URI Too Long"
            500 -> "Internal Server Error"
            502 -> "Bad Gateway"
            else -> "Response"
        }
        private fun safeName(name: String) = name.matches(Regex("[A-Za-z0-9!#$%&'*+.^_`|~-]{1,128}"))
        private fun safeValue(value: String) = value.length <= 8192 && value.none { it == '\r' || it == '\n' || it == '\u0000' || it.code < 32 && it != '\t' }
    }
}
