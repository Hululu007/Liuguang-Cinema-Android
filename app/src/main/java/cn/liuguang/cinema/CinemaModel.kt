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
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup

enum class Screen(val title: String) {
    Home("点播"), Live("直播"), Channel("我的频道"), Library("媒体库"), Mine("我的"),
    Sources("片源管理"), Search("搜索"), Folder("站点目录"), Detail("影片详情"), Link("站点解析深度联动"),
    Player("正在播放"), Settings("外观与偏好"), Server("媒体服务器"), Cloud("云盘"), Bili("哔哩哔哩"),
    Widgets("组件"), Downloads("下载管理"), Cast("投屏"), About("关于流光影院"),
    PlayerSettings("播放设置"), Caption("字幕与弹幕"), Ai("智能字幕"), Music("音乐"), Local("本地文件"), Data("数据管理"),
    History("观看记录"), Favorites("我的收藏"), SystemAdapt("系统权限与设备适配");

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

internal const val MAX_DIRECTORY_ID = 65536
internal const val MAX_DIRECTORY_DEPTH = 64
internal fun directoryPathProblem(length: Int, depth: Int): String? = when {
    length !in 1..MAX_DIRECTORY_ID -> "目录路径过长，请返回上一级"
    depth >= MAX_DIRECTORY_DEPTH -> "目录层级过深，请返回上一级"
    else -> null
}

/** Filters discovered on a category enrich the existing home. Keep the
 * exact card pages and selection of siblings belonging to that home only. */
internal fun CatalogPage.mergeShelfFilters(
    category: String, response: CatalogPage, retained: MutableMap<String,PageState>?
): CatalogPage {
    val merged = withCategoryFilters(category,response)
    if (retained != null && merged !== this) {
        for (entry in retained.entries) {
            val saved = entry.value
            if (saved.home === this) entry.setValue(saved.copy(home=merged))
        }
    }
    return merged
}

data class DetailState(
    val film: Film, val line: Int = 0, val index: Int = 0, val loading: Boolean = false,
    val error: String = "", val alternatives: List<Film> = emptyList(), val finding: Boolean = false, val handoff: Resume? = null
)
data class SearchState(
    val keyword: String = "", val loading: Boolean = false, val results: List<Film> = emptyList(),
    val errors: Int = 0, val finished: Int = 0, val total: Int = 0, val problem: String = "",
    val next: Map<String, Int> = emptyMap(), val revision: Long = -1, val started: Long = 0L,
    val sites: Map<String,SiteProgress> = emptyMap()
)
internal class BiliVerificationRequest(
    val url: String, val query: String, val video: String,
    val revision: Long, val generation: Long, val origin: Screen,
    val valid: () -> Boolean, val onVerified: () -> Unit, val changes: StateFlow<*>?
)

internal object SearchSettings {
    const val KEY = "search.concurrency"
    const val DEFAULT = 8
    const val MAX = 36
    fun parse(raw: String?): Int = raw?.toIntOrNull()?.coerceIn(1, MAX) ?: DEFAULT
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
    internal val predictionCache = SearchPredictions()
    internal val receiver = CastReceiver(this)
    val catalog = CinemaData.catalog
    val store = CinemaData.vault
    val stack = mutableStateListOf(Screen.Home)
    val screen get() = stack.last()
    // Retained tabs subscribe only to their own visibility. Reading stack from
    // every page (or the theme) invalidated the entire window on every route change.
    val root by derivedStateOf(structuralEqualityPolicy()) { stack.first() }
    val atRoot by derivedStateOf(structuralEqualityPolicy()) { stack.size == 1 }
    private val visibility = Screen.entries.map { page ->
        derivedStateOf(structuralEqualityPolicy()) { stack.last() == page }
    }
    fun showing(page: Screen) = visibility[page.ordinal].value
    var ready by mutableStateOf(false)
    var message by mutableStateOf("")
    var selected by mutableStateOf<Site?>(null)
    var reselect by mutableIntStateOf(0)
    var libraryTab by mutableIntStateOf(0)
    var page by mutableStateOf(PageState())
    var search by mutableStateOf(SearchState())
    var searchScope by mutableStateOf("")
    internal var searchSubset by mutableStateOf(emptySet<String>())
        private set
    var detail by mutableStateOf<DetailState?>(null)
    var playback by mutableStateOf<Playback?>(null)
    internal var subtitleTiming by mutableStateOf(cn.liuguang.cinema.player.SubtitleTiming())
    internal var activeCaptions by mutableStateOf<cn.liuguang.cinema.player.LoadedCaptions?>(null)
    internal var biliPrompt by mutableStateOf<BiliLoginPrompt?>(null)
    internal var biliRefresh by mutableStateOf<Playback?>(null)
    var playingVisible by mutableStateOf(false)
    // The full player, in-app window and system PiP share one owner. A return must
    // never resolve a new URL, seek to a saved mark or leave two players in Back.
    internal fun returnToPlayer() {
        val active=cn.liuguang.cinema.player.PlaybackService.instance.value?.current
        if (active==null && playback==null) return
        if (active!=null && !preparingPlayback) playback=active
        playingVisible=true
        go(Screen.Player)
    }
    internal fun minimizeVideo(): Boolean {
        if (screen!=Screen.Player || playback?.audio!=false || !store.flag("player.inline",true) ||
            stack.size<2 || playback?.cast!=null) return false
        playingVisible=true
        return back()
    }
    internal fun endVideo() {
        biliPrompt = null
        if (playback?.cast!=null) receiver.cancel()
        cn.liuguang.cinema.player.PlaybackService.instance.value?.end()
        playback=null
        activeCaptions=null
        playingVisible=false
        stack.removeAll { it==Screen.Player }
    }
    // Unknown until the player has chosen a split or immersive layout.
    // Keep the previous bars while the service is binding to the window.
    var splitPlayer by mutableStateOf<Boolean?>(null)
    var busy by mutableStateOf(false)
    var picker by mutableStateOf(false)
    internal var directoryRequest by mutableStateOf<DirectoryRequest?>(null)
        private set
    internal var biliVerification by mutableStateOf<BiliVerificationRequest?>(null)
        private set
    internal data class UnifiedAuthRequest(
        val site: Site,
        val login: LoginSite? = null,
        val title: String = site.name,
        val reason: String = "",
        val onAuthorized: (() -> Unit)? = null,
        val onFallbackOriginal: (() -> Unit)? = null
    )
    internal var unifiedAuth by mutableStateOf<UnifiedAuthRequest?>(null)
    internal var managingSite by mutableStateOf<Site?>(null)
    internal var spiderAction by mutableStateOf<cn.liuguang.cinema.ui.SpiderActionRequest?>(null)
        private set

    internal fun openUnifiedAuth(site: Site, login: LoginSite? = null, title: String = site.name,
                                 reason: String = "", onAuthorized: (() -> Unit)? = null,
                                 onFallbackOriginal: (() -> Unit)? = null) {
        if (store.flag("private")) {
            alert("无痕模式下不使用账号授权")
            return
        }
        if (site.fromPeer || !SiteAccounts.eligible(site)) {
            onFallbackOriginal?.invoke() ?: alert("当前站点不支持应用内统一账号授权")
            return
        }
        unifiedAuth = UnifiedAuthRequest(site,login,title,reason,onAuthorized,onFallbackOriginal)
    }

    internal fun dismissUnifiedAuth() {
        unifiedAuth = null
        managingSite = null
    }

    private val settingsCardTitle = Regex("查看|状态|配置|设置|管理|清除|清理|删除|解绑|退出|重置|清空")
    private val settingsCardPayload = Regex("查看|状态|清除|清理|删除|解绑|退出|重置|清空")
    private fun detectCloudLogin(site: Site, title: String, payload: String, lineName: String = "", rawUrl: String = ""): LoginSite? {
        val parsed = runCatching { cn.liuguang.cinema.ui.SpiderActionParser.parse(payload,title) }.getOrNull()
        parsed?.suggestedLogin?.let { return it }
        cn.liuguang.cinema.ui.SpiderActionParser.detectLoginSite(title)?.let { detected ->
            val hints = listOf("登录","扫码","授权","账号","token","cookie","配置","绑定","网盘","云盘")
            if (hints.any { title.contains(it,true) || payload.contains(it,true) }) return detected
        }
        if (lineName.isNotBlank()) CloudEpisode.lineService(lineName)?.let { return it }
        if (rawUrl.isNotBlank()) {
            CloudShare.parse(rawUrl)?.provider?.let { return LoginSite.of(it) }
            CloudEpisode.parse(rawUrl,null)?.link?.provider?.let { return LoginSite.of(it) }
        }
        site.protocol.provider?.takeIf { !it.server }?.let { return LoginSite.of(it) }
        if (site.bili) return LoginSite.BILI
        return null
    }

    fun openSpiderAction(site: Site, title: String, payload: String, initialResponse: Boolean = false,
                         bypassUnifiedAuth: Boolean = false) {
        if (!bypassUnifiedAuth && !site.fromPeer && SiteAccounts.eligible(site) && !store.flag("private")) {
            val detected = detectCloudLogin(site,title,payload)
            val alreadyAuthorized = detected != null &&
                catalog.siteAccounts.status(site,detected) in setOf(SiteAccess.SHARED,SiteAccess.LINKED) &&
                catalog.siteAccounts.label(detected).isNotEmpty()
            val settingsOrClear = settingsCardTitle.containsMatchIn(title) || settingsCardPayload.containsMatchIn(payload)
            if (detected != null && !alreadyAuthorized && !settingsOrClear &&
                !catalog.siteAccounts.isUsingOriginalImpl(site.source,detected)) {
                val isLoginCard = initialResponse ||
                    listOf("登录","扫码","授权","账号","token","cookie","网盘","云盘","bili","b站").any {
                        title.contains(it,true) || payload.contains(it,true)
                    }
                if (isLoginCard) {
                    openUnifiedAuth(
                        site = site,
                        login = detected,
                        title = title,
                        reason = "检测到${detected.label}授权入口，可使用应用统一授权并复用给当前仓库。",
                        onAuthorized = { openSpiderAction(site,title,payload,initialResponse,bypassUnifiedAuth=true) },
                        onFallbackOriginal = { openSpiderAction(site,title,payload,initialResponse,bypassUnifiedAuth=true) }
                    )
                    return
                }
            }
        }
        // Only locally opened catalog cards carry this indication. A pending
        // player command and a remote operation have their own entry points.
        val digest = if (site.script && !site.fromPeer) catalog.siteGrant(site) else null
        spiderAction = cn.liuguang.cinema.ui.SpiderActionRequest(site, title, payload, initialResponse=initialResponse,
            scriptDigest=digest,scriptRevision=digest?.let { store.siteAccountRevision.value })
    }
    fun dismissSpiderAction() { spiderAction = null }
    internal fun startBiliVerification(query: String, video: String = "", valid: () -> Boolean = { true },
                                       changes: StateFlow<*>? = null, onVerified: () -> Unit) {
        if (biliVerification != null || !ready || !valid()) return
        if (store.flag("private")) return alert("无痕浏览不使用验证会话，请退出无痕模式后重试")
        val id = BiliDirectory.verificationVideo(video)
        val term = query.trim().take(128)
        biliVerification = BiliVerificationRequest(BiliDirectory.verificationUrl(term,id),term,id,
            store.siteAccountRevision.value,catalog.generation.value,screen,valid,onVerified,changes)
    }

    internal fun dismissBiliVerification(request: BiliVerificationRequest) {
        if (biliVerification === request) biliVerification = null
    }

    internal fun verificationCurrent(request: BiliVerificationRequest): Boolean =
        biliVerification === request && ready && !store.flag("private") &&
            request.revision == store.siteAccountRevision.value && request.generation == catalog.generation.value &&
            request.origin == screen && request.valid()

    internal suspend fun completeBiliVerification(request: BiliVerificationRequest, cookie: String,
                                                   userAgent: String, current: () -> Boolean): Boolean {
        if (!verificationCurrent(request)) return false
        val accepted = withContext(Dispatchers.IO) {
            catalog.completeBiliVerification(cookie,userAgent,request.query,request.video) {
                current() && verificationCurrent(request)
            }
        }
        return accepted && current() && verificationCurrent(request)
    }

    internal fun retryDetail(film: Film) {
        val target = detail
        if (target?.error == BiliDirectory.verification && target.film === film &&
            catalog.biliOrigin(store,film)) {
            startBiliVerification("",film.id,valid={ detail === target }) { open(film) }
        } else open(film)
    }
    var query by mutableStateOf("")
    var appearance by mutableStateOf("system")
    var systemLight by mutableStateOf("classicLight")
        private set
    var systemDark by mutableStateOf("classicDark")
        private set

    internal fun setAutomaticTheme(key: String) {
        when (key) {
            in Appearance.lightKeys -> { systemLight = key; store.put(Appearance.LIGHT,key) }
            in Appearance.darkKeys -> { systemDark = key; store.put(Appearance.DARK,key) }
        }
    }

    private fun readAppearance() {
        appearance = store.string("theme").takeIf { it in Appearance.fixed } ?: "system"
        systemLight = Appearance.light(store.string(Appearance.LIGHT))
        systemDark = Appearance.dark(store.string(Appearance.DARK))
        textScale = TextSizes.scale(store.string("scale"))
    }
    var textScale by mutableFloatStateOf(1f)
    var tilt by mutableStateOf(true)
    var layoutMode by mutableStateOf(LayoutMode.Auto)
    var reduced by mutableStateOf(false)
    var optics by mutableStateOf("auto")
    var zoom by mutableStateOf("中")
    internal var outgoingShare by mutableStateOf<cn.liuguang.cinema.platform.ShareDraft?>(null)
    internal fun shareFilm(state: DetailState) {
        val episode=state.film.lines.getOrNull(state.line)?.episodes?.getOrNull(state.index)
        val service=cn.liuguang.cinema.player.PlaybackService.instance.value
        val playing=service?.current
        val position=when {
            episode==null || store.flag("private") -> 0L
            playing!=null && playing.film.identity==state.film.identity && playing.line==state.line &&
                playing.index==state.index -> service.handoffPosition()
            else -> resumeFor(state,episode.name).takeUnless { it.finished }?.position ?: 0L
        }
        outgoingShare=cn.liuguang.cinema.platform.ShareDraft(state.film,state.line,state.index,position)
    }
    internal fun sharePlayback(item: Playback) {
        val service = cn.liuguang.cinema.player.PlaybackService.instance.value
        val position = service?.takeIf { it.current === item }?.handoffPosition() ?: 0L
        outgoingShare = cn.liuguang.cinema.platform.ShareDraft(item.film,item.line,item.index,position)
    }

    var pendingShare by mutableStateOf("")
    internal var viewingShare by mutableStateOf<ShareRequest?>(null)
    internal var shareInput: String?
        get() = viewingShare?.address
        set(value) {
            viewingShare = value?.let { ShareRequest(it) }
            if (value == null) shareNeedsLogin = false
        }
    internal var shareNeedsLogin by mutableStateOf(false)
    internal var pendingDrive by mutableStateOf<Provider?>(null)
    internal var toolProvider by mutableStateOf<Provider?>(null)
    internal var returnShare: ShareRequest? = null
    internal var driveLookup by mutableStateOf<Pair<String,String>?>(null)
    var promptStream by mutableStateOf(false)
    var promptTvPush by mutableStateOf(false)
    internal var wallpaper by mutableStateOf<Film?>(null)
    private var listing: Job? = null
    private var homeVerification: HomeVerification? = null
    private class InterruptedPage(val site: Site, val revision: Long, val failed: PageState)
    private var interruptedPage by mutableStateOf<InterruptedPage?>(null)
    private val connectivity by lazy { app.getSystemService(ConnectivityManager::class.java) }
    private var searching: SearchBatch? = null
    // Only an actively submitted batch may carry its original account
    // revision to an additional page. Automatic searches start as guests.
    private var submission: SearchSubmission? = null
    private var boundHome: Long? = null
    // One result set for this screen, including already paged films. Filtered views
    // share the same Film objects and never populate the memo in private mode.
    private var aggregate: SearchState? = null
    private var loadingDetail: Job? = null
    private var alternatives: Job? = null
    private var importing: Job? = null
    private var resolving: Job? = null
    private var playbackAttemptId = 0L
    var preparingPlayback by mutableStateOf(false)
        private set
    var playbackIssue by mutableStateOf("")
        private set
    private val detailTrail = ArrayDeque<DetailState>()
    private val folders = mutableStateListOf<DirectoryFolder>()
    internal val folder get() = folders.lastOrNull()
    internal fun canPreviewPop() = !picker && stack.size > 1 && screen != Screen.Player &&
        (screen != Screen.Detail || detailTrail.isEmpty()) && (screen != Screen.Folder || folders.size <= 1)
    private var autoUpdateChecked = false

    init {
        viewModelScope.launch {
            store.siteAccountRevision.collect { revision ->
                if (homeVerification?.current(selected,page,revision) == false) homeVerification = null
                if (boundHome?.let { it != revision } == true) {
                    boundHome = null
                    listing?.cancel()
                    interruptedPage = null
                    shelves.clear()
                    page = PageState(problem="账号或授权已变化，请重新选择站点")
                }
                if (submission?.let { it.bound && it.revision != revision } == true) {
                    searching?.cancel()
                    submission = null
                    aggregate = null
                    search = SearchState(query,problem="账号或授权已变化，请重新搜索")
                }
                val active = cn.liuguang.cinema.player.PlaybackService.instance.value?.current ?: playback
                if (active?.siteMedia?.usable(catalog) == false) {
                    endVideo()
                    alert("站点账号授权已变化，请重新选择片源")
                } else if (active?.biliAccess?.usable(store) == false) {
                    endVideo()
                    alert("账号或隐私模式已变化，请重新打开哔哩哔哩视频")
                }
            }
        }
        cn.liuguang.cinema.player.MagnetStream.clearStale(app)
        viewModelScope.launch(Dispatchers.IO) { UpdateTransfer.prune(app.cacheDir,BuildConfig.VERSION_CODE) }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    catalog.load()
                    listOf("theme", Appearance.LIGHT, Appearance.DARK, "scale", "motion", "optics", "size", "history", "favorites", "progress", "active", "link.enabled",
                        "link.peer", "folders", "searches", "live", "shows", "private").forEach { store.string(it) }
                    // The first TV page queries progress for many posters. Reuse one read-only
                    // view of each loaded collection rather than decoding it for every card.
                    store.progressIndex()
                    store.savedFilms("history").films
                    store.savedFilms("favorites")
                }
                readAppearance()
                reduced = store.flag("motion")
                optics = store.string("optics", "auto")
                tilt = store.flag("tilt",true)
                layoutMode = LayoutMode.read(store.string("layoutMode"))
                zoom = store.string("size", "中")
                val initial = catalog.find(store.string("active")) ?: catalog.sites().firstOrNull()
                launch(Dispatchers.IO) { runCatching { catalog.warmActive(initial) } }
                if (initial != null) select(initial)
                restoreSearchScope()
            } catch (ex: Exception) { message = ex.forUser() }
            finally { ready = true }
            launch {
                if (!autoUpdateChecked) {
                    autoUpdateChecked = true
                    val network = connectivity
                    val online = network?.activeNetwork != null
                    updates.autoCheck(
                        enabled = store.flag(AUTO_UPDATE_KEY, true),
                        privateMode = store.flag("private"),
                        online = online,
                        neverCheck = store.flag(NEVER_CHECK_UPDATE_KEY)
                    )
                }
            }
            launch {
                updates.state.collect { state ->
                    val offer = state.offer
                    if (state.stage == UpdateStage.Offer && offer != null) {
                        val skipped = store.string(SKIPPED_UPDATE_KEY).toIntOrNull() ?: 0
                        val neverCheck = store.flag(NEVER_CHECK_UPDATE_KEY)
                        if (shouldPromptUpdate(offer, BuildConfig.VERSION_CODE, skipped, neverCheck, state.manual) &&
                            (state.manual || dismissedUpdateTag != offer.tag)) {
                            updateDialogOffer = offer
                        }
                    } else if (state.stage == UpdateStage.Download || state.stage == UpdateStage.Current) {
                        updateDialogOffer = null
                    }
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
                    readAppearance()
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

    internal var updateDialogOffer by mutableStateOf<UpdateOffer?>(null)
    private var dismissedUpdateTag: String = ""

    internal fun dismissUpdateDialog() {
        updateDialogOffer?.let { dismissedUpdateTag = it.tag }
        updateDialogOffer = null
    }

    internal fun skipUpdateVersion(offer: UpdateOffer) {
        store.put(SKIPPED_UPDATE_KEY, offer.version.code.toString())
        dismissedUpdateTag = offer.tag
        updateDialogOffer = null
        alert("已跳过 ${offer.version.name}，后续新版本将继续提示")
    }

    internal fun neverCheckUpdates() {
        store.put(NEVER_CHECK_UPDATE_KEY, true)
        store.put(AUTO_UPDATE_KEY, false)
        updateDialogOffer?.let { dismissedUpdateTag = it.tag }
        updateDialogOffer = null
        alert("已关闭自动检查更新，可随时在关于页重新开启")
    }

    internal fun startUpdateFromDialog(direct: Boolean = false) {
        val offer = updateDialogOffer
        dismissUpdateDialog()
        if (offer != null) {
            updates.download(direct)
            go(Screen.About)
        }
    }

    internal var settingsTarget by mutableStateOf<Pair<Screen,String>?>(null)
    internal fun openSetting(target: Screen, topic: String?) {
        go(target)
        settingsTarget = topic?.let { target to it }
    }

    fun go(target: Screen) {
        if (target == screen) return
        biliVerification = null
        biliPrompt = null
        settingsTarget = null
        toolProvider = null
        resolving?.cancel()
        if (target in Screen.primary) {
            folders.clear()
            if (Screen.Search in stack) leaveSearch()
            leaveDetails()
            if (stack.size > 1) stack.removeRange(1,stack.size)
            stack[0] = target
        } else {
            if (target==Screen.Player) {
                stack.removeAll { it==Screen.Player }
                playingVisible=true
            }
            stack.add(target)
        }
    }
    fun back(): Boolean {
        if (biliVerification != null) { biliVerification = null; return true }
        if (biliPrompt != null) { biliPrompt = null; return true }
        resolving?.cancel()
        if (wallpaper != null) { wallpaper = null; return true }
        if (picker) { picker = false; return true }
        if (screen == Screen.Detail) {
            loadingDetail?.cancel(); alternatives?.cancel()
            if (detailTrail.isNotEmpty()) { detail = detailTrail.removeLast(); return true }
            detail = null
        }
        if (screen == Screen.Folder && folders.isNotEmpty()) {
            val drive = folders.removeAt(folders.lastIndex).returnDrive
            if (folders.isNotEmpty()) return true
            if (drive != null && selected === drive && catalog.find(drive.hash) === drive &&
                stack.getOrNull(stack.lastIndex-1) == Screen.Home) load()
        }
        if (screen == Screen.Search) leaveSearch()
        toolProvider = null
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
        readAppearance()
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
        val manual = if (update && target != null) pending else pending.filterNot { catalog.canAutoEnable(it.first) }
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

    internal fun driveSettings(drive: Site): Site? {
        if (drive.protocol != DirectoryProtocol.RemoteDrive) return null
        if (selected?.hash != drive.hash) return null
        val current = catalog.find(drive.hash)?.takeIf { it.hash == drive.hash } ?: return null
        val repo = catalog.repositoryFor(current)?.takeUnless { it.fromPeer } ?: return null
        val sites = repo.sites.map { site -> catalog.find(site.hash)?.takeIf { it.hash == site.hash } ?: site }
        return current.driveSettings(sites)?.let { found ->
            catalog.find(found.hash)?.takeIf { it.hash == found.hash }
        }
    }

    internal fun openDriveSettings(drive: Site, target: Site) {
        if (screen != Screen.Home) return
        val current = driveSettings(drive) ?: return
        if (current.hash != target.hash) return
        folders.clear()
        val activeDrive = catalog.find(drive.hash)?.takeIf { it.hash == drive.hash } ?: drive
        folders.add(DirectoryFolder(current,Film(current.hash,"",current.name),0,returnDrive=activeDrive))
        go(Screen.Folder)
    }

    internal fun chooseSite(site: Site, explicit: Boolean = false) {
        if (catalog.find(site.hash) !== site) return
        picker = false
        when (site.hostTool()) {
            SiteTool.Push -> { promptTvPush = true; return }
            SiteTool.Cloud, SiteTool.Server -> {
                val provider = site.protocol.provider
                go(if (provider?.server == true) Screen.Server else Screen.Cloud)
                toolProvider = provider
                return
            }
            SiteTool.Files -> { go(Screen.Local); return }
            SiteTool.None -> Unit
        }
        val pending = site.requiresDirectory && !catalog.authorized(site)
        if (pending && !catalog.canAutoEnable(site)) {
            prepareDirectories(target=site)
            return
        }
        // The listing job already awaits local setup in Catalog.query. Select
        // immediately so a slow activation cannot later undo a second tap.
        if (pending && site === selected) load() else selectSite(site,
            explicit && site.script && !pending && !store.flag("private") && store.string(SiteAccounts.KEY).isNotEmpty())
        if (screen == Screen.Sources) go(Screen.Home)
    }

    fun importSource(origin: String, text: String? = null, name: String = "") =
        importSelection { catalog.import(origin,text,name) }

    fun importLocalFile(uri: android.net.Uri, onAddressList: (String) -> Unit = {}) {
        importing?.cancel()
        importing = work {
            busy = true
            try {
                val resolver = getApplication<Application>().contentResolver
                val displayName = runCatching {
                    resolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) c.getString(0) else null
                    }
                }.getOrNull().orEmpty()
                val isZip = withContext(Dispatchers.IO) {
                    if (displayName.endsWith(".zip", true)) return@withContext true
                    resolver.openInputStream(uri)?.use { stream ->
                        val magic = ByteArray(4)
                        val read = stream.read(magic)
                        read == 4 && magic[0] == 0x50.toByte() && magic[1] == 0x4b.toByte() &&
                            magic[2] == 0x03.toByte() && magic[3] == 0x04.toByte()
                    } == true
                }
                if (isZip) {
                    val added = catalog.importLocalZip(uri, displayName)
                    finishImportSelection(added)
                    return@work
                }
                val raw = withContext(Dispatchers.IO) {
                    resolver.openInputStream(uri)?.use { RepositoryTransport.content(it.bounded(RepositoryInput.LIMIT)) }
                        ?: throw UserProblem("无法读取配置文件")
                }
                val links = RepositoryInput.addresses(raw)
                if (links.isNotEmpty()) {
                    onAddressList(if (links.size > RepositoryInput.ADDRESS_LIMIT) raw else links.joinToString("\n"))
                    alert("已填入文件中的链接，请核对后点导入")
                } else {
                    val added = catalog.import("file:" + raw.sha256(), raw, displayName.substringBeforeLast('.').ifBlank { "本地仓库" })
                    finishImportSelection(added)
                }
            } finally { if (currentCoroutineContext().isActive) busy = false }
        }
    }

    fun importLocalFolder(uri: android.net.Uri) =
        importSelection { catalog.importLocalTree(uri) }

    fun importAddresses(addresses: List<String>) = importSelection { catalog.importAddresses(addresses) }

    private suspend fun finishImportSelection(added: ImportResult) {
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
    }

    private fun importSelection(read: suspend () -> ImportResult) {
        importing?.cancel()
        importing = work {
            busy = true
            try {
                finishImportSelection(read())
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
    internal fun currentRepoSiteHashes(): Set<String> {
        val activeRepo = selected?.source ?: catalog.entries.value.firstOrNull()?.origin ?: return emptySet()
        return catalog.sites().asSequence()
            .filter { it.source == activeRepo && it.offersSearch && (catalog.authorized(it) || catalog.canAutoEnable(it)) }
            .mapTo(linkedSetOf()) { it.hash }
    }

    private fun restoreSearchScope() {
        if (store.flag("private")) return
        val allowed = catalog.sites().asSequence()
            .filter { it.offersSearch && (catalog.authorized(it) || catalog.canAutoEnable(it)) }
            .mapTo(hashSetOf()) { it.hash }
        val savedScope = store.string("search.scope")
        val savedSubset = store.array("search.subset").strings().filterTo(linkedSetOf()) { it in allowed }
        when {
            savedScope == CUSTOM_SCOPE && savedSubset.size > 1 && savedSubset.size < allowed.size -> {
                searchScope = CUSTOM_SCOPE
                searchSubset = savedSubset
            }
            savedScope == CUSTOM_SCOPE && savedSubset.size == 1 -> {
                searchScope = savedSubset.first()
                searchSubset = emptySet()
            }
            savedScope.isNotEmpty() && savedScope in allowed -> {
                searchScope = savedScope
                searchSubset = emptySet()
            }
            searchScope == CUSTOM_SCOPE -> {
                val kept = searchSubset.filterTo(linkedSetOf()) { it in allowed }
                if (kept.size > 1 && kept.size < allowed.size) searchSubset = kept
                else { searchScope = kept.singleOrNull().orEmpty(); searchSubset = emptySet() }
            }
            searchScope.isNotEmpty() && searchScope !in allowed -> searchScope = ""
        }
    }

    private fun afterCatalogChange(preferred: Site? = null) {
        shelves.clear()
        val next = preferred ?: catalog.find(store.string("active")) ?: catalog.sites().firstOrNull()
        searching?.cancel()
        aggregate = null
        search = SearchState()
        restoreSearchScope()
        val changingRepository = next?.source != selected?.source
        if (next !== selected) {
            leaveDetails()
            stack.removeAll { it == Screen.Detail }
            select(next)
        }
        if (!changingRepository && screen == Screen.Search && query.isNotBlank()) searchFor()
    }
    fun select(site: Site?) = selectSite(site,false)
    private fun selectSite(site: Site?, explicit: Boolean) {
        if (site != null && site.hostTool() != SiteTool.None) { chooseSite(site); return }
        picker = false
        if (site === selected && page.problem.isEmpty() && !explicit) return
        if (site != null && !store.flag("private")) {
            val latest = (listOf(site.hash) + store.array("recentSites").strings()).distinct().filter { catalog.find(it) != null }.take(8)
            store.put("recentSites",JSONArray(latest))
        }
        val repositoryChanged = selected?.source != site?.source
        if (repositoryChanged) {
            searching?.cancel()
            aggregate = null
            search = SearchState()
            searchScope = ""
            searchSubset = emptySet()
        }
        listing?.cancel()
        prefetchJob?.cancel()
        interruptedPage = null
        boundHome = null
        homeVerification = null
        selected = site
        store.put("active", site?.hash.orEmpty())
        page = PageState()
        if (site != null) loadPage("", emptyMap(), more = false, automatic = false,
            visit=if (explicit) ScriptVisit(site,store.siteAccountRevision.value,"home") else null)
        if (repositoryChanged && screen == Screen.Search && query.isNotBlank()) searchFor()
    }
    // Remember completed shelves while the remote moves up and down. A refresh, site
    // or repository generation change makes the previous directory ineligible.
    private var shelfGeneration = -1L
    private var shelfSite = ""
    private val shelves = LinkedHashMap<String,PageState>(16,.75f,true)
    private var prefetchJob: Job? = null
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
        if (saved == null) loadPage(category, emptyMap(), more = false, automatic = false, refresh = false)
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
        loadPage(category, filters, more, automatic = false, refresh = !more)

    internal fun canVerifyHome(site: Site?, failed: PageState) =
        homeVerification?.current(site,failed,store.siteAccountRevision.value) == true

    internal fun verifyHome(site: Site?, failed: PageState) {
        val challenge = homeVerification ?: return
        fun current() = screen == Screen.Home && homeVerification === challenge && selected === site &&
            page === failed && canVerifyHome(site,failed) && site != null && catalog.find(site.hash) === site
        startBiliVerification(challenge.query,valid=::current) {
            if (current()) loadPage(failed.category,failed.filters,failed.more,automatic=false,
                refresh=!failed.more,visit=challenge.visit)
        }
    }

    private fun loadPage(category: String, filters: Map<String, String>, more: Boolean, automatic: Boolean,
                         refresh: Boolean = false, visit: ScriptVisit? = null) {
        val site = selected ?: return
        val revision = catalog.generation.value
        val accessAtStart = store.siteAccountRevision.value
        val old = page
        if (!more && category == old.category && filters == old.filters) shelves.clear()
        if (more && (old.loading || !old.more)) return
        homeVerification = null
        listing?.cancel()
        prefetchJob?.cancel()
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
                var opening = visit
                suspend fun readHome(reload: Boolean): CatalogPage {
                    val request = CatalogRequest("home")
                    val selectedVisit = opening
                    opening = null
                    return if (selectedVisit == null || automatic || !needHome) catalog.query(site,request,reload=reload)
                    else catalog.submittedQuery(site,request,selectedVisit,reload) { boundHome = selectedVisit.revision }
                }
                val preferDouban = needHome && !site.ownRecommendations && !store.flag("private") && RecommendationSettings.preferDouban(store)
                val preferredHome = if (needHome && preferDouban) coroutineScope {
                    val homeTask = async { site.enterHome(refresh,::readHome) }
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
                    if (needHome) site.enterHome(refresh,::readHome) else old.home
                }
                val (actual,result) = if (needHome && filters.isEmpty()) {
                    site.openingShelf(preferredHome) { request -> catalog.query(site,request,reload = refresh) }
                } else {
                    val id = if (needHome && preferredHome.films.isEmpty()) preferredHome.categories.firstOrNull()?.id.orEmpty() else category
                    OpeningShelf(id,if (id.isBlank() && !more) preferredHome else
                        catalog.query(site,CatalogRequest("category",id,number,filters),reload=refresh))
                }
                ensureActive()
                if (selected !== site || catalog.find(site.hash) !== site) return@launch
                val films = (if (more) old.current.films + result.films else result.films).distinctBy { it.identity }
                val retained = shelves.takeIf {
                    !needHome && preferredHome === old.home && shelfSite == site.hash &&
                        shelfGeneration == revision && catalog.generation.value == revision
                }
                val home = preferredHome.mergeShelfFilters(actual,result,retained)
                page = PageState(result.copy(films = films, page = number), home,
                    actual, filters, recovered = recovering,
                    more = result.pages > number && result.films.isNotEmpty() && (!more || films.size > old.current.films.size))
                if (needHome && !store.flag("private") && !site.fromPeer && !site.settingsDirectory &&
                    catalog.authorized(site) && home.categories.isNotEmpty()) {
                    val upcoming = home.categories.map { it.id }.filter { it.isNotBlank() && it != actual }.take(2)
                    if (upcoming.isNotEmpty()) {
                        prefetchJob?.cancel()
                        prefetchJob = viewModelScope.launch(Dispatchers.IO) {
                            delay(280)
                            for (catId in upcoming) {
                                ensureActive()
                                if (selected !== site || catalog.generation.value != revision) break
                                runCatching {
                                    withTimeoutOrNull(8_000L) {
                                        catalog.query(site, CatalogRequest("category", catId, 1, emptyMap()), reload = false)
                                    }
                                }
                            }
                        }
                    }
                }
                if (!more && !automatic && (result.extensionNotice || needHome && preferredHome.extensionNotice) &&
                    screen == Screen.Home && !picker && message.isEmpty() && DirectoryForeground.available() &&
                    catalog.generation.value == revision && catalog.authorized(site) && !store.flag("private"))
                    message = "此扩展有使用提示，请查看来源说明。"
            } catch (ex: CancellationException) { throw ex }
            catch (ex: SiteCatalogInteractionException) {
                if (!isActive || selected !== site || catalog.find(site.hash) !== site) return@launch
                page = page.copy(loading = false,problem = "本站需要设置或授权，请在弹窗中继续")
                openSpiderAction(site,site.name,ex.payload,initialResponse = true)
            }
            catch (ex: Exception) {
                if (!isActive || selected !== site) return@launch
                val offline = !more && !automatic && site.directApi.isNotEmpty() && connectionFailure(ex) &&
                    connectivity?.disconnected() == true && catalog.generation.value == revision
                ensureActive()
                if (selected !== site) return@launch
                page = page.copy(loading = false, problem = if (offline) "网络已断开，恢复连接后自动重试" else ex.forUser())
                homeVerification = HomeVerification.pending(site,page,ex,accessAtStart,
                    visit?.takeIf { it.revision == boundHome })
                if (offline) interruptedPage = InterruptedPage(site, revision, page)
            }
        }
    }
    fun privacy(enabled:Boolean) {
        if (enabled == store.flag("private")) return
        clearSearch()
        searchScope = ""
        predictionCache.clear()
        searchSubset = emptySet()
        catalog.clearLookupCache()
        store.put("private",enabled)
        if (enabled) catalog.stopRelaying()
    }
    private fun leaveSearch() {
        aggregate = null
        if (store.flag("private")) {
            clearSearch()
            searchScope = ""
        } else {
            searching?.cancel()
            submission?.retire()
            search = search.copy(loading=false,next=if (submission?.bound == true) emptyMap() else search.next,
                problem=if (search.problem == BiliDirectory.verification) "本次搜索已结束，请重新提交关键词" else search.problem)
        }
    }
    fun clearSearch() {
        searching?.cancel()
        submission = null
        aggregate = null
        query = ""
        search = SearchState()
    }
    fun searchFor(keyword: String = query, scope: String = searchScope, append: Boolean = false, submitted: Boolean = false) {
        if (keyword.isBlank() || append && (search.loading || search.next.isEmpty() || search.keyword != keyword ||
                keyword != query.trim() || scope != searchScope)) return
        if (screen != Screen.Search) go(Screen.Search)
        searching?.cancel()
        val term = keyword.trim().take(128)
        val previousSubmit = submission
        val revisionAtSubmit = store.siteAccountRevision.value
        val continuing = previousSubmit?.takeIf { it.matches(term,scope,searchSubset,revisionAtSubmit) }
        val submittedSearch = when {
            store.flag("private") -> null
            append -> continuing
            submitted -> SearchSubmission(term,scope,searchSubset,revisionAtSubmit)
            else -> null
        }
        if (previousSubmit?.revision != submittedSearch?.revision || previousSubmit?.bound == true && continuing == null)
            aggregate = null
        submission = submittedSearch
        if (append && previousSubmit?.bound == true && submittedSearch == null) {
            search = SearchState(term,problem="站点或账号授权已变化，请重新搜索")
            return
        }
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
        if (!append && scope != CUSTOM_SCOPE) aggregate?.filterToSite(scope)?.let {
            search = it
            return
        }
        val next = if (append) search.next else emptyMap()
        val candidates = catalog.sites().filter { matchesScope(it.hash,scope,searchSubset) }
        val ranked = searchOrder(candidates.filter { catalog.authorized(it) || catalog.canAutoEnable(it) },
            selected,store.array("pinnedSites").strings(),next,exclude=null,currentRepo=selected?.source.orEmpty())
        val available = ranked.take(96)
        val previous = search.takeIf { append }
        val old = previous?.results.orEmpty()
        val pages = ranked.drop(available.size).associate { it.hash to (next[it.hash] ?: 1) }.toMutableMap()
        val initial = SearchState(term,true,old,revision=revision,started=previous?.started ?: now,
            sites=previous?.sites.orEmpty())
        val batch = SearchBatch(viewModelScope,initial,available,pages,SearchSettings.read(store),
            query = { site,number,reload ->
                val request = CatalogRequest("search",term,number)
                if (submittedSearch != null && site.script)
                    catalog.submittedQuery(site,request,ScriptSearch(site,submittedSearch.revision,term,number),reload) {
                        submittedSearch.bound = true
                    }
                else catalog.query(site,request,reload=reload)
            },
            secondary = { site,alternate,number,reload ->
                currentCoroutineContext().ensureActive()
                if (catalog.generation.value!=revision || catalog.find(site.hash)!==site ||
                    !catalog.authorized(site) || !matchesScope(site.hash,searchScope,searchSubset))
                    throw CancellationException()
                catalog.query(site,CatalogRequest("search",alternate,number),reload=reload)
            },
            publish = publish@{ value ->
                if (revision != catalog.generation.value && ranked.any { catalog.find(it.hash) !== it }) {
                    searching?.cancel()
                    aggregate = null
                    search = SearchState(term,problem = "片源已更新，请重新搜索")
                    return@publish
                }
                if (value.loading) {
                    search = value
                    return@publish
                }
                val result = value.copy(revision = catalog.generation.value,
                    results = value.results.filter { film -> catalog.find(film.site)?.let(catalog::authorized) == true })
                search = result
                aggregate = when {
                    result.errors > 0 || available.isEmpty() -> null
                    scope.isEmpty() -> result
                    append && scope != CUSTOM_SCOPE -> aggregate?.plusSitePage(scope,result)
                    else -> null
                }
            })
        startSearchBatch(batch,refresh,next)
    }

    internal fun startSearchBatch(batch: SearchBatch, refresh: Boolean, next: Map<String,Int>) {
        if (screen != Screen.Search) {
            batch.cancel()
            return
        }
        searching?.cancel()
        searching = batch
        batch.start(refresh,next)
    }

    internal fun verifySearchSite(state: SearchState, hash: String? = null) {
        val pending = SearchVerification.pending(state,hash) ?: return
        val batch = searching
        if (batch == null || !batch.active) {
            if (search === state) search = state.copy(problem="本次搜索已结束，请重新提交关键词")
            return
        }
        val scope = searchScope
        val subset = searchSubset.toSet()
        fun current() = screen == Screen.Search && searching === batch && batch.active && pending.current(search,query) &&
            scope == searchScope && subset == searchSubset && matchesScope(pending.site,scope,subset) &&
            submission?.matches(search.keyword,scope,subset,store.siteAccountRevision.value) != false
        startBiliVerification(pending.query,valid=::current) {
            if (current()) retrySearchSite(pending.site)
        }
    }

    internal fun retrySearchSite(hash: String) {
        val old = search
        if (screen != Screen.Search || old.keyword != query.trim() || old.sites[hash]?.failed != true ||
            !matchesScope(hash,searchScope,searchSubset)) return
        if (searching?.active != true || submission?.matches(old.keyword,searchScope,searchSubset,store.siteAccountRevision.value) == false) {
            search = old.copy(problem="搜索条件或授权已变化，请重新搜索")
            return
        }
        val site = catalog.find(hash)
        if (site == null || old.revision != catalog.generation.value ||
            !catalog.authorized(site) && !catalog.canAutoEnable(site)) {
            search = old.copy(problem="片源已更新，请重新搜索")
            return
        }
        if (searching?.retry(site) == true) aggregate = null
    }

    internal fun editSearch(value: String) {
        if (value == query) return
        if (value.isEmpty()) { clearSearch(); return }
        submission?.retire()
        searching?.cancel()
        if (search.loading) search = search.copy(loading=false)
        query = value.take(128).dropLastWhile { it.isHighSurrogate() }
    }
    internal fun selectSearchSites(hashes: Set<String>,submit: Boolean = true,keepSubset: Boolean = false) {
        val allowed = catalog.sites().filter { it.offersSearch &&
            (catalog.authorized(it) || catalog.canAutoEnable(it)) }.mapTo(linkedSetOf()) { it.hash }
        val selected = hashes.intersect(allowed)
        if (selected.isEmpty()) return
        val target = when {
            keepSubset -> CUSTOM_SCOPE
            selected.size == allowed.size -> ""
            selected.size == 1 -> selected.first()
            else -> CUSTOM_SCOPE
        }
        if (target == searchScope && (target != CUSTOM_SCOPE || selected == searchSubset)) return
        predictionCache.clear()
        searchSubset = if (target == CUSTOM_SCOPE) selected else emptySet()
        if (!store.flag("private")) {
            store.put("search.scope",target.ifEmpty { null })
            store.put("search.subset",if (target == CUSTOM_SCOPE) JSONArray(selected.toList()) else null)
        }
        if (!submit || query.isBlank()) searchScope = target else searchFor(scope=target,submitted=true)
    }

    fun open(film: Film, swap: Boolean = false, playNow: Boolean = false) {
        resolving?.cancel()
        playbackIssue = ""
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
        // Wallpaper actions can mean "apply" or "download". Only a separate
        // confirmation in the preview can replace the user's local backdrop.
        if (site?.wallpaperDirectory == true && RoomWallpaper.candidates(film).isNotEmpty()) {
            wallpaper = film
            return
        }
        if (film.isCatalogAction || site?.requiresDirectory == true &&
            cn.liuguang.cinema.ui.SpiderActionParser.isPresentation(film.id)) {
            when {
                site == null -> message = "片源已更新，请重新打开目录"
                site.fromPeer -> message = "请在来源设备完成站点交互"
                site.requiresDirectory || site.type == 4 ->
                    openSpiderAction(site,film.name,film.catalogAction?.payload ?: film.id)
                else -> message = "此站点没有可用的操作接口"
            }
            return
        }
        if (site != null && film.isCatalogFolder) {
            // Browsing a search hit must not change the home site, its selected
            // shelf or the search session underneath this directory.
            if (screen != Screen.Folder) folders.clear()
            val ancestor = folders.indexOfFirst { it.site.hash == site.hash && it.id == film.id }
            if (ancestor >= 0) {
                if (ancestor < folders.lastIndex) folders.removeRange(ancestor+1,folders.size)
                return
            }
            directoryPathProblem(film.id.length, folders.size)?.let {
                message = it
                return
            }
            val filters = when {
                screen == Screen.Folder && folder?.site === site -> folder?.filters.orEmpty()
                screen == Screen.Home && selected === site && page.current.films.any { it.identity == film.identity } ->
                    page.filters
                else -> emptyMap()
            }
            folders.add(DirectoryFolder(site,film.copy(lines=emptyList()),folders.size,filters.toMap()))
            go(Screen.Folder)
            return
        }
        val previous = detail
        val fromSearch = screen == Screen.Search && search.revision == catalog.generation.value &&
            search.results.any { it.identity == film.identity }
        val peers = when {
            swap && previous != null -> alternateChoices(previous,film)
            screen == Screen.Detail && previous?.film?.identity == film.identity -> previous.alternatives
            fromSearch -> film.switchCandidates((aggregate ?: search).results)
            else -> emptyList()
        }.filter { choice -> catalog.find(choice.site)?.let { it.changeable && catalog.authorized(it) } == true }
        if (screen == Screen.Detail && !swap && previous != null && previous.film.identity != film.identity)
            detailTrail.addLast(previous)
        if (screen != Screen.Detail) go(Screen.Detail)
        loadingDetail?.cancel()
        alternatives?.cancel()
        val opensForm = site != null && (site.settingsDirectory || site.nativeForm(film))
        val readyFromSearch = !opensForm && site != null && (fromSearch || swap) && freshEpisodeList(site,film)
        detail = DetailState(film, loading = !readyFromSearch && (site != null || film.site == "bili"),alternatives = peers)
        loadingDetail = viewModelScope.launch {
            try {
                val base = when {
                    film.site == "bili" -> BiliClient.detail(store,film)
                    site == null || readyFromSearch -> film
                    opensForm -> withContext(DirectoryGesture.card()) {
                        catalog.detail(site,film)
                    }
                    else -> catalog.detail(site,film)
                }
                ensureActive()
                val full = CoverArt.withPosterBackup(base.copy(picture = base.picture.ifEmpty { film.picture }, wide = base.wide.ifEmpty { film.wide },
                    score = base.score.ifEmpty { film.score },
                    remark = base.remark.ifEmpty { film.remark }, year = base.year.ifBlank { film.year },
                    area = base.area.ifBlank { film.area }, description = base.description.ifBlank { film.description }),
                    previous?.film?.takeIf { swap })
                val resume = store.resume(full)
                val prior = previous?.takeIf { swap && it.film.sameWorkAs(full) }
                val priorLine = prior?.film?.lines?.getOrNull(prior.line)
                val priorEpisode = priorLine?.episodes?.getOrNull(prior.index)
                val wanted = priorEpisode?.name ?: resume.episode
                val choice = matchEpisode(full,priorLine?.name ?: resume.line,wanted)
                val line = choice?.first ?: full.lines.indexOfFirst { it.name == resume.line }.coerceAtLeast(0)
                val index = choice?.second ?: if (full.lines.isEmpty()) 0 else withContext(Dispatchers.Default) {
                    store.episodeOrders.get(full,line).indices.firstOrNull() ?: 0
                }
                val handoff = if (choice != null && priorEpisode != null)
                    resumeFor(prior,priorEpisode.name).takeIf { !it.finished && it.position > 0 }
                        ?.copy(line = full.lines[line].name, episode = full.lines[line].episodes[index].name) else null
                if (wanted.isNotEmpty() && choice == null && full.lines.isNotEmpty()) message = "未找到唯一的同名分集，请重新选择"
                detail = DetailState(full, line, index, error = if (site == null && full.lines.isEmpty()) "该来源已移除或需要重新打开" else "",
                    handoff = handoff, alternatives = if (fromSearch) full.switchCandidates(peers) else peers)
                val metadataOrPiandan = site != null && !site.fromPeer &&
                    (full.lines.isEmpty() || site.curated || site.recommendationShelf || site.ownRecommendations)
                val autoAggregate = metadataOrPiandan && (!fromSearch && !swap || full.lines.isEmpty() && peers.isEmpty())
                if (site != null && !opensForm && !store.flag("private") && full.name.isNotBlank() &&
                    (autoAggregate || !fromSearch && !swap && site.changeable))
                    findSources(automatic = true)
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
                if (playNow && full.lines.any { it.episodes.isNotEmpty() } && (wanted.isEmpty() || choice != null) &&
                    screen == Screen.Detail) play(currentPlayback())
            } catch (ex: CancellationException) {
                // A dialog dismissal can cancel only the directory call. Don't
                // leave a spinner, or pop a different page after a newer request.
                if (isActive && opensForm && screen == Screen.Detail &&
                    detail?.film?.identity == film.identity && detail?.loading == true) back()
                throw ex
            }
            catch (ex: SiteCatalogInteractionException) {
                if (isActive && screen == Screen.Detail && detail?.film?.identity == film.identity &&
                    site != null && catalog.find(site.hash) === site && catalog.authorized(site)) {
                    val pending = DetailState(film,error = "本站需要设置或授权，请在弹窗中继续",alternatives = peers)
                    detail = pending
                    // Only retry this read after explicit in-app login. Do not replay
                    // tool actions, another title or a replaced source.
                    val retry: (() -> Unit)? = if (opensForm) null else ({
                        if (screen == Screen.Detail && detail === pending && catalog.find(site.hash) === site &&
                            catalog.authorized(site)) open(film,swap,playNow)
                    })
                    spiderAction = cn.liuguang.cinema.ui.SpiderActionRequest(site,film.name,ex.payload,
                        initialResponse = true,onAuthorized = retry)
                }
            }
            catch (ex: Exception) { if (isActive) detail = DetailState(film, error = ex.forUser(),alternatives = peers) }
        }
    }
    internal fun saveEpisodeOrder(film: Film, line: Int, code: String?) {
        val orders = store.episodeOrders
        val active = cn.liuguang.cinema.player.PlaybackService.instance.value
        val state = detail?.takeIf { it.film.identity == film.identity &&
            it.film.lines.getOrNull(it.line) != null && it.handoff == null &&
            active?.current?.film?.identity != film.identity && store.resume(it.film).episode.isBlank() }
        val wasFirst = state != null && orders.get(state.film,state.line).indices.firstOrNull() == state.index
        orders.save(film,line,code)
        if (wasFirst) orders.get(state.film,state.line).indices.firstOrNull()?.let {
            detail = state.copy(index = it)
        }
        active?.refreshEpisodeOrder(film.identity)
    }

    fun chooseLine(line: Int) {
        val state = detail ?: return
        val selected = state.film.lines.getOrNull(state.line)?.episodes?.getOrNull(state.index)?.name
        val target = state.film.lines.getOrNull(line) ?: return
        val position = selected?.let { matchEpisode(state.film, target.name, it, onlyLine = line)?.second } ?: -1
        detail = state.copy(line = line, index = if (position >= 0) position else
            store.episodeOrders.get(state.film,line).indices.firstOrNull() ?: 0,
            handoff = if (position >= 0) state.handoff?.copy(line = target.name, episode = target.episodes[position].name) else null)
        if (position < 0) message = "这条线路没有同名分集，请重新选择"
    }
    private fun hintsKey(scope: String) = listOf(scope,if (scope==CUSTOM_SCOPE) searchSubset.sorted().joinToString(",") else "",
        store.flag(FilmDiscovery.SUGGEST),
        store.flag(FilmDiscovery.SITE_HINTS),store.biliRevision.value,store.driveRevision.value).joinToString("|")
    internal suspend fun instantPredictions(term: String, scope: String = searchScope, remote: List<String> = emptyList(),
                                    library: List<Film> = emptyList()): List<String> {
        if (term.isBlank() || store.flag("private")) { predictionCache.clear(); return emptyList() }
        val history = store.array("searches").strings()
        val local = sequenceOf(page.current.films,page.home.films,library,search.results).flatten()
            .filter { matchesScope(it.site,scope,searchSubset) }.map { it.name }.take(500).toList()
        val cached = predictionCache.names(catalog.generation.value,hintsKey(scope),term)
        val online=remote+cached
        return withContext(Dispatchers.Default) { rankPredictions(term,history,local,online) }
    }
    internal suspend fun streamPredictions(term: String, scope: String, library: List<Film> = emptyList(),
                                            update: (List<String>) -> Unit) {
        val common = store.flag(FilmDiscovery.SUGGEST)
        val sitesAllowed = store.flag(FilmDiscovery.SITE_HINTS)
        if (!FilmDiscovery.canSuggest(term) || store.flag("private") || !common && !sitesAllowed) return
        val revision = catalog.generation.value
        val key = hintsKey(scope)
        val subset = searchSubset
        fun current() = screen == Screen.Search && query.trim() == term && searchScope == scope &&
            searchSubset == subset && catalog.generation.value == revision && !store.flag("private") && key == hintsKey(scope)
        if (!current()) return
        if (predictionCache.fresh(revision,key,term)) {
            val choices=instantPredictions(term,scope,library=library)
            if (current()) update(choices)
            return
        }
        val pool = mutableListOf<String>()
        var received = false
        suspend fun publish(names: List<String>) {
            currentCoroutineContext().ensureActive()
            if (!current()) return
            received = true
            pool += names
            val receivedCount=pool.size
            val choices=instantPredictions(term,scope,pool.distinct(),library)
            if (current() && pool.size==receivedCount) update(choices)
        }
        supervisorScope {
            if (common) launch {
                try { withTimeoutOrNull(1600) { discovery.hints(term,::current) }?.let { publish(it.map { item -> item.title }) } }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { }
            }
            if (!sitesAllowed) return@supervisorScope
            val candidates = catalog.sites().filter { matchesScope(it.hash,scope,searchSubset) }
            val sites = searchOrder(candidates.filter { catalog.authorized(it) && predictionCache.healthy(it.hash) &&
                (it.directApi.isNotBlank() || it.xbpq || search.results.any { film -> film.site == it.hash } && search.revision == revision) },
                selected,store.array("pinnedSites").strings(),emptyMap()).take(2)
            for (site in sites) launch {
                try {
                    val page = withTimeoutOrNull(1800) { catalog.query(site,CatalogRequest("search",term)) }
                    if (page == null) predictionCache.failed(site.hash)
                    else if (catalog.find(site.hash) === site) publish(page.films.filter { it.vodTag.isBlank() }.map { it.name }.take(6))
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { predictionCache.failed(site.hash) }
            }
        }
        currentCoroutineContext().ensureActive()
        if (current() && received) predictionCache.put(revision,key,term,pool)
    }
    fun alternateChoices(previous: DetailState, target: Film) = (listOf(previous.film) + previous.alternatives)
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
        val cached = (aggregate ?: search).takeIf { it.revision == catalog.generation.value &&
            it.results.any { row -> row.identity == film.identity } }?.results.orEmpty()
        val candidates = film.switchCandidates(cached).filter { row ->
            catalog.find(row.site)?.let { it.changeable && catalog.authorized(it) } == true
        }
        if (!force && candidates.isNotEmpty()) {
            onFound(candidates)
            return
        }
        val originSite = catalog.find(film.site)
        val priority = (listOfNotNull(originSite.takeIf { film.lines.isNotEmpty() }) + candidates.mapNotNull { catalog.find(it.site) }).toSet()
        val playableCandidates = catalog.sites().filter {
            it.offersSearch && it.changeable && !it.curated && !it.recommendationShelf && !it.settingsDirectory &&
                (film.lines.isNotEmpty() || it.hash != film.site) &&
                (catalog.authorized(it) || catalog.canAutoEnable(it))
        }
        val activeRepo = originSite?.source?.takeIf { it.isNotBlank() } ?: selected?.source.orEmpty()
        val sites = searchOrder(playableCandidates, selected,
            store.array("pinnedSites").strings(), emptyMap(), originSite.takeIf { film.lines.isNotEmpty() }, activeRepo)
            .sortedByDescending { it in priority || it.hash in searchSubset }.take(36)
        val slots = Semaphore(SearchSettings.read(store))
        withTimeoutOrNull(18_000L) {
            for (site in sites) launch {
                try {
                    val query = CatalogRequest("search",name)
                    val found = slots.withPermit {
                        withTimeoutOrNull(12_000L) querySite@ {
                            val hits = film.switchCandidates(catalog.query(site,query,reload = force).films)
                            if (hits.size != 1) return@querySite hits.take(6)
                            val hit = hits.single()
                            val full = if (hit.lines.any { it.episodes.isNotEmpty() }) hit
                                else catalog.detail(site,hit,reload = force)
                            listOfNotNull(full.takeIf { it.sameWorkAs(film) &&
                                it.lines.any { line -> line.episodes.isNotEmpty() } })
                        }
                    }
                    ensureActive()
                    if (catalog.find(site.hash) === site && catalog.authorized(site) && !found.isNullOrEmpty()) onFound(found)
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
        val loaded = if (freshEpisodeList(site,target)) target else catalog.detail(site,target)
        currentCoroutineContext().ensureActive()
        if (catalog.find(site.hash) != site) throw UserProblem("来源已改变，请重新选择")
        if (loaded.lines.none { it.episodes.isNotEmpty() }) throw UserProblem("这个来源没有可用线路")
        return loaded.copy(picture = loaded.picture.ifBlank { target.picture },wide = loaded.wide.ifBlank { target.wide },
            year = loaded.year.ifBlank { target.year })
    }

    fun findSources(refresh: Boolean = false, automatic: Boolean = false) {
        val state = detail ?: return
        if (state.finding || !refresh && state.alternatives.isNotEmpty()) return
        alternatives?.cancel()
        detail = state.copy(finding = true, alternatives = emptyList())
        alternatives = viewModelScope.launch {
            try {
                withTimeoutOrNull(18_000L) {
                    sourceOptions(state.film,force = refresh) { found ->
                        detail?.takeIf { it.film.identity == state.film.identity }?.let {
                            detail = it.copy(alternatives = (it.alternatives + found).distinctBy(Film::identity))
                        }
                    }
                }
            } finally {
                if (isActive) detail?.takeIf { it.film.identity == state.film.identity }?.let {
                    detail = it.copy(finding = false)
                    if (!automatic && it.alternatives.isEmpty()) message = "没有找到其他可用来源"
                }
            }
        }
    }
    fun resumeFor(state: DetailState, name: String) =
        state.handoff?.takeIf { episodeKey(it.episode) == episodeKey(name) } ?: store.resume(state.film,name)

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
        val start=if (resume.finished || !store.flag("resume",true)) 0L else resume.resumePosition
        return Playback(state.film, state.line, i, start, headers = catalog.find(state.film.site)?.headers.orEmpty(),
            savedDuration=if (start>0 && state.handoff==null) resume.duration else 0L)
    }
    fun playMusic(songs: List<Film>, track: Film, shuffled: Boolean = false) {
        val mode = if (shuffled) QueueOrder.Shuffle else
            QueueOrder.entries.firstOrNull { it.name == store.string("musicOrder") } ?: QueueOrder.Sequence
        val queue = MusicQueue.create(songs,track,mode) ?: return open(track)
        val start = store.resume(track).let { if (it.finished || !store.flag("resume",true)) 0 else it.position }
        play(queue.track(queue.indexOf(track),start))
    }

    fun play(value: Playback?) {
        if (value == null) return
        detail?.takeIf { it.film.identity == value.film.identity }?.let { detail = it.copy(line = value.line,index = value.index) }
        requestPlay(value)
    }
    internal fun playExternal(uri: Uri, mime: String?) {
        if (uri.scheme != "content") return
        resolvePlayback({ true }, {}) {
            LocalFiles.external(getApplication<Application>().contentResolver, uri, mime)
        }
    }
    fun requestPlay(value: Playback, accept: () -> Boolean = { true }, onReady: (Playback) -> Unit = {}) =
        resolvePlayback(accept, onReady) { value }

    internal fun resumeEpisode(next: Playback, issue: SitePlaybackInteractionException?, share: String?, accept: () -> Boolean) {
        if (!accept()) return
        if (share != null) {
            resolving?.cancel()
            preparingPlayback = false
            ++playbackAttemptId
            try { presentShare(share,next.film.site) }
            catch (e: UserProblem) { alert(e.forUser()) }
            return
        }
        resolvePlayback(accept,{},initialIssue=issue) { next }
    }

    // External metadata shares the resolver job so back, navigation and newer media cancel it.
    private fun resolvePlayback(accept: () -> Boolean, onReady: (Playback) -> Unit, useSite: Boolean = false,
                                offerLogin: Boolean = true, initialIssue: SitePlaybackInteractionException? = null,
                                bypassUnifiedAuth: Boolean = false, retryAfterLogin: Boolean = true,
                                input: suspend () -> Playback) {
        val owner = ++playbackAttemptId
        resolving?.cancel()
        preparingPlayback = true
        playbackIssue = ""
        resolving = work {
            var resolvedInput: Playback? = null
            fun offerFile(source: Site, episode: CloudEpisode, original: Playback, fallback: (() -> Unit)?) {
                if (!accept() || owner != playbackAttemptId) return
                resolving = null
                val origin = screen
                val before = detail
                fun stillSelected() = owner == playbackAttemptId && screen == origin && detail === before &&
                    accept() && !store.flag("private") && catalog.find(source.hash) === source && catalog.authorized(source)
                shareNeedsLogin = false
                viewingShare = ShareRequest(episode.link.official,episode,source,playVerified = { file ->
                    if (stillSelected()) {
                        val joined = original.withCloudFile(file)
                        if (showPlayer(joined)) onReady(joined)
                    } else alert("站点或播放内容已变更，请重新选择")
                }, useSite = fallback?.let { retry -> {
                    if (stillSelected()) retry() else alert("站点或播放内容已变更，请重新选择")
                } })
            }
            fun tryAuthorizedCloudReuse(source: Site?, playbackReq: Playback, extraEpisode: CloudEpisode? = null): Boolean {
                if (useSite || store.flag("private") || source == null || source.fromPeer || !SiteAccounts.eligible(source) ||
                    !accept() || catalog.find(source.hash) !== source || !catalog.authorized(source)) return false
                val reqUrl = playbackReq.episode.url
                val unwrapped = if (reqUrl.startsWith("push://", true)) reqUrl.substring(7).trim() else reqUrl
                val lineProvider = CloudEpisode.lineService(playbackReq.currentLine.name)?.provider
                val ep = extraEpisode
                    ?: CloudEpisode.parse(reqUrl, lineProvider)
                    ?: CloudEpisode.parse(unwrapped, lineProvider)
                    ?: CloudEpisode.parse(reqUrl, null)
                val directShare = if (ep == null) CloudShare.parse(unwrapped) else null
                val provider = ep?.link?.provider ?: directShare?.provider ?: return false
                val login = LoginSite.of(provider)
                if (catalog.siteAccounts.isUsingOriginalImpl(source.source, login)) return false
                val access = catalog.siteAccounts.status(source, login)
                val repoAuthorized = access in setOf(SiteAccess.SHARED, SiteAccess.LINKED)
                if (!repoAuthorized || !CloudCredentials.saved(store, provider)) return false
                if (ep != null) {
                    offerFile(source, ep, playbackReq) {
                        resolvePlayback(accept, onReady, useSite = true, bypassUnifiedAuth = true, retryAfterLogin = false) { playbackReq }
                    }
                    return true
                }
                if (directShare != null) {
                    resolving = null
                    presentShare(directShare.official, source.hash)
                    return true
                }
                return false
            }
            try {
            val value = input()
            resolvedInput = value
            currentCoroutineContext().ensureActive()
            val rawUrl = value.episode.url
            val site = if (!useSite) catalog.find(value.film.site) else null
            val linked = if (initialIssue == null) site?.let { catalog.linkedCloud(store,it,value) } else null
            if (site != null && linked != null) {
                offerFile(site,linked,value) { resolvePlayback(accept,onReady,useSite=true) { value } }
                return@work
            }
            val share = CloudShare.parse(rawUrl)
            // A local component may turn a share or magnet into its own
            // managed queue, playback proxy or authorization interface.
            val nativeFile = catalog.componentFirst(catalog.find(value.film.site),rawUrl,useSite)
            if (initialIssue == null && share != null && !nativeFile && !value.live && value.cacheId.isEmpty()) {
                if (accept()) presentShare(rawUrl,value.film.site,CloudEpisode.parse(rawUrl,null))
                return@work
            }
            if (initialIssue == null && !nativeFile && cn.liuguang.cinema.player.MagnetStream.isMagnet(rawUrl) && !value.live && value.cacheId.isEmpty()) {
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
            var qualityHeaders: Map<String, Map<String, String>> = emptyMap()
            val prepared = try {
                // Consume the site's original response exactly once. Reissuing
                // the player action can invalidate the QR code already shown.
                if (initialIssue != null) throw initialIssue
                when {
                    value.film.site == "bili" && rawUrl.startsWith("bili:") -> BiliClient.resolve(store,value)
                    else -> catalog.preparePlayback(value,recoverEmpty=store.string("routes","auto")=="auto",
                        gesture=true) { qualityHeaders = it }
                }
            } catch (e: BiliVerificationNeeded) {
                currentCoroutineContext().ensureActive()
                if (!offerLogin || !accept() || !catalog.biliOrigin(store,value.film)) throw e
                val before = detail
                val source = catalog.find(value.film.site)
                resolving = null
                playbackIssue = e.forUser()
                startBiliVerification("",value.film.id,valid={
                    owner == playbackAttemptId && detail === before && accept() &&
                        catalog.find(value.film.site) === source && catalog.biliOrigin(store,value.film)
                }) { resolvePlayback(accept,onReady,useSite,offerLogin=false) { value } }
                return@work
            } catch (e: BiliPermissionProblem) {
                currentCoroutineContext().ensureActive()
                if (!offerLogin || !accept() || !catalog.biliOrigin(store,value.film) ||
                    (!e.expired && store.string("bili.session").isNotBlank())) throw e
                val origin = screen
                val id = detail?.film?.identity
                val source = catalog.find(value.film.site)
                resolving = null
                playbackIssue = e.forUser()
                if (!bypassUnifiedAuth && source != null && !source.fromPeer && SiteAccounts.eligible(source) &&
                    !store.flag("private") && !catalog.siteAccounts.isUsingOriginalImpl(source.source,LoginSite.BILI)) {
                    openUnifiedAuth(
                        site = source,
                        login = LoginSite.BILI,
                        title = "${value.film.name} · ${value.currentLine.name}",
                        reason = e.forUser(),
                        onAuthorized = {
                            if (owner == playbackAttemptId && screen == origin && detail?.film?.identity == id && accept() &&
                                catalog.find(value.film.site) === source)
                                resolvePlayback(accept,onReady,useSite,offerLogin=false,bypassUnifiedAuth=true) { value }
                        },
                        onFallbackOriginal = {
                            if (screen == origin && detail?.film?.identity == id && accept())
                                resolvePlayback(accept,onReady,useSite=true,offerLogin=true,bypassUnifiedAuth=true) { value }
                        }
                    )
                    return@work
                }
                askBiliLogin(e,valid = {
                    owner == playbackAttemptId && screen == origin && detail?.film?.identity == id && accept() &&
                        catalog.find(value.film.site) === source && catalog.biliOrigin(store,value.film)
                }) { resolvePlayback(accept,onReady,useSite,offerLogin=false) { value } }
                return@work
            } catch (e: cn.liuguang.cinema.catalog.DirectoryHost.DirectoryLoginCommitted) {
                if (retryAfterLogin && accept()) {
                    resolving = null
                    message = "站点登录已保存，正在重新解析播放地址…"
                    resolvePlayback(accept, onReady, useSite = true, offerLogin = false,
                        bypassUnifiedAuth = true, retryAfterLogin = false) { value }
                }
                return@work
            } catch (e: SitePlaybackInteractionException) {
                currentCoroutineContext().ensureActive()
                if (!accept() || catalog.find(e.site.hash) !== e.site || !catalog.authorized(e.site)) return@work
                val episode = if (!useSite && !store.flag("private")) e.linkedEpisode() else null
                if (tryAuthorizedCloudReuse(e.site, e.request, episode)) return@work
                if (episode != null && episode.link.provider != Provider.UC &&
                    catalog.siteAccounts.status(e.site,LoginSite.of(episode.link.provider)) in setOf(SiteAccess.NATIVE,SiteAccess.LINKED,SiteAccess.SHARED) &&
                    CloudCredentials.saved(store,episode.link.provider)) {
                    offerFile(e.site,episode,e.request) { resolvePlayback(accept,onReady,useSite=true,bypassUnifiedAuth=true) { value } }
                    return@work
                }
                val currentScreen = screen
                val currentDetail = detail
                val rawPending = cn.liuguang.cinema.ui.SpiderActionRequest(e.site,"${value.film.name} · ${value.currentLine.name}",e.payload,
                    initialResponse = !e.dispatchAction,
                    onAuthorized = {
                        if (screen == currentScreen && detail === currentDetail && accept() &&
                            catalog.find(e.site.hash) === e.site && catalog.authorized(e.site))
                            requestPlay(value,accept,onReady)
                    })
                val detected = detectCloudLogin(e.site,"${value.film.name} · ${value.currentLine.name}",e.payload,
                    value.currentLine.name,rawUrl)
                val genericLoginHint = detected == null &&
                    listOf("登录","扫码","授权","cookie","token","网盘","云盘").any {
                        e.payload.contains(it,true) || value.currentLine.name.contains(it,true)
                    }
                val canUnified = !bypassUnifiedAuth && !e.site.fromPeer && SiteAccounts.eligible(e.site) &&
                    !store.flag("private") &&
                    ((detected != null && !catalog.siteAccounts.isUsingOriginalImpl(e.site.source,detected)) ||
                        (genericLoginHint && LoginSite.entries.none { catalog.siteAccounts.isUsingOriginalImpl(e.site.source,it) }))
                if (canUnified) {
                    openUnifiedAuth(
                        site = e.site,
                        login = detected,
                        title = "${value.film.name} · ${value.currentLine.name}",
                        reason = if (detected != null) "当前播放需要${detected.label}授权，可使用应用统一授权并复用给当前仓库。"
                            else "站点提示需要登录网盘或 B 站账号，可在下方选择复用给当前仓库，或返回原仓库实现。",
                        onAuthorized = {
                            if (screen == currentScreen && detail === currentDetail && accept() &&
                                catalog.find(e.site.hash) === e.site && catalog.authorized(e.site))
                                requestPlay(value,accept,onReady)
                        },
                        onFallbackOriginal = {
                            if (screen == currentScreen && detail === currentDetail && accept() &&
                                catalog.find(e.site.hash) === e.site && catalog.authorized(e.site)) {
                                val parsed = if (!e.dispatchAction) runCatching {
                                    cn.liuguang.cinema.ui.SpiderActionParser.parse(e.payload, "${value.film.name} · ${value.currentLine.name}")
                                }.getOrNull() else null
                                val hasInteractive = e.dispatchAction || (parsed != null && (parsed.hasQr || parsed.fields.isNotEmpty() || parsed.options.isNotEmpty() || parsed.submitAction.isNotBlank()))
                                if (hasInteractive) spiderAction = rawPending
                                else resolvePlayback(accept, onReady, useSite = true, bypassUnifiedAuth = true, retryAfterLogin = false) { value }
                            }
                        }
                    )
                    resolving = null
                    return@work
                }
                spiderAction = rawPending
                resolving = null
                return@work
            } catch (e: cn.liuguang.cinema.catalog.DirectoryGapProblem) {
                currentCoroutineContext().ensureActive()
                val source = catalog.find(value.film.site)
                if (tryAuthorizedCloudReuse(source, value)) return@work
                val detected = if (source != null) detectCloudLogin(source,"${value.film.name} · ${value.currentLine.name}","",
                    value.currentLine.name,rawUrl) else null
                if (!bypassUnifiedAuth && source != null && detected != null && !source.fromPeer &&
                    SiteAccounts.eligible(source) && !store.flag("private") &&
                    e.gap in setOf(cn.liuguang.cinema.catalog.DirectoryGap.GUARDED_PLAYER,
                        cn.liuguang.cinema.catalog.DirectoryGap.EMPTY_PLAYER) &&
                    !catalog.siteAccounts.isUsingOriginalImpl(source.source,detected)) {
                    val currentScreen = screen
                    val currentDetail = detail
                    openUnifiedAuth(
                        site = source,
                        login = detected,
                        title = "${value.film.name} · ${value.currentLine.name}",
                        reason = e.forUser(),
                        onAuthorized = {
                            if (screen == currentScreen && detail === currentDetail && accept() &&
                                catalog.find(source.hash) === source && catalog.authorized(source))
                                requestPlay(value,accept,onReady)
                        },
                        onFallbackOriginal = {
                            if (screen == currentScreen && detail === currentDetail && accept() &&
                                catalog.find(source.hash) === source && catalog.authorized(source))
                                resolvePlayback(accept,onReady,useSite=true,bypassUnifiedAuth=true) { value }
                        }
                    )
                    resolving = null
                    return@work
                }
                throw e
            }
            currentCoroutineContext().ensureActive()
            if (!accept()) return@work
            val request = prepared.copy(streamHeaders = qualityHeaders)
            val resolvedUrl = request.episode.url
            if (CloudShare.parse(resolvedUrl) != null) {
                resolving = null
                presentShare(resolvedUrl,request.film.site)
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
            if (showPlayer(request)) {
                if (request.line != value.line) {
                    detail?.takeIf { it.film.identity == request.film.identity }?.let {
                        detail = it.copy(line=request.line,index=request.index)
                    }
                    message = "已切换同一集的线路 · ${request.currentLine.name}"
                }
                onReady(request)
            }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val failedRequest = resolvedInput
                if (failedRequest != null && tryAuthorizedCloudReuse(catalog.find(failedRequest.film.site), failedRequest)) return@work
                if (owner == playbackAttemptId && accept()) {
                    playbackIssue = e.forUser()
                    message = playbackIssue
                }
            } finally {
                if (owner == playbackAttemptId) preparingPlayback = false
            }
        }
    }
    private fun presentShare(address: String, site: String, episode: CloudEpisode? = null) {
        val share = episode?.link ?: CloudShare.parse(address) ?: return
        if (catalog.find(site)?.fromPeer == true) throw UserProblem("请在来源设备完成网盘授权")
        shareNeedsLogin = !store.flag("private") && Account.read(store).none { it.type == share.provider }
        viewingShare = ShareRequest(address,episode)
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
