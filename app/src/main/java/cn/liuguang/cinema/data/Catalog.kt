package cn.liuguang.cinema.data

import android.content.Context
import cn.liuguang.cinema.catalog.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

data class ImportResult(val entries: List<Repository>, val failed: Int, val unread: List<Int> = emptyList()) {
    /** Don't land on an inert placeholder while a usable built-in directory is available. */
    fun preferred(previous: Site?): Site? {
        val sites = entries.asSequence().flatMap { it.sites.asSequence() }
        if (previous != null) sites.firstOrNull { it.source == previous.source && it.key == previous.key }?.let { return it }
        return sites.firstOrNull { it.builtIn } ?: sites.firstOrNull { it.requiresDirectory } ?: sites.firstOrNull()
    }
}

/** Local non-peer components enable automatically; peer/linked components keep manual review. */
internal object LocalDirectoryPolicy {
    fun needsAuto(site: Site) = site.requiresDirectory && !site.fromPeer
    fun autoKey(site: Site): String {
        val raw = site.scriptSource?.addresses?.firstOrNull() ?: site.jar
        val spec = runCatching { DirectoryPackage.parse(raw) }.getOrNull()
        val address = spec?.address ?: raw.substringBefore(';').trim()
        return address + "|" + (spec?.digest ?: "")
    }
}

class Catalog(context: Context, private val store: Vault) {
    private val appContext = context.applicationContext ?: context
    private val host = DirectoryHost(context, store)
    private val curated = CuratedDirectory()
    private val bili = BiliDirectory()
    internal fun biliDirectory(): BiliDirectory = bili
    @Volatile private var proxyServer: SpiderProxyServer? = null
    private val proxyLock = Any()
    private val lock = Mutex()
    private val memo = CatalogMemo()
    private val autoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val autoLock = Any()
    private val autoFlights = HashMap<String, Deferred<String>>()
    val entries = MutableStateFlow<List<Repository>>(emptyList())
    val generation = MutableStateFlow(0L)
    @Volatile private var initialized = false
    suspend fun load() = withContext(Dispatchers.IO) {
        lock.withLock {
            if (!initialized) {
                entries.value = store.array("repos").objects().map(Repository::restore)
                host.prune(sites())
                initialized = true
            }
        }
    }
    fun sites() = entries.value.flatMap { it.sites }
    fun find(hash: String) = sites().firstOrNull { it.hash == hash }
    fun authorized(site: Site) = site.builtIn || site.requiresDirectory && host.isTrusted(site)
    fun sharedSites(): List<Site> = sites().filter { authorized(it) && store.flag("share." + it.hash, true) }.distinctBy { it.hash }.take(4096)
    internal fun repositoryFor(site: Site): Repository? =
        entries.value.firstOrNull { repo -> repo.sites.any { it.hash == site.hash } }

    internal suspend fun spiderCall(site: Site, operation: String, value: String = "",
                                   extra: JSONObject = JSONObject()): String {
        if (!site.requiresDirectory) throw UserProblem("此站点没有可用的目录组件")
        if (!host.isTrusted(site)) throw UserProblem("站点组件尚未授权，请刷新仓库后重新核对")
        val stamp = generation.value
        val answer = host.call(site, operation, value, extra, false)
        currentCoroutineContext().ensureActive()
        if (stamp != generation.value && (find(site.hash) !== site || !authorized(site)))
            throw UserProblem("片源或授权已变化，请重新选择站点")
        return answer
    }

    internal suspend fun liveContent(site: Site, url: String): String =
        if (site.xbpq) XbpqEngine.liveContent(site, url) else spiderCall(site, "live", url)

    internal suspend fun spiderAction(site: Site, value: String): String =
        spiderCall(site, "action", value)

    internal suspend fun sniff(url: String, headers: Map<String, String>, rules: List<SniffRule>): Sniffed? =
        WebSniffer.sniff(appContext, url, headers, rules)

    private fun proxyReply(raw: String): ProxyReply {
        val doc = JSONObject(raw)
        val headerObject = doc.optJSONObject("headers") ?: JSONObject()
        val headers = linkedMapOf<String, String>()
        if (headerObject.length() <= 64) for (name in headerObject.keys()) {
            if (headerObject.length() > 0 && headers.size < 64) {
                val value = headerObject.optString(name)
                if (name.matches(Regex("[A-Za-z0-9!#$%&'*+.^_`|~-]{1,128}")) &&
                    value.length in 1..4096 && value.none { it.isISOControl() }) headers[name] = value
            }
        }
        val body = doc.optString("body")
        val bytes = if (doc.optBoolean("base64", false)) runCatching { Base64.getDecoder().decode(body) }.getOrDefault(ByteArray(0))
        else body.toByteArray(Charsets.UTF_8)
        return ProxyReply(doc.optInt("status", 200).coerceIn(100, 599),
            doc.optString("contentType", "application/octet-stream").takeIf { it.isNotBlank() } ?: "application/octet-stream",
            headers, bytes)
    }

    private fun proxyHandler(params: Map<String, String>, requestHeaders: Map<String, String>): ProxyReply? {
        val hash = params["site"] ?: return null
        val site = find(hash) ?: return null
        if (!authorized(site) || !site.requiresDirectory) return ProxyReply(403, "text/plain; charset=utf-8", body = "Forbidden".toByteArray())
        val clean = LinkedHashMap<String, String>(params.filterKeys { it != "site" })
        for (name in listOf("range", "user-agent", "referer", "accept")) {
            requestHeaders[name]?.takeIf { it.length <= 2048 && it.none(Char::isISOControl) }?.let {
                clean.putIfAbsent(name, it)
            }
        }
        val result = try {
            runBlocking(Dispatchers.IO) {
                spiderCall(site, "proxy", clean["do"].orEmpty(),
                    JSONObject().put("params", JSONObject(clean)))
            }
        } catch (_: Exception) { return ProxyReply(502, "text/plain; charset=utf-8", body = "Proxy unavailable".toByteArray()) }
        return runCatching { proxyReply(result) }.getOrNull()
    }

    internal fun isOwnProxy(url: okhttp3.HttpUrl): Boolean {
        val port = proxyServer?.port ?: return false
        return port > 0 && url.scheme == "http" && url.host == "127.0.0.1" && url.port == port &&
            (url.encodedPath == "/proxy" || url.encodedPath.startsWith("/proxy/"))
    }
    internal fun isOwnProxy(url: String): Boolean =
        url.web() && runCatching { isOwnProxy(url.toHttpUrl()) }.getOrDefault(false)

    internal suspend fun completeBiliVerification(cookie: String, userAgent: String, query: String): Boolean =
        bili.completeVerification(cookie, userAgent, query)

    internal fun mapProxy(url: String, site: Site): String {
        if (!url.startsWith("proxy://", true)) return url
        if (!site.requiresDirectory && !site.xbpq) return url
        val server = synchronized(proxyLock) {
            proxyServer ?: SpiderProxyServer(::proxyHandler).also {
                it.start()
                proxyServer = it
            }
        }
        val mapped = SpiderProxyServer.map(url, server.port)
        return mapped + (if (mapped.contains('?')) "&" else "?") + "site=" + site.hash
    }

    suspend fun import(origin: String, raw: String? = null, name: String = "") =
        read(listOf(origin.trim()),raw,name)

    internal suspend fun importAddresses(addresses: List<String>): ImportResult {
        val roots = addresses.distinct()
        if (roots.size !in 1..RepositoryInput.ADDRESS_LIMIT || roots.any { it.length > 4096 || !it.web() })
            throw UserProblem("每行一个完整地址，单次最多导入 ${RepositoryInput.ADDRESS_LIMIT} 个")
        return read(roots,null,"")
    }

    private suspend fun read(roots: List<String>, raw: String?, name: String): ImportResult = withContext(Dispatchers.IO) {
        load()
        data class Document(val address: String, val inline: String?, val title: String,
                            val input: Int, val fromPeer: Boolean)
        val pending = ArrayDeque<Document>()
        // A refresh of a synchronized subscription must retain its network boundary.
        val originals = entries.value.associateBy { it.origin }
        val linkedOrigins = originals.values.filter { it.fromPeer }.map { it.origin }.toHashSet()
        roots.forEachIndexed { index,address ->
            pending.add(Document(address,raw,name,index+1,address in linkedOrigins))
        }
        val seen = roots.toMutableSet()
        val unread = mutableListOf<Int>()
        val accepted = mutableListOf<Repository>()
        var failed = 0
        var used = 0L
        while (pending.isNotEmpty()) {
            ensureActive()
            val batch = List(minOf(pending.size,16)) { pending.removeFirst() }
            // Resolve a bounded group concurrently, then merge in declaration order.
            val results = batch.map { item -> async {
                val (address, inline, title) = item
                try {
                    // Only addresses explicitly supplied by this user are roots. Documents
                    // discovered in a collection are always restricted to public destinations.
                    val linked = item.fromPeer || address in linkedOrigins
                    val importTimeout = if (roots.size > 1 || item.input == 0) 12L else 23L
                    val reply = if (inline == null) RepositoryTransport.fetchImport(address,publicOnly = linked || item.fromPeer,timeoutSeconds = importTimeout) else null
                    val base = reply?.url ?: address
                    val doc = RepositoryInput.document(inline ?: RepositoryTransport.content(requireNotNull(reply)),base)
                    val old = originals[address]
                    val label = old?.name ?: title.ifBlank { doc.text("name") }
                    val parsed = CatalogCodec.repository(address,label,doc,linked,base)
                    parsed.copy(backup = old?.backup.orEmpty(),automatic = old?.automatic == true,
                        nested = item.input == 0 && (linked || parsed.fromPeer)) to RepositoryInput.children(base,doc)
                } catch (ex: CancellationException) { throw ex }
                catch (ex: Exception) { if (item.input > 0 && roots.size == 1) throw ex; null }
            } }.awaitAll()
            for ((index,result) in results.withIndex()) {
                val input = batch[index].input
                if (result == null) {
                    if (input > 0) unread += input
                    failed++
                    continue
                }
                val (repo,children) = result
                used += repo.raw.toString().length
                if (used > MAX_CATALOG) throw UserProblem("仓库内容过多，请分批导入")
                if (repo.sites.isNotEmpty() || repo.lives.isNotEmpty()) accepted.add(repo)
                else if (children.isEmpty()) {
                    if (input > 0) unread += input
                    failed++
                }
                for ((address, title) in children) {
                    if (seen.size >= MAX_CHILDREN) break
                    if (seen.add(address)) pending.add(Document(address,null,title,0,repo.fromPeer))
                }
            }
        }
        if (accepted.isEmpty()) throw UserProblem("没有可导入的点播或直播站点，请检查仓库")
        lock.withLock {
            ensureActive()
            val current = entries.value.associateBy { it.origin }.toMutableMap()
            if (accepted.any { current[it.origin] !== originals[it.origin] }) throw UserProblem("仓库在读取期间已更改，请重新导入")
            accepted.forEach { current[it.origin] = it }
            val next = current.values.toList()
            if (next.size > MAX_REPOS || next.sumOf { it.raw.toString().length.toLong() } > MAX_CATALOG)
                throw UserProblem("已超过仓库容量，请先移除不再使用的来源")
            accepted.forEach { entry -> originals[entry.origin]?.let { keepChoices(it,entry) } }
            replace(next)
            // Confirm the queued atomic write before reporting a completed import.
            store.flush("repos")
        }
        ImportResult(accepted,failed,unread)
    }
    internal suspend fun appendLinked(repos: List<Repository>, announce: Boolean = false): Int = lock.withLock {
        currentCoroutineContext().ensureActive()
        val next = entries.value.toMutableList()
        val before = next.size
        var bytes = next.sumOf { it.raw.toString().length.toLong() }
        for (repo in repos) {
            if (next.size >= MAX_REPOS || next.any { it.origin.equals(repo.origin, true) }) continue
            val size = repo.raw.toString().length
            if (bytes + size > MAX_CATALOG) continue
            bytes += size
            next += repo
        }
        if (next.size > before) {
            store.put("repos", JSONArray(next.map { it.json() }))
            entries.value = next
            // The authenticated exchange sends its acknowledgment before announcing a new catalog revision.
            if (announce) invalidate()
        }
        next.size - before
    }
    private fun replace(next: List<Repository>) {
        val old = sites().asSequence().filter { it.requiresDirectory }.distinctBy { it.componentId }.toList()
        val keep = next.asSequence().flatMap { it.sites.asSequence() }.filter { it.requiresDirectory }.map { it.componentId }.toHashSet()
        store.put("repos", JSONArray(next.map { it.json() }))
        entries.value = next
        old.filterNot { it.componentId in keep }.forEach(host::revoke)
        host.prune(sites())
        invalidate()
    }
    /** A slow request cannot bring back removed content, or overwrite an edited mirror. */
    private fun update(previous: Repository, fresh: Repository, content: Boolean) {
        val next = entries.value.toMutableList()
        val index = next.indexOfFirst { it === previous }
        if (index == -1) throw UserProblem("仓库已更改，请重试")
        next[index] = fresh
        if (content) {
            if (next.sumOf { it.raw.toString().length.toLong() } > MAX_CATALOG) throw UserProblem("仓库容量不足，已保留上次的仓库")
            keepChoices(previous,fresh)
            replace(next)
        } else {
            // Purely local metadata must not interrupt an open detail or restart the phone connection.
            store.stage("repos",JSONArray(next.map { it.json() }).toString())
            entries.value = next
        }
    }
    private fun keepChoices(old: Repository, next: Repository) {
        val mapping = RepositoryRefresh.replacements(old,next)
        if (mapping.isEmpty()) return
        synchronized(store) {
            mapping[store.string("active")]?.let { store.put("active",it) }
            for (key in listOf("pinnedSites","recentSites")) {
                val list = store.array(key).strings()
                if (list.any(mapping::containsKey)) store.put(key,JSONArray(list.map { mapping[it] ?: it }.distinct()))
            }
            for ((from,to) in mapping) if (!store.flag("share." + from,true)) store.put("share." + to,false)
        }
    }
    suspend fun configure(repo: Repository, label: String, backup: String, automatic: Boolean) = withContext(Dispatchers.IO) {
        lock.withLock { update(repo,RepositoryRefresh.configure(repo,label,backup,automatic),false) }
    }
    suspend fun refresh(repo: Repository): Repository = withContext(Dispatchers.IO) {
        val fresh = try { RepositoryRefresh.fetch(repo) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            lock.withLock {
                ensureActive()
                if (entries.value.any { it === repo }) update(repo,repo.copy(attempted = System.currentTimeMillis()),false)
            }
            throw e
        }
        lock.withLock {
            ensureActive()
            val changed = repo.raw.toString() != fresh.raw.toString() || repo.base != fresh.base
            val result = if (changed) fresh else fresh.copy(raw = repo.raw,sites = repo.sites,lives = repo.lives)
            update(repo,result,changed)
            result
        }
    }
    suspend fun remove(repository: Repository) = withContext(Dispatchers.IO) {
        lock.withLock {
            val current = entries.value.singleOrNull { it.origin == repository.origin } ?: return@withLock
            current.sites.forEach {
                store.put("share." + it.hash, null)
            }
            replace(entries.value.filterNot { it.origin == repository.origin })
        }
    }
    internal suspend fun review(site: Site, file: ByteArray? = null, request: DirectoryRequest? = null) = host.stage(site, file, request)
    internal fun pending(repos: List<Repository> = entries.value) = directoryGroups(repos, ::authorized)

    /** Downloads and trusts a local component on demand, coalescing identical JAR URLs. */
    internal suspend fun ensureLocal(site: Site): Boolean {
        if (!site.requiresDirectory) return true
        if (site.fromPeer) return false
        if (authorized(site)) return true
        if (find(site.hash) !== site) throw UserProblem("仓库已更新，请重新核对")
        val key = LocalDirectoryPolicy.autoKey(site)
        val request = DirectoryRequest(emptyList(), site, false)
        val flight = synchronized(autoLock) {
            autoFlights[key] ?: autoScope.async { host.stage(site, null, request) }.also { autoFlights[key] = it }
        }
        val hash = try {
            flight.await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            synchronized(autoLock) { if (autoFlights[key] === flight) autoFlights.remove(key) }
            runCatching { host.prune(sites(), request) }
            throw e
        }
        try {
            approve(listOf(site to hash))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            synchronized(autoLock) { if (autoFlights[key] === flight) autoFlights.remove(key) }
            throw e
        } finally {
            runCatching { host.prune(sites(), request) }
        }
        return authorized(site)
    }

    /** Warms local primary JARs after import so the first open is already ready. */
    internal fun prewarmLocal(repos: List<Repository>) {
        val groups = directoryGroups(repos) { authorized(it) }
            .filter { LocalDirectoryPolicy.needsAuto(it.first) && !it.first.script }
            .distinctBy { LocalDirectoryPolicy.autoKey(it.first) }
            .take(32)
        if (groups.isEmpty()) return
        autoScope.launch {
            for (group in groups) runCatching { ensureLocal(group.first) }
        }
    }

    suspend fun trust(site: Site, digest: String) = approve(listOf(site to digest))

    internal suspend fun approve(items: List<Pair<Site,String>>) = withContext(Dispatchers.IO) {
        require(items.isNotEmpty())
        lock.withLock {
            for ((site,hash) in items) {
                ensureActive()
                if (find(site.hash) !== site) throw UserProblem("仓库已更新，请重新核对")
                host.verifyStaged(site,hash)
            }
            ensureActive()
            for ((site,hash) in items) host.trust(site,hash)
            invalidate()
            for ((site,_) in items) store.flush(site.componentId)
        }
    }

    internal suspend fun discardStaging(request: DirectoryRequest? = null) = withContext(Dispatchers.IO) { lock.withLock { host.prune(sites(),request) } }

    fun revoke(site: Site) {
        val key = runCatching { LocalDirectoryPolicy.autoKey(site) }.getOrNull()
        if (key != null) synchronized(autoLock) { autoFlights.remove(key) }
        host.revoke(site)
        invalidate()
    }
    fun share(site: Site, enabled: Boolean) {
        store.put("share." + site.hash, enabled)
        invalidate()
    }
    internal suspend fun publicBili(site: Site, request: Playback): Playback {
        val id = request.currentLine.episodes[request.index].url
        if (!site.bili || !id.matches(Regex("bili:[1-9][0-9]{0,18}:[1-9][0-9]{0,18}:[0-9]{1,19}")))
            throw UserProblem("分集标识无效，请重新打开详情")
        val canReuseLocal = !site.fromPeer && !store.flag("private") && store.string("bili.session").isNotBlank()
        val result = if (canReuseLocal) {
            try { BiliClient.resolve(store, request, personal = true) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { BiliClient.resolve(store, request, personal = false) }
        } else BiliClient.resolve(store, request, personal = false)
        currentCoroutineContext().ensureActive()
        if (find(site.hash) !== site || !Net.isPublicWeb(result.stream) ||
            result.audioStream.isNotBlank() && !Net.isPublicWeb(result.audioStream))
            throw UserProblem("地址已失效，请重新打开详情")
        return result.copy(publicOnly=true)
    }

    internal fun clearLookupCache() {
        host.clearSessions()
        bili.clearCache()
        BiliClient.clearCache()
        memo.invalidate()
    }
    @Synchronized private fun invalidate() {
        generation.value++
        clearLookupCache()
    }
    suspend fun query(site: Site, request: CatalogRequest, linked: Boolean = false, reload: Boolean = false): CatalogPage {
        if (linked || store.flag("private") || !authorized(site))
            return fetch(site,request,linked,reload)
        val stamp = generation.value
        if (find(site.hash) !== site) throw UserProblem("片源已更新，请重新选择")
        val answer = memo.read(CatalogMemo.Key(site.hash,stamp,request),reload) { fetch(site,request,false,reload) }
        currentCoroutineContext().ensureActive()
        if (stamp != generation.value && (find(site.hash) !== site || !authorized(site)))
            throw UserProblem("片源或授权已变化，请重新选择站点")
        return answer
    }
    private suspend fun fetch(site: Site, request: CatalogRequest, linked: Boolean, reload: Boolean): CatalogPage = withContext(Dispatchers.IO) {
        val revision = generation.value
        if (request.op == "search" && !site.searchable) throw UserProblem("本站不提供搜索")
        if (linked && !store.flag("share." + site.hash, true)) throw UserProblem("站点未授权")
        val endpoint = site.directApi
        val response = when {
            site.curated -> curated.query(site,request,reload)
            site.bili -> bili.query(site,request,linked, if (linked || site.fromPeer || store.flag("private")) "" else store.string("bili.session"))
            site.xbpq -> XbpqEngine.query(site, request, reload)
            endpoint.isNotEmpty() -> {
                suspend fun read(address: String): CatalogPage {
                    val response = Net.read(address,site.headers,publicOnly = linked || site.fromPeer,allowAnyPort = true)
                    return CatalogCodec.parse(response.catalogText(),site.hash,request.page,response.url,
                        fallbackId = if (request.op == "detail") request.value else "")
                }
                val url = buildUrl(site, request)
                val page = read(url)
                when {
                    request.op == "home" && page.categories.isEmpty() && site.categories.isNotEmpty() ->
                        page.copy(categories = site.categories.mapIndexed { i,c -> Category((i+1).toString(),c) })
                    request.op == "detail" && page.films.none { it.id == request.value && it.lines.isNotEmpty() } && !site.t4 -> {
                        // Some CMS variants ignore ids unless ac=detail. Never substitute the first result.
                        ensureActive()
                        read(url.toHttpUrl().newBuilder().setQueryParameter("ac","detail").build().toString())
                            .takeIf { retry -> retry.films.any { it.id == request.value } } ?: page
                    }
                    else -> page
                }
            }
            site.requiresDirectory -> {
                if (!host.isTrusted(site)) throw UserProblem("启用仓库组件后可读取本站和共用该组件的其他站点。")
                CatalogCodec.parse(host.read(site, request, linked), site.hash, request.page,
                    fallbackId = if (request.op == "detail") request.value else "")
            }
            else -> throw UserProblem("本站没有可读的原生目录，请切换站点")
        }
        ensureActive()
        if (revision != generation.value && (find(site.hash) !== site || !authorized(site) ||
                linked && !store.flag("share." + site.hash,true))) throw UserProblem("片源或授权已变化，请重新选择站点")
        val normalized = if (request.op == "detail" && response.films.none { it.id == request.value }) {
            val single = response.films.singleOrNull()
            if (single != null && (site.requiresDirectory || site.xbpq) && single.lines.isNotEmpty()) {
                response.copy(films = listOf(single.copy(id = request.value)))
            } else throw UserProblem("该作品已变更，请刷新片单")
        } else response
        if (!site.publicOnly && !linked) normalized else normalized.copy(films = normalized.films.map { film ->
            film.copy(publicOnly = true, picture = film.picture.takeIf(Net::isPublicEndpoint).orEmpty(),
                wide = film.wide.takeIf(Net::isPublicEndpoint).orEmpty(), webPage = film.webPage.takeIf(Net::isPublicEndpoint).orEmpty())
        })
    }
    companion object {
        private const val MAX_CHILDREN = 120
        private const val MAX_REPOS = 200
        private const val MAX_CATALOG = 64L * 1024 * 1024
        fun buildUrl(site: Site, request: CatalogRequest): String {
            val b = site.directApi.toHttpUrl().newBuilder()
            fun param(k: String, v: String) { b.setQueryParameter(k, v) }
            val pg = request.page.toString()
            val action = if (site.t4) "detail" else "videolist"
            when (request.op) {
                "home" -> { if (site.t4) param("filter", "true") else param("ac", "class") }
                "category" -> {
                    param("ac", action); param("t", request.value); param("pg", pg)
                    if (site.t4) {
                        param("filter", "true")
                        param("ext", Base64.getEncoder().encodeToString(JSONObject(request.filters).toString().toByteArray()))
                    } else request.filters.filterKeys { it in setOf("year", "area", "lang", "class", "by", "letter") }.forEach(::param)
                }
                "detail" -> { param("ac", action); param("ids", request.value) }
                "search" -> { param("ac", action); if (site.t4) param("quick","false"); param("pg", pg); param("wd", request.value) }
            }
            if (site.type == 4 && site.ext != null && site.ext != JSONObject.NULL) param("extend", site.ext.toString())
            return b.toString()
        }
    }
}
