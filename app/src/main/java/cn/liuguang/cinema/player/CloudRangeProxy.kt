package cn.liuguang.cinema.player

import androidx.media3.datasource.DataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import cn.liuguang.cinema.data.CloudSettings
import cn.liuguang.cinema.data.LocalHttpRequest
import cn.liuguang.cinema.data.Net
import cn.liuguang.cinema.data.Playback
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.ProtocolException
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CancellationException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Bounded in-memory LRU cache for verified cloud range chunks within one route. */
internal class CloudBlockCache(private val maxBytes: Int = 8 * 1024 * 1024) {
    private class Entry(val last: Long, val validator: String?, val data: ByteArray)
    private val entries = LinkedHashMap<Long, Entry>(16, 0.75f, true)
    private var totalBytes = 0
    private var lastValidator: String? = null

    @Synchronized fun get(first: Long, last: Long, validator: String?): ByteArray? {
        if (validator != null && lastValidator != null && validator != lastValidator) {
            clear()
            return null
        }
        val entry = entries[first] ?: return null
        if (entry.last != last || entry.validator != validator) return null
        return entry.data
    }

    @Synchronized fun put(first: Long, last: Long, validator: String?, data: ByteArray) {
        if (data.isEmpty() || data.size > maxBytes || data.size > 2 * 1024 * 1024) return
        if (validator != null && lastValidator != null && validator != lastValidator) clear()
        if (validator != null) lastValidator = validator
        entries.remove(first)?.let { totalBytes -= it.data.size }
        while (totalBytes + data.size > maxBytes && entries.isNotEmpty()) {
            val iterator = entries.entries.iterator()
            val oldest = iterator.next()
            totalBytes -= oldest.value.data.size
            iterator.remove()
        }
        entries[first] = Entry(last, validator, data)
        totalBytes += data.size
    }

    @Synchronized fun clear() {
        entries.clear()
        totalBytes = 0
        lastValidator = null
    }
}

/** Session-local, single-range media endpoint. Unverified bytes never enter the output window. */
internal class CloudRangeProxy {
    companion object {
        private const val MAX_CLIENTS = 8
        private const val MAX_CHUNK = CloudSettings.MAX_CHUNK_MB * 1024 * 1024
        const val MAX_WINDOW = 16 * 1024 * 1024
        private const val COPY_BUFFER = 64 * 1024
        private val reservedHeaders = setOf("range","if-range","accept-encoding","content-length","transfer-encoding",
            "connection","host","if-none-match","if-modified-since","proxy-authorization")

        // Reserve the whole ordered window before submitting any work. A later chunk
        // must never take the last permits away from the first chunk in a stream.
        private val budget = Semaphore(MAX_WINDOW)
        private fun pool(name: String, workers: Int = MAX_CLIENTS) = ThreadPoolExecutor(workers,workers,15,TimeUnit.SECONDS,
            ArrayBlockingQueue(MAX_CLIENTS * CloudSettings.MAX_THREADS)) { r -> Thread(r,"cloud-proxy-$name").apply { isDaemon = true } }
            .apply { allowCoreThreadTimeOut(true) }
        private val clients = pool("conn")
        private val watchers = pool("disconnect")
        private val chunks = pool("chunk",CloudSettings.MAX_THREADS)
    }

    private class Route(
        val request: Request,
        val client: OkHttpClient,
        val threads: Int,
        val chunkBytes: Int,
        val dav: Boolean
    ) {
        val blockCache = CloudBlockCache()
        @Volatile var window = 0
        @Volatile var adaptiveSize = minOf(chunkBytes,384 * 1024)
        @Volatile var probe: Probe? = null
        @Volatile var sequential = false
        @Volatile var rangeUnsupported = false
    }

    internal class Probe(
        val size: Long? = null,
        val type: String = "application/octet-stream",
        val partial: Boolean = false,
        val etag: String? = null,
        val modified: String? = null
    ) {
        val strongTag = etag?.takeIf { tag ->
            tag.length >= 2 && tag.first() == '"' && tag.last() == '"' &&
                (1 until tag.lastIndex).none { tag[it] == '"' || tag[it].code <= 32 || tag[it].code == 127 }
        }
        val validator = strongTag ?: modified?.takeIf { date ->
            date.length == 29 && date.endsWith(" GMT") && runCatching {
                java.time.ZonedDateTime.parse(date,java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
            }.isSuccess
        }

        fun verify(response: Response,total: Long?) {
            fun changed(key: String,expected: String?) =
                expected != null && response.header(key)?.let { it != expected } == true
            if (size != null && total != null && size != total ||
                changed("ETag",etag) || changed("Last-Modified",modified) ||
                response.code == 200 && validator != null &&
                response.header(if (strongTag != null) "ETag" else "Last-Modified") != validator)
                throw ProtocolException("The cloud object changed")
        }
    }

    private class Transfer(val socket: Socket) {
        @Volatile var route: Route? = null
        @Volatile var cancelled = false
        private val calls = ConcurrentHashMap.newKeySet<Call>()
        private val pending = ConcurrentHashMap.newKeySet<Future<*>>()

        fun checkActive() {
            if (cancelled || Thread.currentThread().isInterrupted) throw InterruptedIOException("Cancelled")
        }

        fun call(route: Route,range: String? = null): Call {
            checkActive()
            val request = route.request.newBuilder().apply {
                if (range != null) {
                    header("Range",range)
                    route.probe?.validator?.let { header("If-Range",it) }
                }
            }.build()
            val call = route.client.newCall(request)
            calls.add(call)
            // A disconnect can race registration.
            if (cancelled) call.cancel()
            return call
        }

        fun release(call: Call) { calls.remove(call) }
        fun track(task: Future<*>) {
            pending.add(task)
            if (cancelled) task.cancel(true)
        }
        fun release(task: Future<*>) { pending.remove(task) }
        fun cancel() {
            cancelled = true
            pending.forEach { it.cancel(true) }
            calls.forEach { it.cancel() }
            runCatching { socket.close() }
        }
    }

    private val routes = linkedMapOf<String,Route>()
    private val active = mutableSetOf<Transfer>()
    private val http: OkHttpClient = OkHttpClient.Builder()
        .dispatcher(Dispatcher().apply { maxRequests = 64; maxRequestsPerHost = 16 })
        .connectionPool(ConnectionPool(24, 3, TimeUnit.MINUTES))
        .dns(Net.fastDns)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(28, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    @Volatile private var server: ServerSocket? = null
    val port: Int get() = server?.localPort ?: 0
    /** Invoked with the origin URL when a probe proves the source ignores Range. */
    @Volatile internal var onRangeUnsupported: ((String) -> Unit)? = null

    @Synchronized fun start() {
        if (server != null) return
        val listener = ServerSocket(0,32,InetAddress.getByName("127.0.0.1"))
        server = listener
        Thread({
            while (server === listener) {
                val socket = try { listener.accept() } catch (_: IOException) { break }
                accept(listener,Transfer(socket))
            }
        },"cloud-proxy-accept").apply { isDaemon = true }.start()
    }

    @Synchronized private fun accept(listener: ServerSocket,transfer: Transfer) {
        if (server !== listener || active.size >= MAX_CLIENTS) return transfer.cancel()
        active.add(transfer)
        try {
            clients.execute {
                try { handle(transfer) }
                catch (_: IOException) { /* Reader left during headers or a write. */ }
                catch (_: RejectedExecutionException) { /* Too many simultaneous local readers. */ }
                finally {
                    transfer.cancel()
                    synchronized(this) { active.remove(transfer) }
                }
            }
        } catch (_: RejectedExecutionException) {
            active.remove(transfer)
            transfer.cancel()
        }
    }

    private val localHttp: OkHttpClient = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .build()

    fun dataSourceFactory(): DataSource.Factory = OkHttpDataSource.Factory(localHttp)

    @Synchronized fun register(
        url: String,
        headers: Map<String,String>,
        config: CloudSettings.Accel,
        hintName: String = "",
        chunkBytesOverride: Int? = null,
        davRoot: String = "",
        publicOnly: Boolean = false,
        drive: Playback? = null
    ): String {
        val source = Request.Builder().url(url).header("Accept-Encoding","identity")
        val scoped = headers.filter { (k,v) ->
            k.isNotBlank() && v.isNotBlank() && k.trim().lowercase() !in reservedHeaders
        }
        if (drive == null) scoped.forEach { (k,v) -> source.header(k,v) }
        val request = source.build()
        val origin = request.url
        val base = if (publicOnly) MediaNetwork.publicTransport else http
        val client = if (drive != null) {
            require(publicOnly && davRoot.isEmpty() && drive.episode.url == url && drive.driveMedia?.preview == false)
            MediaNetwork.driveClient(drive)
        } else if (davRoot.isNotEmpty()) {
            require(!publicOnly && cn.liuguang.cinema.data.Servers.allowedDav(davRoot,url))
            DavTransport.client(base,davRoot,scoped)
        } else if (scoped.isEmpty()) base else base.newBuilder().addNetworkInterceptor { chain ->
            val req = chain.request()
            val out = req.newBuilder()
            val same = (!origin.isHttps || req.url.isHttps) && MediaNetwork.isSameCloudOrOrigin(origin,req.url)
            for ((k,v) in scoped) {
                if (MediaNetwork.headerAllowed(k,same)) out.header(k,v) else out.removeHeader(k)
            }
            chain.proceed(out.build())
        }.build()
        start()
        val token = UUID.randomUUID().toString().replace("-","")
        // A large custom upper bound must not reduce a parallel route to one worker.
        val chunkBytes = minOf(MAX_WINDOW / config.connections,
            chunkBytesOverride?.coerceIn(16 * 1024,MAX_CHUNK) ?: config.limitBytes)
        if (routes.size >= 6) {
            val oldest = routes.remove(routes.keys.first())
            oldest?.blockCache?.clear()
            active.filter { it.route === oldest }.forEach { it.cancel() }
        }
        routes[token] = Route(request,client,config.connections,chunkBytes,davRoot.isNotEmpty())
        val ext = extractExtension(hintName).ifEmpty { extractExtension(request.url.encodedPath) }
        val suffix = if (ext.isNotEmpty()) "/media.$ext" else ""
        return "http://127.0.0.1:$port/cloud/$token$suffix"
    }

    private fun extractExtension(text: String): String {
        val ext = text.substringAfterLast('/', text).substringAfterLast('.', "").lowercase()
        return if (ext.length in 2..5 && ext.all { it in 'a'..'z' || it in '0'..'9' }) ext else ""
    }

    @Synchronized fun isOwnUrl(url: String): Boolean {
        val parsed = url.toHttpUrlOrNull() ?: return false
        return parsed.scheme == "http" && parsed.host == "127.0.0.1" && parsed.port == port &&
            parsed.encodedPath.startsWith("/cloud/") && routes.containsKey(parsed.pathSegments.getOrNull(1))
    }

    /** Current negotiated read window, independent of the requested policy. */
    @Synchronized internal fun readWindow(url: String): Int {
        if (!isOwnUrl(url)) return 0
        val id = url.toHttpUrlOrNull()?.pathSegments?.getOrNull(1) ?: return 0
        val route = routes[id] ?: return 0
        return when {
            route.sequential -> 1
            route.probe == null -> 0
            else -> maxOf(1,route.window)
        }
    }

    /** After a 200/non-range probe this route is streamed sequentially only. */
    @Synchronized internal fun supportsRandomAccess(url: String): Boolean {
        if (!isOwnUrl(url)) return false
        val id = url.toHttpUrlOrNull()?.pathSegments?.getOrNull(1) ?: return false
        val route = routes[id] ?: return false
        return !route.rangeUnsupported
    }

    @Synchronized fun davReadAhead(): String {
        val route = routes.values.lastOrNull { it.dav } ?: return ""
        return when {
            route.rangeUnsupported -> "顺序读取（不支持拖动）"
            route.sequential -> "顺序读取"
            route.window > 1 -> "并行预读 · ${route.window} 块 · 单块最多 ${route.chunkBytes / 1024} KiB"
            route.probe == null -> "正在确认分段读取支持"
            else -> "按需读取"
        }
    }

    @Synchronized fun clearRoutes() {
        routes.values.forEach { it.blockCache.clear() }
        routes.clear()
        active.forEach { it.cancel() }
    }

    @Synchronized fun stop() {
        val listener = server
        server = null
        runCatching { listener?.close() }
        clearRoutes()
        runCatching { http.connectionPool.evictAll(); http.dispatcher.executorService.shutdown() }
        runCatching { localHttp.connectionPool.evictAll(); localHttp.dispatcher.executorService.shutdown() }
    }

    private fun probe(route: Route,transfer: Transfer): Probe = synchronized(route) {
        route.probe?.let { return it }
        val call = transfer.call(route,"bytes=0-0")
        try {
            val probe = call.execute().use { response ->
                val type = response.header("Content-Type") ?: "application/octet-stream"
                val etag = response.header("ETag")
                val modified = response.header("Last-Modified")
                when (response.code) {
                    206 -> {
                        val part = CloudByteRange.from(response)
                        if (part.first != 0L || part.last != 0L) throw ProtocolException("Not a one-byte probe")
                        response.body!!.byteStream().readCloudChunk(1)
                        Probe(part.total,type,true,etag,modified)
                    }
                    // Accept-Ranges is only a hint. A 200 did not demonstrate random access.
                    200 -> {
                        val hinted = response.header("Accept-Ranges")
                            ?.split(',')?.any { it.trim().equals("bytes",true) } == true
                        if (!hinted) {
                            route.rangeUnsupported = true
                            route.sequential = true
                        }
                        Probe(response.identityLength(),type,false,etag,modified)
                    }
                    else -> throw ProtocolException("Probe failed")
                }
            }
            transfer.checkActive()
            route.probe = probe
            if (route.rangeUnsupported && probe.partial == false) {
                val callback = onRangeUnsupported
                if (callback != null) runCatching { callback(route.request.url.toString()) }
            }
            probe
        } catch (e: IOException) {
            transfer.checkActive()
            // A failed probe does not authorize splicing. Give this GET one direct attempt.
            Probe()
        } finally {
            transfer.release(call)
        }
    }

    private class Reply(val out: BufferedOutputStream) {
        var committed = false
            private set
        fun start(code: Int,type: String,length: Long?,ranges: Boolean,contentRange: String? = null) {
            check(!committed)
            val status = when (code) {
                200 -> "OK"
                206 -> "Partial Content"
                400 -> "Bad Request"
                404 -> "Not Found"
                405 -> "Method Not Allowed"
                416 -> "Range Not Satisfiable"
                502 -> "Bad Gateway"
                else -> "Upstream Error"
            }
            val text = buildString {
                append("HTTP/1.1 $code $status\r\nContent-Type: $type\r\n")
                if (length != null) append("Content-Length: $length\r\n")
                if (contentRange != null) append("Content-Range: $contentRange\r\n")
                if (ranges) append("Accept-Ranges: bytes\r\n")
                append("Connection: close\r\n\r\n")
            }
            committed = true
            out.write(text.toByteArray(Charsets.ISO_8859_1))
            out.flush()
        }

        fun error(code: Int,total: Long? = null) {
            // A partial response must end in a short read, never a second HTTP header.
            if (!committed) start(code,"text/plain",0,false,
                if (code == 416 && total != null) "bytes */$total" else null)
        }
    }

    // Combine capability discovery with the first playable bytes. A NAS which
    // ignores Range streams that same response instead of paying for two GETs.
    // null means the complete request was handled, otherwise return its tail.
    private fun openDav(transfer: Transfer, route: Route, range: CloudRangeRequest?,
                        header: String?, reply: Reply): CloudRangeRequest? {
        val start = range?.first ?: 0L
        val last = minOf(range?.last ?: Long.MAX_VALUE, start + minOf(Long.MAX_VALUE - start,COPY_BUFFER - 1L))
        val call = transfer.call(route,"bytes=$start-$last")
        try {
            call.execute().use { response ->
                transfer.checkActive()
                if (response.code == 200) {
                    val info = Probe(response.identityLength(),response.header("Content-Type") ?: "application/octet-stream",
                        false,response.header("ETag"),response.header("Last-Modified"))
                    val current = synchronized(route) {
                        route.sequential = true
                        route.probe ?: info.also { route.probe = it }
                    }
                    direct(transfer,route,current,range,header,reply,response)
                    return null
                }
                if (response.code != 206) {
                    reply.error(response.code.takeIf { it in 400..599 } ?: 502)
                    return null
                }
                val bytes = CloudByteRange.from(response)
                if (bytes.first != start || bytes.last != minOf(last,bytes.total-1)) throw ProtocolException("Incorrect opening range")
                val sample = response.body!!.byteStream().readCloudChunk(bytes.length.toInt())
                val info = Probe(bytes.total,response.header("Content-Type") ?: "application/octet-stream",
                    true,response.header("ETag"),response.header("Last-Modified"))
                val current = synchronized(route) { route.probe ?: info.also { route.probe = it } }
                current.verify(response,bytes.total)
                val target = range?.resolve(bytes.total) ?: CloudByteRange(0,bytes.total-1,bytes.total)
                // A changing DAV file cannot be stitched from independently fetched versions.
                if (current.validator == null && bytes != target) {
                    route.sequential = true
                } else {
                    transfer.checkActive()
                    reply.start(if (range == null) 200 else 206,current.type,target.length,true,
                        if (range == null) null else target.contentRange)
                    reply.out.write(sample)
                    reply.out.flush()
                    if (bytes == target) return null
                    return CloudRangeRequest(bytes.last + 1,target.last)
                }
            }
        } finally {
            transfer.release(call)
        }
        direct(transfer,route,checkNotNull(route.probe),range,header,reply)
        return null
    }

    private fun handle(transfer: Transfer) {
        val conn = transfer.socket
        conn.soTimeout = 15_000
        val input = BufferedInputStream(conn.getInputStream())
        val reply = Reply(BufferedOutputStream(conn.getOutputStream(),COPY_BUFFER))
        val request = LocalHttpRequest.read(input) ?: return reply.error(400)
        if (request.method != "GET" && request.method != "HEAD") return reply.error(405)
        if (!request.target.startsWith("/cloud/")) return reply.error(404)
        val token = request.target.substringBefore('?').removePrefix("/cloud/").substringBefore('/')
        val route = synchronized(this) { routes[token]?.also { transfer.route = it } } ?: return reply.error(404)
        // No HTTP pipelining on this endpoint. A seek may close the reader while
        // the first upstream request is still blocked, before any writes would detect it.
        conn.soTimeout = 0
        watchers.execute {
            try { input.read() } catch (_: IOException) { /* Socket closed. */ }
            finally { transfer.cancel() }
        }
        try {
            val requested = request.range?.let { CloudRangeRequest.parse(it) ?: return reply.error(416,route.probe?.size) }
            val range = if (route.dav && route.probe == null && request.method == "GET" &&
                (requested == null || requested.first != null)) {
                openDav(transfer,route,requested,request.range,reply) ?: return
            } else requested
            val info = probe(route,transfer)
            if (route.dav && (!info.partial || info.validator == null)) route.sequential = true
            if (route.rangeUnsupported) {
                // The origin ignores Range. Behave like a real non-range server:
                // ignore the client's Range and stream the identity from byte zero
                // with 200 and no Accept-Ranges instead of pretending to seek.
                val total = info.size
                if (request.method == "HEAD") return reply.start(200,info.type,total,false)
                transfer.checkActive()
                return direct(transfer,route,info,null,null,reply)
            }
            transfer.checkActive()
            val total = info.size
            if (request.method == "HEAD") {
                if (route.probe == null) return reply.error(502)
                return reply.start(200,info.type,total,info.partial && !route.sequential)
            }
            val target = if (total == null || total == 0L) null
                else if (range == null) CloudByteRange(0,total-1,total) else range.resolve(total)
            if (range != null && total != null && target == null) return reply.error(416,total)
            // Near the end of a DAV file a seek can be shorter than one nominal
            // chunk. Size the fan-out by the bootstrap slice, not the buffer target.
            val unit = if (route.dav) minOf(route.chunkBytes,192 * 1024) else route.chunkBytes
            if (target != null && info.partial && !route.sequential && route.threads > 1 &&
                target.total > unit && (!route.dav || target.length > unit)) {
                val count = minOf(route.threads,MAX_WINDOW / route.chunkBytes,
                    ((target.length - 1) / unit + 1).coerceAtMost(CloudSettings.MAX_THREADS.toLong()).toInt())
                // Each slot can grow to the steady chunk length after the short
                // bootstrap reads. Reserve its entire slab before launching work.
                val slab = minOf(route.chunkBytes.toLong(),(target.length-1)/count+1).toInt()
                val bytes = count * slab
                val reservation = CloudChunkWindow.reserve(budget,bytes)
                if (reservation != null) {
                    route.window = count
                    val next = reservation.use {
                        parallel(transfer,route,info,target,count,slab,range != null,reply,it)
                    }
                    if (next == null) return
                    transfer.checkActive()
                    // The failed window is completely closed. Retry only the unwritten
                    // suffix using one validated connection, never the already sent bytes.
                    route.sequential = true
                    if (reply.committed) {
                        val tail = CloudRangeRequest(next,target.last)
                        return direct(transfer,route,info,tail,"bytes=$next-${target.last}",reply)
                    }
                }
            }
            direct(transfer,route,info,range,if (reply.committed) target?.header else request.range,reply)
        } catch (_: IOException) {
            if (!transfer.cancelled) reply.error(502)
        }
    }

    private class Job(val call: Call,val future: Future<Unit>,val buffer: ByteArray,val length: Int,
                      val firstByte: Long,val lastByte: Long)

    /** Return null on completion, or the first byte for a single sequential retry. */
    private fun parallel(
        transfer: Transfer,route: Route,info: Probe,target: CloudByteRange,
        capacity: Int,slab: Int,partial: Boolean,reply: Reply,reservation: CloudChunkWindow
    ): Long? {
        val window = ArrayDeque<Job>()
        var spare: ByteArray? = null
        var queued = target.first
        var delivered = target.first
        try {
            while (delivered <= target.last) {
                transfer.checkActive()
                while (window.isEmpty() && queued == delivered && queued <= target.last) {
                    val lead = queued - target.first
                    val wanted = when {
                        route.dav && lead < 1152 * 1024 -> 192 * 1024
                        route.dav -> route.adaptiveSize
                        lead == 0L -> 192 * 1024
                        lead < 640 * 1024 -> minOf(512 * 1024, maxOf(192 * 1024, route.adaptiveSize))
                        else -> route.adaptiveSize
                    }
                    val part = target.chunk(queued,minOf(slab,wanted))
                    val cached = route.blockCache.get(part.first, part.last, info.validator) ?: break
                    transfer.checkActive()
                    if (!reply.committed) reply.start(if (partial) 206 else 200,info.type,target.length,true,
                        if (partial) target.contentRange else null)
                    reply.out.write(cached)
                    reply.out.flush()
                    delivered += cached.size
                    queued = delivered
                }
                if (delivered > target.last) return null
                while (window.size < capacity && queued <= target.last) {
                    // A container reader often seeks again immediately after its
                    // first header or index. Validate a short complete range first
                    // and grow in place as the reader consumes consecutive bytes.
                    val lead = queued - target.first
                    val wanted = when {
                        // Keep the first DAV batches equally short. A seek to a non-key
                        // frame needs several hundred KiB before the first picture and
                        // must not wait for the full steady-state (up to 2 MiB) block.
                        route.dav && lead < 1152 * 1024 -> 192 * 1024
                        route.dav -> route.adaptiveSize
                        lead == 0L -> 192 * 1024
                        lead < 640 * 1024 -> minOf(512 * 1024, maxOf(192 * 1024, route.adaptiveSize))
                        else -> route.adaptiveSize
                    }
                    val part = target.chunk(queued,minOf(slab,wanted))
                    val call = transfer.call(route,part.header)
                    val length = part.length.toInt()
                    // At most capacity buffers per transfer, including on long videos.
                    val buffer = spare ?: ByteArray(slab)
                    spare = null
                    val task = try {
                        reservation.submit(chunks) {
                            transfer.checkActive()
                            val start = System.nanoTime()
                            call.execute().use { response ->
                                if (CloudByteRange.from(response) != part) throw ProtocolException("Mismatched media range")
                                info.verify(response,part.total)
                                response.body!!.byteStream().readCloudChunk(buffer,length)
                            }
                            if (length >= 192 * 1024 && !transfer.cancelled) {
                                val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
                                route.adaptiveSize = DavTransport.nextSize(length,elapsed,route.chunkBytes)
                            }
                        }
                    } catch (_: RejectedExecutionException) {
                        transfer.release(call)
                        transfer.checkActive()
                        return delivered
                    }
                    transfer.track(task)
                    window.addLast(Job(call,task,buffer,length,part.first,part.last))
                    queued = part.last + 1
                }
                val first = window.first()
                try {
                    first.future.get()
                } catch (_: CancellationException) {
                    throw InterruptedIOException("Chunk cancelled")
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    transfer.cancel()
                    throw InterruptedIOException("Interrupted")
                } catch (e: ExecutionException) {
                    transfer.checkActive()
                    if (e.cause !is IOException) throw IOException("Chunk worker failed",e.cause)
                    return delivered
                }
                window.removeFirst()
                transfer.release(first.call)
                transfer.release(first.future)
                transfer.checkActive()
                if (first.length <= 2 * 1024 * 1024 && (info.validator != null || !route.dav)) {
                    route.blockCache.put(first.firstByte, first.lastByte, info.validator, first.buffer.copyOf(first.length))
                }
                if (!reply.committed) reply.start(if (partial) 206 else 200,info.type,target.length,true,
                    if (partial) target.contentRange else null)
                reply.out.write(first.buffer,0,first.length)
                reply.out.flush()
                delivered += first.length
                spare = first.buffer
            }
            return null
        } finally {
            for (job in window) {
                job.call.cancel()
                job.future.cancel(true)
                transfer.release(job.future)
                transfer.release(job.call)
            }
        }
    }

    private fun direct(
        transfer: Transfer,route: Route,info: Probe,range: CloudRangeRequest?,header: String?,reply: Reply,
        existing: Response? = null
    ) {
        val call = if (existing == null) transfer.call(route,header) else null
        try {
            (existing ?: requireNotNull(call).execute()).use { response ->
                transfer.checkActive()
                if (response.code !in 200..299)
                    return reply.error(response.code.takeIf { it in 400..599 } ?: 502,info.size)
                val received = when (response.code) {
                    200 -> null
                    206 -> CloudByteRange.from(response)
                    else -> throw ProtocolException("Missing media")
                }
                val declared = received?.total ?: response.identityLength()
                info.verify(response,declared)
                // A chunked 200 has no length of its own. Only carry the probe size
                // across a seek when verify() matched the same strong entity tag.
                // For a full GET the probe length still prevents silent truncation.
                val total = declared ?: info.size?.takeIf { range == null || info.strongTag != null }
                val target = when {
                    range == null -> null
                    total != null -> range.resolve(total) ?: return reply.error(416,total)
                    range.first == 0L && range.last == null -> null
                    else -> throw ProtocolException("Unverifiable file size")
                }
                // Some non-DAV cloud servers answer the one-byte probe with 200 + Accept-Ranges
                // but still ignore every real Range. Detect that on the first ranged GET and
                // expose the source as non-seekable from then on. WebDAV keeps single-pass skip.
                val ignoredRange = !route.dav && range != null && received == null && !info.partial &&
                    target != null && target.first > 0L
                if (ignoredRange) {
                    route.rangeUnsupported = true
                    route.sequential = true
                    onRangeUnsupported?.let { callback ->
                        runCatching { callback(route.request.url.toString()) }
                    }
                }
                val outTarget = if (ignoredRange) null else target
                if (received != null && (target != received && (range != null || received.length != total)))
                    throw ProtocolException("Unexpected range in direct response")
                val input = response.body!!.byteStream()
                val type = response.header("Content-Type") ?: info.type
                val buffer = ByteArray(COPY_BUFFER)
                // A 200 starts at byte zero even when its advertised length matches a chunk.
                // Discard the real prefix once, before claiming a nonzero range to the player.
                var skip = if (received == null && outTarget != null) outTarget.first else 0L
                while (skip > 0) {
                    transfer.checkActive()
                    val n = input.read(buffer,0,minOf(skip,buffer.size.toLong()).toInt())
                    if (n <= 0) throw EOFException("File ended before requested offset")
                    skip -= n
                }
                val length = outTarget?.length ?: total
                var left = length ?: Long.MAX_VALUE
                val requireEnd = received != null || declared == null && (target == null || target.last == target.total-1)
                if (left == 0L && !reply.committed) {
                    if (requireEnd && input.read() != -1) throw ProtocolException("Unexpected nonempty media")
                    return reply.start(200,type,0,false)
                }
                if (left <= COPY_BUFFER) {
                    if (requireEnd) input.readCloudChunk(buffer,left.toInt()) else input.readCloudBytes(buffer,left.toInt())
                    transfer.checkActive()
                    if (!reply.committed) reply.start(if (outTarget == null) 200 else 206,type,length,
                        received != null || outTarget != null,outTarget?.contentRange)
                    reply.out.write(buffer,0,left.toInt())
                    reply.out.flush()
                    return
                }
                while (left > 0) {
                    transfer.checkActive()
                    val n = input.read(buffer,0,minOf(left,buffer.size.toLong()).toInt())
                    if (n <= 0) {
                        if (length != null) throw EOFException("Incomplete media response")
                        break
                    }
                    left -= n
                    if (left == 0L && requireEnd && input.read() != -1)
                        throw ProtocolException("Oversized media range")
                    if (!reply.committed) reply.start(if (outTarget == null) 200 else 206,type,length,
                        received != null || outTarget != null,outTarget?.contentRange)
                    reply.out.write(buffer,0,n)
                }
                if (!reply.committed) reply.start(200,type,0,false)
                reply.out.flush()
            }
        } finally {
            if (call != null) transfer.release(call)
        }
    }
}
