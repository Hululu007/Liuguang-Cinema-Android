package cn.liuguang.cinema.player

import androidx.media3.datasource.DataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import cn.liuguang.cinema.data.CloudSettings
import cn.liuguang.cinema.data.Net
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * Local 127.0.0.1 multi-threaded sliding-window HTTP Range proxy for cloud drive video & audio.
 * Splits large range requests into bounded parallel chunks (driven by CloudSettings) to overcome
 * single-connection throttling on Quark, UC, Baidu, and Aliyun CDNs while preserving headers.
 */
internal class CloudRangeProxy {
    private data class Route(
        val url: String,
        val headers: Map<String, String>,
        val threads: Int,
        val chunkBytes: Int
    ) {
        @Volatile var contentLength: Long = -1L
        @Volatile var acceptRanges: Boolean = false
        @Volatile var contentType: String = "application/octet-stream"
        @Volatile var probed: Boolean = false
        val probeLock = Any()
    }

    private val routes = ConcurrentHashMap<String, Route>()
    private val clientPool = Executors.newCachedThreadPool { r ->
        Thread(r, "cloud-proxy-conn").apply { isDaemon = true }
    }
    private val chunkPool: ExecutorService = Executors.newFixedThreadPool(8) { r ->
        Thread(r, "cloud-proxy-chunk").apply { isDaemon = true }
    }
    private val http: OkHttpClient = OkHttpClient.Builder()
        .dns(Net.fastDns)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(28, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    @Volatile private var server: ServerSocket? = null
    @Volatile private var running = false
    val port: Int get() = server?.localPort ?: 0

    @Synchronized fun start() {
        if (running) return
        val socket = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        server = socket
        running = true
        Thread({
            while (running) {
                val conn = try { socket.accept() } catch (_: IOException) { break }
                clientPool.execute { handle(conn) }
            }
        }, "cloud-proxy-accept").apply { isDaemon = true }.start()
    }

    private val localHttp: OkHttpClient = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .build()

    fun dataSourceFactory(): DataSource.Factory = OkHttpDataSource.Factory(localHttp)

    /** Registers a cloud media URL for this session and returns a loopback URL. */
    fun register(
        url: String,
        headers: Map<String, String>,
        config: CloudSettings.Accel,
        hintName: String = "",
        chunkBytesOverride: Int? = null
    ): String {
        start()
        val token = UUID.randomUUID().toString().replace("-", "")
        val threads = config.threads.coerceIn(1, 6)
        val chunkBytes = chunkBytesOverride?.coerceIn(16 * 1024, 8 * 1024 * 1024)
            ?: (config.chunkMb.coerceIn(1, 4) * 1024 * 1024)
        // Keep only the latest few routes so memory stays tiny across episode switches.
        if (routes.size >= 6) {
            val oldest = routes.keys.firstOrNull()
            if (oldest != null) routes.remove(oldest)
        }
        routes[token] = Route(url, headers, threads, chunkBytes)
        val ext = extractExtension(hintName).ifEmpty { extractExtension(url.substringBefore('?').substringBefore('#')) }
        val suffix = if (ext.isNotEmpty()) "/media.$ext" else ""
        return "http://127.0.0.1:$port/cloud/$token$suffix"
    }

    private fun extractExtension(text: String): String {
        val ext = text.substringAfterLast('/', text).substringAfterLast('.', "").lowercase()
        return if (ext.length in 2..5 && ext.all { it in 'a'..'z' || it in '0'..'9' }) ext else ""
    }

    fun isOwnUrl(url: String): Boolean {
        val p = port
        if (p <= 0) return false
        val parsed = url.toHttpUrlOrNull() ?: return false
        return parsed.scheme == "http" && parsed.host == "127.0.0.1" &&
            parsed.port == p && parsed.encodedPath.startsWith("/cloud/")
    }

    fun clearRoutes() {
        routes.clear()
    }

    @Synchronized fun stop() {
        running = false
        routes.clear()
        runCatching { server?.close() }
        server = null
    }

    private fun buildRequest(route: Route, rangeHeader: String? = null, head: Boolean = false): Request {
        val origin = route.url.toHttpUrlOrNull()
        val builder = Request.Builder().url(route.url)
        for ((k, v) in route.headers) {
            if (k.isNotBlank() && v.isNotBlank()) builder.header(k, v)
        }
        if (rangeHeader != null) builder.header("Range", rangeHeader)
        if (head) builder.head()
        // Note: OkHttp preserves explicit headers across redirects unless stripped by an interceptor;
        // our CloudRangeProxy http client uses a dedicated redirect-preserving interceptor below.
        return builder.build()
    }

    private fun clientFor(route: Route): OkHttpClient {
        val origin = route.url.toHttpUrlOrNull()
        if (route.headers.isEmpty()) return http
        return http.newBuilder().addNetworkInterceptor { chain ->
            val req = chain.request()
            val out = req.newBuilder()
            val same = origin != null && MediaNetwork.isSameCloudOrOrigin(origin, req.url)
            for ((k, v) in route.headers) {
                if (MediaNetwork.headerAllowed(k, same)) out.header(k, v) else out.removeHeader(k)
            }
            chain.proceed(out.build())
        }.build()
    }

    private fun ensureProbed(route: Route) {
        if (route.probed) return
        synchronized(route.probeLock) {
            if (route.probed) return
            val client = clientFor(route)
            // Probe with a tiny 1-byte Range GET — more reliable than HEAD across Aliyun/Quark/Baidu CDNs.
            try {
                client.newCall(buildRequest(route, rangeHeader = "bytes=0-0")).execute().use { resp ->
                    val ct = resp.header("Content-Type")?.takeIf { it.isNotBlank() }
                    if (ct != null) route.contentType = ct
                    if (resp.code == 206) {
                        val cr = resp.header("Content-Range").orEmpty()
                        val total = cr.substringAfter('/', "").trim().toLongOrNull() ?: -1L
                        if (total > 0L) {
                            route.contentLength = total
                            route.acceptRanges = true
                        }
                    } else if (resp.code == 200) {
                        val len = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                        if (len > 0L) route.contentLength = len
                        route.acceptRanges = resp.header("Accept-Ranges").equals("bytes", ignoreCase = true)
                    }
                }
            } catch (_: Exception) {
                // Fall back to direct pass-through if probe fails.
            } finally {
                route.probed = true
            }
        }
    }

    private fun handle(socket: Socket) {
        socket.use { conn ->
            conn.soTimeout = 30_000
            val input = BufferedInputStream(conn.getInputStream())
            val output = BufferedOutputStream(conn.getOutputStream(), 64 * 1024)
            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val path = parts[1].substringBefore('?')
            var rangeHeader: String? = null
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0 && line.substring(0, colon).trim().equals("Range", ignoreCase = true)) {
                    rangeHeader = line.substring(colon + 1).trim()
                }
            }
            if (method != "GET" && method != "HEAD") {
                writeError(output, 405, "Method Not Allowed")
                return
            }
            val token = path.removePrefix("/cloud/").substringBefore('/')
            val route = routes[token]
            if (route == null) {
                writeError(output, 404, "Not Found")
                return
            }
            ensureProbed(route)
            val total = route.contentLength
            if (method == "HEAD") {
                val headers = buildString {
                    append("HTTP/1.1 200 OK\r\n")
                    append("Content-Type: ").append(route.contentType).append("\r\n")
                    if (total > 0L) append("Content-Length: ").append(total).append("\r\n")
                    if (route.acceptRanges) append("Accept-Ranges: bytes\r\n")
                    append("Connection: close\r\n\r\n")
                }
                output.write(headers.toByteArray(Charsets.ISO_8859_1))
                output.flush()
                return
            }
            // Use multi-threaded sliding-window range fetch when upstream supports Range and file is large enough.
            if (route.acceptRanges && total > route.chunkBytes && route.threads > 1) {
                val (start, end) = parseRange(rangeHeader, total) ?: run {
                    writeError(output, 416, "Range Not Satisfiable")
                    return
                }
                val isPartial = rangeHeader != null
                serveMultiThreaded(route, start, end, total, isPartial, output)
            } else {
                servePassThrough(route, rangeHeader, output)
            }
        }
    }

    private fun servePassThrough(route: Route, rangeHeader: String?, output: BufferedOutputStream) {
        val client = clientFor(route)
        try {
            client.newCall(buildRequest(route, rangeHeader = rangeHeader)).execute().use { resp ->
                val sb = StringBuilder()
                sb.append("HTTP/1.1 ").append(resp.code).append(' ')
                    .append(resp.message.ifBlank { "OK" }).append("\r\n")
                val ct = resp.header("Content-Type") ?: route.contentType
                sb.append("Content-Type: ").append(ct).append("\r\n")
                resp.header("Content-Length")?.let { sb.append("Content-Length: ").append(it).append("\r\n") }
                resp.header("Content-Range")?.let { sb.append("Content-Range: ").append(it).append("\r\n") }
                resp.header("Accept-Ranges")?.let { sb.append("Accept-Ranges: ").append(it).append("\r\n") }
                sb.append("Connection: close\r\n\r\n")
                output.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
                val body = resp.body?.byteStream() ?: return
                val buf = ByteArray(64 * 1024)
                while (running) {
                    val n = body.read(buf)
                    if (n < 0) break
                    output.write(buf, 0, n)
                }
                output.flush()
            }
        } catch (_: IOException) {
            // Client closed or seeked away.
        }
    }

    private fun serveMultiThreaded(
        route: Route,
        start: Long,
        end: Long,
        total: Long,
        isPartial: Boolean,
        output: BufferedOutputStream
    ) {
        val length = end - start + 1
        val headerText = buildString {
            if (isPartial) {
                append("HTTP/1.1 206 Partial Content\r\n")
                append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(total).append("\r\n")
            } else {
                append("HTTP/1.1 200 OK\r\n")
            }
            append("Content-Type: ").append(route.contentType).append("\r\n")
            append("Content-Length: ").append(length).append("\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Connection: close\r\n\r\n")
        }
        val client = clientFor(route)
        val window = ArrayDeque<Future<ByteArray>>()
        val maxWindow = (route.threads + 1).coerceIn(2, 6)
        val chunkSize = route.chunkBytes.toLong()
        var nextStart = start

        fun scheduleMore() {
            while (window.size < maxWindow && nextStart <= end && running) {
                val cStart = nextStart
                val cEnd = minOf(cStart + chunkSize - 1, end)
                nextStart = cEnd + 1
                window.addLast(chunkPool.submit(Callable { fetchChunk(client, route, cStart, cEnd) }))
            }
        }

        try {
            output.write(headerText.toByteArray(Charsets.ISO_8859_1))
            output.flush()
            scheduleMore()
            while (window.isNotEmpty() && running) {
                val future = window.removeFirst()
                val bytes = future.get()
                output.write(bytes)
                output.flush()
                scheduleMore()
            }
        } catch (_: Exception) {
            // Seek or close cancelled the downstream socket; cancel all in-flight chunks immediately.
        } finally {
            while (window.isNotEmpty()) window.removeFirst().cancel(true)
        }
    }

    private fun fetchChunk(client: OkHttpClient, route: Route, start: Long, end: Long): ByteArray {
        val expected = (end - start + 1).toInt()
        var lastError: Exception? = null
        for (attempt in 0..2) {
            if (Thread.currentThread().isInterrupted || !running) throw IOException("Cancelled")
            val call = client.newCall(buildRequest(route, rangeHeader = "bytes=$start-$end"))
            try {
                call.execute().use { resp ->
                    if (resp.code !in setOf(200, 206)) throw IOException("HTTP ${resp.code}")
                    val body = resp.body ?: throw IOException("Empty body")
                    val bytes = body.bytes()
                    if (bytes.size == expected) return bytes
                    if (resp.code == 200 && start == 0L && bytes.size >= expected) {
                        return bytes.copyOfRange(0, expected)
                    }
                    if (bytes.size > expected) return bytes.copyOfRange(0, expected)
                    throw IOException("Short read ${bytes.size}/$expected")
                }
            } catch (ex: Exception) {
                call.cancel()
                if (Thread.currentThread().isInterrupted || !running) throw IOException("Cancelled", ex)
                lastError = ex
                if (attempt < 2) {
                    try { Thread.sleep(200L * (attempt + 1)) } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw IOException("Interrupted")
                    }
                }
            }
        }
        throw lastError ?: IOException("Chunk fetch failed")
    }

    private fun parseRange(header: String?, total: Long): Pair<Long, Long>? {
        if (header.isNullOrBlank()) return 0L to (total - 1)
        val spec = header.trim()
        if (!spec.startsWith("bytes=", ignoreCase = true)) return 0L to (total - 1)
        val first = spec.substring(6).substringBefore(',').trim()
        val dash = first.indexOf('-')
        if (dash < 0) return null
        val left = first.substring(0, dash).trim()
        val right = first.substring(dash + 1).trim()
        return if (left.isEmpty()) {
            val suffix = right.toLongOrNull()?.takeIf { it > 0 } ?: return null
            maxOf(0L, total - suffix) to (total - 1)
        } else {
            val start = left.toLongOrNull()?.takeIf { it in 0 until total } ?: return null
            val end = if (right.isEmpty()) total - 1 else (right.toLongOrNull()?.coerceAtMost(total - 1) ?: return null)
            if (end < start) null else start to end
        }
    }

    private fun readLine(input: InputStream): String? {
        val out = StringBuilder()
        var b = input.read()
        if (b < 0) return null
        while (b >= 0) {
            if (b == '\n'.code) break
            if (b != '\r'.code) out.append(b.toChar())
            if (out.length > 8192) return null
            b = input.read()
        }
        return out.toString()
    }

    private fun writeError(output: BufferedOutputStream, code: Int, text: String) {
        runCatching {
            output.write("HTTP/1.1 $code $text\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            output.flush()
        }
    }
}
