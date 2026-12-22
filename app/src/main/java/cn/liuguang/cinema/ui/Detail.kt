package cn.liuguang.cinema.ui

import android.content.Intent
import androidx.core.net.toUri
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*

@Composable fun Detail(model: CinemaModel) {
    // Keep the outgoing card alive until the cover arrives back in its source grid.
    val outgoing = remember { arrayOfNulls<DetailState>(1) }
    val state = model.detail ?: outgoing[0] ?: return
    SideEffect { outgoing[0] = state }
    key(state.film.identity) {
        val layout = LocalLayout.current
        when {
            layout.tv && layout.rail -> TelevisionDetail(model,state)
            layout.tablet && layout.rail -> WideDetail(model,state)
            else -> PhoneDetail(model,state)
        }
    }
}

internal fun CinemaModel.canDownload(state: DetailState): Boolean {
    val site = catalog.find(state.film.site)
    return state.film.lines.getOrNull(state.line)?.episodes?.any { it.url.web() || EpisodeAddress.needsLookup(site,it.url) } == true
}

internal fun shouldAggregateInline(film: Film, site: Site?): Boolean =
    film.lines.isEmpty() || site?.curated == true || site?.recommendationShelf == true || site?.ownRecommendations == true

/** Inline auto-aggregated playable sources for piandan / list / metadata detail pages. */
@Composable internal fun AggregatedSourcesSection(
    model: CinemaModel,
    state: DetailState,
    tv: Boolean = false,
    firstFocus: FocusRequester? = null,
    modifier: Modifier = Modifier
) {
    val film = state.film
    val labels = rememberSourceLabels(model, state.alternatives)
    val surface = if (tv) Optic.Cinema else Optic.Card
    val titleColor = if (tv) pearl else palette.onSurface
    val subColor = if (tv) pearl.copy(.82f) else palette.onSurfaceVariant
    Column(
        modifier.fillMaxWidth().testTag("detail-aggregated-sources"),
        verticalArrangement = Arrangement.spacedBy(if (tv) 10.dp else 8.dp)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                if (state.alternatives.isNotEmpty()) "聚合片源 · ${state.alternatives.size}" else "聚合片源",
                Modifier.weight(1f),
                style = if (tv) typography.titleLarge else typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = titleColor
            )
            if (!state.finding) {
                TextButton({ model.findSources(refresh = true) }, Modifier.focusRing(controlRadius, surface)) {
                    Text("重新聚合", color = if (tv) pearl else palette.secondary)
                }
            }
            TextButton({ model.searchFor(film.name, "") }, Modifier.focusRing(controlRadius, surface)) {
                Text("全部搜索", color = if (tv) pearl else palette.secondary)
            }
        }
        if (state.finding) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(
                if (state.alternatives.isEmpty()) "正在自动聚合当前仓库与全站可播片源…" else "已找到 ${state.alternatives.size} 个片源，继续搜索更多站点…",
                style = typography.bodySmall,
                color = subColor
            )
        }
        if (state.alternatives.isNotEmpty()) {
            if (tv) {
                LazyRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp)
                ) {
                    itemsIndexed(state.alternatives, key = { _, it -> it.identity }) { idx, target ->
                        val label = labels.getValue(target.identity)
                        Column(
                            Modifier.widthIn(min = 196.dp, max = 280.dp)
                                .then(if (idx == 0 && firstFocus != null) Modifier.focusRequester(firstFocus) else Modifier)
                                .focusRing(radius, Optic.Cinema).clip(radius).glass(radius, Optic.Cinema)
                                .clickable(role = Role.Button, onClickLabel = "切换到${label.name}") {
                                    model.open(target, swap = true)
                                }.padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(label.name, style = typography.titleMedium, fontWeight = FontWeight.SemiBold, color = pearl, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (label.description.isNotBlank()) {
                                Text(label.description, style = typography.bodySmall, color = pearl.copy(.82f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            } else {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.alternatives.take(12).forEach { target ->
                        val label = labels.getValue(target.identity)
                        Entry(label.name, label.description.ifBlank { "点击切换并播放此片源" }, Icons.Outlined.PlayCircle) {
                            model.open(target, swap = true)
                        }
                    }
                    if (state.alternatives.size > 12) {
                        TextButton({ model.searchFor(film.name, "") }, Modifier.focusRing(controlRadius)) {
                            Text("查看全部 ${state.alternatives.size} 个聚合片源")
                        }
                    }
                }
            }
        } else if (!state.finding) {
            if (tv) {
                Text("暂未自动匹配到同片名可播片源，可点击上方「全部搜索」手动查找。", style = typography.bodyMedium, color = subColor)
            } else {
                Hint("暂未自动匹配到可播片源，可重新聚合或搜索同名作品。", "搜索同名作品") {
                    model.searchFor(film.name, "")
                }
            }
        }
    }
}

/** Phone, tablet and TV share exactly the same resolved alternatives and explicit refresh action. */
@Composable internal fun ChooseFilmSource(model: CinemaModel,state: DetailState,close: () -> Unit) {
    val labels=rememberSourceLabels(model,state.alternatives)
    CinemaSheet("切换片源",close) {
        Text(state.film.name,style=typography.bodyLarge,maxLines=2,overflow=TextOverflow.Ellipsis)
        if (state.finding) LinearProgressIndicator(Modifier.fillMaxWidth())
        else if (state.alternatives.isEmpty()) Hint("没有找到可切换的来源。","重新查找") { model.findSources(refresh=true) }
        FeedList(Modifier.fillMaxWidth().weight(1f,false),tvBack=false) {
            items(state.alternatives,key = { it.identity }) { target ->
                val label=labels.getValue(target.identity)
                Entry(label.name,label.description,Icons.Outlined.Movie) {
                    close()
                    model.open(target,swap=true)
                }
            }
            if (state.alternatives.isNotEmpty() && !state.finding) item {
                TextButton({ model.findSources(refresh=true) },Modifier.focusRing()) { Text("重新查找片源") }
            }
        }
        Action("搜索更多片源",Icons.Outlined.Search,modifier=Modifier.fillMaxWidth()) {
            close()
            model.searchFor(state.film.name,"")
        }
    }
}

@Composable private fun WideDetail(model: CinemaModel,state: DetailState) {
    val layout = LocalLayout.current
    val context = LocalContext.current
    val film = state.film
    val line = film.lines.getOrNull(state.line)
    val episode = line?.episodes?.getOrNull(state.index)
    val site = model.catalog.find(film.site)
    val revision by model.store.revision.collectAsState()
    val favorite = remember(revision,film.identity) { model.store.savedFilms("favorites").contains(film.identity) }
    val resume = remember(revision,episode?.name,state.handoff) { model.resumeFor(state,episode?.name.orEmpty()) }
    val short = layout.height < 620.dp
    val downloadable = remember(film,state.line,site) { model.canDownload(state) }
    var sources by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    fun swap() {
        if(site == null) { model.searchFor(film.name,""); return }
        sources = true
        if(state.alternatives.isEmpty()) model.findSources()
    }
    val related = remember(model.page.current,film.identity) {
        model.page.current.films.filter { it.site==film.site && it.id!=film.id }.take(16)
    }
    val metadata: @Composable () -> Unit = {
        Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(if(short) 8.dp else 14.dp)) {
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(16.dp)) {
                Artwork(film,false,Modifier.fillMaxWidth(.35f).aspectRatio(.7f))
                Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                    Text(film.name,style=typography.headlineMedium,maxLines=4,overflow=TextOverflow.Ellipsis)
                    ScoreLabel(film.score,false)
                    if (film.subtitle.isNotEmpty()) Text(film.subtitle,color=palette.onSurfaceVariant,style=typography.bodyMedium)
                    if (film.director.isNotBlank()) Text("导演  "+film.director,maxLines=2,overflow=TextOverflow.Ellipsis,style=typography.bodySmall)
                    if (film.actor.isNotBlank()) Text("主演  "+film.actor,maxLines=3,overflow=TextOverflow.Ellipsis,style=typography.bodySmall)
                }
            }
            when {
                state.loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                state.error.isNotBlank() -> Hint(state.error,if(state.error == cn.liuguang.cinema.data.BiliDirectory.verification) "前往验证" else "重试") { model.retryDetail(film) }
                episode != null -> {
                    val action = when {
                        model.store.flag("resume",true) && resume.position>0 && !resume.finished -> "继续观看  "+formatTime(resume.position)
                        resume.finished -> "重新播放"
                        else -> "立即播放"
                    }
                    val caption = episode.name.takeIf { it!=film.name && it.length<=9 }.orEmpty()
                    Action((action+"  "+caption).trim(),Icons.Filled.PlayArrow,true,
                        modifier=Modifier.fillMaxWidth().testTag("detail-play")) { model.play(model.currentPlayback()) }
                }
                film.webPage.web() -> Action("打开原站",Icons.AutoMirrored.Outlined.OpenInNew,true) {
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW,film.webPage.toUri())) }
                        .onFailure { model.alert("设备没有可用的浏览器") }
                }
                state.alternatives.isNotEmpty() -> {
                    val first = state.alternatives.first()
                    val firstSite = model.catalog.find(first.site)?.name.orEmpty()
                    Action(if (firstSite.isNotBlank()) "打开聚合片源 · $firstSite" else "打开聚合片源",
                        Icons.Filled.PlayArrow,true,modifier=Modifier.fillMaxWidth()) { model.open(first,swap=true) }
                }
                state.finding -> Row(Modifier.fillMaxWidth().padding(vertical=6.dp),
                    horizontalArrangement=Arrangement.spacedBy(10.dp),verticalAlignment=Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(20.dp),strokeWidth=2.dp)
                    Text("正在自动聚合相关片源…",style=typography.bodyMedium,color=palette.onSurfaceVariant)
                }
                else -> Action("搜索相关片源",Icons.Outlined.Search,true,modifier=Modifier.fillMaxWidth()) { model.searchFor(film.name,"") }
            }
            BiliDetailAccess(model,state)
            FlowRow(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(9.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Action(if(favorite) "已收藏" else "收藏",if(favorite) Icons.Filled.Bookmark else Icons.Outlined.BookmarkBorder) {
                    model.store.toggleFavorite(film)
                }
                Action(if(site!=null) "换源" else "找片源",Icons.Outlined.SwapHoriz,onClick=::swap)
                if (site != null && SiteAccounts.eligible(site) && !model.store.flag("private"))
                    Action("仓库授权",Icons.Outlined.VerifiedUser) { model.openUnifiedAuth(site) }
                if(downloadable) Action("下载",Icons.Outlined.Download) { saving=true }
            }
            if (film.description.isNotBlank()) Text(film.description,Modifier.fillMaxWidth().focusRing().clickable { expanded=!expanded }
                .padding(vertical=6.dp),style=typography.bodyMedium,color=palette.onSurfaceVariant,
                maxLines=if(expanded) Int.MAX_VALUE else 5,overflow=TextOverflow.Ellipsis)
            if (expanded || film.description.isBlank()) DoubanLink(model,film)
        }
    }
    Column(Modifier.fillMaxSize()) {
        Head(site?.name ?: "影片详情",{ model.back() }) {
            Tool(Icons.Outlined.Share,"分享影片") {
                model.shareFilm(state)
            }
            Tool(Icons.Outlined.Search,"搜索同名作品") { model.searchFor(film.name,"") }
        }
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().padding(horizontal=layout.edge)) {
            val split = maxWidth >= 712.dp && maxHeight >= 274.dp
            Row(Modifier.fillMaxSize(),horizontalArrangement=Arrangement.spacedBy(22.dp)) {
                if(split) FeedColumn(Modifier.weight(.94f),enabled=model.screen == Screen.Detail,
                    inside=Modifier.padding(start=5.dp,top=5.dp,bottom=22.dp,end=5.dp)) { metadata() }
                FeedList(Modifier.weight(1.27f).fillMaxHeight(),enabled=model.screen == Screen.Detail,
                    viewport=Modifier.testTag("detail-shelf"),
                    contentPadding=PaddingValues(start=5.dp,end=5.dp,top=5.dp,bottom=26.dp),
                    verticalArrangement=Arrangement.spacedBy(15.dp)) {
                    if(!split) item("overview") { metadata() }
                    if(film.lines.size>1) item("lines") {
                        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                            Text("线路",style=typography.titleMedium,modifier=Modifier.padding(end=12.dp))
                            Box(Modifier.weight(1f)) { Tags(film.lines.map { it.name },state.line) { model.chooseLine(it) } }
                        }
                    }
                    if (line!=null && line.episodes.size>1) item("episodes") {
                        Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                            EpisodeShelf(model,film,state.line,state.index) { i -> model.play(model.currentPlayback(i)) }
                        }
                    }
                    if (!state.loading && state.error.isBlank() && shouldAggregateInline(film,site)) item("aggregated") {
                        AggregatedSourcesSection(model,state)
                    }
                    if (line==null || line.episodes.size<2) item("art") {
                        if(split) Box(Modifier.fillMaxWidth().aspectRatio(2.28f).clip(largeRadius)) {
                            Artwork(film,true,Modifier.matchParentSize(),edge=true,alignment=BiasAlignment(0f,-.42f))
                        }
                    }
                    if(related.isNotEmpty()) item("related") {
                        Section("同站推荐")
                        LazyRow(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                            items(related,key={it.identity}) { other ->
                                CatalogPoster(model,other,Modifier.width(144.dp),CatalogLayout.Poster)
                            }
                        }
                    }
                }
            }
        }
    }
    if (saving) SaveEpisodes(model,state) { saving=false }
    if (sources) ChooseFilmSource(model,state) { sources=false }
}
