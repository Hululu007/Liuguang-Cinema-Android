package cn.liuguang.cinema.catalog

import android.app.Service
import android.content.Intent
import android.os.ParcelFileDescriptor
import cn.liuguang.cinema.data.PublicLookup
import cn.liuguang.cinema.data.bounded
import com.github.catvod.crawler.Spider
import java.io.ByteArrayOutputStream
import java.io.InputStream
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
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/** Small LRU of per-session runtimes with an independent lock per entry. */
internal class RuntimeLru<T : Any>(private val limit: Int = 6, private val dispose: (T) -> Unit) {
    class Entry<T>(val value: T) {
        private val lanes = Array(31) { ReentrantLock(true) }
        fun lock(lane: String) = lanes[(lane.hashCode() and Int.MAX_VALUE) % lanes.size]
        var users = 0
        var retired = false
        private var disposed = false
        fun readyToDispose(): Boolean {
            if (!retired || users != 0 || disposed) return false
            disposed = true
            return true
        }
    }
    private val entries = object : LinkedHashMap<String, Entry<T>>(8, 0.75f, true) {}

    inner class Lease internal constructor(internal val entry: Entry<T>,private val lane: ReentrantLock) {
        val value: T get() = entry.value
        private var released = false
        private var holdingLane = true
        // An open media body keeps this runtime leased, but does not need
        // the spider's API lock once the callback has returned.
        fun releaseLane() {
            if (!holdingLane) return
            holdingLane = false
            lane.unlock()
        }
        fun release() {
            if (released) return
            released = true
            releaseLane()
            val close = synchronized(entries) { entry.users--; entry.readyToDispose() }
            if (close) runCatching { dispose(entry.value) }
        }
    }

    fun acquire(key: String, lane: String = "", create: () -> T): Lease {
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
                if (synchronized(entries) { victim.readyToDispose() }) runCatching { dispose(victim.value) }
            }
            val gate = entry.lock(lane)
            var leased = false
            try {
                gate.lockInterruptibly()
                if (synchronized(entries) { !entry.retired }) {
                    leased = true
                    return Lease(entry,gate)
                }
                gate.unlock()
            } finally {
                if (!leased) {
                    val close = synchronized(entries) { entry.users--; entry.readyToDispose() }
                    if (close) runCatching { dispose(entry.value) }
                }
            }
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
            if (synchronized(entries) { entry.readyToDispose() }) runCatching { dispose(entry.value) }
        }
    }
}

// The native API uses an empty result both for a catalog without a detail
// endpoint and for a settings action handled entirely by its own window.
internal object DirectoryDetailResult {
    const val EMPTY = "!directory/EMPTY_DETAIL"
    const val CLOSED = "!directory/CLOSED_DETAIL"
    fun encode(raw: String,presented: Boolean): String =
        if (raw.isNotBlank()) raw else if (presented) CLOSED else EMPTY

    fun action(raw: String,presented: Boolean,note: String): String {
        if (raw.isNotBlank()) return raw
        // A dismissed native form is already the complete interaction. Preserve
        // explicit provider feedback, but never infer that an empty response succeeded.
        if (presented && note.isBlank()) return CLOSED
        return JSONObject().put("type","msg").put("msg",note.ifBlank {
            "站点未返回操作结果，请刷新核对"
        }).toString()
    }
}

/** Only standalone status messages are placeholders. Remarks, playable items, login prompts
 * and action cards belong to the directory even if they contain a matching word. */
internal object DirectoryPlaceholder {
    class Notice(val status: DirectoryFault) : IllegalStateException()
    private val loading = Regex(
        """^[….\s]*(?:(?:请稍[候等]|爬虫|插件|组件|资源|数据|站点|目录|接口|应用)[\s，,]*)*""" +
            """(?:正在\s*(?:加载|初始化|读取)中?|加载中|初始化中|读取中)[….\s！!，,]*(?:(?:请)?(?:耐心)?(?:稍[等候]|等待)[….\s！!]*)?$"""
    )
    private val verifying = Regex("""^(?:正在|等待|进行|访问|数据|网络|服务端|服务|资源|安全|权限|用户|身份|站点|环境|接口|组件|域名|连接|版本|尚未|未|待)*验证(?:中|未通过|异常|超时|失败)?$""")
    private val refreshLater = Regex("""^请稍后(?:再|重新|尝试|下拉|手动){0,2}刷新(?:页面|重试)?$""")
    private val promptWords = listOf("点击","点此","打开","进入","授权","登录","登陆","绑定","验证码","账号","扫描","扫码","二维码","浏览器","操作","地址","链接","提交","确认","选择","重置","安装","权限申请","跳转","解锁","同步","注册","切换","点开","付款","购买")
    private fun waitingForVerification(row: JSONObject, title: String): Boolean {
        if ("验证" !in title || title.length > 32) return false
        val note = row.optString("vod_remarks").ifBlank { row.optString("remarks") }
        if (note.length !in 5..32 || "刷新" !in note) return false
        // A request to sign in, scan or open another window is still an action.
        if (promptWords.any { it in title || it in note }) return false
        val instruction = note.filter(Char::isLetterOrDigit)
        if (refreshLater.matches(instruction) && verifying.matches(title.filter(Char::isLetterOrDigit))) return true
        // A second form names the view to refresh, e.g. 当前页. Require both
        // halves of the wait instruction and reject any other operation.
        val manual = "请稍后手动刷新"
        return "请稍" in title && instruction.startsWith(manual) &&
            instruction.drop(manual.length).let { it.length <= 4 && it.all { c -> c in '一'..'鿿' } }
    }
    private val protectedFields = listOf("vod_pic","pic","vod_pic_slide","vod_tag","vod_play_url",
        "vod_play_list","vod_play_from","action","url","link","qr","qrcode","type_id")
    private fun message(value: String): DirectoryFault? {
        val title = value.trim()
        if (title.isEmpty() || title.length > 96 ||
            ("加载" !in title && "初始化" !in title && "读取" !in title && "更新失败" !in title)) return null
        return when {
            loading.matches(title) -> DirectoryFault.STARTING
            ("组件" in title || "插件" in title || "爬虫" in title) &&
                ("加载失败" in title || "初始化失败" in title || "更新失败" in title || "读取失败" in title) &&
                promptWords.none { it in title } -> DirectoryFault.UPDATE
            else -> null
        }
    }

    /** Even a mixed list can contain a startup notice before the real cards.
     * Never discard an actionable row, a poster or a status in a film's remarks. */
    fun rowStatus(row: JSONObject, single: Boolean): DirectoryFault? {
        val name = row.optString("vod_name").ifBlank { row.optString("name") }
        val notice = message(name)
        if (notice == null && (!single || !waitingForVerification(row,name))) return null
        if (protectedFields.any { !row.isNull(it) && row.optString(it).isNotBlank() }) return null
        val id = row.optString("vod_id").ifBlank { row.optString("id") }.trim()
        if (id.startsWith('{') || id.startsWith('[') || "://" in id) return null
        val note = row.optString("vod_remarks").ifBlank { row.optString("remarks") }
        if (note.isNotBlank() && promptWords.any { it in note }) return null
        return notice ?: DirectoryFault.VERIFICATION
    }

    fun status(raw: String): DirectoryFault? {
        if (raw.length > 32 * 1024 || ("加载" !in raw && "初始化" !in raw && "更新失败" !in raw && "读取" !in raw &&
            "验证" !in raw && "\\u" !in raw)) return null
        val doc = runCatching { DirectoryHome.document(raw) }.getOrNull() ?: return message(raw)
        var data = doc
        for (depth in 0..4) {
            try { cn.liuguang.cinema.data.CatalogCodec.verifyStatus(data) }
            catch (_: cn.liuguang.cinema.data.UserProblem) { return null }
            if (depth == 4 || DirectoryHome.rows(data) != null) break
            data = data.optJSONObject("data") ?: data.optJSONObject("result") ?: break
        }
        val rows = DirectoryHome.rows(data)
        if (rows == null || rows.length() == 0) {
            if (listOf("class","classes","type_list").any { (data.optJSONArray(it)?.length() ?: 0) > 0 || (doc.optJSONArray(it)?.length() ?: 0) > 0 }) return null
            if (data.has("vod_id") || data.has("vod") || data.has("vod_play_list")) return null
            return listOf("msg","message","info","note","error","name").firstNotNullOfOrNull { message(data.optString(it)) }
        }
        if (rows.length() > 8) return null
        var status: DirectoryFault? = null
        for (i in 0 until rows.length()) {
            val notice = when (val row = rows.opt(i)) {
                is String -> message(row)
                is JSONObject -> rowStatus(row,rows.length() == 1)
                else -> null
            } ?: return null
            if (status != null && status != notice) return null
            status = notice
        }
        return status
    }

    fun isPlaceholder(raw: String) = status(raw) == DirectoryFault.STARTING
}

/** Preserve real home lists, including CMS envelopes and bare arrays, before fallback. */
internal object DirectoryHome {
    private val keys = listOf("list","data","result","videos","vod_list","search_list")
    fun document(raw: String): JSONObject = if (raw.trimStart().startsWith("["))
        JSONObject().put("list",JSONArray(raw)) else JSONObject(raw)
    fun rows(doc: JSONObject): JSONArray? = keys.firstNotNullOfOrNull { doc.optJSONArray(it) }
    fun payload(doc: JSONObject): JSONObject {
        var current = doc
        for (i in 0 until 4) {
            if (rows(current) != null) break
            current = current.optJSONObject("data") ?: current.optJSONObject("result") ?: break
        }
        return current
    }
    private fun hasCategories(raw: String) = runCatching {
        cn.liuguang.cinema.data.CatalogCodec.parse(raw,"directory.home").categories.isNotEmpty()
    }.getOrDefault(false)

    fun merge(raw: String, lastAttempt: Boolean = false, fallback: () -> String): String {
        val notice = DirectoryPlaceholder.status(raw)
        if (notice != null && !hasCategories(raw)) {
            // Some components publish their recommendations separately while
            // homeContent keeps its initial spinner. Try that native API once.
            if (notice != DirectoryFault.STARTING || !lastAttempt) return raw
            val extra = try { fallback() }
                catch (e: InterruptedException) { throw e }
                catch (e: java.util.concurrent.CancellationException) { throw e }
                catch (_: Exception) { return raw }
                catch (_: LinkageError) { return raw }
            if (DirectoryPlaceholder.status(extra) != null) return raw
            val page = try { cn.liuguang.cinema.data.CatalogCodec.parse(extra,"directory.home") }
                catch (_: Exception) { return raw }
            return if (page.films.isNotEmpty() || page.categories.isNotEmpty()) extra else raw
        }
        val doc = document(raw)
        val target = payload(doc)
        if (notice != null) {
            keys.firstOrNull { target.optJSONArray(it) != null }?.let { target.put(it,JSONArray()) }
            return doc.toString()
        }
        if ((rows(target)?.length() ?: 0) > 0) return raw
        val extra = try { fallback() }
            catch (e: InterruptedException) { throw e }
            catch (e: java.util.concurrent.CancellationException) { throw e }
            catch (e: Exception) { if (hasCategories(raw)) return raw else throw e }
            // Some providers load an optional native recommender only in homeVideoContent.
            catch (e: LinkageError) { if (hasCategories(raw)) return raw else throw e }
        if (DirectoryPlaceholder.status(extra) != null) return if (hasCategories(raw)) raw else extra
        val list = runCatching {
            cn.liuguang.cinema.data.CatalogCodec.parse(extra,"directory.home")
            rows(payload(document(extra)))
        }.getOrNull()
        if (list != null && list.length() > 0) target.put("list",list)
        return doc.toString()
    }
}

/** Preserve system resolution for explicitly local directory resources.
 * PublicLookup checks all resolved addresses before using a selected fallback. */
internal class DirectoryLookup(private val external: okhttp3.Dns, private val system: okhttp3.Dns) : okhttp3.Dns {
    override fun lookup(hostname: String): List<java.net.InetAddress> {
        val name = hostname.lowercase().trimEnd('.')
        return if (PublicLookup.allowedName(name)) external.lookup(name) else system.lookup(hostname)
    }
}

/** Android supplies a fresh isolated UID. The service has no application files, accounts or socket permission. */
open class DirectoryService : Service() {
    protected open val isolated: Boolean get() = true
    private val executor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "directory-worker").apply { isDaemon = true }
    }
    private val runtimes = RuntimeLru<DirectoryRuntime>(6) { runtime -> runCatching { runtime.close() } }
    // Interrupt a cancelled wait inside playerContent, including a site waiting for a
    // scan that is no longer on screen. Never interrupt a reused executor thread.
    private inner class Pending {
        private var source: InputStream? = null
        private var cancelled = false
        private var worker: Thread? = null
        @Synchronized fun enter() {
            if (cancelled) throw InterruptedException()
            worker = Thread.currentThread()
        }
        @Synchronized fun reading(stream: InputStream) {
            if (cancelled) throw InterruptedException()
            source = stream
        }
        @Synchronized fun cancel() {
            if (cancelled) return
            cancelled = true
            worker?.interrupt()
            // A network read may ignore interruption. Never block Binder.
            source?.let { stream -> runCatching { executor.execute { runCatching { stream.close() } } } }
        }
        @Synchronized fun leave() { worker = null; source = null }
    }
    private val pending = java.util.concurrent.ConcurrentHashMap<String, Pending>()
    private val binder = object : IDirectory.Stub() {
        override fun cancel(requestId: String) {
            pending[requestId]?.cancel()
            if (!isolated) DirectoryWindow.release(requestId)
        }
        override fun read(requestId: String, archive: ParcelFileDescriptor, query: String, result: ParcelFileDescriptor, network: IReadPublic) {
            val work = Pending()
            if (pending.putIfAbsent(requestId,work) != null) {
                archive.close()
                result.closeWithError("重复请求")
                return
            }
            executor.execute {
                val parent = Thread.currentThread().contextClassLoader
                var lease: RuntimeLru<DirectoryRuntime>.Lease? = null
                var runtime: DirectoryRuntime? = null
                var acquired: Spider? = null
                var window: DirectoryWindow? = null
                try {
                    work.enter()
                    val request = JSONObject(query)
                    val session = request.optString("session")
                    val archiveKey = request.optString("jar").takeIf { it.matches(Regex("[0-9a-fA-F]{8,64}")) }
                        ?: session.ifEmpty { "archive" }
                    val key = "$archiveKey:$session"
                    val lane = if (isolated) "" else request.optString("api")
                    lease = runtimes.acquire(key,lane) { DirectoryRuntime(applicationContext, isolated) }
                    runtime = lease.value
                    val mapped = !isolated && request.optBoolean("_cookieMap")
                    runtime.cookieBridge(if (mapped) network else null)
                    val native = if (isolated) null else nativeClient(request.optString("_directoryDns"))
                    Spider.installDirectoryTransport(if (native == null || mapped) transport(network,native) else native)
                    com.github.catvod.utils.Notify.clear()
                    val spider = runtime.obtain(archive, request)
                    acquired = spider
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    if (!isolated && request.optString("_window") == requestId)
                        window = runtime.openWindow(requestId,network)
                    if (request.optString("op") == "proxy") {
                        // The worker can be recreated between playback and a
                        // playlist/key request. Rebind only its local archive.
                        proxyEndpoint(discover = true)
                        val params = hashMapOf<String,String>()
                        request.optJSONObject("params")?.let { obj ->
                            obj.keys().forEach { key -> params[key] = obj.optString(key) }
                        }
                        writeProxy(spider.directoryProxy(params) ?: com.github.catvod.proxy.Proxy.proxy(params),
                            result,network,work,lease::releaseLane)
                        return@execute
                    }
                    val raw = execute(spider, request)
                    val json = if (request.optString("op") == "player") {
                        val possible = "/proxy" in raw && ("127.0.0.1:" in raw || "localhost:" in raw)
                        val endpoint = proxyEndpoint(discover = possible)
                        val mapped = endpoint?.player(raw) ?: raw
                        if (!isolated && possible && mapped===raw && "127.0.0.1:-1" in raw) {
                            val owner = com.github.catvod.Init.context()?.classLoader as? JarFirstClassLoader
                            owner?.let { LocalProxyEndpoint.instanceCallback(spider,it::owns) }?.player(raw) ?: raw
                        } else mapped
                    } else raw
                    window?.awaitDialog()
                    val value = when (request.optString("op")) {
                        "detail" -> DirectoryDetailResult.encode(json,window?.presented == true)
                        "action" -> DirectoryDetailResult.action(json,window?.presented == true,
                            com.github.catvod.utils.Notify.consumeLast())
                        else -> json
                    }
                    require(value.isNotBlank())
                    val data = value.toByteArray()
                    require(data.size <= 8 * 1024 * 1024)
                    ParcelFileDescriptor.AutoCloseOutputStream(result).use { it.write(data) }
                } catch (error: Throwable) {
                    // Only a closed set of codes may cross the boundary, never a provider message or URL.
                    runCatching {
                        val fault = if (error is DirectoryPlaceholder.Notice) error.status
                            else runtime?.failure(error) ?: DirectoryFault.QUERY
                        val kind = if (error is DirectoryPlaceholder.Notice) null else (error.cause ?: error).javaClass.simpleName
                            .takeIf { it.matches(Regex("[A-Za-z0-9_$]{1,48}")) }
                        val tag = ("!directory/" + fault.name + if (kind != null) "/$kind" else "").toByteArray()
                        ParcelFileDescriptor.AutoCloseOutputStream(result).use { it.write(tag) }
                    }
                } finally {
                    work.leave()
                    pending.remove(requestId,work)
                    window?.close()
                    DirectoryWindow.leave()
                    runtime?.cookieBridge(null)
                    runCatching { runtime?.release(acquired) }
                    com.github.catvod.utils.Notify.clear()
                    com.github.catvod.Init.init(null)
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
        if (q.optString("op") !in setOf("home","category","search","detail")) return dispatch(spider,q)
        var retries = 0
        while (true) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val answer = dispatch(spider,q,lastAttempt = retries == startupDelays.size)
            val status = DirectoryPlaceholder.status(answer) ?: return answer
            if (status != DirectoryFault.STARTING || retries == startupDelays.size) throw DirectoryPlaceholder.Notice(status)
            Thread.sleep(startupDelays[retries++])
        }
    }

    private val startupDelays = longArrayOf(250L,650L,1400L,2500L)

    private fun dispatch(spider: Spider, q: JSONObject, lastAttempt: Boolean = false): String {
        val value = q.getString("value")
        val page = q.getInt("page").toString()
        return when (q.getString("op")) {
            "home" -> {
                val raw = spider.homeContent(true).orEmpty().ifBlank { "{}" }
                DirectoryHome.merge(raw,lastAttempt) { spider.homeVideoContent().orEmpty() }
            }
            "category" -> {
                val filters = q.getJSONObject("filters")
                val options = HashMap<String, String>()
                filters.keys().forEach { options[it] = filters.getString(it) }
                spider.categoryContent(value, page, true, options)
            }
            "search" -> spider.searchContent(value, false, page)
            "detail" -> spider.detailContent(listOf(value)).orEmpty()
            "player" -> {
                val flag = q.optString("flag")
                val id = q.optString("id").ifBlank { value }
                val vip = q.optJSONArray("vip")?.let { array ->
                    (0 until array.length()).map { array.optString(it) }.filter(String::isNotBlank)
                }.orEmpty()
                spider.playerContent(flag, id, vip).orEmpty().ifBlank {
                    JSONObject().put("type","msg").put("msg",com.github.catvod.utils.Notify.consumeLast().ifBlank {
                        "站点播放接口未返回地址或授权信息，请重试、切换线路或检查网盘授权"
                    }).toString()
                }
            }
            "live" -> spider.liveContent(value)
            "action" -> spider.action(value).orEmpty().trim()
            else -> throw IllegalArgumentException()
        }
    }

    /** Serialize the flexible CatVod proxyLocal return shapes for the host proxy server. */
    private fun proxyEndpoint(discover: Boolean = false): LocalProxyEndpoint? {
        if (isolated) return null
        val owner = com.github.catvod.Init.context()?.classLoader as? JarFirstClassLoader ?: return null
        if (discover) owner.bindLocalProxy()
        return owner.proxyEndpoint
    }

    private fun writeProxy(result: Any?, destination: ParcelFileDescriptor, network: IReadPublic,
                           pending: Pending, releaseLane: () -> Unit) {
        if (result == null) throw IllegalArgumentException()
        var status = 200
        var contentType = "application/octet-stream"
        var body: ByteArray? = null
        var source: InputStream? = null
        val headers = JSONObject()
        fun consume(value: Any?, first: Boolean) {
            when (value) {
                null -> Unit
                is ByteArray -> body = value
                is InputStream -> {
                    if (source != null) { value.close(); throw IOException("Multiple proxy streams") }
                    source = value
                }
                is Number -> if (first && value.toInt() in 200..599) status = value.toInt()
                is Map<*, *> -> value.forEach { (k, v) ->
                    if (k != null && v != null && headers.length() < 64)
                        headers.put(k.toString().take(128),v.toString().take(4096))
                }
                is String -> {
                    val trimmed = value.trim()
                    if (trimmed.matches(Regex("^[A-Za-z0-9.+-]+/[A-Za-z0-9.+-]+.*$")) && contentType == "application/octet-stream")
                        contentType = trimmed.take(256)
                    else if (body == null && source == null) body = value.toByteArray(Charsets.UTF_8)
                }
                is ByteArrayOutputStream -> body = value.toByteArray()
                else -> if (body == null && source == null) body = value.toString().toByteArray(Charsets.UTF_8)
            }
        }
        fun send(bytes: ByteArray, type: String) {
            val meta = JSONObject().put("status",status).put("contentType",type).put("headers",headers)
            val frame = DirectoryProxyFrame(meta,bytes)
            ParcelFileDescriptor.AutoCloseOutputStream(destination).use { frame.write(it) }
        }
        try {
            if (result is Array<*>) result.forEachIndexed { i,item -> consume(item,i == 0) }
            else consume(result,true)
            source?.buffered()?.let { reader ->
                pending.reading(reader)
                val prefix = if (isolated) null else LiveFlv.header(reader,status,contentType)
                if (prefix != null) {
                    val media = network.openLive()
                    if (media == null) {
                        // A manifest probe or HEAD wants just the verified type.
                        send(prefix,LiveFlv.MIME)
                    } else ParcelFileDescriptor.AutoCloseOutputStream(media).use { output ->
                        releaseLane()
                        send(prefix,LiveFlv.MIME)
                        LiveFlvClock.copy(reader,output)
                    }
                    return
                }
                body = reader.bounded(DirectoryProxyFrame.MAX_BODY)
            }
            val original = body ?: ByteArray(0)
            val endpoint = proxyEndpoint()
            val bytes = if (endpoint != null && (contentType.contains("mpegurl",true) ||
                    original.size >= 7 && String(original,0,7,Charsets.ISO_8859_1) == "#EXTM3U"))
                endpoint.playlist(original.toString(Charsets.UTF_8)).toByteArray() else original
            send(bytes,contentType)
        } finally {
            runCatching { source?.close() }
        }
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

    // At most one client per built-in resolver. Share the dispatcher and pool,
    // but do not mutate the policy of another site's in-flight request.
    private val clients = java.util.concurrent.ConcurrentHashMap<String,OkHttpClient>()
    private fun nativeClient(provider: String): OkHttpClient {
        val selection = PublicLookup.canonical(provider)
        if (selection == "system") return directClient
        return clients.computeIfAbsent(selection) {
            val resolver = PublicLookup().apply { configure(it) }
            directClient.newBuilder().dns(DirectoryLookup(resolver,directClient.dns)).build()
        }
    }

    private fun transport(network: IReadPublic, native: OkHttpClient? = null): OkHttpClient =
        (native ?: directClient).newBuilder().addInterceptor { chain ->
        val req = chain.request()
        if (native != null && req.headers("Cookie").none { "lg_site=" in it }) return@addInterceptor chain.proceed(req)
        if (native != null && req.headers("Cookie").size != 1) throw IOException("站点账号引用无效")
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
        pending.keys.forEach(binder::cancel)
        runtimes.closeAll()
        executor.shutdown()
        super.onDestroy()
    }
}

/** Crash-isolated helper process used by local JARs and reviewed native libraries. */
class NativeDirectoryService : DirectoryService() {
    override val isolated: Boolean get() = false
}
