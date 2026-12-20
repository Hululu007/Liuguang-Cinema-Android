package cn.liuguang.cinema.catalog

import cn.liuguang.cinema.data.absolute
import cn.liuguang.cinema.data.web
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLDecoder
import java.net.Socket
import java.io.IOException
import cn.liuguang.cinema.data.LocalHttpRequest
import cn.liuguang.cinema.player.CloudRangeRequest
import kotlinx.coroutines.*

data class ProxyReply(
    val status: Int = 200,
    val contentType: String = "application/octet-stream",
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray = ByteArray(0),
    internal val progressive: Boolean = false
)

/** Loopback HTTP proxy for CatVod proxy:// URLs. It forwards requests to the verified
 * spider and rewrites HLS playlists so relative segments resolve against the upstream. */
class SpiderProxyServer(private val handler: suspend (Map<String, String>, Map<String, String>) -> ProxyReply?) : Closeable {
    @Volatile private var server: ServerSocket? = null
    val port: Int get() = server?.localPort ?: 0
    private val readers = mutableSetOf<Socket>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Synchronized fun start(): Int {
        server?.let { return port }
        check(scope.isActive) { "Proxy is closed" }
        val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        server = socket
        Thread({ acceptLoop(socket) }, "spider-proxy-accept").apply { isDaemon = true }.start()
        return port
    }

    fun map(url: String): String = map(url, start())

    private fun acceptLoop(socket: ServerSocket) {
        while (server === socket) {
            val client = try { socket.accept() } catch (_: IOException) { break }
            accept(socket,client)
        }
    }

    @Synchronized private fun accept(listener: ServerSocket,client: Socket) {
        // Each verified directory frame can hold up to 16 MiB. Never queue
        // unbounded sockets behind slow upstream requests.
        if (listener !== server || !client.inetAddress.isLoopbackAddress || readers.size >= 8) {
            runCatching { client.close() }
            return
        }
        readers.add(client)
        scope.launch {
            try { handle(client) }
            catch (_: IOException) { /* Seek, decoder release or socket timeout during read/write. */ }
        }.invokeOnCompletion {
            runCatching { client.close() }
            synchronized(this) { readers.remove(client) }
        }
    }

    private suspend fun handle(socket: Socket) {
        socket.soTimeout = 8000
        val input = BufferedInputStream(socket.getInputStream())
        val headers = linkedMapOf<String, String>()
        val request = LocalHttpRequest.read(input,16512,headers)
        fun error(code: Int) = writeResponse(socket.getOutputStream(),ProxyReply(code,"text/plain"),false)
        if (request == null || request.length?.any { it != '0' } == true) return error(400)
        val method = request.method
        if (method !in setOf("GET","HEAD")) return error(405)
        val target = request.target
        val path = target.substringBefore('?').substringBefore('#')
        if (path != "/proxy" && !path.startsWith("/proxy/")) return error(404)
        val query = target.substringAfter('?', "")
        if (query.length > 16384) return error(414)
        val params = parseQuery(query)
        val site = params["site"]
        if (site != null && !validSite(site)) return error(400)
        request.range?.let { value ->
            if (value.length > 2048 || value.any(Char::isISOControl)) return error(400)
            val expected = CloudRangeRequest.parse(value) ?: return error(400)
            // Catalog forwards selected client headers as component parameters.
            // Do not let a URL parameter silently replace the player's seek.
            if (params.any { (key,range) -> key.equals("range",true) && CloudRangeRequest.parse(range) != expected })
                return error(400)
        }

        // One request per connection. A player often cancels a blocked HLS
        // read before any write can detect the disconnect. Cancel only this
        // job so DirectoryHost can release the matching remote call.
        coroutineScope {
            val owner = coroutineContext.job
            val relay = ProxyStream {
                owner.cancel()
                runCatching { socket.close() }
            }
            socket.soTimeout = 60_000
            launch {
                try {
                    while (true) {
                        try { input.read(); break }
                        catch (_: java.net.SocketTimeoutException) { if (!relay.flowing()) break }
                    }
                } catch (_: IOException) { /* Closed or reset. */ }
                finally {
                    owner.cancel()
                    runCatching { socket.close() }
                }
            }
            try {
                val reply = try {
                    if (method == "GET") withContext(relay) { handler(params,headers) }
                    else handler(params,headers)
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { ProxyReply(502,"text/plain") }
                    ?: ProxyReply(404,"text/plain; charset=utf-8",body="Not Found".toByteArray())
                ensureActive()
                val live = reply.status == 200 && reply.contentType == LiveFlv.MIME && LiveFlv.valid(reply.body)
                val streaming = live || reply.progressive
                if (method == "GET" && streaming != relay.attached) return@coroutineScope error(502)
                val frame = DirectoryMedia.frame(reply.status,reply.contentType,
                    if (live) DirectoryMedia.liveHeaders(reply.headers) else reply.headers,verifiedFlv=live)
                if ((reply.status == 200 || reply.status == 206) && frame?.matches(request.range) != true)
                    return@coroutineScope error(502)
                if (reply.progressive && (reply.body.isNotEmpty() || frame?.stream != true))
                    return@coroutineScope error(502)
                if (!streaming && frame != null && frame.bytes >= 0 && frame.bytes != reply.body.size.toLong())
                    return@coroutineScope error(502)
                val body = rewriteBody(reply,params)
                val adjusted = if (body === reply.body) reply else reply.copy(body=body)
                val out = socket.getOutputStream()
                writeResponse(out,adjusted,method == "HEAD",live,frame?.bytes)
                if (streaming && method == "GET") relay.transfer(out)
            } finally {
                relay.close()
                runCatching { socket.close() }
            }
        }
    }

    internal fun rewriteBody(reply: ProxyReply, params: Map<String, String>): ByteArray {
        // A partial body has byte coordinates in the original representation.
        if (reply.status != 200) return reply.body
        val isPlaylist = reply.contentType.contains("mpegurl", true) ||
            reply.body.size >= 7 && String(reply.body, 0, minOf(7, reply.body.size), Charsets.ISO_8859_1) == "#EXTM3U"
        if (!isPlaylist) return reply.body
        val text = String(reply.body, Charsets.UTF_8)
        val base = params["url"] ?: params["base"] ?: params["ext"] ?: ""
        return rewriteM3u8(text, base, port, params["site"].orEmpty()).toByteArray(Charsets.UTF_8)
    }

    private fun writeResponse(out: OutputStream, reply: ProxyReply, headOnly: Boolean, live: Boolean = false,
                              streamLength: Long? = null) {
        val status = reply.status.coerceIn(100, 599)
        val builder = StringBuilder("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n")
        val contentType = reply.contentType.takeIf { safeValue(it) && it.isNotBlank() } ?: "application/octet-stream"
        builder.append("Content-Type: ").append(contentType).append("\r\n")
        for ((name, value) in reply.headers) {
            val lower = name.lowercase()
            if (live && lower in setOf("content-range","content-encoding","accept-ranges")) continue
            if (lower in setOf("connection", "content-length", "transfer-encoding", "content-type")) continue
            if (!safeName(name) || !safeValue(value)) continue
            builder.append(name).append(": ").append(value).append("\r\n")
        }
        val size = if (reply.progressive) streamLength else reply.body.size.toLong()
        if (!live && size != null && size >= 0) builder.append("Content-Length: ").append(size).append("\r\n")
        builder.append("Connection: close\r\n\r\n")
        out.write(builder.toString().toByteArray(Charsets.ISO_8859_1))
        if (!headOnly && reply.body.isNotEmpty()) out.write(reply.body)
        out.flush()
    }

    /** The local port is shared by the catalog. Every nested request must
     * remain bound to the title's original site, even after a redirect. */
    internal fun owns(url: okhttp3.HttpUrl, siteHash: String): Boolean =
        port > 0 && siteHash.isNotBlank() && url.scheme == "http" && url.host == "127.0.0.1" &&
            url.port == port && url.username.isEmpty() && url.password.isEmpty() &&
            (url.encodedPath == "/proxy" || url.encodedPath.startsWith("/proxy/")) &&
            url.queryParameterValues("site").singleOrNull() == siteHash

    internal fun parseQuery(query: String): Map<String, String> {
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
                if ((out.size < 128 || name == "site") && name.isNotEmpty()) out[name] = decoded
            }
        }
        return out
    }

    @Synchronized override fun close() {
        val listener = server
        server = null
        runCatching { listener?.close() }
        scope.cancel()
        readers.toList().forEach { runCatching { it.close() } }
    }

    companion object {
        private fun validSite(site: String) = site.length in 1..128 && site.all { it.isLetterOrDigit() || it == '-' || it == '_' }
        fun map(url: String, port: Int): String {
            val raw = url.trim()
            if (!raw.startsWith("proxy://", true)) return raw
            val rest = raw.substring(8).trimStart('?')
            return "http://127.0.0.1:$port/proxy" + if (rest.isEmpty()) "" else "?$rest"
        }

        /** The parent is the only routing authority, including for keys and nested playlists.
         * Keep signed payloads byte-for-byte. Never identify keys by a substring of a value. */
        fun bound(raw: String, port: Int, siteHash: String): String {
            val mapped = map(raw.substringBefore('#'),port)
            if (siteHash.isBlank() || !raw.trimStart().startsWith("proxy://",true)) return mapped
            require(validSite(siteHash))
            val params = mapped.substringAfter('?', "").splitToSequence('&').filter { field ->
                val key = field.substringBefore('=')
                field.isNotEmpty() && runCatching { URLDecoder.decode(key,"UTF-8") != "site" }.getOrDefault(false)
            }.joinToString("&")
            return mapped.substringBefore('?') + "?" + (if (params.isEmpty()) "" else "$params&") + "site=" + siteHash
        }

        fun rewriteM3u8(text: String, baseUrl: String, port: Int, siteHash: String = ""): String {
            fun mappedProxy(raw: String) = bound(raw,port,siteHash)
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
