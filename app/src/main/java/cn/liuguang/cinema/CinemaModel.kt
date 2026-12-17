@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema

import android.app.Application
import android.net.ConnectivityManager
import android.net.Uri
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.link.LinkService
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject

enum class Screen(val title: String) {
    Home("点播"), Live("直播"), Channel("我的频道"), Library("媒体库"), Mine("我的"),
    Sources("片源管理"), Search("搜索"), Detail("影片详情"), Link("站点解析深度联动"),
    Player("正在播放"), Settings("外观与偏好"), Server("媒体服务器"), Cloud("云盘"), Bili("哔哩哔哩"),
    Widgets("组件"), Downloads("下载管理"), Cast("投屏"), About("关于流光影院"),
    PlayerSettings("播放设置"), Caption("字幕与弹幕"), Ai("智能字幕"), Music("音乐"), Local("本地文件"), Data("数据管理");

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

class CinemaModel(app: Application) : AndroidViewModel(app) {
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
    private val slots = Semaphore(8)

    init {
        cn.liuguang.cinema.player.MagnetStream.clearStale(app)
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
    fun work(block: suspend () -> Unit): Job = viewModelScope.launch {
        try { block() } catch (ex: CancellationException) { throw ex }
        catch (ex: Exception) { message = ex.forUser() }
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
                val site = added.preferred(selected)
                afterCatalogChange(site)
                val sites = added.entries.sumOf { it.sites.size }
                val live = added.entries.sumOf { it.lives.size }
                message = buildString {
                    append("已导入 ${added.entries.size} 个仓库")
                    if (sites > 0) append(" · $sites 个站点")
                    if (live > 0) append(" · $live 个直播源")
                    if (added.unread.isNotEmpty()) append("\n第 ${added.unread.joinToString("、")} 个地址未读到内容")
                    val children = added.failed-added.unread.size
                    if (children > 0) append("\n另有 $children 个子仓库未能读取")
                    if (site?.isSpider == true && !catalog.authorized(site)) append("\n请在片源管理核对目录组件")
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
    }
    // Remember completed shelves while the remote moves up and down. A refresh, site
    // or repository generation change makes the previous directory ineligible.
    private var shelfGeneration = -1L
    private var shelfSite = ""
    private val shelves = LinkedHashMap<String,PageState>(6,.75f,true)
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
            while(shelves.size > 5) shelves.remove(shelves.keys.first())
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
                val home = if (category.isEmpty() && !more) catalog.query(site, CatalogRequest("home")) else old.home
                val actual = if (category.isBlank() && home.films.isEmpty()) home.categories.firstOrNull()?.id.orEmpty() else category
                val result = if (actual.isBlank() && !more) home else catalog.query(site, CatalogRequest("category", actual, number, filters))
                ensureActive()
                if (selected?.hash != site.hash) return@launch
                val films = (if (more) old.current.films + result.films else result.films).distinctBy { it.identity }
                page = PageState(result.copy(films = films, page = number), home, actual, filters, recovered = recovering,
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
        val available = catalog.sites().filter { it.searchable && catalog.authorized(it) && (scope.isEmpty() || it.hash == scope) &&
            (!append || next.containsKey(it.hash)) }.distinctBy { it.hash }.take(96)
        val previous = search.takeIf { append }
        val old = previous?.results.orEmpty()
        search = SearchState(term, true, old, total = available.size, revision = revision,
            started = previous?.started ?: now)
        searching = viewModelScope.launch {
            try {
                val seen = old.map { it.identity }.toMutableSet()
                val pages = mutableMapOf<String, Int>()
                supervisorScope {
                    available.forEach { site ->
                        launch {
                            try {
                                val number = next[site.hash] ?: 1
                                val response = slots.withPermit {
                                    withTimeoutOrNull(14_000L) { catalog.query(site, CatalogRequest("search",term,number),reload = refresh) }
                                        ?: throw UserProblem("站点搜索超时")
                                }
                                ensureActive()
                                val added = response.films.filter { seen.add(it.identity) }
                                if (response.pages > number && added.isNotEmpty()) pages[site.hash] = number + 1
                                search = search.copy(results = search.results + added)
                            } catch (ex: CancellationException) { throw ex }
                            catch (_: Exception) { if (isActive) search = search.copy(errors = search.errors + 1) }
                            finally { if (isActive) search = search.copy(finished = search.finished + 1) }
                        }
                    }
                }
                ensureActive()
                val reason = when {
                    available.isEmpty() -> "当前范围没有已授权的可搜索站点"
                    search.results.isNotEmpty() -> ""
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
                audio = film.id.substringBefore('?').substringAfterLast('.').lowercase() in listOf("mp3","flac","aac","wav","ogg","m4a") || film.remark == "音乐"))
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
        val site = catalog.find(film.site)
        loadingDetail?.cancel()
        alternatives?.cancel()
        val readyFromSearch = site != null && (fromSearch || swap) && freshEpisodeList(site,film)
        detail = DetailState(film, loading = !readyFromSearch && (site != null || film.site == "bili"),alternatives = peers)
        loadingDetail = viewModelScope.launch {
            try {
                val loaded = when {
                    film.site == "bili" -> BiliClient.detail(store,film)
                    site == null || readyFromSearch -> film
                    else -> catalog.query(site, CatalogRequest("detail", film.id)).films.first { it.id == film.id }
                }
                ensureActive()
                val full = loaded.copy(picture = loaded.picture.ifEmpty { film.picture }, wide = loaded.wide.ifEmpty { film.wide },
                    remark = loaded.remark.ifEmpty { film.remark }, year = loaded.year.ifBlank { film.year },
                    area = loaded.area.ifBlank { film.area }, description = loaded.description.ifEmpty { film.description })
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
        val sites = catalog.sites().filter { it.hash != film.site && it.searchable && it.changeable && catalog.authorized(it) }
            .distinctBy { it.hash }.take(36)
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
            if (CloudShare.parse(value.episode.url) != null && !value.live && value.cacheId.isEmpty()) {
                if (accept()) shareInput = value.episode.url
                return@work
            }
            val request = when {
                value.film.site == "bili" && value.episode.url.startsWith("bili:") -> BiliClient.resolve(store,value)
                else -> catalog.preparePlayback(value)
            }
            currentCoroutineContext().ensureActive()
            if (!accept()) return@work
            resolving = null
            if (CloudShare.parse(request.episode.url) != null) shareInput = request.episode.url
            else if (showPlayer(request)) onReady(request)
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
        if (!magnet && !address.web() && !address.startsWith("content://") && !address.startsWith("rtsp://") && !address.startsWith("file://")) {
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
