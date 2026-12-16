package cn.liuguang.cinema.catalog

import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.ParcelFileDescriptor
import cn.liuguang.cinema.data.bounded
import com.github.catvod.crawler.Spider
import dalvik.system.InMemoryDexClassLoader
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.zip.ZipInputStream

/** Android supplies a fresh isolated UID. The service has no application files, accounts or socket permission. */
class DirectoryService : Service() {
    private val executor = Executors.newSingleThreadExecutor()
    private val binder = object : IDirectory.Stub() {
        override fun read(archive: ParcelFileDescriptor, query: String, result: ParcelFileDescriptor, network: IReadPublic) {
            executor.execute {
                try {
                    val request = JSONObject(query)
                    val api = request.getString("api")
                    require(api.matches(Regex("csp_[A-Za-z0-9_]{1,120}")))
                    val loader = loadDex(archive)
                    Spider.installDirectoryTransport(transport(network))
                    val type = Class.forName("com.github.catvod.spider." + api.removePrefix("csp_"), true, loader)
                    val json = type.asSubclass(Spider::class.java).getDeclaredConstructor().newInstance().use { spider ->
                        spider.siteKey = request.getString("key")
                        spider.init(applicationContext, request.getString("ext"))
                        dispatch(spider, request)
                    }
                    val data = json.toByteArray()
                    require(data.size <= 2 * 1024 * 1024)
                    ParcelFileDescriptor.AutoCloseOutputStream(result).use { it.write(data) }
                } catch (_: Throwable) {
                    // Do not propagate a vendor exception or credential-bearing URL to the host.
                    runCatching { result.closeWithError("目录无法执行") }
                } finally {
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
                val raw = spider.homeContent(true).ifBlank { "{}" }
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
            else -> throw IllegalArgumentException()
        }
    }

    private fun loadDex(archive: ParcelFileDescriptor): ClassLoader {
        val parts = mutableListOf<ByteBuffer>()
        var left = 48 * 1024 * 1024
        ZipInputStream(ParcelFileDescriptor.AutoCloseInputStream(archive)).use { zip ->
            var count = 0
            while (true) {
                val entry = zip.nextEntry ?: break
                require(++count <= 1024 && !entry.name.contains(".."))
                val bytes = zip.bounded(left)
                left -= bytes.size
                if (entry.name.matches(Regex("classes[0-9]*\\.dex"))) {
                    require(parts.size < 12 && bytes.size > 64)
                    parts.add(ByteBuffer.allocateDirect(bytes.size).apply { put(bytes); rewind() })
                }
            }
        }
        require(parts.isNotEmpty())
        return if (Build.VERSION.SDK_INT >= 27) InMemoryDexClassLoader(parts.toTypedArray(), classLoader)
            else InMemoryDexClassLoader(parts.single(), classLoader)
    }

    private fun transport(network: IReadPublic): OkHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
        val req = chain.request()
        if (req.method != "GET") throw IOException("仅支持目录查询")
        val headers = JSONObject().apply { req.headers.names().forEach { put(it, req.header(it)) } }
        val file = network.get(req.url.toString(), headers.toString()) ?: throw IOException("请求被拒绝")
        val bytes = ParcelFileDescriptor.AutoCloseInputStream(file).use { it.bounded(2 * 1024 * 1024) }
        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(bytes.toResponseBody()).build()
    }.build()

    override fun onBind(intent: Intent) = binder
    override fun onDestroy() { executor.shutdownNow(); super.onDestroy() }
}
