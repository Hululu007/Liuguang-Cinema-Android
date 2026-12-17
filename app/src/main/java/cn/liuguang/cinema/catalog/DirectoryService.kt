package cn.liuguang.cinema.catalog

import android.app.Service
import android.content.Intent
import android.os.ParcelFileDescriptor
import cn.liuguang.cinema.data.bounded
import com.github.catvod.crawler.Spider
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.Executors

/** Android supplies a fresh isolated UID. The service has no application files, accounts or socket permission. */
open class DirectoryService : Service() {
    protected open val isolated: Boolean get() = true
    private val executor = Executors.newSingleThreadExecutor()
    private val runtime by lazy { DirectoryRuntime(applicationContext, isolated) }
    @Volatile private var active: IReadPublic? = null
    private val client by lazy { transport() }
    private val binder = object : IDirectory.Stub() {
        override fun read(archive: ParcelFileDescriptor, query: String, result: ParcelFileDescriptor, network: IReadPublic) {
            executor.execute {
                val parent = Thread.currentThread().contextClassLoader
                try {
                    val request = JSONObject(query)
                    active = network
                    Spider.installDirectoryTransport(client)
                    com.github.catvod.utils.Notify.clear()
                    val json = dispatch(runtime.obtain(archive,request),request)
                    require(json.isNotBlank())
                    val data = json.toByteArray()
                    require(data.size <= 2 * 1024 * 1024)
                    ParcelFileDescriptor.AutoCloseOutputStream(result).use { it.write(data) }
                } catch (error: Throwable) {
                    // Only a closed set of codes may cross the boundary, never a provider message or URL.
                    runCatching {
                        val tag = ("!directory/" + runtime.failure(error).name).toByteArray()
                        ParcelFileDescriptor.AutoCloseOutputStream(result).use { it.write(tag) }
                    }
                } finally {
                    Thread.currentThread().contextClassLoader = parent
                    runCatching { result.close() }
                    active = null
                    Spider.installDirectoryTransport(null)
                    runCatching { archive.close() }
                }
            }
        }
    }

    private fun dispatch(spider: Spider, q: JSONObject): String {
        val value = q.getString("value")
        val page = q.getInt("page").toString()
        return when (q.getString("op")) {
            "home" -> {
                val raw = spider.homeContent(true).orEmpty().ifBlank { "{}" }
                val doc = JSONObject(raw)
                if ((doc.optJSONArray("list")?.length() ?: 0) == 0) {
                    val fallback = runCatching { JSONObject(spider.homeVideoContent()).optJSONArray("list") }.getOrNull()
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
                is InputStream -> body = value.use { it.bounded(2 * 1024 * 1024) }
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

    private fun transport(): OkHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
        val network = active ?: throw IOException("目录请求已结束")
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
        val raw = ParcelFileDescriptor.AutoCloseInputStream(file).use { it.bounded(4 * 1024 * 1024) }
        val wire = DirectoryWire.decode(raw) ?: throw IOException("目录响应无效")
        val code = wire.code.takeIf { it in 100..599 } ?: 200
        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code)
            .message(wire.message.ifBlank { if (code in 200..299) "OK" else "HTTP $code" })
            .headers(wire.headers()).body(wire.body.toResponseBody(null)).build()
    }.build()

    override fun onBind(intent: Intent) = binder
    override fun onUnbind(intent: Intent?): Boolean {
        active = null
        executor.execute { runtime.close() }
        return false
    }
    override fun onDestroy() {
        active = null
        executor.execute { runtime.close() }
        executor.shutdown()
        super.onDestroy()
    }
}

/** Crash-isolated helper process used only for reviewed JARs shipping native ABI .so files. */
class NativeDirectoryService : DirectoryService() {
    override val isolated: Boolean get() = false
}
