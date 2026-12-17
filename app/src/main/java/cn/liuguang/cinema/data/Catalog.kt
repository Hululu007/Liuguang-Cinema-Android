package cn.liuguang.cinema.data

import android.content.Context
import cn.liuguang.cinema.catalog.DirectoryHost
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
        return sites.firstOrNull { it.directApi.isNotEmpty() } ?: sites.firstOrNull { it.isSpider } ?: sites.firstOrNull()
    }
}

class Catalog(context: Context, private val store: Vault) {
    private val host = DirectoryHost(context, store)
    private val lock = Mutex()
    private val memo = CatalogMemo()
    val entries = MutableStateFlow<List<Repository>>(emptyList())
    val generation = MutableStateFlow(0L)
    @Volatile private var initialized = false
    suspend fun load() = withContext(Dispatchers.IO) {
        lock.withLock {
            if (!initialized) {
                entries.value = store.array("repos").objects().map(Repository::restore)
                initialized = true
            }
        }
    }
    fun sites() = entries.value.flatMap { it.sites }
    fun find(hash: String) = sites().firstOrNull { it.hash == hash }
    fun authorized(site: Site) = site.directApi.isNotEmpty() || site.isSpider && host.isTrusted(site)
    fun sharedSites(): List<Site> = sites().filter { authorized(it) && store.flag("share." + it.hash, true) }.distinctBy { it.hash }.take(4096)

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
            val batch = List(minOf(pending.size,4)) { pending.removeFirst() }
            // Resolve a bounded group concurrently, then merge in declaration order.
            val results = batch.map { item -> async {
                val (address, inline, title) = item
                try {
                    // Only addresses explicitly supplied by this user are roots. Documents
                    // discovered in a collection are always restricted to public destinations.
                    val linked = item.fromPeer || address in linkedOrigins
                    val reply = if (inline == null) RepositoryTransport.fetchImport(address,publicOnly = linked || item.input == 0) else null
                    val base = reply?.url ?: address
                    val doc = RepositoryInput.document(inline ?: RepositoryTransport.content(requireNotNull(reply)),base)
                    val old = originals[address]
                    val label = old?.name ?: title.ifBlank { doc.text("name") }
                    val parsed = CatalogCodec.repository(address,label,doc,linked,base)
                    parsed.copy(backup = old?.backup.orEmpty(),automatic = old?.automatic == true,
                        nested = item.input == 0) to RepositoryInput.children(base,doc)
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
                if (used > 24_000_000) throw UserProblem("仓库内容过多，请分批导入")
                if (repo.sites.isNotEmpty() || repo.lives.isNotEmpty()) accepted.add(repo)
                else if (children.isEmpty()) {
                    if (input > 0) unread += input
                    failed++
                }
                for ((address, title) in children) {
                    if (seen.size >= 40) break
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
            if (next.size > 80 || next.sumOf { it.raw.toString().length.toLong() } > 24_000_000)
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
            if (next.size >= 80 || next.any { it.origin.equals(repo.origin, true) }) continue
            val size = repo.raw.toString().length
            if (bytes + size > 24_000_000) continue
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
        store.put("repos", JSONArray(next.map { it.json() }))
        entries.value = next
        invalidate()
    }
    /** A slow request cannot bring back removed content, or overwrite an edited mirror. */
    private fun update(previous: Repository, fresh: Repository, content: Boolean) {
        val next = entries.value.toMutableList()
        val index = next.indexOfFirst { it === previous }
        if (index == -1) throw UserProblem("仓库已更改，请重试")
        next[index] = fresh
        if (content) {
            if (next.sumOf { it.raw.toString().length.toLong() } > 24_000_000) throw UserProblem("仓库容量不足，已保留上次的仓库")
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
                if (it.isSpider) host.revoke(it)
            }
            replace(entries.value.filterNot { it.origin == repository.origin })
            host.prune(sites())
        }
    }
    suspend fun review(site: Site, file: ByteArray? = null) = host.stage(site, file)
    fun trust(site: Site, digest: String) {
        if (find(site.hash) == null) throw UserProblem("仓库已更新，请重新核对")
        host.trust(site, digest)
        invalidate()
    }
    fun revoke(site: Site) { host.revoke(site); invalidate() }
    fun share(site: Site, enabled: Boolean) {
        store.put("share." + site.hash, enabled)
        invalidate()
    }
    internal fun clearLookupCache() = memo.invalidate()
    @Synchronized private fun invalidate() {
        generation.value++
        memo.invalidate()
    }
    suspend fun query(site: Site, request: CatalogRequest, linked: Boolean = false, reload: Boolean = false): CatalogPage {
        if (linked || request.op !in setOf("search","detail") || store.flag("private") || !authorized(site))
            return fetch(site,request,linked)
        val stamp = generation.value
        if (find(site.hash) !== site) throw UserProblem("片源已更新，请重新选择")
        val answer = memo.read(CatalogMemo.Key(site.hash,stamp,request),reload) { fetch(site,request,false) }
        currentCoroutineContext().ensureActive()
        if (stamp != generation.value && (find(site.hash) !== site || !authorized(site)))
            throw UserProblem("片源或授权已变化，请重新选择站点")
        return answer
    }
    private suspend fun fetch(site: Site, request: CatalogRequest, linked: Boolean): CatalogPage = withContext(Dispatchers.IO) {
        val revision = generation.value
        if (request.op == "search" && !site.searchable) throw UserProblem("本站不提供搜索")
        if (linked && !store.flag("share." + site.hash, true)) throw UserProblem("站点未授权")
        val endpoint = site.directApi
        val response = when {
            endpoint.isNotEmpty() -> {
                suspend fun read(address: String): CatalogPage {
                    val response = Net.read(address,site.headers,publicOnly = linked || site.fromPeer)
                    return CatalogCodec.parse(response.catalogText(),site.hash,request.page,response.url)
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
            site.isSpider -> {
                if (!host.isTrusted(site)) throw UserProblem("此站点依赖 Android 目录组件，请先核对来源和摘要")
                CatalogCodec.parse(host.read(site, request), site.hash, request.page)
            }
            else -> throw UserProblem("本站没有可读的原生目录，请切换站点")
        }
        ensureActive()
        if (revision != generation.value && (find(site.hash) !== site || !authorized(site) ||
                linked && !store.flag("share." + site.hash,true))) throw UserProblem("片源或授权已变化，请重新选择站点")
        if (request.op == "detail" && response.films.none { it.id == request.value })
            throw UserProblem("该作品已变更，请刷新片单")
        if (!site.publicOnly && !linked) response else response.copy(films = response.films.map { film ->
            film.copy(publicOnly = true, picture = film.picture.takeIf(Net::isPublicWeb).orEmpty(),
                wide = film.wide.takeIf(Net::isPublicWeb).orEmpty(), webPage = film.webPage.takeIf(Net::isPublicWeb).orEmpty())
        })
    }
    companion object {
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
