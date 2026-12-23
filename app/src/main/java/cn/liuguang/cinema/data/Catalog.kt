package cn.liuguang.cinema.data

import android.content.Context
import cn.liuguang.cinema.catalog.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

data class ImportResult(val entries: List<Repository>, val failed: Int, val unread: List<Int> = emptyList()) {
    /** Don't land on an inert placeholder while a usable built-in directory is available. */
    fun preferred(previous: Site?): Site? {
        val sites = entries.asSequence().flatMap { it.sites.asSequence() }.filter { it.hostTool() == SiteTool.None }
        if (previous != null) sites.firstOrNull { it.source == previous.source && it.key == previous.key }?.let { return it }
        return sites.firstOrNull { it.builtIn } ?: sites.firstOrNull { it.requiresDirectory } ?: sites.firstOrNull()
    }
}

/** Local non-peer components enable automatically; peer/linked components keep manual review. */
internal object LocalDirectoryPolicy {
    fun needsAuto(site: Site) = site.requiresDirectory && !site.fromPeer && site.scriptSource?.uz != true
    fun autoKey(site: Site): String {
        // A script bundle includes its rules and language, not only its entry URL.
        site.scriptSource?.let { return "script." + it.identity }
        val spec = DirectoryPackage.parse(site.jar)
        return "jar." + spec.address + "|" + spec.digest.lowercase()
    }
}

/** Share the entire stage/approve/prune lifetime, not a stale staged filename. */
internal class LocalDirectoryFlights(private val scope: CoroutineScope, parallel: Int = 3) {
    private val gate = Semaphore(parallel)
    private val running = HashMap<String, Deferred<Unit>>()

    suspend fun run(key: String, prepare: suspend () -> Unit) {
        val flight = synchronized(running) {
            running[key] ?: scope.async(start = CoroutineStart.LAZY) {
                gate.withPermit { prepare() }
            }.also { work ->
                running[key] = work
                work.invokeOnCompletion {
                    synchronized(running) { if (running[key] === work) running.remove(key) }
                }
            }
        }
        flight.await()
        currentCoroutineContext().ensureActive()
    }

    fun cancel(key: String) = synchronized(running) { running.remove(key)?.cancel() }
    fun clear() {
        val previous = synchronized(running) { running.values.toList().also { running.clear() } }
        previous.forEach { it.cancel() }
    }
}

class Catalog(context: Context, private val store: Vault) {
    private val appContext = context.applicationContext ?: context
    init { LocalRepositoryStorage.init(appContext) }
    private val host = DirectoryHost(context, store, ::invalidateComponent,
        repoSitesFor = { site -> repositoryFor(site)?.sites ?: listOf(site) },
        repoAccountCleared = ::accountChanged)
    internal val siteAccounts get() = host.accounts
    internal fun siteGrant(site: Site): String? =
        if (find(site.hash) === site && SiteAccounts.eligible(site)) host.trustedDigest(site) else null
    @Synchronized internal fun grantSelectedAccounts(groups: List<SiteAccounts.Selection>, login: LoginSite,
                                                     expected: Long, expectedAccess: Long) {
        if (groups.any { group -> group.sites.any { siteGrant(it) != group.jar } })
            throw UserProblem("仓库或组件已更改，请重新核对")
        siteAccounts.configureSelected(groups,login,expected,expectedAccess)
        accountChanged(login)
    }

    @Synchronized internal fun grantRepositoryAccount(repo: Repository, login: LoginSite, shared: Boolean,
                                                      expected: Long, expectedAccess: Long): Int {
        val currentRepo = entries.value.firstOrNull { it.origin == repo.origin }
            ?: throw UserProblem("仓库已变化，请重新打开")
        val eligible = currentRepo.sites.filter { SiteAccounts.eligible(it) }
        val digests = eligible.mapNotNull { candidate ->
            siteGrant(candidate)?.let { candidate.hash to it }
        }.toMap()
        val count = siteAccounts.configureRepository(currentRepo.origin,eligible,digests,login,shared,expected,expectedAccess)
        accountChanged(login)
        return count
    }

    @Synchronized internal fun detachRepositoryAccount(repo: Repository, login: LoginSite, expectedAccess: Long) {
        val currentRepo = entries.value.firstOrNull { it.origin == repo.origin } ?: repo
        siteAccounts.detachRepository(currentRepo.origin,currentRepo.sites,login,expectedAccess)
        DirectoryNativeCredentials.clearProvider(store, currentRepo.origin, login)
        accountChanged(login)
    }

    @Synchronized internal fun useOriginalSiteImpl(site: Site, login: LoginSite, original: Boolean) {
        siteAccounts.setUseOriginalImpl(site.source,login,original)
        accountChanged(login)
    }

    private suspend fun refreshSiteAccount(site: Site) {
        if (!SiteAccounts.eligible(site) || store.string(SiteAccounts.KEY).isEmpty() || store.flag("private")) return
        val jar = siteGrant(site) ?: return
        siteAccounts.refreshAccess(site)
        currentCoroutineContext().ensureActive()
        if (siteGrant(site) != jar || store.flag("private")) throw UserProblem("账号或站点已变化，请重新选择")
    }
    private val curated = CuratedDirectory()
    private val bili = store.biliDirectory
    internal fun biliDirectory(): BiliDirectory = bili
    @Volatile private var proxyServer: SpiderProxyServer? = null
    private val proxyLock = Any()
    private val lock = Mutex()
    private val memo = CatalogMemo()
    private val autoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val autoFlights = LocalDirectoryFlights(autoScope)
    // Additive grants notify subscribers without retiring already valid lookup results.
    @Volatile private var lookupRevision = 0L
    internal val playbackRevision get() = lookupRevision
    val entries = MutableStateFlow<List<Repository>>(emptyList())
    val generation = MutableStateFlow(0L)
    @Volatile private var initialized = false
    suspend fun load() = withContext(Dispatchers.IO) {
        lock.withLock {
            if (!initialized) {
                entries.value = store.array("repos").objects().map(Repository::restore)
                host.prune(sites())
                LocalRepositoryStorage.prune(entries.value.map { it.origin })
                initialized = true
            }
        }
    }
    /** Repositories and their site lists are replaced as a unit. Never publish an
     * index built from a superseded snapshot. Duplicate hashes retain import order. */
    private class SiteIndex(val entries: List<Repository>) {
        val sites = entries.flatMap { it.sites }
        val linked by lazy { LinkedSiteIndex(sites) }
        val byHash = HashMap<String,Site>(sites.size)
        val repositories = HashMap<String,Repository>(sites.size)
        init {
            for (repo in entries) for (site in repo.sites) {
                byHash.putIfAbsent(site.hash,site)
                repositories.putIfAbsent(site.hash,repo)
            }
        }
    }
    @Volatile private var cachedIndex: SiteIndex? = null
    private val indexLock = Any()
    private fun index(): SiteIndex {
        val snapshot = entries.value
        cachedIndex?.takeIf { it.entries === snapshot }?.let { return it }
        return synchronized(indexLock) {
            val latest = entries.value
            cachedIndex?.takeIf { it.entries === latest } ?: SiteIndex(latest).also { cachedIndex = it }
        }
    }
    fun sites(): List<Site> = index().sites
    internal fun linkedSites() = index().linked
    fun find(hash: String) = index().byHash[hash]
    fun authorized(site: Site) = site.builtIn || site.requiresDirectory && host.isTrusted(site)
    private fun denied(site: Site) = "local.directory.denied." + site.componentId
    internal fun canAutoEnable(site: Site) = LocalDirectoryPolicy.needsAuto(site) &&
        store.flag("local.directory.automatic",true) && !store.flag(denied(site))

    @Synchronized internal fun automatic(enabled: Boolean) {
        store.put("local.directory.automatic",enabled)
        invalidate()
    }

    private fun playbackKey(site: Site) = "local.playback.files." + site.hash

    /** A preference for the application's share/magnet handler is local
     * to this exact site and reviewed bytes. It conveys no account grant. */
    internal fun hostFilesFirst(site: Site): Boolean {
        if (!SiteAccounts.eligible(site) || store.flag("private")) return false
        val digest = store.string(playbackKey(site))
        return digest.isNotEmpty() && digest == siteGrant(site)
    }

    @Synchronized internal fun hostFilesFirst(site: Site, digest: String, enable: Boolean): Boolean {
        if (digest.isEmpty() || store.flag("private") || siteGrant(site) != digest) return false
        store.put(playbackKey(site),digest.takeIf { enable })
        return true
    }

    private fun actionKey(site: Site) = "local.share.interaction." + site.hash

    // A new peer, component revision or site definition must obtain a fresh local grant.
    internal fun interactionScope(site: Site): String? {
        if (site.fromPeer || (!site.requiresDirectory && site.type != 4) ||
            store.flag("private") || find(site.hash) !== site || !store.flag("share." + site.hash,true) ||
            !authorized(site)) return null
        val peer = cn.liuguang.cinema.link.Peer.read(store.json("link.peer")) ?: return null
        val component = if (site.requiresDirectory) host.trustedDigest(site) ?: return null else "api"
        return listOf(peer.key,peer.pin,site.hash,site.componentId,component).joinToString("|").sha256()
    }

    // Unlike directory access, relaying actual bytes is a session-only opt-in.
    // Changes to the bound computer, site configuration, component or account
    // must never transfer a previous decision to a different source.
    private val mediaGrants = mutableMapOf<String,String>()
    internal fun relayScope(site: Site): String? {
        if (!store.flag("link.enabled")) return null
        val scope = interactionScope(site) ?: return null
        if (site.hostTool() != SiteTool.None) return null
        return "$scope|${store.siteAccountRevision.value}|${store.biliRevision.value}".sha256()
    }

    @Synchronized internal fun relayShared(site: Site): Boolean {
        val grant = mediaGrants[site.hash] ?: return false
        return grant == relayScope(site)
    }

    @Synchronized internal fun shareRelay(site: Site, scope: String?) {
        if (scope == null) mediaGrants.remove(site.hash)
        else {
            if (relayScope(site) != scope) throw UserProblem("电脑、站点或账号已变化，请重新核对")
            mediaGrants[site.hash] = scope
        }
        generation.value++
    }

    @Synchronized internal fun stopRelaying() {
        if (mediaGrants.isEmpty()) return
        mediaGrants.clear()
        generation.value++
    }

    internal fun actionsShared(site: Site): Boolean {
        val granted = store.string(actionKey(site))
        return granted.isNotEmpty() && granted == interactionScope(site)
    }

    @Synchronized internal fun shareActions(site: Site, scope: String?) {
        if (scope != null && interactionScope(site) != scope)
            throw UserProblem("电脑、站点或授权已变化，请重新核对")
        store.put(actionKey(site),scope)
        generation.value++
    }

    fun sharedSites(): List<Site> {
        if (store.flag("private")) return emptyList()
        val snapshot = index()
        return snapshot.sites.asSequence().filter {
            snapshot.byHash[it.hash] === it && snapshot.linked.outgoing(it.hash) != null &&
                !LocalRepositoryStorage.isManagedFile(it.repositoryBase) &&
                authorized(it) && it.hostTool() == SiteTool.None && store.flag("share." + it.hash, true)
        }.take(4096).toList()
    }
    internal fun repositoryFor(site: Site): Repository? =
        index().repositories[site.hash]

    internal suspend fun spiderCall(site: Site, operation: String, value: String = "",
                                   extra: JSONObject = JSONObject(),payload: ((ByteArray) -> Unit)? = null): String {
        if (!site.requiresDirectory) throw UserProblem("此站点没有可用的目录组件")
        if (find(site.hash) !== site) throw UserProblem("片源已更新，请重新选择")
        if (!host.isTrusted(site) && canAutoEnable(site)) ensureLocal(site)
        if (!host.isTrusted(site)) throw UserProblem("站点组件尚未授权，请刷新仓库后重新核对")
        if (operation != "proxy") refreshSiteAccount(site)
        val stamp = generation.value
        val answer = host.call(site, operation, value, extra, false,payload)
        currentCoroutineContext().ensureActive()
        if (stamp != generation.value && (find(site.hash) !== site || !authorized(site)))
            throw UserProblem("片源或授权已变化，请重新选择站点")
        return answer
    }

    internal suspend fun liveContent(site: Site, url: String): String =
        if (site.xbpq) XbpqEngine.liveContent(site, url) else spiderCall(site, "live", url)

    internal suspend fun spiderAction(site: Site, value: String): String {
        if (site.fromPeer) throw UserProblem("请在来源设备完成站点交互")
        try {
            return dispatchAction(site,value)
        } finally {
            // Settings are visible to all entries using the same approved
            // component. Never let a cached home restore old form values.
            invalidateComponent(site)
        }
    }

    private fun invalidateComponent(site: Site) {
        val component = site.componentId
        val impacted = repositoryFor(site)?.sites.orEmpty()
            .filter { component.isNotBlank() && it.componentId == component }
            .mapTo(mutableSetOf(site.hash)) { it.hash }
        memo.settingsChanged(impacted)
    }

    private suspend fun dispatchAction(site: Site, value: String): String {
        if (site.type != 4) return spiderCall(site, "action", value)
        if (find(site.hash) !== site || !authorized(site)) throw UserProblem("站点或授权已变化，请重新打开")
        val address = CatalogAction.endpoint(site,value) ?: throw UserProblem("该操作需要本站提供同源公开地址")
        val stamp = generation.value
        val response = Net.read(address,limit=512*1024,publicOnly=true,timeoutSeconds=12,
            follow=false,singleAttempt=true,allowAnyPort=true)
        currentCoroutineContext().ensureActive()
        if (stamp != generation.value || find(site.hash) !== site || !authorized(site))
            throw UserProblem("站点或授权已变化，请重新打开")
        return response.catalogText(512*1024)
    }

    internal suspend fun sniff(url: String,headers: Map<String,String>,rules: List<SniffRule>,
                               explicit: Boolean, publicOnly: Boolean): Sniffed? =
        WebSniffer.sniff(appContext,url,headers,rules,explicit=explicit,publicOnly=publicOnly)

    private fun proxyReply(raw: String, payload: ByteArray?): ProxyReply {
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
        val bytes = payload ?: if (doc.optBoolean("base64", false)) Base64.getDecoder().decode(body)
        else body.toByteArray(Charsets.UTF_8)
        return ProxyReply(doc.optInt("status", 200).coerceIn(100, 599),
            doc.optString("contentType", "application/octet-stream").takeIf { it.isNotBlank() } ?: "application/octet-stream",
            headers, bytes, progressive=doc.optBoolean("progressive"))
    }

    internal suspend fun prepareManifest(item: Playback, requireAvailable: Boolean = false): Playback {
        val server = proxyServer ?: return item
        val url = item.episode.url
        if (item.cacheId.isNotBlank() || !ownsPlaybackProxy(url,item.film.site) || item.manifest?.matches(url) == true) return item
        val params = server.parseQuery(url.toHttpUrl().encodedQuery ?: return item)
        if (params["site"] != item.film.site) return item
        // Do not consume a one-shot progressive route in a speculative GET.
        // ManifestProbe can detect an undeclared playlist on the actual read.
        if (!requireAvailable && !DirectoryMedia.playlist(params) && !item.withLiveTiers().live) return item
        val headers = item.headers.mapKeys { it.key.lowercase() }.toMutableMap()
        headers["user-agent"] = cn.liuguang.cinema.player.MediaNetwork.effectiveUserAgent(item.headers,store.string("ua"))
        headers.putIfAbsent("accept","*/*")
        val reply = withContext(Dispatchers.IO) { proxyRequest(params,headers) }
        if (reply?.progressive == true && DirectoryMedia.length(reply.status,reply.contentType,reply.headers) != null) return item
        if (reply == null || reply.status !in 200..299 || reply.body.isEmpty()) {
            if (requireAvailable) throw UserProblem("该画质暂时无法读取")
            return item
        }
        if (reply.status != 200) return item
        if (reply.contentType == LiveFlv.MIME && LiveFlv.valid(reply.body)) {
            val site = find(item.film.site) ?: return item
            if (site.fromPeer || site.bili || !site.requiresDirectory || !authorized(site) ||
                item.film.lines.any { site.needsWindow("player",it.name) }) return item
            return item.withLiveTiers()
        }
        val seed = cn.liuguang.cinema.player.PreparedManifest.detect(url,server.rewriteBody(reply,params)) ?: return item
        return item.copy(manifest=seed)
    }

    private suspend fun proxyRequest(params: Map<String, String>, requestHeaders: Map<String, String>): ProxyReply? {
        val hash = params["site"] ?: return null
        val site = find(hash) ?: return null
        if (!authorized(site) || !site.requiresDirectory) return ProxyReply(403, "text/plain; charset=utf-8", body = "Forbidden".toByteArray())
        val clean = LinkedHashMap<String, String>(params.filterKeys { it != "site" })
        for (name in listOf("range", "user-agent", "referer", "accept")) {
            requestHeaders[name]?.takeIf { it.length <= 2048 && it.none(Char::isISOControl) }?.let {
                clean.putIfAbsent(name, it)
            }
        }
        var binary: ByteArray? = null
        val result = try {
            spiderCall(site,"proxy",clean["do"].orEmpty(),JSONObject().put("params",JSONObject(clean))) { binary=it }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { return ProxyReply(502, "text/plain; charset=utf-8", body = "Proxy unavailable".toByteArray()) }
        return runCatching { proxyReply(result,binary) }.getOrNull()
    }

    internal fun ownsPlaybackProxy(url: okhttp3.HttpUrl, siteHash: String) =
        proxyServer?.owns(url,siteHash) == true
    internal fun ownsPlaybackProxy(url: String, siteHash: String) =
        url.web() && runCatching { ownsPlaybackProxy(url.toHttpUrl(),siteHash) }.getOrDefault(false)
    internal fun isOwnProxy(url: okhttp3.HttpUrl): Boolean {
        val port = proxyServer?.port ?: return false
        return port > 0 && url.scheme == "http" && url.host == "127.0.0.1" && url.port == port &&
            (url.encodedPath == "/proxy" || url.encodedPath.startsWith("/proxy/"))
    }
    internal fun isOwnProxy(url: String): Boolean =
        url.web() && runCatching { isOwnProxy(url.toHttpUrl()) }.getOrDefault(false)

    internal suspend fun completeBiliVerification(cookie: String, userAgent: String, query: String,
                                                  video: String, current: () -> Boolean): Boolean {
        if (!current() || store.flag("private")) return false
        val revision = store.biliRevision.value
        val session = store.string("bili.session")
        val accepted = bili.completeVerification(cookie,userAgent,query,session,video) {
            current() && !store.flag("private") && store.biliRevision.value == revision
        }
        if (accepted) {
            memo.settingsChanged(sites().filter { it.bili || SiteAccounts.eligible(it) &&
                siteAccounts.status(it,LoginSite.BILI) in setOf(SiteAccess.LINKED,SiteAccess.SHARED) }
                .mapTo(hashSetOf()) { it.hash })
            BiliClient.clearCache()
        }
        return accepted
    }

    internal fun mapProxy(url: String, site: Site): String {
        if (!url.startsWith("proxy://", true)) return url
        if (!site.requiresDirectory && !site.xbpq) return url
        val server = synchronized(proxyLock) {
            proxyServer ?: SpiderProxyServer(::proxyRequest).also {
                it.start()
                proxyServer = it
            }
        }
        return SpiderProxyServer.bound(url,server.port,site.hash)
    }

    suspend fun import(origin: String, raw: String? = null, name: String = "") =
        read(listOf(origin.trim()),raw,name)

    suspend fun importLocalZip(uri: android.net.Uri, displayName: String = ""): ImportResult = withContext(Dispatchers.IO) {
        load()
        val staged = appContext.contentResolver.openInputStream(uri)?.use { stream ->
            LocalRepositoryStorage.stageZip(appContext, stream, displayName)
        } ?: throw UserProblem("无法读取本地仓库压缩包")
        try {
            read(listOf(staged.configUri), null, staged.label)
        } catch (e: Throwable) {
            LocalRepositoryStorage.deletePackage(staged.packDir)
            throw e
        }
    }

    suspend fun importLocalTree(uri: android.net.Uri): ImportResult = withContext(Dispatchers.IO) {
        load()
        val staged = LocalRepositoryStorage.stageTree(appContext, uri)
        try {
            read(listOf(staged.configUri), null, staged.label)
        } catch (e: Throwable) {
            LocalRepositoryStorage.deletePackage(staged.packDir)
            throw e
        }
    }

    internal suspend fun importAddresses(addresses: List<String>): ImportResult {
        val roots = addresses.distinct()
        if (roots.size !in 1..RepositoryInput.ADDRESS_LIMIT || roots.any { it.length > 4096 || !it.web() })
            throw UserProblem("每行一个完整地址，单次最多导入 ${RepositoryInput.ADDRESS_LIMIT} 个")
        return read(roots,null,"")
    }

    private suspend fun read(roots: List<String>, raw: String?, name: String): ImportResult = withContext(Dispatchers.IO) {
        load()
        val originals = entries.value.associateBy { it.origin }
        val result = SubscriptionBranches.read(roots,raw,name,originals)
        val accepted = result.entries
        lock.withLock {
            ensureActive()
            val current = entries.value.associateBy { it.origin }.toMutableMap()
            if (accepted.any { current[it.origin] !== originals[it.origin] }) throw UserProblem("仓库在读取期间已更改，请重新导入")
            accepted.forEach { current[it.origin] = it }
            val next = current.values.toList()
            if (next.size > MAX_REPOS || next.sumOf { it.catalogBytes } > MAX_CATALOG)
                throw UserProblem("已超过仓库容量，请先移除不再使用的来源")
            accepted.forEach { entry -> originals[entry.origin]?.let { keepChoices(it,entry) } }
            replace(next)
            // Confirm the queued atomic write before reporting a completed import.
            store.flush("repos")
        }
        result
    }
    internal suspend fun appendLinked(repos: List<Repository>, announce: Boolean = false,
                                      authorize: (() -> Unit)? = null): Int = lock.withLock {
        currentCoroutineContext().ensureActive()
        val next = entries.value.toMutableList()
        val before = next.size
        var bytes = next.sumOf { it.catalogBytes }
        for (repo in repos) {
            if (next.size >= MAX_REPOS || next.any { it.origin.equals(repo.origin, true) }) continue
            val size = repo.catalogBytes
            if (bytes + size > MAX_CATALOG) continue
            bytes += size
            next += repo
        }
        if (next.size > before) {
            val snapshot = JSONArray(next.map { it.json() }).toString()
            val context = currentCoroutineContext()
            synchronized(store) {
                // The catalog lock may have been held while a user revoked the connection.
                context.ensureActive()
                authorize?.invoke()
                // Remote writes never trigger a fresh local change notification.
                if (authorize != null) store.stage("repos", snapshot) else store.put("repos", snapshot)
                entries.value = next
            }
            // The authenticated exchange sends its acknowledgment before announcing a new catalog revision.
            if (announce) invalidate()
        }
        next.size - before
    }
    private fun replace(next: List<Repository>) {
        val keptSites = next.flatMap { it.sites }.mapTo(hashSetOf()) { it.hash }
        val removed = sites().filter { it.hash !in keptSites }
        val old = sites().asSequence().filter { it.requiresDirectory }.distinctBy { it.componentId }.toList()
        val keep = next.asSequence().flatMap { it.sites.asSequence() }.filter { it.requiresDirectory }.map { it.componentId }.toHashSet()
        store.put("repos", JSONArray(next.map { it.json() }))
        entries.value = next
        removed.forEach {
            synchronized(this@Catalog) { mediaGrants.remove(it.hash) }
            if (store.string(actionKey(it)).isNotEmpty()) store.put(actionKey(it),null)
            if (store.string(playbackKey(it)).isNotEmpty()) store.put(playbackKey(it),null)
        }
        old.filterNot { it.componentId in keep }.forEach(host::revoke)
        host.prune(sites())
        LocalRepositoryStorage.prune(next.map { it.origin })
        invalidate()
    }
    /** A slow request cannot bring back removed content, or overwrite an edited mirror. */
    private fun update(previous: Repository, fresh: Repository, content: Boolean) {
        val next = entries.value.toMutableList()
        val index = next.indexOfFirst { it === previous }
        if (index == -1) throw UserProblem("仓库已更改，请重试")
        next[index] = fresh
        if (content) {
            if (next.sumOf { it.catalogBytes } > MAX_CATALOG && fresh.catalogBytes > previous.catalogBytes) throw UserProblem("仓库容量不足，已保留上次的仓库")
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
            DirectoryNativeCredentials.clearRepository(store, current.origin)
            replace(entries.value.filterNot { it.origin == repository.origin })
        }
    }
    internal suspend fun review(site: Site, file: ByteArray? = null, request: DirectoryRequest? = null) = host.stage(site, file, request)
    internal fun pending(repos: List<Repository> = entries.value) = directoryGroups(repos, ::authorized)

    /** Local imports opt in automatically; linked callers never enter this path. */
    internal suspend fun ensureLocal(site: Site): Boolean = withContext(Dispatchers.IO) {
        if (find(site.hash) !== site) throw UserProblem("仓库已更新，请重新核对")
        if (!site.requiresDirectory) return@withContext true
        if (site.fromPeer) return@withContext false
        if (authorized(site)) return@withContext true
        if (!canAutoEnable(site)) return@withContext false
        val key = LocalDirectoryPolicy.autoKey(site)
        val revision = lookupRevision
        autoFlights.run(key) {
            if (find(site.hash) !== site || revision != lookupRevision) throw UserProblem("仓库已更新，请重新核对")
            val request = DirectoryRequest(emptyList(), site, false)
            try {
                val hash = host.trustedDigest(site) ?: host.stage(site, null, request)
                // Pin each local subscription independently, even when bytes are shared.
                val targets = sites().filter { candidate ->
                    canAutoEnable(candidate) &&
                        runCatching { LocalDirectoryPolicy.autoKey(candidate) == key }.getOrDefault(false)
                }
                if (find(site.hash) !== site) throw UserProblem("仓库已更新，请重新核对")
                // An imported sibling must not silently replace an already pinned grant.
                val pending = targets.filterNot(::authorized)
                if (pending.isNotEmpty()) approve(pending.map { it to hash }, revision)
            } finally {
                request.closed = true
                host.prune(sites(), request)
            }
        }
        if (find(site.hash) !== site || revision != lookupRevision) throw UserProblem("片源或授权已变化，请重新选择站点")
        authorized(site)
    }

    /** Pre-spawn the native helper process and pre-stage the active repo's local components. */
    internal fun warmActive(site: Site?) {
        val currentSites = sites()
        if (currentSites.any { it.requiresDirectory && !it.fromPeer && !it.script }) {
            host.warmNative()
        }
        val activeRepo = site?.let(::repositoryFor) ?: entries.value.firstOrNull()
        if (activeRepo != null) prewarmLocal(listOf(activeRepo))
    }

    /** Three independent components at a time; failed downloads remain retryable on demand. */
    internal fun prewarmLocal(repos: List<Repository>) {
        val groups = directoryGroups(repos, ::authorized)
            .filter { canAutoEnable(it.first) }
            .distinctBy { runCatching { LocalDirectoryPolicy.autoKey(it.first) }.getOrDefault(it.id) }
            .take(32)
        if (groups.isEmpty()) return
        autoScope.launch {
            for (group in groups) launch {
                try { ensureLocal(group.first) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { /* Opening the site retries and reports the actual failure. */ }
            }
        }
    }

    suspend fun trust(site: Site, digest: String) = approve(listOf(site to digest))

    internal suspend fun approve(items: List<Pair<Site,String>>, expectedRevision: Long? = null) = withContext(Dispatchers.IO) {
        require(items.isNotEmpty())
        lock.withLock {
            if (expectedRevision != null && expectedRevision != lookupRevision)
                throw UserProblem("片源或授权已变化，请重新选择站点")
            require(items.groupBy { it.first.componentId }.values.all { group -> group.map { it.second }.distinct().size == 1 })
            for ((site,_) in items) {
                ensureActive()
                if (find(site.hash) !== site) throw UserProblem("仓库已更新，请重新核对")
            }
            val components = items.distinctBy { it.first.componentId }
            for ((site,hash) in components) {
                ensureActive()
                host.verifyStaged(site,hash)
            }
            val changed = synchronized(this@Catalog) {
                ensureActive()
                if (expectedRevision != null && expectedRevision != lookupRevision)
                    throw UserProblem("片源或授权已变化，请重新选择站点")
                val updates = components.filter { (site,hash) -> host.trustedDigest(site) != hash }
                if (updates.isEmpty()) return@withLock
                val replaced = updates.any { (site,_) -> host.trustedDigest(site) != null }
                if (expectedRevision != null && updates.any { !canAutoEnable(it.first) })
                    throw UserProblem("已关闭组件自动启用，请重新核对")
                for ((site,hash) in updates) {
                    host.trust(site,hash)
                    if (expectedRevision == null && store.flag(denied(site))) store.put(denied(site),null)
                    // A rollback to previously approved bytes must not revive an earlier permission.
                    if (replaced) revokeInteractions(site)
                }
                if (replaced) invalidate() else generation.value++
                updates
            }
            for ((site,_) in changed) store.flush(site.componentId)
        }
    }

    internal suspend fun discardStaging(request: DirectoryRequest? = null) = withContext(Dispatchers.IO) { lock.withLock { host.prune(sites(),request) } }

    private fun revokeInteractions(site: Site) {
        for (row in sites()) if (row.componentId == site.componentId) {
            mediaGrants.remove(row.hash)
            if (store.string(actionKey(row)).isNotEmpty()) store.put(actionKey(row),null)
            if (store.string(playbackKey(row)).isNotEmpty()) store.put(playbackKey(row),null)
        }
    }

    @Synchronized fun revoke(site: Site) {
        if (find(site.hash) !== site) return
        store.put(denied(site),true)
        revokeInteractions(site)
        val key = runCatching { LocalDirectoryPolicy.autoKey(site) }.getOrNull()
        if (key != null) autoFlights.cancel(key)
        host.revoke(site)
        invalidate()
    }
    @Synchronized fun share(site: Site, enabled: Boolean) {
        if (!enabled) {
            mediaGrants.remove(site.hash)
            store.put(actionKey(site),null)
        }
        store.put("share." + site.hash, enabled)
        invalidate()
    }
    internal suspend fun publicBili(site: Site, request: Playback, page: BiliWebPage? = null): Playback {
        val previous = store.biliRevision.value
        val consent = siteAccounts.biliConsent(site)
        val guest = consent == null
        val session = if (guest) "" else store.string("bili.session")
        fun checkAccount() {
            if (store.biliRevision.value != previous || consent != siteAccounts.biliConsent(site))
                throw UserProblem("哔哩哔哩账号已变化，请重试")
        }
        val id = if (page == null) request.currentLine.episodes[request.index].url else {
            val result = bili.query(site,CatalogRequest("detail",page.address),guest,session)
            checkAccount()
            result.films.single().lines.single().episodes.single().url
        }
        if (page == null && !site.bili || !id.matches(Regex("bili:[1-9][0-9]{0,18}:[1-9][0-9]{0,18}:[0-9]{1,19}")))
            throw UserProblem("分集标识无效，请重新打开详情")
        currentCoroutineContext().ensureActive()
        if (find(site.hash) !== site || !authorized(site)) throw UserProblem("片源已变化，请重试")
        val result = BiliClient.resolve(store,request,personal=!guest,episodeId=id,owner=site)
        checkAccount()
        currentCoroutineContext().ensureActive()
        if (find(site.hash) !== site || !authorized(site) || !BiliClient.permittedMedia(result.stream) ||
            result.audioStream.isNotBlank() && !BiliClient.permittedMedia(result.audioStream))
            throw UserProblem("地址已失效，请重新打开详情")
        return result.copy(publicOnly=true)
    }

    @Synchronized internal fun accountChanged(login: LoginSite? = null) {
        // Retire in-flight playback and metadata before releasing the old account.
        mediaGrants.clear()
        lookupRevision++
        if (login == LoginSite.BILI) {
            // The vault discards proof on a real account or privacy change. A new
            // grant for the same user must not cause a second challenge.
            bili.clearCache(keepVerification=true)
            BiliClient.clearCache()
        }
        host.clearSessions()
        memo.invalidate()
    }

    /** Called by short-lived catalog owners once there is no longer a player. */
    internal fun dispose() {
        synchronized(proxyLock) {
            proxyServer?.close()
            proxyServer = null
        }
        clearLookupCache()
    }
    @Synchronized internal fun clearLookupCache(keepVerification: Boolean = false) {
        lookupRevision++
        autoFlights.clear()
        host.clearSessions()
        bili.clearCache(keepVerification)
        BiliClient.clearCache()
        ParserHealth.clear()
        memo.invalidate()
    }
    @Synchronized private fun invalidate() {
        generation.value++
        clearLookupCache(keepVerification=true)
    }
    private fun accountRevision(site: Site) = when {
        site.bili -> store.biliRevision.value
        site.requiresDirectory -> store.siteAccountRevision.value
        else -> 0L
    }

    /** Borrow the existing in-memory directory, never call a site while building
     * the local keyboard index. Discard snapshots across permission/account changes. */
    internal fun predictionPages(allowed: (String) -> Boolean): List<List<Film>> {
        if (store.flag("private")) return emptyList()
        val stamp = lookupRevision
        val account = store.biliRevision.value
        val drives = store.driveRevision.value
        val active = sites().asSequence().filter {
            allowed(it.hash) && authorized(it) && (it.offersSearch || it.recommendationShelf)
        }.associate { it.hash to accountRevision(it) }
        val pages = memo.visiblePages(stamp,active)
        return if (lookupRevision == stamp && account == store.biliRevision.value &&
            drives == store.driveRevision.value && !store.flag("private"))
            pages else emptyList()
    }

    internal suspend fun detail(site: Site,film: Film,reload: Boolean = false): Film {
        if (film.site != site.hash) throw UserProblem("来源已变化，请刷新片单")
        if (film.localShelfTitle) {
            currentCoroutineContext().ensureActive()
            if (find(site.hash) !== site || !authorized(site)) throw UserProblem("来源已变化，请刷新片单")
            return DetailIdentity.metadata(site,film.id,film) ?: throw UserProblem("请重新打开原片单")
        }
        val card = detailEvidence(site,film)
        val result = lookup(site,CatalogRequest("detail",film.id),false,reload,card).films.first { it.id == film.id }
        // Wildcard script details only provide a play identifier. Keep the
        // matching card's real title instead of displaying the episode label.
        return withListingTitle(site,film,result)
    }

    private fun detailEvidence(site: Site, film: Film): Film? = when {
            !site.requiresDirectory || site.fromPeer || site.settingsDirectory -> null
            film.folderDetailKey != null -> Film(film.site,film.id,film.name,picture=film.picture,year=film.year,area=film.area,
                director=film.director,vodTag=film.vodTag,folderDetailKey=film.folderDetailKey)
            !DetailIdentity.mediaCard(film) -> null
            site.recommendationShelf -> DetailIdentity.metadata(site,film.id,film)
            else -> Film(film.site,film.id,film.name,picture=film.picture,year=film.year,area=film.area,
                director=film.director,vodTag=film.vodTag)
    }

    private fun withListingTitle(site: Site, film: Film, result: Film) =
        if (site.script && result.name == "正片" && film.name.isNotBlank() && result.lines.isNotEmpty())
            result.copy(name = film.name) else result

    suspend fun query(site: Site, request: CatalogRequest, linked: Boolean = false, reload: Boolean = false) =
        lookup(site,request,linked,reload,null)

    /** Only an explicit local entry can ask a reviewed script for an account
     * projection. Never join this work with the anonymous or shared memo. */
    internal suspend fun submittedQuery(site: Site, request: CatalogRequest, intent: ScriptIntent,
                                        reload: Boolean = false, onBound: () -> Unit = {}): CatalogPage {
        val access = store.siteAccountRevision.value
        val gesture = currentCoroutineContext()[DirectoryGesture]
        if (!intent.matches(site,access,request.op,request.value,request.page,
                gesture != null,gesture?.local == false,store.flag("private")) ||
            store.string(SiteAccounts.KEY).isEmpty()) return query(site,request,reload=reload)
        // Keep the normal review and lazy activation path for new components.
        val digest = siteGrant(site) ?: return query(site,request,reload=reload)
        val allowed = withContext(Dispatchers.IO) { siteAccounts.bindings(site,digest).isNotEmpty() }
        if (!allowed) return query(site,request,reload=reload)
        fun checkCurrent() {
            if (siteGrant(site) != digest || access != store.siteAccountRevision.value || store.flag("private"))
                throw UserProblem("站点或账号授权已变化，请重新操作")
        }
        checkCurrent()
        onBound()
        val answer = withContext(intent) { fetch(site,request,false,reload,null) }
        currentCoroutineContext().ensureActive()
        checkCurrent()
        return answer
    }

    internal fun checkShared(site: Site) {
        if (store.flag("private") || find(site.hash) !== site || !authorized(site) ||
            !store.flag("share." + site.hash,true)) throw UserProblem("站点未授权共享")
    }

    internal suspend fun queryShared(site: Site, request: CatalogRequest, listing: Film? = null): CatalogPage {
        checkShared(site)
        val revision = playbackRevision
        // A peer can supply only an opaque selector. The card and any folder
        // evidence must come from the phone's own page in this connection.
        if (listing != null && (request.op != "detail" || listing.site != site.hash ||
            listing.id != request.value || listing.localShelfTitle || !DetailIdentity.mediaCard(listing)))
            throw UserProblem("expired")
        val result = lookup(site,request,linked=false,reload=false,
            card=listing?.let { detailEvidence(site,it) },shared=true)
        currentCoroutineContext().ensureActive()
        checkShared(site)
        if (playbackRevision != revision) throw UserProblem("站点或账号已变化")
        return result.copy(films = result.films.map {
            val film = if (listing != null && it.id == listing.id) withListingTitle(site,listing,it) else it
            CoverArt.publicImages(film,true)
        })
    }

    private suspend fun lookup(site: Site,request: CatalogRequest,linked: Boolean,reload: Boolean,card: Film?,
                               shared: Boolean = false): CatalogPage {
        currentCoroutineContext().ensureActive()
        if (find(site.hash) !== site) throw UserProblem("片源已更新，请重新选择")
        if (!linked && canAutoEnable(site) && !authorized(site)) ensureLocal(site)
        if (!linked) refreshSiteAccount(site)
        if (linked || store.flag("private") || !authorized(site) ||
            request.op == "detail" && currentCoroutineContext()[DirectoryGesture] != null)
            return fetch(site,request,linked,reload,card)
        val stamp = generation.value
        val account = accountRevision(site)
        val answer = memo.read(CatalogMemo.Key(site.hash,lookupRevision,request,account,card,shared),reload) { fetch(site,request,false,reload,card) }
        if (account != accountRevision(site)) throw UserProblem(if (site.bili) "哔哩哔哩账号已变化，请重试" else "网盘账号已变化，请重试")
        currentCoroutineContext().ensureActive()
        if (stamp != generation.value && (find(site.hash) !== site || !authorized(site)))
            throw UserProblem("片源或授权已变化，请重新选择站点")
        return answer
    }
    private suspend fun fetch(site: Site, request: CatalogRequest, linked: Boolean, reload: Boolean, card: Film?): CatalogPage = withContext(Dispatchers.IO) {
        val revision = generation.value
        if (request.op == "search" && !site.searchable) throw UserProblem("本站不提供搜索")
        if (linked && !store.flag("share." + site.hash, true)) throw UserProblem("站点未授权")
        val endpoint = site.directApi
        val response = when {
            site.curated -> curated.query(site,request,reload)
            site.bili -> {
                val guest = linked || site.fromPeer || store.flag("private")
                bili.query(site,request,guest, if (guest) "" else store.string("bili.session"),reload)
            }
            site.xbpq -> XbpqEngine.query(site, request, reload)
            endpoint.isNotEmpty() -> {
                suspend fun read(address: String): CatalogPage {
                    val response = Net.read(address,site.headers,publicOnly = linked || site.fromPeer,allowAnyPort = true)
                    return CatalogCodec.parse(response.catalogText(),site.hash,request.page,response.url,
                        fallbackId = if (request.op == "detail") request.value else "",
                        category = if (request.op == "category") request.value else "")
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
                val raw = host.read(site, request, linked)
                catalogPresentation(raw)?.let { presentation ->
                    if (linked || site.fromPeer) throw UserProblem("请在来源设备完成站点交互")
                    throw SiteCatalogInteractionException(site,presentation)
                }
                if (raw.isEmpty() && site.recommendationShelf && request.op == "detail") CatalogPage()
                else CatalogCodec.directory(raw,site,request,linked)
            }
            else -> throw UserProblem("本站没有可读的原生目录，请切换站点")
        }
        ensureActive()
        if (revision != generation.value && (find(site.hash) !== site || !authorized(site) ||
                linked && !store.flag("share." + site.hash,true))) throw UserProblem("片源或授权已变化，请重新选择站点")
        val normalized = if (request.op == "detail") DetailIdentity.bind(response,request.value,card,site.takeUnless { linked }) else response
        if (!site.publicOnly && !linked) normalized else normalized.copy(films = normalized.films.map { film ->
            CoverArt.publicImages(film,linked || site.fromPeer)
        })
    }
    companion object {
        private const val MAX_REPOS = 200
        private const val MAX_CATALOG = SubscriptionBranches.MAX_CATALOG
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
