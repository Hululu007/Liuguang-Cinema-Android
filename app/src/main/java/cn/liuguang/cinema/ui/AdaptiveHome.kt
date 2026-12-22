package cn.liuguang.cinema.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.catalog.requiresDirectory
import kotlinx.coroutines.flow.drop

internal val LocalCatalogNotice = compositionLocalOf<SnackbarHostState?> { null }

@Composable internal fun CatalogBar(model: CinemaModel, extra: @Composable RowScope.() -> Unit = {}) {
    val site = model.selected
    val layout = LocalLayout.current
    Row(Modifier.fillMaxWidth().heightIn(min = 54.dp),verticalAlignment = Alignment.CenterVertically) {
        val choice = if (site == null) Modifier else Modifier.focusRing().clip(radius)
            .clickable(role = Role.Button,onClickLabel = "切换站点") { model.picker = true }
        Row(Modifier.weight(1f).then(choice).heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            CinemaMark(Modifier.size(if (layout.small) 25.dp else 32.dp),palette.primary)
            Text(site?.name ?: "流光影院",Modifier.weight(1f,false),
                style = if (layout.small) typography.titleMedium else typography.titleLarge, maxLines = 1,overflow = TextOverflow.Ellipsis)
            if (site != null) Icon(Icons.Outlined.ExpandMore,"切换仓库或站点", Modifier.size(20.dp))
        }
        LocalCatalogNotice.current?.let { notices ->
            SnackbarHost(notices,Modifier.widthIn(max=layout.width * .29f).padding(horizontal=10.dp)) { data ->
                Text(data.visuals.message,Modifier.glass(glassPill,Optic.Control,palette.surfaceContainerHigh.copy(.9f))
                    .padding(horizontal=14.dp,vertical=6.dp),style=typography.bodyMedium,color=palette.onSurface)
            }
        }
        extra()
        Tool(Icons.Outlined.Search,"搜索") { model.go(Screen.Search) }
        Tool(Icons.Outlined.Tune,"片源管理") { model.go(Screen.Sources) }
    }
}

@Composable internal fun CatalogTabs(model: CinemaModel, modifier: Modifier = Modifier, showFilter: Boolean = true, extras: @Composable RowScope.() -> Unit = {}) {
    val page = model.page
    val site = model.selected ?: return
    val menu = if (page.home.films.isEmpty()) page.home.categories else listOf(Category("","推荐"))+page.home.categories
    val filters = page.home.filtersFor(page.category).filter { site.filterable && it.options.isNotEmpty() }
    var show by rememberSaveable(site.hash, page.category) { mutableStateOf(false) }
    Row(modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            if (menu.isNotEmpty()) Tags(menu.map { it.name },menu.indexOfFirst { it.id == page.category }) {
                if (menu[it].id != page.category) model.load(menu[it].id,emptyMap())
            } else Text("全部影片",style = typography.titleMedium)
        }
        if (showFilter && filters.isNotEmpty()) Tool(if(page.filters.isEmpty()) Icons.Outlined.FilterList else Icons.Outlined.FilterAlt,"筛选") { show = true }
        extras()
    }
    if(show) FilterPanel(model,filters) { show = false }
}

@Composable internal fun CatalogProblem(model: CinemaModel) {
    val page = model.page
    val site = model.selected
    val trust = site?.requiresDirectory == true && !model.catalog.authorized(site)
    if (page.problem.isNotBlank()) {
        val context = androidx.compose.ui.platform.LocalContext.current
        val verify = model.canVerifyHome(site,page)
        val label = if (trust) "启用本站" else if (verify) "到 B 站验证" else "重试"
        val retry: () -> Unit = {
            when {
                trust -> model.prepareDirectories(target=site)
                verify -> model.verifyHome(site,page)
                else -> model.load(more = page.more)
            }
        }
        if (LocalLayout.current.compactCatalog) {
            Column(Modifier.fillMaxWidth().padding(vertical=8.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                Text(page.problem,style=typography.bodyMedium,color=palette.onSurfaceVariant)
                FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                    Action(label,primary=true,onClick=retry)
                    Action("切换站点",Icons.Outlined.Layers) { model.picker = true }
                }
            }
        } else Hint(page.problem,label,retry)
    } else if (site != null && page.current.films.isEmpty() && !page.loading) {
        val filtered = page.filters.isNotEmpty()
        val settings = if (!filtered) model.driveSettings(site) else null
        if (settings != null) {
            Hint("当前目录为空。如需登录，请打开同一仓库的「${settings.name}」，完成后返回刷新。","打开仓内设置") {
                model.openDriveSettings(site,settings)
            }
            return
        }
        Hint(if (filtered) "没有符合条件的影片" else "这个分类暂时没有内容",
            if (filtered) "清空筛选" else "切换站点") {
            if (filtered) model.load(page.category,emptyMap()) else model.picker = true
        }
    }
}

/** Wide and short windows keep both touch targets and a reading column beside the still. */
@Composable internal fun FilmBanner(model: CinemaModel,film: Film,modifier: Modifier = Modifier,compact: Boolean = false) {
    val layout = LocalLayout.current
    val scale = LocalDensity.current.fontScale
    val sky = LocalDaylight.current
    val revision by model.store.libraryRevision.collectAsState()
    val saved = remember(revision,film.identity) { model.store.resume(film) }
    val resume = saved.position > 0 && !saved.finished && model.store.flag("resume",true)
    val metadata = film.target(model.catalog.find(film.site)) == CatalogTarget.Title
    val title = if (metadata) "查看详情" else if (resume) "继续播放" else "播放"
    val height = (if (compact) 144.dp else if (layout.tv) 189.dp else 220.dp) +
        ((scale-1f).coerceAtLeast(0f) * (if (compact) 85f else 112f)).dp
    Box(modifier.fillMaxWidth().testTag("vod-featured").heightIn(min = height).clip(largeRadius).background(ink)
        .filmAction("查看详情") { model.open(film) }) {
        Crossfade(film,modifier = Modifier.matchParentSize(),animationSpec = tween(if (layout.reduce) 0 else 205),label = "海报背景") {
            Box(Modifier.fillMaxSize(),contentAlignment = Alignment.CenterEnd) {
                Artwork(it,true,Modifier.fillMaxWidth(if (layout.tv || layout.tablet) .63f else 1f).fillMaxHeight(),
                    edge = true,alignment = BiasAlignment(0f,-.44f))
            }
        }
        Box(Modifier.matchParentSize().background(Brush.horizontalGradient(
            0f to ink.copy(.98f), .37f to ink.copy(if (layout.tv || layout.tablet) 1f else .77f), .61f to ink.copy(.37f), 1f to Color.Transparent)))
        Box(Modifier.matchParentSize().background(Brush.verticalGradient(listOf(Color.Transparent,ink.copy(.06f),ink.copy(.55f)))))
        Column(Modifier.align(Alignment.BottomStart).padding(if(compact) 12.dp else 20.dp)
            .fillMaxWidth(if(layout.tv && layout.rail) .60f else if(compact) .97f else .67f),verticalArrangement = Arrangement.spacedBy(if(compact) 4.dp else 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                ScoreLabel(film.score,true)
                if (film.subtitle.isNotBlank()) Text(film.subtitle,style = typography.labelMedium,
                    color = pearl.copy(.93f),maxLines = 1,overflow = TextOverflow.Ellipsis)
            }
            Text(film.name,style = if(compact) typography.titleLarge else typography.headlineLarge,
                fontWeight = FontWeight.Bold,fontFamily = LocalFonts.current.family("poster"),color = pearl,
                maxLines = if(compact) 1 else 2,overflow = TextOverflow.Ellipsis)
            if (!compact && film.description.isNotBlank() && !layout.tv) Text(film.description, style = typography.bodyMedium,
                color = pearl.copy(.89f),maxLines = 2,overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                CinemaButton(title,if (metadata) Icons.Outlined.Info else Icons.Outlined.PlayArrow,Modifier.weight(1f,false)) {
                    model.open(film,playNow = !metadata)
                }
                if (!metadata) {
                    if (!compact) CinemaButton("详情",Icons.Outlined.Info,Modifier.weight(1f,false),false) { model.open(film) }
                    else LensButton(Icons.Outlined.Info,"影片详情") { model.open(film) }
                }
            }
        }
        if (resume) LinearProgressIndicator({ saved.progress },Modifier.align(Alignment.BottomStart).fillMaxWidth()
            .height(4.dp),color = sky.indicator,trackColor = pearl.copy(.22f))
    }
}

@Composable internal fun BoxScope.NextCatalog(model: CinemaModel, state: LazyGridState, feed: FeedScroll, posters: Int) {
    val page = model.page
    FeedNavigation(feed, next = if (page.more && page.problem.isBlank()) page.current.page + 1 else null,
        loading = page.loading, enabled = model.screen == Screen.Home && !model.picker,
        // One automatic fill at most. A short response to the user's first
        // swipe after recovery must not start another request by itself.
        bottom = phoneDockClearance, fill = !LocalLayout.current.tv && !page.recovered && page.current.page == 1,
        minimumItems = posters) {
        if (model.screen == Screen.Home && model.page === page && !model.picker) model.load(more = true)
    }
    val reduce = LocalLayout.current.reduce
    LaunchedEffect(state,reduce) {
        snapshotFlow { model.reselect }.drop(1).collect {
            if (model.screen == Screen.Home) {
                if (reduce) state.scrollToItem(0) else state.animateScrollToItem(0)
            }
        }
    }
}

// Compact screens start with one row of actions and put more space into programme names.
@Composable internal fun CompactHome(model: CinemaModel) {
    val layout = LocalLayout.current
    val page = model.page
    val site = model.selected
    val repositories by model.catalog.entries.collectAsState()
    val films = page.current.films
    val revision by model.store.libraryRevision.collectAsState()
    val recent = remember(revision) { model.store.bookmarked("history").recentWorks(4) }
    val density = LocalDensity.current
    val state = key(site?.hash,page.category,page.filters) { rememberLazyGridState() }
    val horizontal = layout.width > layout.height && layout.width >= 545.dp
    val margin = layout.edge
    var view by remember(site?.hash) { mutableStateOf(CatalogLayout.saved(model.store,"small."+site?.hash,CatalogLayout.List)) }
    val compactText = density.fontScale > 1.24f || layout.width < 305.dp
    val count = when {
        view == CatalogLayout.List -> if (horizontal && layout.width > 740.dp && !compactText) 2 else 1
        horizontal -> if (view == CatalogLayout.Poster) 4 else 3
        compactText || view == CatalogLayout.Wide -> 1
        else -> 2
    }
    val feed = rememberFeed(state)
    // Keep filters reachable during a long portrait scroll. Short landscape windows
    // need that row back for the list, so they scroll it together with the films.
    val pinTabs = site != null && !horizontal && layout.height >= 530.dp
    val tabs = @Composable {
        if (site != null) CatalogTabs(model) {
            LayoutSelector(view) { view = it; model.store.put("catalogLayout.small."+site.hash,it.name) }
        }
    }
    Column(Modifier.fillMaxSize().testTag("compact-home")) {
        Box(Modifier.padding(horizontal = margin)) {
            CatalogBar(model) {
                if (horizontal && site != null) Tool(Icons.Outlined.Refresh,"刷新片单") { model.load() }
            }
        }
        if (pinTabs) Box(Modifier.padding(horizontal=margin)) { tabs() }
        if (page.loading && films.isEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
        Box(Modifier.fillMaxSize()) {
            LazyVerticalGrid(GridCells.Fixed(count),state = state,
                modifier = Modifier.fillMaxSize().testTag("vod-list").then(feed.input),
                contentPadding = PaddingValues(start = margin,end = margin,
                    bottom = feed.bottomInset(phoneDockClearance,phoneDockClearance)),
                verticalArrangement = Arrangement.spacedBy(10.dp),horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                if (site == null) {
                    val live = repositories.onlyLive()
                    full("welcome") {
                        Arrival(model,Modifier.fillMaxWidth().heightIn(min = if(horizontal) 174.dp else 216.dp)
                            .clip(largeRadius).testTag(if (live) "vod-live-only" else "vod-empty"),
                            live,layout.width < 332.dp || density.fontScale > 1.11f)
                    }
                    full("shortcut") { LaunchTools(model) }
                    if (recent.isNotEmpty()) full("resume") { ResumeRail(model,recent) }
                    full("computer") { LinkCard(model) }
                } else {
                    if (!pinTabs) full("tabs") { tabs() }
                    val landing = page.category.isBlank() && !site.toolPage(films)
                    val banner = landing && films.size > 2 && !horizontal && !films.first().target(site).tool
                    val last = if (landing && model.store.flag("resume",true)) recent.firstOrNull { candidate ->
                        (!banner || candidate.identity!=films.first().identity) &&
                            model.store.resume(candidate).let { it.position>0 && !it.finished }
                    } else null
                    if (last!=null) full("last") {
                        val film = last
                        val seen = model.store.resume(film)
                        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).focusRing().clip(radius)
                            .glass(radius,Optic.Card).filmAction("继续播放") { model.open(film,playNow = true) }
                            .padding(horizontal = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(Icons.Outlined.PlayCircle,"继续播放",tint = palette.secondary)
                            Text(film.name,Modifier.weight(1f),style = typography.titleMedium,maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(formatTime(seen.position),style = typography.labelMedium,color = palette.onSurfaceVariant)
                        }
                    }
                    if (banner) full("featured") { FilmBanner(model,films.first(),compact = true) }
                    if (!page.more && page.problem.isNotBlank() || films.isEmpty()) full("status") { CatalogProblem(model) }
                    items(films.drop(if (banner) 1 else 0),key = { it.identity }) { film ->
                        CatalogPoster(model,film,layout = if (compactText && view == CatalogLayout.Poster) CatalogLayout.List else view)
                    }
                    if (page.more && page.problem.isNotBlank() && films.isNotEmpty()) full("append-error") { CatalogProblem(model) }
                    if (page.loading && films.isNotEmpty()) full("next") { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    full("tools") {
                        Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Action("刷新",Icons.Outlined.Refresh) { model.load() }
                        }
                    }
                }
            }
            NextCatalog(model,state,feed,films.size)
        }
    }
}
