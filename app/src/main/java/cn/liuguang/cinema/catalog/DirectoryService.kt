package cn.liuguang.cinema.catalog

import android.app.Service
import android.content.Intent
import android.os.ParcelFileDescriptor
import cn.liuguang.cinema.data.bounded
import com.github.catvod.crawler.Spider
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import java.io.IOException

/** Small LRU of per-session runtimes with an independent lock per entry. */
internal class RuntimeLru<T : Any>(private val limit: Int = 6, private val dispose: (T) -> Unit) {
    class Entry<T>(val value: T) {
        val lock = ReentrantLock()
        var users = 0
        var retired = false
    }
    private val entries = object : LinkedHashMap<String, Entry<T>>(8, 0.75f, true) {}

    inner class Lease internal constructor(internal val entry: Entry<T>) {
        val value: T get() = entry.value
        private var released = false
        fun release() {
            if (released) return
            released = true
            entry.lock.unlock()
            var close = false
            synchronized(entries) {
                entry.users--
                if (entry.retired && entry.users == 0) close = true
            }
            if (close) runCatching { dispose(entry.value) }
        }
    }

    fun acquire(key: String, create: () -> T): Lease {
        while (true) {
            val victims = ArrayList<Entry<T>>()
            val entry: Entry<T>
            synchronized(entries) {
                var current = entries[key]
                if (current != null && current.retired) {
                    entries.remove(key)
                    current = null
                }
                if (current == null) {
                    val fresh = Entry(create())
                    entries[key] = fresh
                    current = fresh
                    if (entries.size > limit) {
                        val iterator = entries.entries.iterator()
                        while (entries.size > limit && iterator.hasNext()) {
                            val row = iterator.next()
                            if (row.key == key) continue
                            iterator.remove()
                            row.value.retired = true
                            victims += row.value
                        }
                    }
                }
                current!!.users++
                entry = current!!
            }
            for (victim in victims) {
                var close = false
                synchronized(entries) { if (victim.users == 0) close = true }
                if (close) runCatching { dispose(victim.value) }
            }
            entry.lock.lock()
            val valid = synchronized(entries) { !entry.retired }
            if (valid) return Lease(entry)
            entry.lock.unlock()
            var close = false
            synchronized(entries) {
                entry.users--
                if (entry.users == 0) close = true
            }
            if (close) runCatching { dispose(entry.value) }
        }
    }

    fun closeAll() {
        val values = synchronized(entries) {
            val list = entries.values.toList()
            entries.clear()
            list.forEach { it.retired = true }
            list
        }
        for (entry in values) {
            var close = false
            synchronized(entries) { if (entry.users == 0) close = true }
            if (close) runCatching { dispose(entry.value) }
        }
    }
}

/** Detects short placeholder catalogs while a spider component is still initializing. */
internal object DirectoryPlaceholder {
    private val markers = listOf("加载中", "初始化中")
    fun isPlaceholder(raw: String): Boolean {
        if (raw.isBlank() || raw.length > 32 * 1024) return false
        if (markers.none { it in raw }) return false
        val doc = runCatching { JSONObject(raw) }.getOrNull() ?: return true
        val list = doc.optJSONArray("list")
        if (list != null) {
            if (list.length() > 8) return false
            for (i in 0 until list.length()) {
                val row = list.optJSONObject(i) ?: (list.opt(i) as? String)?.let { JSONObject().put("name", it) } ?: continue
                for (key in row.keys()) {
                    val value = row.optString(key)
                    if (markers.any { it in value }) return true
                }
            }
            return false
        }
        return listOf("msg", "message", "info", "note", "error", "name").any { key ->
            val value = doc.optString(key)
            markers.any { it in value }
        }
    }
}

/** Android supplies a fresh isolated UID. The service has no application files, accounts or socket permission. */
open class DirectoryService : Service() {
    protected open val isolated: Boolean get() = true
    private val executor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "directory-worker").apply { isDaemon = true }
    }
    private val runtimes = RuntimeLru<DirectoryRuntime>(6) { runtime -> runCatching { runtime.close() } }
    private val binder = object : IDirectory.Stub() {
        override fun read(archive: ParcelFileDescriptor, query: String, result: ParcelFileDescriptor, network: IReadPublic) {
            executor.execute {
                val parent = Thread.currentThread().contextClassLoader
                var lease: RuntimeLru<DirectoryRuntime>.Lease? = null
                var runtime: DirectoryRuntime? = null
                try {
                    val request = JSONObject(query)
                    val session = request.optString("session")
                    val archiveKey = request.optString("jar").takeIf { it.matches(Regex("[0-9a-fA-F]{8,64}")) }
                        ?: session.ifEmpty { "archive" }
                    val key = "$archiveKey:$session"
                    lease = runtimes.acquire(key) { DirectoryRuntime(applicationContext, isolated) }
                    runtime = lease.value
                    Spider.installDirectoryTransport(if (isolated) transport(network) else directClient)
                    com.github.catvod.utils.Notify.clear()
                    val json = execute(runtime.obtain(archive, request), request)
                    require(json.isNotBlank())
                    val data = json.toByteArray()
                    require(data.size <= 8 * 1024 * 1024)
                    ParcelFileDescriptor.AutoCloseOutputStream(result).use { it.write(data) }
                } catch (error: Throwable) {
                    // Only a closed set of codes may cross the boundary, never a provider message or URL.
                    runCatching {
                        val fault = runtime?.failure(error) ?: DirectoryFault.QUERY
                        val kind = (error.cause ?: error).javaClass.simpleName
                            .takeIf { it.matches(Regex("[A-Za-z0-9_$]{1,48}")) }
                        val tag = ("!directory/" + fault.name + if (kind != null) "/$kind" else "").toByteArray()
                        ParcelFileDescriptor.AutoCloseOutputStream(result).use { it.write(tag) }
                    }
                } finally {
                    Thread.currentThread().contextClassLoader = parent
                    runCatching { result.close() }
                    Spider.installDirectoryTransport(null)
                    runCatching { archive.close() }
                    runCatching { lease?.release() }
                }
            }
        }
    }

    private fun execute(spider: Spider, q: JSONObject): String {
        var answer = dispatch(spider, q)
        var retries = 0
        while (retries < 4 && DirectoryPlaceholder.isPlaceholder(answer)) {
            try {
                Thread.sleep(1200L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
            retries++
            answer = dispatch(spider, q)
        }
        return answer
    }

    private fun dispatch(spider: Spider, q: JSONObject): String {
        val value = q.getString("value")
        val page = q.getInt("page").toString()
        return when (q.getString("op")) {
            "home" -> {
                val raw = spider.homeContent(true).orEmpty().ifBlank { "{}" }
                if (DirectoryPlaceholder.isPlaceholder(raw)) return raw
                val doc = JSONObject(raw)
                if ((doc.optJSONArray("list")?.length() ?: 0) == 0) {
                    val fallbackRaw = runCatching { spider.homeVideoContent() }.getOrNull().orEmpty()
                    if (DirectoryPlaceholder.isPlaceholder(fallbackRaw)) return fallbackRaw
                    val fallback = runCatching { JSONObject(fallbackRaw).optJSONArray("list") }.getOrNull()
                    if (fallback != null) doc.put("list", fallback)
                }
                doc.toString()
            }
            "category" -> {
                val filters = q.getJSONObject("filters")
                val options = HashMap<String, String>()
                filters.keys().forEach { options[it] = filters.getString(it) }
                spider.categoryContent(value, page, true, options)
            }
            "search" -> spider.searchContent(value, false, page)
            "detail" -> spider.detailContent(listOf(value))
            "player" -> {
                val flag = q.optString("flag")
                val id = q.optString("id").ifBlank { value }
                val vip = q.optJSONArray("vip")?.let { array ->
                    (0 until array.length()).map { array.optString(it) }.filter(String::isNotBlank)
                }.orEmpty()
                spider.playerContent(flag, id, vip)
            }
            "live" -> spider.liveContent(value)
            "action" -> {
                val res = spider.action(value).orEmpty().trim()
                if (res.isNotEmpty()) res else {
                    val note = com.github.catvod.utils.Notify.consumeLast()
                    if (note.isNotEmpty()) JSONObject().put("msg", note).toString() else "{\"msg\":\"操作已完成\"}"
                }
            }
            "proxy" -> {
                val params = HashMap<String, String>()
                q.optJSONObject("params")?.let { obj ->
                    obj.keys().forEach { key -> params[key] = obj.optString(key) }
                }
                proxyJson(spider.proxyLocal(params) ?: spider.proxy(params))
            }
            else -> throw IllegalArgumentException()
        }
    }

    /** Serialize the flexible CatVod proxyLocal return shapes for the host proxy server. */
    private fun proxyJson(result: Any?): String {
        if (result == null) throw IllegalArgumentException()
        val out = JSONObject()
        var status = 200
        var contentType = "application/octet-stream"
        var body: ByteArray? = null
        val headers = JSONObject()
        fun consume(value: Any?, first: Boolean) {
            when (value) {
                null -> Unit
                is ByteArray -> body = value
                is InputStream -> body = value.use { it.bounded(8 * 1024 * 1024) }
                is Number -> if (first && value.toInt() in 200..599) status = value.toInt()
                is Map<*, *> -> value.forEach { (k, v) ->
                    if (k != null && v != null) headers.put(k.toString().take(128), v.toString().take(4096))
                }
                is String -> {
                    val trimmed = value.trim()
                    if (trimmed.matches(Regex("^[A-Za-z0-9.+-]+/[A-Za-z0-9.+-]+.*$")) && contentType == "application/octet-stream")
                        contentType = trimmed.take(256)
                    else if (body == null) body = value.toByteArray(Charsets.UTF_8)
                }
                is ByteArrayOutputStream -> body = value.toByteArray()
                else -> if (body == null) body = value.toString().toByteArray(Charsets.UTF_8)
            }
        }
        if (result is Array<*>) {
            result.forEachIndexed { index, item -> consume(item, index == 0) }
        } else consume(result, true)
        out.put("status", status).put("contentType", contentType).put("headers", headers)
            .put("body", Base64.getEncoder().encodeToString(body ?: ByteArray(0))).put("base64", true)
        return out.toString()
    }

    private val directClient by lazy {
        OkHttpClient.Builder()
            .dispatcher(Dispatcher().apply { maxRequests = 128; maxRequestsPerHost = 24 })
            .connectionPool(ConnectionPool(32, 3, TimeUnit.MINUTES))
            .connectTimeout(9, TimeUnit.SECONDS)
            .readTimeout(16, TimeUnit.SECONDS)
            .callTimeout(23, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private fun transport(network: IReadPublic): OkHttpClient = directClient.newBuilder().addInterceptor { chain ->
        val req = chain.request()
        if (req.method !in setOf("GET", "POST", "PUT", "HEAD", "PATCH", "DELETE")) throw IOException("不支持的请求方式")
        val headers = JSONObject().apply { req.headers.names().forEach { put(it, req.header(it)) } }
        val body = if (req.method in setOf("POST", "PUT", "PATCH", "DELETE")) {
            val payload = req.body
            if (payload == null) null else {
                val buffer = Buffer()
                payload.writeTo(buffer)
                if (buffer.size > 2L * 1024 * 1024) throw IOException("请求体过大")
                buffer.readByteArray()
            }
        } else null
        val file = network.request(req.method, req.url.toString(), headers.toString(), body) ?: throw IOException("请求被拒绝")
        val raw = ParcelFileDescriptor.AutoCloseInputStream(file).use { it.bounded(8 * 1024 * 1024 + 128 * 1024) }
        val wire = DirectoryWire.decode(raw) ?: throw IOException("目录响应无效")
        val code = wire.code.takeIf { it in 100..599 } ?: 200
        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code)
            .message(wire.message.ifBlank { if (code in 200..299) "OK" else "HTTP $code" })
            .headers(wire.headers()).body(wire.body.toResponseBody(null)).build()
    }.build()

    override fun onBind(intent: Intent) = binder
    override fun onUnbind(intent: Intent?): Boolean {
        runtimes.closeAll()
        return false
    }
    override fun onDestroy() {
        runtimes.closeAll()
        executor.shutdown()
        super.onDestroy()
    }
}

/** Crash-isolated helper process used by local JARs and reviewed native libraries. */
class NativeDirectoryService : DirectoryService() {
    override val isolated: Boolean get() = false
}
