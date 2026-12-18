@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema

import android.app.Application
import android.net.ConnectivityManager
import android.net.Uri
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.catalog.*
import cn.liuguang.cinema.link.LinkService
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup

enum class Screen(val title: String) {
    Home("点播"), Live("直播"), Channel("我的频道"), Library("媒体库"), Mine("我的"),
    Sources("片源管理"), Search("搜索"), Detail("影片详情"), Link("站点解析深度联动"),
    Player("正在播放"), Settings("外观与偏好"), Server("媒体服务器"), Cloud("云盘"), Bili("哔哩哔哩"),
    Widgets("组件"), Downloads("下载管理"), Cast("投屏"), About("关于流光影院"),
    PlayerSettings("播放设置"), Caption("字幕与弹幕"), Ai("智能字幕"), Music("音乐"), Local("本地文件"), Data("数据管理"),
    SystemAdapt("系统权限与设备适配");

    companion object {
        val primary = listOf(Home,Live,Channel,Library,Mine)
    }
}

data class PageState(
    val current: CatalogPage = CatalogPage(), val home: CatalogPage = CatalogPage(),
    val category: String = "", val filters: Map<String, String> = emptyMap(),
    val loading: Boolean = false, val problem: String = "", val more: Boolean = false,
    val recovered: Boolean = false
)
data class DetailState(
    val film: Film, val line: Int = 0, val index: Int = 0, val loading: Boolean = false,
    val error: String = "", val alternatives: List<Film> = emptyList(), val finding: Boolean = false, val handoff: Resume? = null
)
data class SearchState(
    val keyword: String = "", val loading: Boolean = false, val results: List<Film> = emptyList(),
    val errors: Int = 0, val finished: Int = 0, val total: Int = 0, val problem: String = "",
    val next: Map<String, Int> = emptyMap(), val revision: Long = -1, val started: Long = 0L
)
internal data class BiliVerificationRequest(val url: String, val query: String, val onVerified: () -> Unit)

internal object SearchSettings {
    const val KEY = "search.concurrency"
    const val DEFAULT = 8
    fun parse(raw: String?): Int = raw?.toIntOrNull()?.coerceIn(1, 36) ?: DEFAULT
    fun read(store: Vault): Int = parse(store.string(KEY))
}

internal object RecommendationSettings {
    const val DOUBAN = "douban.enabled"
    const val SOURCE = "vod.recommendations"
    fun doubanEnabled(store: Vault): Boolean = store.flag(DOUBAN, true)
    fun preferDouban(store: Vault): Boolean = store.string(SOURCE, "0") == "1"
}

internal data class DoubanMeta(val score: String = "", val picture: String = "")
internal data class DoubanSuggestHit(val id: String, val picture: String = "")
internal object DoubanMetadata {
    fun parseSuggestHit(raw: String, title: String, year: String): DoubanSuggestHit? {
        val rows = runCatching { JSONArray(raw) }.getOrNull() ?: return null
        val wanted = title.trim().lowercase().replace(Regex("""[\s\p{P}\p{S}]"""), "")
        if (wanted.isEmpty()) return null
        var best: Pair<DoubanSuggestHit, Int>? = null
        for (i in 0 until minOf(rows.length(), 20)) {
            val row = rows.optJSONObject(i) ?: continue
            val type = row.text("type").lowercase()
            if (type.isNotEmpty() && type !in setOf("movie", "tv")) continue
            val id = row.text("id").takeIf { it.matches(Regex("[1-9][0-9]{0,11}")) } ?: continue
            val name = row.text("title").lowercase().replace(Regex("""[\s\p{P}\p{S}]"""), "")
            if (name.isEmpty()) continue
            var score = if (name == wanted) 90 else if (name.contains(wanted) || wanted.contains(name)) 55 else 0
            val rowYear = row.text("year").take(4)
            if (year.length >= 4 && rowYear.length == 4)
                score += if (rowYear == year.take(4)) 20 else if (kotlin.math.abs(rowYear.toInt() - year.take(4).toInt()) <= 1) 8 else -25
            val img = CoverArt.upgradeDoubanUrl(row.text("img")).takeIf { it.web() }.orEmpty()
            if (best == null || score > best.second) best = DoubanSuggestHit(id, img) to score
        }
        return best?.takeIf { it.second >= 80 }?.first
    }
    fun parseSuggest(raw: String, title: String, year: String): String? = parseSuggestHit(raw, title, year)?.id
    fun parseSubject(html: String): DoubanMeta {
        val doc = runCatching { Jsoup.parse(html) }.getOrNull() ?: return DoubanMeta()
        val rating = doc.selectFirst("strong[property=v:average], [property=v:average]")?.text()?.trim().orEmpty()
        val score = Regex("""\d+(?:\.\d+)?""").find(rating)?.value?.let { raw ->
            raw.toDoubleOrNull()?.takeIf { it in 0.0..10.0 }?.let { String.format(java.util.Locale.ROOT, "%.1f", it) }
        }.orEmpty()
        val picture = CoverArt.upgradeDoubanUrl(
            doc.selectFirst("meta[property=og:image]")?.attr("content")?.trim().orEmpty()
                .ifBlank { doc.selectFirst("#mainpic img")?.attr("src")?.trim().orEmpty() }
        )
        return DoubanMeta(score, picture.takeIf { it.web() } ?: "")
    }
}
internal object DoubanRecommendations {
    fun films(rows: List<DiscoveryTitle>): List<Film> = rows.map {
        Film("douban", "douban:" + it.id, it.title, picture = it.cover,
            remark = listOf(it.year, it.rating).filter(String::isNotBlank).joinToString(" · "),
            score = it.rating)
    }
}

class CinemaModel(app: Application) : AndroidViewModel(app) {
    internal val updates by lazy { AndroidUpdates(app,viewModelScope) }
    internal val discovery = FilmDiscovery()
    internal val receiver = CastReceiver(this)
    val catalog = CinemaData.catalog
    val store = CinemaData.vault
    val stack = mutableStateListOf(Screen.Home)
    val screen get() = stack.last()
    val root get() = stack.first()
    var ready by mutableStateOf(false)
    var message by mutableStateOf("")
    var selected by mutableStateOf<Site?>(null)
    var reselect by mutableIntStateOf(0)
    var libraryTab by mutableIntStateOf(0)
    var page by mutableStateOf(PageState())
    var search by mutableStateOf(SearchState())
    var searchScope by mutableStateOf("")
    var detail by mutableStateOf<DetailState?>(null)
    var playback by mutableStateOf<Playback?>(null)
    var playingVisible by mutableStateOf(false)
    // Unknown until the player has chosen a split or immersive layout.
    // Keep the previous bars while the service is binding to the window.
    var splitPlayer by mutableStateOf<Boolean?>(null)
    var busy by mutableStateOf(false)
    var picker by mutableStateOf(false)
    internal var directoryRequest by mutableStateOf<DirectoryRequest?>(null)
        private set
    internal var biliVerification by mutableStateOf<BiliVerificationRequest?>(null)
        private set
    internal var spiderAction by mutableStateOf<cn.liuguang.cinema.ui.SpiderActionRequest?>(null)
        private set
    fun openSpiderAction(site: Site, title: String, payload: String) {
        spiderAction = cn.liuguang.cinema.ui.SpiderActionRequest(site, title, payload)
    }
    fun dismissSpiderAction() { spiderAction = null }
    fun startBiliVerification(query: String, onVerified: () -> Unit) {
        biliVerification = BiliVerificationRequest(BiliDirectory.verificationUrl(query), query, onVerified)
    }
    fun dismissBiliVerification() { biliVerification = null }
    suspend fun completeBiliVerification(cookie: String, userAgent: String, query: String): Boolean =
        catalog.completeBiliVerification(cookie, userAgent, query)
    var query by mutableStateOf("")
    var appearance by mutableStateOf("system")
    var textScale by mutableFloatStateOf(1f)
    var tilt by mutableStateOf(true)
    var layoutMode by mutableStateOf(LayoutMode.Auto)
    var reduced by mutableStateOf(false)
    var optics by mutableStateOf("auto")
    var zoom by mutableStateOf("中")
    var pendingShare by mutableStateOf("")
    internal var shareInput by mutableStateOf<String?>(null)
    internal var pendingDrive by mutableStateOf<Provider?>(null)
    internal var returnShare: String? = null
    internal var driveLookup by mutableStateOf<Pair<String,String>?>(null)
    var promptStream by mutableStateOf(false)
    var promptTvPush by mutableStateOf(false)
    private var listing: Job? = null
    private class InterruptedPage(val site: Site, val revision: Long, val failed: PageState)
    private var interruptedPage by mutableStateOf<InterruptedPage?>(null)
    private val connectivity by lazy { app.getSystemService(ConnectivityManager::class.java) }
    private var searching: Job? = null
    // One result set for this screen, including already paged films. Filtered views
    // share the same Film objects and never populate the memo in private mode.
    private var aggregate: SearchState? = null
    private var loadingDetail: Job? = null
    private var alternatives: Job? = null
    private var importing: Job? = null
    private var resolving: Job? = null
    private val detailTrail = ArrayDeque<DetailState>()
    private var autoUpdateChecked = false

    init {
        cn.liuguang.cinema.player.MagnetStream.clearStale(app)
        viewModelScope.launch(Dispatchers.IO) { UpdateTransfer.prune(app.cacheDir,BuildConfig.VERSION_CODE) }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    catalog.load()
                    listOf("theme", "scale", "motion", "optics", "size", "history", "favorites", "progress", "active", "link.enabled",
                        "link.peer", "folders", "searches", "live", "shows", "private").forEach { store.string(it) }
                }
                appearance = store.string("theme", "system")
                textScale = (store.string("scale").toFloatOrNull() ?: 1f).coerceIn(.9f, 1.25f)
                reduced = store.flag("motion")
                optics = store.string("optics", "auto")
                tilt = store.flag("tilt",true)
                layoutMode = LayoutMode.read(store.string("layoutMode"))
                zoom = store.string("size", "中")
                val initial = catalog.find(store.string("active")) ?: catalog.sites().firstOrNull()
                if (initial != null) select(initial)
            } catch (ex: Exception) { message = ex.forUser() }
            finally { ready = true }
            launch {
                if (!autoUpdateChecked) {
                    autoUpdateChecked = true
                    val network = connectivity
                    val online = network?.activeNetwork != null
                    if (autoCheckAllowed(store.flag(AUTO_UPDATE_KEY, true), store.flag("private"), online))
                        updates.check()
                }
            }
            launch {
                catalog.entries.collect { entries ->
                    if (!busy) reconcileCatalog()
                    if (!busy && selected == null && entries.isNotEmpty() && store.string("active").isEmpty()) {
                        entries.flatMap { it.sites }.firstOrNull { it.directApi.isNotEmpty() }?.let(::select)
                    }
                }
            }
            store.syncedPreferences.collect { change ->
                if (change > 0) {
                    appearance = store.string("theme","system")
                    textScale = (store.string("scale").toFloatOrNull() ?: 1f).coerceIn(.9f,1.25f)
                    reduced = store.flag("motion")
                    optics = store.string("optics","auto")
                    tilt = store.flag("tilt",true)
                    layoutMode = LayoutMode.read(store.string("layoutMode"))
                    zoom = store.string("size","中")
                }
            }
        }
        viewModelScope.launch {
            store.revision.collectLatest {
                delay(350)
                runCatching { cn.liuguang.cinema.widget.CinemaWidgets.updateAll(getApplication()) }
            }
        }
    }

    fun go(target: Screen) {
        if (target == screen) return
        resolving?.cancel()
        if (target in Screen.primary) {
            if (Screen.Search in stack) leaveSearch()
            leaveDetails()
            stack.clear()
            stack.add(target)
        } else stack.add(target)
    }
    fun back(): Boolean {
        resolving?.cancel()
        if (picker) { picker = false; return true }
        if (screen == Screen.Detail) {
            loadingDetail?.cancel(); alternatives?.cancel()
            if (detailTrail.isNotEmpty()) { detail = detailTrail.removeLast(); return true }
            detail = null
        }
        if (screen == Screen.Search) leaveSearch()
        if (stack.size > 1) { stack.removeAt(stack.lastIndex); return true }
        if (root != Screen.Home) { go(Screen.Home); return true }
        return false
    }
    private fun leaveDetails() {
        loadingDetail?.cancel(); alternatives?.cancel()
        detailTrail.clear(); detail = null
    }
    fun alert(text: String) { message = text }
    fun whenReady(block: () -> Unit) {
        viewModelScope.launch {
            snapshotFlow { ready }.first { it }
            block()
        }
    }
    fun continueWatching() {
        val film = runCatching { store.bookmarked("history").firstOrNull() }.getOrNull()
        if (film == null) { alert("还没有观看记录"); return }
        open(film, playNow = true)
    }
    internal fun reloadPreferences() {
        appearance = store.string("theme", "system")
        textScale = (store.string("scale").toFloatOrNull() ?: 1f).coerceIn(.9f, 1.25f)
        reduced = store.flag("motion")
        optics = store.string("optics", "auto")
        tilt = store.flag("tilt", true)
        layoutMode = LayoutMode.read(store.string("layoutMode"))
        zoom = store.string("size", "中")
    }
    fun work(block: suspend () -> Unit): Job = viewModelScope.launch {
        try { block() } catch (ex: CancellationException) { throw ex }
        catch (ex: Exception) { message = ex.forUser() }
    }
    internal fun prepareDirectories(repos: List<Repository> = catalog.entries.value, target: Site? = null, imported: Boolean = false, update: Boolean = false) {
        if (directoryRequest != null) return
        val groups = if (update && target != null) directoryGroups(repos) { false } else catalog.pending(repos)
        val pending = groups.filter { target == null || it.id == target.componentId }
        if (pending.isEmpty()) {
            if (target != null && catalog.authorized(target)) select(target)
            return
        }
        val manual = if (update && target != null) pending else pending.filter { it.first.fromPeer }
        val auto = pending.filter { it.first !in manual.map { row -> row.first } }
        if (manual.isNotEmpty()) directoryRequest = DirectoryRequest(manual,if (update) null else target,imported)
        if (auto.isNotEmpty()) autoEnableGroups(auto, target, imported, update)
    }

    private fun autoEnableGroups(groups: List<DirectoryGroup>, target: Site?, imported: Boolean, update: Boolean) {
        work {
            var enabled = 0
            var lastError: Exception? = null
            for (group in groups) {
                try {
                    if (catalog.ensureLocal(group.first)) enabled++
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastError = e
                }
            }
            if (enabled > 0) {
                val ready = target?.takeIf { catalog.find(it.hash) === it && catalog.authorized(it) }
                if (ready != null) {
                    if (ready === selected) load() else select(ready)
                    if (screen == Screen.Sources) go(Screen.Home)
                    message = "已启用 ${groups.sumOf { it.count }} 个站点"
                } else {
                    val active = selected
                    if (active != null && active.requiresDirectory && catalog.authorized(active) && page.problem.isNotBlank()) load()
                    if (imported && screen == Screen.Sources && active != null && catalog.authorized(active)) go(Screen.Home)
                    if (update) message = "已更新 ${groups.sumOf { it.count }} 个站点"
                }
            } else if (target != null && lastError != null && selected === target) {
                message = (lastError as? UserProblem)?.message ?: lastError?.forUser().orEmpty()
            }
        }
    }

    internal fun dismissDirectories(request: DirectoryRequest) {
        if (request !== directoryRequest) return
        directoryRequest = null
        request.closed = true
        work { catalog.discardStaging(request) }
    }

    internal fun directoriesEnabled(request: DirectoryRequest, count: Int) {
        if (request !== directoryRequest) return
        dismissDirectories(request)
        val target = request.target?.takeIf { catalog.find(it.hash) === it && catalog.authorized(it) }
        if (target != null) {
            if (target === selected) load() else select(target)
            if (screen == Screen.Sources) go(Screen.Home)
        } else {
            val active = selected
            if (active != null && catalog.authorized(active) && page.problem.isNotBlank()) load()
            if (request.imported && screen == Screen.Sources && active != null && catalog.authorized(active)) go(Screen.Home)
        }
        message = "已启用 $count 个站点"
    }

    internal fun chooseSite(site: Site) {
        if (catalog.find(site.hash) !== site) return
        picker = false
        if (site.requiresDirectory && !catalog.authorized(site)) {
            if (LocalDirectoryPolicy.needsAuto(site)) {
                work {
                    try {
                        if (catalog.ensureLocal(site)) {
                            if (site === selected) load() else select(site)
                            if (screen == Screen.Sources) go(Screen.Home)
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { message = e.forUser() }
                }
            } else prepareDirectories(target=site)
        } else {
            select(site)
            if (screen == Screen.Sources) go(Screen.Home)
        }
    }

    fun importSource(origin: String, text: String? = null, name: String = "") =
        importSelection { catalog.import(origin,text,name) }

    fun importAddresses(addresses: List<String>) = importSelection { catalog.importAddresses(addresses) }

    private fun importSelection(read: suspend () -> ImportResult) {
        importing?.cancel()
        importing = work {
            busy = true
            try {
                val added = read()
                currentCoroutineContext().ensureActive()
                val site = added.preferred(selected).let { preferred ->
                    if (preferred != null && !catalog.authorized(preferred))
                        added.entries.asSequence().flatMap { it.sites.asSequence() }.firstOrNull(catalog::authorized) ?: preferred
                    else preferred
                }
                afterCatalogChange(site)
                catalog.prewarmLocal(added.entries)
                prepareDirectories(added.entries,imported=true)
                val sites = added.entries.sumOf { it.sites.size }
                val live = added.entries.sumOf { it.lives.size }
                message = buildString {
                    append("已导入 ${added.entries.size} 个仓库")
                    if (sites > 0) append(" · $sites 个站点")
                    if (live > 0) append(" · $live 个直播源")
                    if (added.unread.isNotEmpty()) append("\n第 ${added.unread.joinToString("、")} 个地址未读到内容")
                    val children = added.failed-added.unread.size
                    if (children > 0) append("\n另有 $children 个子仓库未能读取")
                    if (site == null && live > 0) append("\n请在直播页选择频道")
                }
            } finally { if (currentCoroutineContext().isActive) busy = false }
        }
    }
    private fun reconcileCatalog() {
        val current = selected ?: return
        if (catalog.find(current.hash) !== current) afterCatalogChange()
    }

    fun refreshSource(repo: Repository) {
        if (busy) return
        importing = work {
            busy = true
            try {
                val fresh = catalog.refresh(repo)
                if (screen == Screen.Sources || screen == Screen.Home) prepareDirectories(listOf(fresh))
                message = if (fresh.usingBackup) "主地址暂不可用，已从备用地址更新" else "已刷新 ${fresh.name}"
            } finally {
                if (currentCoroutineContext().isActive) { busy = false; reconcileCatalog() }
            }
        }
    }

    suspend fun refreshWhenIdle() {
        val network = connectivity ?: return
        snapshotFlow {
            ready && !busy && !picker && playback == null && screen in Screen.primary && screen != Screen.Live
        }.collectLatest { idle ->
            if (!idle) return@collectLatest
            // Leave first paint and foreground work alone. Changing screens cancels the active HTTP call.
            delay(5000)
            while (currentCoroutineContext().isActive) {
                val slot = RepositoryRefresh.slot()
                val pending = catalog.entries.value.filter { it.automatic && it.origin.web() && it.attempted < slot }
                    .sortedByDescending { repo -> repo.sites.any { it.hash == selected?.hash } }
                for (repo in pending) {
                    if (store.flag("private") || network.activeNetwork == null ||
                        (network.isActiveNetworkMetered && !store.flag("repo.metered"))) break
                    try {
                        catalog.refresh(repo)
                        reconcileCatalog()
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { /* The previous catalog and failed-attempt status stay visible in Sources. */ }
                    delay(800)
                }
                delay(60_000)
            }
        }
    }

    fun cancelImport() { importing?.cancel(); busy = false; reconcileCatalog() }
    fun remove(repo: Repository) = work {
        catalog.remove(repo)
        afterCatalogChange()
        message = "已移除 ${repo.name}"
    }
    private fun afterCatalogChange(preferred: Site? = null) {
        shelves.clear()
        val next = preferred ?: catalog.find(store.string("active")) ?: catalog.sites().firstOrNull()
        searching?.cancel()
        aggregate = null
        search = SearchState()
        if (catalog.find(searchScope) == null) searchScope = ""
        if (next === selected) return
        leaveDetails()
        stack.removeAll { it == Screen.Detail }
        select(next)
    }
    fun select(site: Site?) {
        picker = false
        if (site === selected && page.problem.isEmpty()) return
        if (site != null && !store.flag("private")) {
            val latest = (listOf(site.hash) + store.array("recentSites").strings()).distinct().filter { catalog.find(it) != null }.take(8)
            store.put("recentSites",JSONArray(latest))
        }
        listing?.cancel()
        interruptedPage = null
        selected = site
        store.put("active", site?.hash.orEmpty())
        page = PageState()
        if (site != null) load()
        if (site != null && LocalDirectoryPolicy.needsAuto(site) && !catalog.authorized(site)) {
            viewModelScope.launch {
                val ok = try { catalog.ensureLocal(site) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { false }
                if (ok && selected === site && catalog.find(site.hash) === site) {
                    listing?.cancel()
                    load()
                }
            }
        }
    }
    // Remember completed shelves while the remote moves up and down. A refresh, site
    // or repository generation change makes the previous directory ineligible.
    private var shelfGeneration = -1L
    private var shelfSite = ""
    private val shelves = LinkedHashMap<String,PageState>(16,.75f,true)
    fun changeShelf(category: String) {
        val site = selected ?: return
        val generation = catalog.generation.value
        val current = page
        if (category == current.category) return
        if (shelfSite != site.hash || shelfGeneration != generation ||
            shelves.values.any { it.home !== current.home }) shelves.clear()
        shelfSite = site.hash
        shelfGeneration = generation
        if (!current.loading && current.problem.isEmpty() && current.current.films.size <= 250) {
            shelves[current.category] = current
            while(shelves.size > 16) shelves.remove(shelves.keys.first())
        }
        val saved = shelves.remove(category)
        if (saved == null) load(category,emptyMap())
        else { listing?.cancel(); interruptedPage = null; page = saved }
    }
    // The Activity collects this only while resumed. Leaving Home cancels the network
    // observation. Returning can resume it only if the exact failed page still exists.
    internal suspend fun recoverVisibleCatalog() {
        val network = connectivity ?: return
        snapshotFlow { interruptedPage?.takeIf { ready && screen == Screen.Home && !busy && !picker } }
            .combine(catalog.generation) { pending, generation -> pending to generation }
            .collectLatest { (pending, generation) ->
                if (pending == null) return@collectLatest
                val online = pending.revision == generation && network.waitForCatalogNetwork()
                currentCoroutineContext().ensureActive()
                if (interruptedPage !== pending || screen != Screen.Home || busy || picker) return@collectLatest
                interruptedPage = null
                if (page !== pending.failed || selected !== pending.site) return@collectLatest
                when {
                    catalog.generation.value != pending.revision || catalog.find(pending.site.hash) !== pending.site ||
                        !catalog.authorized(pending.site) -> page = page.copy(problem = "片源设置已更新，请重新加载")
                    online -> loadPage(page.category, page.filters, more = false, automatic = true)
                    else -> page = page.copy(problem = "请检查网络连接后重试")
                }
            }
    }

    fun load(category: String = page.category, filters: Map<String, String> = page.filters, more: Boolean = false) =
        loadPage(category, filters, more, automatic = false)

    private fun loadPage(category: String, filters: Map<String, String>, more: Boolean, automatic: Boolean) {
        val site = selected ?: return
        val revision = catalog.generation.value
        val old = page
        if (!more && category == old.category && filters == old.filters) shelves.clear()
        if (more && (old.loading || !old.more)) return
        listing?.cancel()
        interruptedPage = null
        val keep = old.category == category && old.filters == filters
        // Explicit retries also retain the old scroll anchor. Never use that offset
        // as consent to fetch a second page after recovering from a failed request.
        val recovering = automatic || (!more && keep && old.problem.isNotBlank())
        val number = if (more) old.current.page + 1 else 1
        page = old.copy(current = if (keep) old.current else CatalogPage(), category = category,
            filters = filters, loading = true, more = more && old.more, problem = "")
        listing = viewModelScope.launch {
            try {
                val needHome = category.isEmpty() && !more
                val preferDouban = needHome && !store.flag("private") && RecommendationSettings.preferDouban(store)
                val preferredHome = if (needHome && preferDouban) coroutineScope {
                    val homeTask = async { catalog.query(site, CatalogRequest("home")) }
                    val rows = try {
                        withTimeoutOrNull(2500) { discovery.popular { !store.flag("private") && RecommendationSettings.preferDouban(store) } }.orEmpty()
                    } catch (e: CancellationException) {
                        homeTask.cancel()
                        throw e
                    } catch (_: Exception) { emptyList() }
                    val home = homeTask.await()
                    val douban = DoubanRecommendations.films(rows)
                    if (douban.isEmpty()) home else home.copy(films = douban)
                } else {
                    val home = if (needHome) catalog.query(site, CatalogRequest("home")) else old.home
                    home
                }
                val actual = if (category.isBlank() && preferredHome.films.isEmpty()) preferredHome.categories.firstOrNull()?.id.orEmpty() else category
                val result = if (actual.isBlank() && !more) preferredHome else catalog.query(site, CatalogRequest("category", actual, number, filters))
                ensureActive()
                if (selected?.hash != site.hash) return@launch
                val films = (if (more) old.current.films + result.films else result.films).distinctBy { it.identity }
                page = PageState(result.copy(films = films, page = number), preferredHome, actual, filters, recovered = recovering,
                    more = result.pages > number && result.films.isNotEmpty() && (!more || films.size > old.current.films.size))
            } catch (ex: CancellationException) { throw ex }
            catch (ex: Exception) {
                if (!isActive || selected !== site) return@launch
                val offline = !more && !automatic && site.directApi.isNotEmpty() && connectionFailure(ex) &&
                    connectivity?.disconnected() == true && catalog.generation.value == revision
                ensureActive()
                if (selected !== site) return@launch
                page = page.copy(loading = false, problem = if (offline) "网络已断开，恢复连接后自动重试" else ex.forUser())
                if (offline) interruptedPage = InterruptedPage(site, revision, page)
            }
        }
    }
    fun privacy(enabled:Boolean) {
        if (enabled == store.flag("private")) return
        clearSearch()
        searchScope = ""
        catalog.clearLookupCache()
        store.put("private",enabled)
    }
    private fun leaveSearch() {
        aggregate = null
        if (store.flag("private")) {
            clearSearch()
            searchScope = ""
        } else {
            searching?.cancel()
            search = search.copy(loading = false)
        }
    }
    fun clearSearch() {
        searching?.cancel()
        aggregate = null
        query = ""
        search = SearchState()
    }
    fun searchFor(keyword: String = query, scope: String = searchScope, append: Boolean = false) {
        if (keyword.isBlank() || append && (search.loading || search.keyword != keyword ||
                keyword != query.trim() || scope != searchScope)) return
        if (screen != Screen.Search) go(Screen.Search)
        searching?.cancel()
        val term = keyword.trim().take(128)
        // Switching the filter reuses still-fresh site pages. An explicit repeat
        // of the same query in the same scope remains a refresh.
        val refresh = !append && search.keyword == term && searchScope == scope
        query = term; searchScope = scope
        if (!store.flag("private")) store.put("searches", JSONArray((listOf(term) + store.array("searches").strings()).distinct().take(20)))
        val revision = catalog.generation.value
        val slots = Semaphore(SearchSettings.read(store))
        if (append && revision != search.revision) {
            search = search.copy(next = emptyMap(),problem = "片源已更新，请重新搜索")
            return
        }
        val now = android.os.SystemClock.elapsedRealtime()
        if (!append && (refresh || aggregate?.keyword != term || aggregate?.revision != revision ||
                now - (aggregate?.started ?: 0) !in 0..35_000L)) aggregate = null
        if (!append) aggregate?.filterToSite(scope)?.let {
            search = it
            return
        }
        val next = if (append) search.next else emptyMap()
        val candidates = if (scope.isBlank()) catalog.sites() else listOfNotNull(catalog.find(scope))
        val ranked = searchOrder(candidates.filter(catalog::authorized),selected,store.array("pinnedSites").strings(),next)
        val available = ranked.take(96)
        val previous = search.takeIf { append }
        val old = previous?.results.orEmpty()
        search = SearchState(term, true, old, total = available.size, revision = revision,
            started = previous?.started ?: now)
        searching = viewModelScope.launch {
            try {
                val seen = old.map { it.identity }.toMutableSet()
                val pages = ranked.drop(available.size).associate { it.hash to (next[it.hash] ?: 1) }.toMutableMap()
                var verification = false
                val componentGates = java.util.concurrent.ConcurrentHashMap<String, Semaphore>()
                supervisorScope {
                    available.forEach { site ->
                        launch {
                            try {
                                val number = next[site.hash] ?: 1
                                suspend fun executeSite(): CatalogPage = slots.withPermit {
                                    withTimeoutOrNull(14_000L) { catalog.query(site, CatalogRequest("search",term,number),reload = refresh) }
                                        ?: throw UserProblem("站点搜索超时")
                                }
                                val response = if (site.requiresDirectory) {
                                    componentGates.computeIfAbsent(site.componentId) { Semaphore(1) }.withPermit {
                                        executeSite()
                                    }
                                } else executeSite()
                                ensureActive()
                                val added = response.films.filter { seen.add(it.identity) }
                                if (response.pages > number && added.isNotEmpty()) pages[site.hash] = number + 1
                                search = search.copy(results = search.results + added)
                            } catch (ex: CancellationException) { throw ex }
                            catch (e: Exception) {
                                if (isActive) {
                                    if (site.bili && e.message == BiliDirectory.verification) verification = true
                                    search = search.copy(errors = search.errors + 1)
                                }
                            }
                            finally { if (isActive) search = search.copy(finished = search.finished + 1) }
                        }
                    }
                }
                ensureActive()
                val reason = when {
                    available.isEmpty() -> "当前范围没有已授权的可搜索站点"
                    search.results.isNotEmpty() -> ""
                    pages.values.any { it == 1 } -> "本批未找到影片，可以继续搜索其他站点"
                    verification -> BiliDirectory.verification
                    search.errors == available.size -> "未能连接所选站点，请检查仓库和网络"
                    else -> "没有找到相关影片，试试缩短片名或换一个站点"
                }
                if (revision != catalog.generation.value) {
                    aggregate = null
                    search = SearchState(term,problem = "片源已更新，请重新搜索")
                    return@launch
                }
                val result = search.copy(loading = false, next = pages.toMap(), problem = reason)
                search = result
                aggregate = when {
                    result.errors > 0 || available.isEmpty() -> null
                    scope.isEmpty() -> result
                    append -> aggregate?.plusSitePage(scope,result)
                    else -> null
                }
            } finally { if (isActive) search = search.copy(loading = false) }
        }
    }

    fun open(film: Film, swap: Boolean = false, playNow: Boolean = false) {
        resolving?.cancel()
        if (film.site == "douban" && film.name.isNotBlank()) {
            searchFor(film.name)
            return
        }
        if (film.site.startsWith("server:")) {
            resolving = work {
                val account = Account.read(store).firstOrNull { it.source == film.site } ?: throw UserProblem("原账号已移除，请重新连接")
                val request = Servers.play(account, RemoteFile(film.id,film.name,music = film.remark == "音乐"),store)
                currentCoroutineContext().ensureActive()
                if (Account.read(store).any { it.id == account.id }) play(request)
            }
            return
        }
        if (film.site == "download") {
            work {
                val row = cn.liuguang.cinema.player.Offline.list(getApplication()).firstOrNull { it.request.id == film.id }
                    ?: throw UserProblem("这条下载已移除")
                play(cn.liuguang.cinema.player.Offline.play(row))
            }
            return
        }
        if (film.site == "local" || film.site == "direct") {
            play(Playback(if (film.lines.isEmpty()) film.copy(lines = listOf(Line("原画", listOf(Episode(film.name, film.id))))) else film,
                subtitle = film.sidecar,
                start = store.resume(film).let { if (it.finished || !store.flag("resume",true)) 0 else it.position },
                audio = film.id.substringBefore('?').substringAfterLast('.').lowercase() in
                    setOf("mp3","flac","aac","wav","ogg","opus","m4a","ape","wma","alac","dsf","dff","mka") || film.remark == "音乐"))
            return
        }
        val site = catalog.find(film.site)
        if (site != null && film.vodTag.equals("folder", true)) {
            select(site)
            load(film.id)
            if (screen != Screen.Home) go(Screen.Home)
            return
        }
        if (site != null && site.requiresDirectory &&
            (film.vodTag.equals("action", true) || film.id.trimStart().startsWith("{") && film.id.contains("actionId"))) {
            openSpiderAction(site, film.name, film.id)
            return
        }
        val previous = detail
        val fromSearch = screen == Screen.Search && search.revision == catalog.generation.value &&
            search.results.any { it.identity == film.identity }
        val peers = when {
            swap && previous != null -> alternateChoices(previous,film)
            fromSearch -> groupSearch((aggregate ?: search).results).firstOrNull { hit -> hit.choices.any { it.identity == film.identity } }
                ?.choices.orEmpty().filter { it.identity != film.identity }
            else -> emptyList()
        }.filter { choice -> catalog.find(choice.site)?.let { it.changeable && catalog.authorized(it) } == true }
        if (screen == Screen.Detail && !swap && previous != null && previous.film.identity != film.identity)
            detailTrail.addLast(previous)
        if (screen != Screen.Detail) go(Screen.Detail)
        loadingDetail?.cancel()
        alternatives?.cancel()
        val readyFromSearch = site != null && (fromSearch || swap) && freshEpisodeList(site,film)
        detail = DetailState(film, loading = !readyFromSearch && (site != null || film.site == "bili"),alternatives = peers)
        loadingDetail = viewModelScope.launch {
            try {
                val base = when {
                    film.site == "bili" -> BiliClient.detail(store,film)
                    site == null || readyFromSearch -> film
                    else -> catalog.query(site, CatalogRequest("detail", film.id)).films.first { it.id == film.id }
                }
                ensureActive()
                val full = base.copy(picture = base.picture.ifEmpty { film.picture }, wide = base.wide.ifEmpty { film.wide },
                    score = base.score.ifEmpty { film.score },
                    remark = base.remark.ifEmpty { film.remark }, year = base.year.ifBlank { film.year },
                    area = base.area.ifBlank { film.area }, description = base.description.ifBlank { film.description })
                val resume = store.resume(full)
                val prior = previous?.takeIf { swap && it.film.sameWorkAs(full) }
                val priorLine = prior?.film?.lines?.getOrNull(prior.line)
                val priorEpisode = priorLine?.episodes?.getOrNull(prior.index)
                val wanted = priorEpisode?.name ?: resume.episode
                val choice = matchEpisode(full,priorLine?.name ?: resume.line,wanted)
                val line = choice?.first ?: full.lines.indexOfFirst { it.name == resume.line }.coerceAtLeast(0)
                val index = choice?.second ?: 0
                val handoff = if (choice != null && priorEpisode != null)
                    resumeFor(prior,priorEpisode.name).takeIf { !it.finished && it.position > 0 } else null
                if (wanted.isNotEmpty() && choice == null && full.lines.isNotEmpty()) message = "未找到唯一的同名分集，请重新选择"
                detail = DetailState(full, line, index, error = if (site == null && full.lines.isEmpty()) "该来源已移除或需要重新打开" else "",
                    handoff = handoff, alternatives = peers)
                if (!store.flag("private") && RecommendationSettings.doubanEnabled(store) &&
                    CoverArt.eligible(full) && (full.score.isBlank() || full.picture.isBlank())) {
                    launch {
                        val meta = runCatching { withTimeoutOrNull(4500) { doubanLookup(full.name, full.year) } }.getOrNull()
                        if (meta != null && (meta.score.isNotBlank() || meta.picture.isNotBlank())) {
                            detail?.takeIf { it.film.identity == full.identity }?.let { current ->
                                detail = current.copy(film = current.film.copy(
                                    score = current.film.score.ifBlank { meta.score },
                                    picture = current.film.picture.ifBlank { meta.picture }))
                            }
                        }
                    }
                }
                if (playNow && (wanted.isEmpty() || choice != null) && screen == Screen.Detail) play(currentPlayback())
            } catch (ex: CancellationException) { throw ex }
            catch (ex: Exception) { if (isActive) detail = DetailState(film, error = ex.forUser(),alternatives = peers) }
        }
    }
    fun chooseLine(line: Int) {
        val state = detail ?: return
        val selected = state.film.lines.getOrNull(state.line)?.episodes?.getOrNull(state.index)?.name
        val target = state.film.lines.getOrNull(line) ?: return
        val position = target.episodes.indices.singleOrNull { target.episodes[it].name == selected } ?: -1
        detail = state.copy(line = line, index = position.coerceAtLeast(0),handoff = state.handoff.takeIf { position >= 0 })
        if (position < 0) message = "这条线路没有同名分集，请重新选择"
    }
    fun alternateChoices(previous: DetailState, target: Film) = (previous.alternatives + previous.film)
        .filter { it.site != target.site }.distinctBy(Film::identity)
    suspend fun sourceOptions(film: Film, force: Boolean = false, onFound: (List<Film>) -> Unit) {
        val existing = detail?.takeIf { it.film.identity == film.identity }?.alternatives.orEmpty()
            .filter { choice -> catalog.find(choice.site)?.let { it.changeable && catalog.authorized(it) } == true }
        if (!force && existing.isNotEmpty()) {
            onFound(existing)
            return
        }
        val name = film.name.trim()
        if (name.isEmpty()) return
        val sites = searchOrder(catalog.sites().filter(catalog::authorized), selected,
            store.array("pinnedSites").strings(), emptyMap(), catalog.find(film.site)).take(36)
        val slots = Semaphore(SearchSettings.read(store))
        supervisorScope {
            for (site in sites) launch {
                try {
                    val query = CatalogRequest("search",name)
                    val found = slots.withPermit {
                        withTimeoutOrNull(12_000L) { catalog.query(site,query,reload = force) }
                    }?.films.orEmpty()
                        .filter { it.name.contains(name,true) || name.contains(it.name,true) }.take(3)
                    ensureActive()
                    if (catalog.find(site.hash) == site && found.isNotEmpty()) onFound(found)
                } catch (ex: CancellationException) { throw ex }
                catch (_: Exception) { /* Preserve results from other independent sources. */ }
            }
        }
        currentCoroutineContext().ensureActive()
    }

    private fun freshEpisodeList(site: Site, film: Film): Boolean =
        search.revision == catalog.generation.value && android.os.SystemClock.elapsedRealtime() - search.started in 0..35_000L &&
        site.directApi.isNotEmpty() && (aggregate ?: search).results.any { it.identity == film.identity && it.lines === film.lines } &&
        film.lines.any { line -> line.episodes.size > 1 && line.episodes.all { it.url.web() || EpisodeAddress.needsLookup(site,it.url) } }

    suspend fun readAlternative(target: Film): Film {
        val site = catalog.find(target.site) ?: throw UserProblem("来源已移除，请刷新")
        if (!site.changeable || !catalog.authorized(site)) throw UserProblem("该站点已停止参与换源")
        val loaded = if (freshEpisodeList(site,target)) target else catalog.query(site,CatalogRequest("detail",target.id)).films.singleOrNull { it.id == target.id }
            ?: throw UserProblem("站点没有返回对应作品")
        currentCoroutineContext().ensureActive()
        if (catalog.find(site.hash) != site) throw UserProblem("来源已改变，请重新选择")
        if (loaded.lines.none { it.episodes.isNotEmpty() }) throw UserProblem("这个来源没有可用线路")
        return loaded.copy(picture = loaded.picture.ifBlank { target.picture },wide = loaded.wide.ifBlank { target.wide },
            year = loaded.year.ifBlank { target.year })
    }

    fun findSources(refresh: Boolean = false) {
        val state = detail ?: return
        if (state.finding || !refresh && state.alternatives.isNotEmpty()) return
        alternatives?.cancel()
        detail = state.copy(finding = true, alternatives = emptyList())
        alternatives = viewModelScope.launch {
            sourceOptions(state.film,force = refresh) { found ->
                detail?.takeIf { it.film.identity == state.film.identity }?.let {
                    detail = it.copy(alternatives = (it.alternatives + found).distinctBy(Film::identity))
                }
            }
            detail?.takeIf { it.film.identity == state.film.identity }?.let {
                detail = it.copy(finding = false)
                if (it.alternatives.isEmpty()) message = "没有找到其他可用来源"
            }
        }
    }
    fun resumeFor(state: DetailState, name: String) =
        state.handoff?.takeIf { it.episode == name } ?: store.resume(state.film,name)

    private suspend fun doubanLookup(title: String, year: String): DoubanMeta? {
        val clean = CoverArt.cleanTitle(title).ifBlank { title.trim() }
        if (clean.length !in 1..80 || clean.any(Char::isISOControl) || clean.contains("://")) return null
        val query = java.net.URLEncoder.encode(clean.take(80), "UTF-8")
        val suggest = Net.read("https://movie.douban.com/j/subject_suggest?q=$query",
            mapOf("Referer" to "https://movie.douban.com/", "User-Agent" to "Mozilla/5.0"),
            limit = 128 * 1024, publicOnly = true, timeoutSeconds = 5, follow = false, singleAttempt = true).text()
        val hit = DoubanMetadata.parseSuggestHit(suggest, clean, year) ?: return null
        val subject = runCatching {
            val html = Net.read("https://movie.douban.com/subject/${hit.id}/",
                mapOf("Referer" to "https://www.douban.com/", "User-Agent" to "Mozilla/5.0"),
                limit = 256 * 1024, publicOnly = true, timeoutSeconds = 5, follow = false, singleAttempt = true).text()
            DoubanMetadata.parseSubject(html)
        }.getOrNull()
        val score = subject?.score.orEmpty()
        val picture = subject?.picture?.ifBlank { hit.picture } ?: hit.picture
        return DoubanMeta(score, picture).takeIf { it.score.isNotBlank() || it.picture.isNotBlank() }
    }

    fun currentPlayback(index: Int? = null): Playback? {
        val state = detail ?: return null
        val i = index ?: state.index
        val episode = state.film.lines.getOrNull(state.line)?.episodes?.getOrNull(i) ?: return null
        val resume = resumeFor(state,episode.name)
        return Playback(state.film, state.line, i, if (resume.finished || !store.flag("resume",true)) 0 else resume.position, headers = catalog.find(state.film.site)?.headers.orEmpty())
    }
    fun playMusic(songs: List<Film>, track: Film, shuffled: Boolean = false) {
        val mode = if (shuffled) QueueOrder.Shuffle else
            QueueOrder.entries.firstOrNull { it.name == store.string("musicOrder") } ?: QueueOrder.Sequence
        val queue = MusicQueue.create(songs,track,mode) ?: return open(track)
        val start = store.resume(track).let { if (it.finished || !store.flag("resume",true)) 0 else it.position }
        play(queue.track(queue.indexOf(track),start))
    }

    fun play(value: Playback?) { if (value != null) requestPlay(value) }
    internal fun playExternal(uri: Uri, mime: String?) {
        if (uri.scheme != "content") return
        resolvePlayback({ true }, {}) {
            LocalFiles.external(getApplication<Application>().contentResolver, uri, mime)
        }
    }
    fun requestPlay(value: Playback, accept: () -> Boolean = { true }, onReady: (Playback) -> Unit = {}) =
        resolvePlayback(accept, onReady) { value }

    // External metadata shares the resolver job so back, navigation and newer media cancel it.
    private fun resolvePlayback(accept: () -> Boolean, onReady: (Playback) -> Unit, input: suspend () -> Playback) {
        resolving?.cancel()
        resolving = work {
            val value = input()
            currentCoroutineContext().ensureActive()
            val rawUrl = value.episode.url
            if (CloudShare.parse(rawUrl) != null && !value.live && value.cacheId.isEmpty()) {
                if (accept()) shareInput = rawUrl
                return@work
            }
            if (cn.liuguang.cinema.player.MagnetStream.isMagnet(rawUrl) && !value.live && value.cacheId.isEmpty()) {
                message = "正在解析磁力节点，请稍候…"
                val opened = cn.liuguang.cinema.player.MagnetStream.open(
                    getApplication(), rawUrl, value.film.name, value.film.picture
                )
                currentCoroutineContext().ensureActive()
                if (!accept()) return@work
                resolving = null
                if (showPlayer(opened)) onReady(opened)
                return@work
            }
            val request = when {
                value.film.site == "bili" && rawUrl.startsWith("bili:") -> BiliClient.resolve(store,value)
                else -> catalog.preparePlayback(value)
            }
            currentCoroutineContext().ensureActive()
            if (!accept()) return@work
            val resolvedUrl = request.episode.url
            if (CloudShare.parse(resolvedUrl) != null) {
                resolving = null
                shareInput = resolvedUrl
                return@work
            }
            if (cn.liuguang.cinema.player.MagnetStream.isMagnet(resolvedUrl)) {
                message = "正在解析站点磁力资源，请稍候…"
                val opened = cn.liuguang.cinema.player.MagnetStream.open(
                    getApplication(), resolvedUrl, request.film.name, request.film.picture
                )
                currentCoroutineContext().ensureActive()
                if (!accept()) return@work
                resolving = null
                if (showPlayer(opened)) onReady(opened)
                return@work
            }
            resolving = null
            if (showPlayer(request)) onReady(request)
        }
    }
    internal fun presentCast(request: Playback, continuation: Boolean) {
        require(request.cast != null)
        if (continuation && screen != Screen.Player) {
            // The user may be inspecting the cast panel or using the mini player.
            // Replace the media, keep their current screen and any pending local choice.
            playback = request
            cn.liuguang.cinema.player.PlaybackService.instance.value?.open(request)
            return
        }
        if (screen == Screen.Cast && stack.getOrNull(stack.lastIndex - 1) == Screen.Player) back()
        showPlayer(request)
    }
    private fun showPlayer(request: Playback): Boolean {
        val address = request.episode.url
        val magnet = request.film.site == "ephemeral:magnet" && address.startsWith("lgstream://media/")
        val protocolOk = address.web() || address.startsWith("content://") || address.startsWith("file://") ||
            address.startsWith("rtsp://", true) || address.startsWith("rtmp://", true) || address.startsWith("rtmps://", true)
        if (!magnet && !protocolOk) {
            message = "本站未给出可直接播放的媒体，请换源或切换线路"
            return false
        }
        if ((address.startsWith("content:") || address.startsWith("file:")) && request.film.site !in setOf("local", "download")) {
            message = "站点不能读取本机文件"
            return false
        }
        detail?.takeIf { it.film.identity == request.film.identity }?.let { detail = it.copy(index = request.index, line = request.line,handoff = null) }
        if (request.cast == null && playback?.cast != null) receiver.cancel()
        playback = request
        playingVisible = true
        go(Screen.Player)
        return true
    }
}
