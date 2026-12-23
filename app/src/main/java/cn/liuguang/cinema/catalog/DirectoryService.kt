package cn.liuguang.cinema.catalog

import android.app.Service
import android.content.Intent
import android.os.ParcelFileDescriptor
import cn.liuguang.cinema.data.CatalogContainers
import cn.liuguang.cinema.data.PublicLookup
import cn.liuguang.cinema.data.RepositoryInput
import cn.liuguang.cinema.data.bounded
import cn.liuguang.cinema.data.hasSiteMarker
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
    init { require(limit > 0) }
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
    // An open response can keep an evicted runtime alive. A further request
    // from that session must rejoin it, never start a second copy of its SDK.
    private val draining = mutableMapOf<String, Entry<T>>()

    inner class Lease internal constructor(private val key: String, internal val entry: Entry<T>,private val lane: ReentrantLock) {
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
        fun discard() {
            synchronized(entries) {
                if (released) return
                entries.remove(key,entry)
                draining.remove(key,entry)
                entry.retired = true
            }
        }
        fun release() {
            if (released) return
            released = true
            releaseLane()
            leave(key,entry)
        }
    }

    private fun leave(key: String, entry: Entry<T>) {
        val close = synchronized(entries) {
            check(entry.users > 0)
            entry.users--
            if (entry.users == 0 && draining.remove(key,entry)) entry.retired = true
            entry.readyToDispose()
        }
        if (close) runCatching { dispose(entry.value) }
    }

    fun acquire(key: String, lane: String = "", create: () -> T): Lease {
        var victim: Entry<T>? = null
        val entry = synchronized(entries) {
            // closeSession interrupts workers before retiring the entry, even
            // when a queued worker has not yet reached lockInterruptibly().
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            entries.getOrPut(key) { draining.remove(key) ?: Entry(create()) }.also { current ->
                current.users++
                if (entries.size > limit) {
                    val iterator = entries.entries.iterator()
                    val row = iterator.next()
                    val name = row.key
                    val old = row.value
                    iterator.remove()
                    if (old.users == 0) {
                        old.retired = true
                        if (old.readyToDispose()) victim = old
                    } else {
                        draining[name] = old
                    }
                }
            }
        }
        victim?.let { runCatching { dispose(it.value) } }
        val gate = entry.lock(lane)
        var leased = false
        try {
            gate.lockInterruptibly()
            if (synchronized(entries) { entry.retired }) {
                gate.unlock()
                throw InterruptedException("Directory session retired")
            }
            leased = true
            return Lease(key,entry,gate)
        } finally {
            if (!leased) leave(key,entry)
        }
    }

    fun close(key: String) {
        val value = synchronized(entries) {
            val entry = entries.remove(key) ?: draining.remove(key) ?: return
            entry.retired = true
            entry.takeIf { it.readyToDispose() }
        }
        if (value != null) runCatching { dispose(value.value) }
    }

    fun closeAll() {
        val values = synchronized(entries) {
            val list = entries.values + draining.values
            entries.clear()
            draining.clear()
            list.forEach { it.retired = true }
            list
        }
        for (entry in values) {
            if (synchronized(entries) { entry.readyToDispose() }) runCatching { dispose(entry.value) }
        }
    }
}

// Settings entries may implement a command in detailContent itself. A
// loading placeholder is not permission to run the gesture a second time.
internal object DirectorySubmission {
    fun once(operation: String, gesture: Boolean) = operation == "action" || gesture && operation == "detail"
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
        for (depth in 0..CatalogContainers.DEPTH) {
            try { cn.liuguang.cinema.data.CatalogCodec.verifyStatus(data) }
            catch (_: cn.liuguang.cinema.data.UserProblem) { return null }
            if (depth == CatalogContainers.DEPTH || DirectoryHome.rows(data) != null) break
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
    private val keys = CatalogContainers.lists
    fun document(raw: String): JSONObject {
        val text = RepositoryInput.normalizeJson(raw.trimStart('\uFEFF',' ','\r','\n','\t'))
        return if (text.startsWith("[")) JSONObject().put("list",JSONArray(text))
        else CatalogContainers.expand(JSONObject(text))
    }
    fun rows(doc: JSONObject): JSONArray? = CatalogContainers.rows(doc)
    fun payload(doc: JSONObject): JSONObject {
        var current = doc
        for (i in 0 until CatalogContainers.DEPTH) {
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
        // A complete settings dialog is already a response. In particular,
        // do not replace a login challenge's empty list with recommendations.
        if (cn.liuguang.cinema.data.catalogPresentation(raw) != null) return raw
        var envelope = doc
        while (true) {
            try { cn.liuguang.cinema.data.CatalogCodec.verifyStatus(envelope) }
            catch (_: cn.liuguang.cinema.data.UserProblem) { return raw }
            if (envelope === target) break
            envelope = envelope.optJSONObject("data") ?: envelope.optJSONObject("result") ?: break
        }
        val extra = try { fallback() }
            catch (e: InterruptedException) { throw e }
            catch (e: java.util.concurrent.CancellationException) { throw e }
            catch (e: Exception) { if (hasCategories(raw)) return raw else throw e }
            // Some providers load an optional native recommender only in homeVideoContent.
            catch (e: LinkageError) { if (hasCategories(raw)) return raw else throw e }
        if (DirectoryPlaceholder.status(extra) != null) return if (hasCategories(raw)) raw else extra
        if (!hasCategories(raw) && cn.liuguang.cinema.data.catalogPresentation(extra) != null) return extra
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
    private val runtimes = RuntimeLru<DirectoryRuntime>(6) { runtime ->
        // onUnbind may run while another connection is being established.
        // Retire its entries synchronously, but never call a provider's
        // destroy/close callback on Android's UI thread.
        if (android.os.Looper.myLooper() === android.os.Looper.getMainLooper())
            executor.execute { runCatching { runtime.close() } }
        else runCatching { runtime.close() }
    }
    // Interrupt a cancelled wait inside playerContent, including a site waiting for a
    // scan that is no longer on screen. Never interrupt a reused executor thread.
    private inner class Pending(val session: String) {
        private var source: InputStream? = null
        private var cancelled = false
        private var worker: Thread? = null
        private var scope: DirectoryTransport.Scope? = null
        @Synchronized fun attach(value: DirectoryTransport.Scope) {
            if (cancelled) throw InterruptedException()
            scope = value
        }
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
            val calls = scope?.revoke().orEmpty()
            worker?.interrupt()
            // A network read may ignore interruption. Never block Binder.
            if (calls.isNotEmpty()) runCatching { executor.execute { calls.forEach { it.cancel() } } }
            source?.let { stream -> runCatching { executor.execute { runCatching { stream.close() } } } }
        }
        @Synchronized fun leave() { worker = null; source = null; scope = null }
    }
    private val pending = java.util.concurrent.ConcurrentHashMap<String, Pending>()
    private val binder = object : IDirectory.Stub() {
        override fun cancel(requestId: String) {
            pending[requestId]?.cancel()
            if (!isolated) DirectoryWindow.release(requestId)
        }
        override fun closeSession(sessionId: String) {
            pending.forEach { (id,work) -> if (work.session == sessionId) cancel(id) }
            // close() can call provider code. Keep it off Binder.
            if (!executor.isShutdown) runCatching { executor.execute { runtimes.close(sessionId) } }
        }
        override fun read(sessionId: String, requestId: String, archive: ParcelFileDescriptor, query: String, result: ParcelFileDescriptor, network: IReadPublic) {
            val work = Pending(sessionId)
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
                var networkScope: DirectoryTransport.Scope? = null
                var editing = false
                try {
                    work.enter()
                    val request = JSONObject(query)
                    ensureHelperThreadShield()
                    require(sessionId == request.getString("session") && sessionId.matches(Regex("catalog[0-9a-f]{32}")))
                    val lane = if (isolated) "" else request.optString("api")
                    lease = runtimes.acquire(sessionId,lane) { DirectoryRuntime(applicationContext, isolated) }
                    runtime = lease.value
                    val mapped = !isolated && request.optBoolean("_cookieMap")
                    runtime.cookieBridge(if (mapped) network else null)
                    val native = if (isolated) null else nativeClient(request.optString("_directoryDns"))
                    val single = native != null && (request.optBoolean("_singleAttempt") || request.optString("op") == "action")
                    val route = if (native == null || mapped) transport(network,native)
                        else okhttp3.Interceptor { chain -> chain.proceed(chain.request()) }
                    val active = runtime.transport.open(request.getString("site"),native ?: directClient,route,single,mapped)
                    networkScope = active
                    work.attach(active)
                    com.github.catvod.utils.Notify.clear()
                    val edits = if (!isolated && request.optBoolean("_writeOptions")) DirectoryOptions.Edits() else null
                    val nativeCreds = if (!isolated && request.optBoolean("_writeOptions")) DirectoryNativeCredentials.Edits() else null
                    val spider = runtime.obtain(archive, request, network, mapped)
                    acquired = spider
                    // Never persist implicit constructor defaults or background
                    // catalog activity as a user change.
                    runtime.editSettings(edits)
                    runtime.editNativeCredentials(nativeCreds)
                    editing = edits != null
                    val fileSnapshot = if (nativeCreds != null) runtime.snapshotTextFiles() else emptyMap()
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    if (!isolated && request.optString("_window") == requestId) {
                        if (request.optBoolean("_windowLazy")) DirectoryWindow.defer(requestId)
                        window = runtime.openWindow(requestId,network,edits,nativeCreds)
                    }
                    if (request.optString("op") == "proxy") {
                        // The worker can be recreated between playback and a
                        // playlist/key request. Rebind only its local archive.
                        proxyEndpoint(discover = true)
                        val params = hashMapOf<String,String>()
                        request.optJSONObject("params")?.let { obj ->
                            obj.keys().forEach { key -> params[key] = obj.optString(key) }
                        }
                        // Keep the caller's offset even if the component edits its parameter map.
                        val requestedRange = params["range"]
                        writeProxy(spider.directoryProxy(params) ?: com.github.catvod.proxy.Proxy.proxy(params),
                            result,network,work,requestedRange,lease::releaseLane)
                        return@execute
                    }
                    val raw = execute(spider, request)
                    val json = if (request.optString("op") == "player") {
                        val possible = "/proxy" in raw && ("127.0.0.1:" in raw || "localhost:" in raw)
                        val endpoint = proxyEndpoint(discover = possible)
                        val mapped = endpoint?.player(raw) ?: raw
                        if (!isolated && possible && mapped === raw) {
                            val owner = com.github.catvod.Init.context()?.classLoader as? JarFirstClassLoader
                            when {
                                "127.0.0.1:-1" in raw -> owner?.let { LocalProxyEndpoint.instanceCallback(spider, it::owns) }?.player(raw) ?: raw
                                ("127.0.0.1:9978/proxy?" in raw || "localhost:9978/proxy?" in raw) &&
                                    owner != null && (LocalProxyEndpoint.hasProxyHandler(spider, owner::owns) || owner.hasProxyBridge()) ->
                                    LocalProxyEndpoint.split().player(raw)
                                else -> mapped
                            }
                        } else mapped
                    } else raw
                    window?.awaitDialog()
                    if (mapped && !isolated) runtime.detectClearedSyncedProviders()
                    if (nativeCreds != null && !isolated) runtime.diffNativeCredentialFiles(fileSnapshot, nativeCreds)
                    val value = when (val operation = request.optString("op")) {
                        "detail" -> DirectoryDetailResult.encode(json,window?.presented == true)
                        "action" -> DirectoryDetailResult.action(json,window?.presented == true,
                            com.github.catvod.utils.Notify.consumeLast())
                        "player","search" -> DirectoryGap.encode(spider,operation,json,window?.presented == true,
                            com.github.catvod.utils.Notify.consumeLast())
                        else -> json
                    }
                    require(value.isNotBlank())
                    val data = value.toByteArray()
                    require(data.size <= 8 * 1024 * 1024)
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    val valid = !value.startsWith("!directory/") || value == DirectoryDetailResult.CLOSED || window?.presented == true
                    if (valid) {
                        edits?.changes()?.let { check(network.stageSettings(it)) }
                        nativeCreds?.changes()?.let { network.stageNativeCredentials(it) }
                    }
                    else if (editing) lease.discard()
                    ParcelFileDescriptor.AutoCloseOutputStream(result).use { it.write(data) }
                } catch (error: Throwable) {
                    // SharedPreferences were visible inside the worker while
                    // the gesture ran. Discard uncommitted values before the
                    // host can receive the error and retry.
                    if (editing) lease?.discard()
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
                    runCatching { networkScope?.close() }
                    work.leave()
                    pending.remove(requestId,work)
                    window?.close()
                    DirectoryWindow.leave()
                    runtime?.cookieBridge(null)
                    runtime?.editSettings(null)
                    runtime?.editNativeCredentials(null)
                    runCatching { runtime?.release(acquired) }
                    com.github.catvod.utils.Notify.clear()
                    com.github.catvod.Init.init(null)
                    Thread.currentThread().contextClassLoader = parent
                    runCatching { result.close() }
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
            if (q.optBoolean("_singleAttempt") || status != DirectoryFault.STARTING || retries == startupDelays.size)
                throw DirectoryPlaceholder.Notice(status)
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
            "search" -> spider.searchContent(value, false, page).orEmpty()
            "detail" -> spider.detailContent(listOf(value)).orEmpty()
            "player" -> {
                val flag = q.optString("flag")
                val id = q.optString("id").ifBlank { value }
                val vip = q.optJSONArray("vip")?.let { array ->
                    (0 until array.length()).map { array.optString(it) }.filter(String::isNotBlank)
                }.orEmpty()
                spider.playerContent(flag, id, vip).orEmpty()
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
                           pending: Pending, requestedRange: String?, releaseLane: () -> Unit) {
        if (result == null) throw IllegalArgumentException()
        var status = 200
        var contentType = "application/octet-stream"
        var body: ByteArray? = null
        var source: InputStream? = null
        val headers = linkedMapOf<String,String>()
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
                    if (k != null && v != null) DirectoryMedia.addHeader(headers,k.toString(),v)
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
        fun send(bytes: ByteArray, type: String, progressive: Boolean = false) {
            val meta = JSONObject().put("status",status).put("contentType",type).put("headers",JSONObject(headers))
            if (progressive) meta.put("progressive",true)
            val frame = DirectoryProxyFrame(meta,bytes)
            ParcelFileDescriptor.AutoCloseOutputStream(destination).use { frame.write(it) }
        }
        try {
            if (result is Array<*>) {
                // Own the stream before rejecting header maps, whatever their position.
                result.forEachIndexed { i,item -> if (item !is Map<*,*>) consume(item,i == 0) }
                result.forEach { item -> if (item is Map<*,*>) consume(item,false) }
            } else consume(result,true)
            val reader = source?.buffered()?.also { pending.reading(it) }
            val prefix = if (isolated || reader == null) null else LiveFlv.header(reader,status,contentType)
            if (prefix != null) headers.keys.retainAll(DirectoryMedia.liveHeaders(headers).keys)
            val frame = if (status == 200 || status == 206)
                DirectoryMedia.frame(status,contentType,headers,verifiedFlv=prefix != null)?.takeIf { it.matches(requestedRange) }
                    ?: throw IOException("Invalid directory media range")
            else null
            if (reader != null) {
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
                // Only a verified local runtime can stream a finite file through
                // the existing cancellable pipe. Isolated components, playlists,
                // small objects and non-media responses retain the bounded frame.
                if (!isolated && frame?.stream == true && DirectoryMedia.binary(reader,frame.bytes,frame.start ?: 0L)) {
                    val media = network.openLive()
                    if (media == null) send(ByteArray(0),contentType,progressive=true)
                    else ParcelFileDescriptor.AutoCloseOutputStream(media).use { output ->
                        releaseLane()
                        send(ByteArray(0),contentType,progressive=true)
                        DirectoryMedia.copy(reader,output,frame.bytes)
                    }
                    return
                }
                body = reader.bounded(DirectoryProxyFrame.MAX_BODY)
            }
            val original = body ?: ByteArray(0)
            if (frame != null && frame.bytes >= 0 && frame.bytes != original.size.toLong())
                throw IOException("Incorrect proxy frame size")
            val endpoint = proxyEndpoint()
            val bytes = if (status == 200 && endpoint != null && (contentType.contains("mpegurl",true) ||
                    original.size >= 7 && String(original,0,7,Charsets.ISO_8859_1) == "#EXTM3U"))
                endpoint.playlist(original.toString(Charsets.UTF_8)).toByteArray() else original
            if (bytes !== original) headers.keys.removeAll { it.equals("Content-Length",true) }
            send(bytes,contentType)
        } finally {
            runCatching { source?.close() }
        }
    }

    private val directClient by lazy {
        OkHttpClient.Builder()
            .dispatcher(Dispatcher().apply { maxRequests = 128; maxRequestsPerHost = 32 })
            .connectionPool(ConnectionPool(48, 3, TimeUnit.MINUTES))
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(22, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .addNetworkInterceptor { chain ->
                // Also covers stale references after revocation and redirects.
                // Valid bridge requests never reach this native transport.
                val request = chain.request()
                if (request.url.toString().hasSiteMarker() || request.headers.any { it.second.hasSiteMarker() })
                    throw IOException("站点账号引用无效")
                chain.proceed(request)
            }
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

    private fun transport(network: IReadPublic, native: OkHttpClient? = null): okhttp3.Interceptor =
        okhttp3.Interceptor { chain ->
            val req = chain.request()
            if (req.url.toString().hasSiteMarker() || req.headers.any { !it.first.equals("Cookie",true) && it.second.hasSiteMarker() })
                throw IOException("站点账号引用无效")
            if (native != null && req.headers("Cookie").none { it.hasSiteMarker() }) return@Interceptor chain.proceed(req)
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
        }

    override fun onCreate() {
        super.onCreate()
        ensureHelperThreadShield()
        installHelperMainLooperShield()
    }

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

    companion object {
        private val mainLooperShieldInstalled = java.util.concurrent.atomic.AtomicBoolean(false)
        @Volatile private var previousUncaughtHandler: Thread.UncaughtExceptionHandler? = null
        private val helperUncaughtHandler = Thread.UncaughtExceptionHandler { thread, error ->
            val main = runCatching { android.os.Looper.getMainLooper()?.thread }.getOrNull()
            if (shouldContainHelperThreadError(thread, main, error)) {
                android.util.Log.w(
                    "DirectoryService",
                    "Contained uncaught ${error.javaClass.simpleName} on helper thread ${thread.name}"
                )
            } else {
                previousUncaughtHandler?.uncaughtException(thread, error)
            }
        }

        /** Contain non-fatal errors (e.g. optional native LinkageError or RuntimeException)
         * thrown by third-party spider daemon threads so they cannot kill :directory / :directory_native
         * and abort concurrent requests with PIPE_EMPTY. Main-looper errors and JVM-level
         * VirtualMachineErrors keep default crash handling. */
        internal fun shouldContainHelperThreadError(
            thread: Thread,
            mainThread: Thread?,
            error: Throwable
        ): Boolean = thread !== mainThread && error !is VirtualMachineError

        /** Contain non-fatal UI exceptions posted directly to the helper process's main looper
         * by third-party spiders (e.g. constructing a View with null Activity during headless queries).
         * Only frames originating from com.github.catvod.* are contained; host/framework errors propagate. */
        internal fun shouldContainHelperMainLooperError(error: Throwable): Boolean {
            if (error is VirtualMachineError) return false
            var current: Throwable? = error
            var depth = 0
            while (current != null && depth++ < 8) {
                if (current.stackTrace.any { it.className.startsWith("com.github.catvod.") }) return true
                current = current.cause
            }
            return false
        }

        /** Re-assert the helper process thread shield after third-party Init.init, since some
         * archives replace Thread.defaultUncaughtExceptionHandler during bootstrap. */
        @Synchronized internal fun ensureHelperThreadShield() {
            val current = Thread.getDefaultUncaughtExceptionHandler()
            if (current === helperUncaughtHandler) return
            if (previousUncaughtHandler == null) previousUncaughtHandler = current
            Thread.setDefaultUncaughtExceptionHandler(helperUncaughtHandler)
        }

        private fun installHelperMainLooperShield() {
            if (!mainLooperShieldInstalled.compareAndSet(false, true)) return
            val looper = android.os.Looper.getMainLooper() ?: return
            android.os.Handler(looper).post {
                while (true) {
                    try {
                        android.os.Looper.loop()
                        break
                    } catch (error: Throwable) {
                        if (shouldContainHelperMainLooperError(error)) {
                            android.util.Log.w(
                                "DirectoryService",
                                "Contained third-party main-looper ${error.javaClass.simpleName}"
                            )
                        } else {
                            throw error
                        }
                    }
                }
            }
        }
    }
}

/** Crash-isolated helper process used by local JARs and reviewed native libraries. */
class NativeDirectoryService : DirectoryService() {
    override val isolated: Boolean get() = false
}
