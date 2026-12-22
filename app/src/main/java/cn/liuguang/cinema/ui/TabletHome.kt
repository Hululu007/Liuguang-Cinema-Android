package cn.liuguang.cinema.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*

/** Only the film grid pages. The panel beside it keeps the filter draft or a resumable shelf. */
@Composable internal fun TabletHome(model: CinemaModel) {
    val layout = LocalLayout.current
    val scale = LocalDensity.current.fontScale
    val site = model.selected
    val page = model.page
    val films = page.current.films
    val revision by model.store.libraryRevision.collectAsState()
    val history = remember(revision) { model.store.bookmarked("history").recentWorks(8) }
    val repositories by model.catalog.entries.collectAsState()
    val live = repositories.onlyLive()
    val state = key(site?.hash,page.category,page.filters) { rememberLazyGridState() }
    val tools = remember(site,films) { site.toolPage(films) }
    var view by remember(site?.hash,tools) {
        mutableStateOf(CatalogLayout.saved(model.store,"tablet."+site?.hash,CatalogLayout.default(site,tools)))
    }
    val filters = page.home.filtersFor(page.category).filter { site?.filterable == true && it.options.isNotEmpty() }
    val bottom = phoneDockClearance
    val edge = layout.edge
    BoxWithConstraints(Modifier.fillMaxSize().testTag("tablet-home").padding(horizontal = edge)) {
        val stageLimit = (maxHeight-137.dp).coerceAtLeast(265.dp)
        val hasSpace = maxWidth >= 730.dp && maxHeight >= 400.dp && maxWidth >= 608.dp * scale.coerceAtLeast(1f)
        val landing = page.category.isEmpty() && filters.isEmpty() && !tools
        val split = hasSpace && (site == null || filters.isNotEmpty() || landing && films.size >= 4)
        val featured = when {
            !landing || films.size <= 2 -> emptyList()
            split -> films.take(if (films.size >= 10) 3 else 1).takeWhile { !it.target(site).tool }
            else -> films.take(1).takeWhile { !it.target(site).tool }
        }
        val feed = rememberFeed(state)
        val left = (maxWidth*.36f).coerceIn(284.dp,410.dp)
        val stackButtons = !hasSpace && maxWidth < 450.dp * scale || split && maxWidth < 855.dp * scale
        val roomy = maxWidth > 450.dp * scale.coerceAtLeast(1f)
        Column(Modifier.fillMaxSize(),verticalArrangement = Arrangement.spacedBy(6.dp)) {
            CatalogBar(model) {
                if(roomy) {
                    if (site != null) Tool(Icons.Outlined.Refresh,"刷新片单") { model.load() }
                }
            }
            if (site != null) CatalogTabs(model,showFilter = !split) {
                if(!roomy) Tool(Icons.Outlined.Refresh,"刷新片单") { model.load() }
                LayoutSelector(view) { view = it; model.store.put("catalogLayout.tablet."+site.hash,it.name) }
            }
            if (page.loading && !page.more) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (site == null) {
                val welcome: @Composable (Modifier) -> Unit = { modifier ->
                    Arrival(model,modifier.clip(largeRadius).testTag(if(live) "vod-live-only" else "vod-empty"),live,
                        !roomy || stackButtons)
                }
                val shortcuts: @Composable () -> Unit = {
                    LaunchTools(model)
                    LinkCard(model)
                    if (split) Panel {
                        Entry("媒体服务器","WebDAV、Jellyfin 和 Emby",Icons.Outlined.Dns) { model.go(Screen.Server) }
                        Entry("下载管理","离线影片与下载任务",Icons.Outlined.Download) { model.go(Screen.Downloads) }
                        Entry("音乐","本地歌曲与播放列表",Icons.Outlined.Headphones) { model.go(Screen.Music) }
                    }
                    if (live) Panel { Entry("本地播放","打开本机影片或音乐",Icons.Outlined.FolderOpen) { model.go(Screen.Local) } }
                    if (history.isNotEmpty()) ResumeRail(model,history)
                }
                if(split) Row(Modifier.weight(1f).padding(top=10.dp,bottom=bottom),
                    horizontalArrangement=Arrangement.spacedBy(22.dp)) {
                    Box(Modifier.weight(1.38f).fillMaxHeight()) {
                        welcome(Modifier.fillMaxWidth().fillMaxHeight().heightIn(max=550.dp))
                    }
                    FeedColumn(Modifier.weight(1f),enabled=model.screen == Screen.Home && !model.picker,
                        verticalArrangement = Arrangement.spacedBy(16.dp)) { shortcuts() }
                } else FeedColumn(Modifier.weight(1f),inside=Modifier.padding(bottom = bottom),
                    enabled=model.screen == Screen.Home && !model.picker,
                    verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    welcome(Modifier.fillMaxWidth().heightIn(min=if(roomy) 300.dp else 226.dp))
                    shortcuts()
                }
                return@Column
            }
            Row(Modifier.weight(1f).padding(top=6.dp),horizontalArrangement=Arrangement.spacedBy(20.dp)) {
                if (split) {
                    if(filters.isNotEmpty()) key(site.hash,page.category) {
                        TabletFilters(model,filters,Modifier.width(left).fillMaxHeight().padding(bottom=bottom))
                    } else {
                        val h = (left * 1.13f).coerceIn(320.dp,470.dp).coerceAtMost(stageLimit)
                        FeedList(Modifier.width(left).fillMaxHeight(),viewport=Modifier.testTag("tablet-shelf"),
                            enabled=model.screen == Screen.Home && !model.picker,
                            verticalArrangement = Arrangement.spacedBy(14.dp),contentPadding = PaddingValues(bottom=bottom)) {
                            if(featured.isNotEmpty()) item("spotlight") {
                                Spotlight(model,featured,Modifier.fillMaxWidth().height(h).clip(largeRadius).testTag("vod-featured"))
                            }
                            if(history.isNotEmpty()) {
                                item("history") { Section("继续观看",action="全部") { model.go(Screen.History) } }
                                items(history,key={ "last."+it.identity }) { film ->
                                    val resume = remember(revision,film.identity) { model.store.resume(film) }
                                    Row(Modifier.fillMaxWidth().focusRing().clip(radius).filmAction("继续播放") { model.open(film,playNow=true) },
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),verticalAlignment = Alignment.CenterVertically) {
                                        Artwork(film,true,Modifier.width(96.dp).aspectRatio(1.65f))
                                        Column(Modifier.weight(1f)) {
                                            Text(film.name,style=typography.titleMedium,maxLines=1,overflow=TextOverflow.Ellipsis)
                                            Text(if(resume.finished) "已看完" else formatTime(resume.position),
                                                style=typography.bodySmall,color=palette.onSurfaceVariant)
                                        }
                                        Icon(Icons.Outlined.PlayCircle,"继续播放",tint=palette.secondary)
                                    }
                                }
                            }
                        }
                    }
                }
                BoxWithConstraints(Modifier.weight(1f).fillMaxHeight()) {
                    val cols = when(view) {
                        CatalogLayout.List -> if(maxWidth >= 756.dp * scale) 2 else 1
                        CatalogLayout.Wide -> layout.columns(maxWidth,true)
                        else -> layout.columns(maxWidth)
                    }
                    val compressed = maxWidth < 461.dp
                    LazyVerticalGrid(GridCells.Fixed(cols),state=state,modifier=Modifier.fillMaxSize().testTag("vod-list").then(feed.input),
                        contentPadding = PaddingValues(bottom = feed.bottomInset(bottom,bottom)),
                        verticalArrangement = Arrangement.spacedBy(17.dp),horizontalArrangement = Arrangement.spacedBy(layout.gap)) {
                        if (!split && featured.isNotEmpty()) full("featured") { FilmBanner(model,featured.first(),compact=compressed) }
                        if (!split && history.isNotEmpty() && landing) full("history") { ResumeRail(model,history) }
                        if (!page.more && page.problem.isNotBlank() || films.isEmpty()) full("status") { CatalogProblem(model) }
                        items(films.drop(featured.size),key = { it.identity }) { film -> CatalogPoster(model,film,layout=view) }
                        if (page.more && page.problem.isNotBlank() && films.isNotEmpty()) full("append-error") { CatalogProblem(model) }
                        if (page.loading && page.more) full("loading") { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    }
                    NextCatalog(model,state,feed,films.size - featured.size)
                }
            }
        }
    }
}

@Composable private fun TabletFilters(model: CinemaModel,filters: List<Filter>,modifier: Modifier) {
    val page = model.page
    var choices by remember(page.filters) { mutableStateOf(page.filters) }
    Column(modifier.testTag("tablet-filters").glass(largeRadius,Optic.Card).padding(14.dp)) {
        Section("筛选",action = "重置") { choices = emptyMap() }
        FeedList(Modifier.weight(1f),enabled=model.screen == Screen.Home && !model.picker,
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            items(filters) { group ->
                Column {
                    Text(group.label,style=typography.titleMedium,color=palette.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        group.options.forEach { option ->
                            Tag(option.name,choices[group.key].orEmpty() == option.value) {
                                choices = if(option.value.isBlank()) choices - group.key else choices + (group.key to option.value)
                            }
                        }
                    }
                }
            }
        }
        Action("查看结果",Icons.Outlined.Check,true,enabled=choices!=page.filters,modifier=Modifier.fillMaxWidth()) {
            model.load(page.category,choices)
        }
    }
}
