package cn.liuguang.cinema.ui

import android.content.Intent
import androidx.core.net.toUri
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*

@Composable internal fun LensBar(model: CinemaModel, page: Screen, title: String, back: () -> Unit,
                                 solid: Boolean = true, actions: @Composable RowScope.(Boolean) -> Unit = {}) {
    val reduce = LocalLayout.current.reduce
    val sky = LocalDaylight.current
    val shade by animateFloatAsState(if (solid) 1f else 0f,tween(if (reduce) 0 else 165),label = "顶栏遮罩")
    val surface = sky.unifiedHeaderSurface
    val top = lerp(ink.copy(.58f), surface, shade)
    val onCanvas = if (sky.light) top.compositeOver(ink).luminance() > .20f else shade >= .55f
    FollowHeader(model,page,onCanvas)
    val divider = palette.outlineVariant
    Row(Modifier.fillMaxWidth().drawBehind {
        drawRect(Brush.verticalGradient(listOf(top, surface.copy(alpha = shade))))
        if (shade > 0f) {
            val depth = 12.dp.toPx()
            drawRect(Brush.verticalGradient(listOf(surface.copy(alpha = shade * .80f), surface.copy(alpha = 0f))),
                topLeft = Offset(0f, size.height), size = Size(size.width, depth))
            drawRect(divider.copy(alpha = shade * .55f),
                topLeft = Offset(0f, size.height - .5.dp.toPx()), size = Size(size.width, .5.dp.toPx()))
        }
    }
        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
        .padding(start = 8.dp,end = 8.dp).heightIn(min = 58.dp),verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        LensButton(Icons.AutoMirrored.Outlined.ArrowBack,"返回",onCanvas=onCanvas,action = back)
        Text(title,Modifier.weight(1f),color = if (onCanvas) palette.onSurface else pearl,style = typography.titleMedium,
            fontWeight = FontWeight.SemiBold, maxLines = 1,overflow = TextOverflow.Ellipsis)
        actions(onCanvas)
    }
}

@Composable private fun HeaderTool(text: String, icon: ImageVector, selected: Boolean = false, action: () -> Unit) {
    val color = if (selected) Color(0xffffd091) else pearl
    if (LocalLayout.current.small) {
        Row(Modifier.heightIn(min = 48.dp).widthIn(min = 56.dp).focusRing(radius,Optic.Cinema).clip(radius)
            .clickable(role = Role.Button,onClick = action).padding(horizontal = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp,Alignment.CenterHorizontally),verticalAlignment = Alignment.CenterVertically) {
            Icon(icon,null,Modifier.size(19.dp),tint = color)
            Text(text,style=typography.labelMedium,color=color,maxLines=1)
        }
        return
    }
    Column(Modifier.widthIn(min = 48.dp).heightIn(min = 52.dp).focusRing(radius,Optic.Cinema).clip(radius)
        .clickable(role = Role.Button,onClick = action).padding(horizontal = 3.dp),verticalArrangement = Arrangement.spacedBy(3.dp,Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(icon,null,Modifier.size(23.dp),tint = color)
        Text(text,style = typography.labelSmall,color = color,maxLines = 1)
    }
}
@Composable private fun FilmHeader(model: CinemaModel, state: DetailState, favorite: Boolean,
    change: (() -> Unit)?, download: (() -> Unit)?) {
    val film = state.film
    val episode = film.lines.getOrNull(state.line)?.episodes?.getOrNull(state.index)
    val revision by model.store.revision.collectAsState()
    val resume = remember(revision,episode?.name,state.handoff) { model.resumeFor(state,episode?.name.orEmpty()) }
    val showResume = model.store.flag("resume",true) && !resume.finished && resume.position > 0
    val layout = LocalLayout.current
    val context = LocalContext.current
    val light = LocalDaylight.current
    val scale = LocalDensity.current.fontScale
    val compact = layout.small
    val small = compact || layout.width < 360.dp || scale > 1.19f
    val tools = 2 + (if(change == null) 0 else 1) + (if(download == null) 0 else 1)
    val compressed = compact || layout.width.value < 118f + 72f * scale + 56f * tools || scale > 1.35f
    val poster = if (compact) (layout.width * .24f).coerceIn(59.dp,91.dp) else (layout.width * .29f).coerceIn(78.dp,147.dp)
    Box(Modifier.fillMaxWidth().stageEdge().background(lerp(light.skyTop, ink, if (light.light) .35f else .15f))) {
        val haze = if (android.os.Build.VERSION.SDK_INT >= 31 && LocalGlass.current.enabled)
            Modifier.blur(36.dp) else Modifier
        Artwork(film,true,Modifier.matchParentSize().then(haze),edge = true)
        Box(Modifier.matchParentSize().background(Brush.horizontalGradient(listOf(
            light.skyTop.copy(.46f),light.skyTop.copy(.70f),ink.copy(.88f)))))
        Box(Modifier.matchParentSize().background(Brush.verticalGradient(0f to ink.copy(.48f),.56f to Color.Transparent,1f to ink.copy(.82f))))
        Column(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
            .padding(horizontal = if (compact) 12.dp else 17.dp)
            .padding(top = if (compact) 60.dp else 68.dp,bottom = if (compact) 50.dp else 56.dp),
            verticalArrangement = Arrangement.spacedBy(if (compact) 7.dp else 14.dp)) {
            Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(if (compact) 12.dp else 17.dp)) {
                val shape = RoundedCornerShape(12.dp)
                Box(Modifier.width(poster).aspectRatio(.695f).shadow(13.dp,shape).border(1.dp,pearl.copy(.22f),shape).clip(shape)) {
                    Artwork(film,false,Modifier.matchParentSize(),edge = true)
                    if (showResume && resume.duration > 0) Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(4.dp).background(ink.copy(.64f))) {
                        Box(Modifier.fillMaxWidth(resume.progress).fillMaxHeight().background(signal))
                    }
                }
                Column(Modifier.weight(1f),verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    Text(film.name,style = if (small) typography.titleLarge else typography.headlineSmall,color = pearl,
                        fontWeight = FontWeight.Bold,maxLines = if (compressed) 3 else 2,overflow = TextOverflow.Ellipsis)
                    Row(verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ScoreLabel(film.score,true)
                        if (!small && film.subtitle.isNotBlank()) Text(film.subtitle,style = typography.bodySmall,
                            color = pearl.copy(.90f),maxLines = 2,overflow = TextOverflow.Ellipsis)
                        if (small && film.year.isNotBlank()) Text(film.year,style = typography.bodySmall,color = pearl.copy(.92f))
                    }
                    if (!compact && (film.lines.isNotEmpty() || model.catalog.find(film.site) != null)) {
                        val siteName = model.catalog.find(film.site)?.name.orEmpty()
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (siteName.isNotBlank()) {
                                Box(Modifier.clip(glassPill).background(pearl.copy(.14f)).padding(horizontal = 8.dp, vertical = 2.dp)) {
                                    Text(siteName, style = typography.labelSmall, color = pearl.copy(.94f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            if (film.lines.isNotEmpty()) {
                                val epCount = film.lines.getOrNull(state.line)?.episodes?.size ?: 0
                                val meta = if (film.lines.size > 1) "${film.lines.size} 条线路 · $epCount 集" else "$epCount 集"
                                Box(Modifier.clip(glassPill).background(Color(0xff72e4ff).copy(.18f)).padding(horizontal = 8.dp, vertical = 2.dp)) {
                                    Text(meta, style = typography.labelSmall, color = Color(0xffb8f3ff), maxLines = 1)
                                }
                            }
                        }
                    }
                    if (small) {
                        val details = film.subtitle.split('·').map(String::trim).filter { it.isNotEmpty() && it != film.year }
                        if (details.isNotEmpty()) Text(details.joinToString(" · "),style = typography.bodySmall,
                            color = pearl.copy(.9f),maxLines = 1,overflow = TextOverflow.Ellipsis)
                    }
                    if (!compact && film.director.isNotBlank()) Text("导演  " + film.director,style = typography.bodySmall,
                        color = pearl.copy(.84f),maxLines = 1,overflow = TextOverflow.Ellipsis)
                    if (!compact && film.actor.isNotBlank()) Text("主演  " + film.actor,style = typography.bodySmall,
                        color = pearl.copy(.84f),maxLines = if (small) 1 else 2,overflow = TextOverflow.Ellipsis)
                    if (showResume) Row(verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Icon(Icons.Outlined.History,null,Modifier.size(16.dp),tint = pearl)
                        Text("看到 " + formatTime(resume.position),style = typography.labelMedium,color = pearl)
                    }
                }
            }
            val controls: @Composable RowScope.() -> Unit = {
                HeaderTool(if (favorite) "已收藏" else "收藏",if (favorite) Icons.Filled.Bookmark else Icons.Outlined.BookmarkBorder,favorite) {
                    model.store.toggleFavorite(film)
                }
                HeaderTool("分享", Icons.Outlined.Share) {
                    model.shareFilm(state)
                }
                if (change != null) HeaderTool("换源",Icons.Outlined.SwapHoriz,action = change)
                val siteForAuth = model.catalog.find(film.site)
                if (siteForAuth != null && SiteAccounts.eligible(siteForAuth) && !model.store.flag("private"))
                    HeaderTool("授权",Icons.Outlined.VerifiedUser) { model.openUnifiedAuth(siteForAuth) }
                if (download != null) HeaderTool("下载",Icons.Outlined.Download,action = download)
            }
            Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                when {
                    model.preparingPlayback -> Row(Modifier.heightIn(min = 56.dp).weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(10.dp,Alignment.CenterHorizontally),verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(24.dp),color = pearl,strokeWidth = 2.dp)
                        Text("正在解析分集…",color = pearl,style = typography.titleSmall)
                    }
                    state.loading -> Box(Modifier.height(48.dp).weight(1f),contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(24.dp),color = pearl,strokeWidth = 2.dp)
                    }
                    state.error.isNotBlank() -> CinemaButton(if(state.error == cn.liuguang.cinema.data.BiliDirectory.verification) "前往验证" else "重新加载",Icons.Outlined.Refresh,Modifier.weight(1f)) { model.retryDetail(film) }
                    episode != null -> {
                        val name = episode.name.takeUnless { it == film.name }.orEmpty()
                        val action = when {
                            showResume -> "继续观看"
                            resume.finished -> "重新播放"
                            else -> "立即播放"
                        }
                        CinemaButton(if (name.isBlank() || (!compressed && layout.width.value < 465f * scale) || scale > 1.19f || name.length > 7) action else "$action  $name",Icons.Filled.PlayArrow,Modifier.weight(1f)) {
                            model.play(model.currentPlayback())
                        }
                    }
                    film.webPage.web() -> CinemaButton("打开原站",Icons.AutoMirrored.Outlined.OpenInNew,Modifier.weight(1f)) {
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW,film.webPage.toUri())) }
                            .onFailure { model.alert("设备没有可用的浏览器") }
                    }
                    state.alternatives.isNotEmpty() -> {
                        val first = state.alternatives.first()
                        val firstSite = model.catalog.find(first.site)?.name.orEmpty()
                        val wideCta = !compressed && !small && layout.width.value >= 465f * scale && firstSite.length <= 6
                        CinemaButton(if (wideCta && firstSite.isNotBlank()) "打开 · $firstSite" else "打开首条片源",
                            Icons.Filled.PlayArrow,Modifier.weight(1f)) { model.open(first,swap = true) }
                    }
                    state.finding -> Row(Modifier.heightIn(min = 50.dp).weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(10.dp,Alignment.CenterHorizontally),verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(20.dp),color = pearl,strokeWidth = 2.dp)
                        Text("正在聚合片源…",color = pearl,style = typography.titleSmall)
                    }
                    else -> CinemaButton("搜索相关片源",Icons.Outlined.Search,Modifier.weight(1f)) { model.searchFor(film.name,"") }
                }
                if (!compressed) controls()
            }
            if (compressed) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),horizontalArrangement = Arrangement.SpaceEvenly,content = controls)
        }
    }
}

@Composable private fun Credits(model: CinemaModel,film: Film) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val people = listOfNotNull(film.director.takeIf { it.isNotBlank() }?.let { "导演  $it" },
        film.actor.takeIf { it.isNotBlank() }?.let { "主演  $it" }).joinToString(if (expanded) "\n" else "   ·   ")
    if (film.description.isBlank() && people.isEmpty()) { DoubanLink(model,film); return }
    val motion = if (LocalLayout.current.reduce) Modifier else Modifier.animateContentSize(tween(180,easing = glide))
    Row(Modifier.fillMaxWidth().focusRing().clip(radius)
        .clickable(role = Role.Button,onClickLabel = if (expanded) "收起简介" else "展开简介") { expanded = !expanded }
        .padding(vertical = 8.dp),horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Column(Modifier.weight(1f).then(motion),verticalArrangement = Arrangement.spacedBy(7.dp)) {
            if (expanded && people.isNotBlank()) Text(people,style = typography.bodySmall)
            if (film.description.isBlank() && !expanded) Text("演职人员",style = typography.bodyMedium)
            if (film.description.isNotBlank()) Text(film.description,style = typography.bodySmall,color = palette.onSurfaceVariant,
                maxLines = if (expanded) Int.MAX_VALUE else if (LocalLayout.current.small) 1 else 2,overflow = TextOverflow.Ellipsis)
        }
        Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,null, tint = palette.onSurfaceVariant)
    }
    if (expanded) DoubanLink(model,film)
}

@Composable internal fun PhoneDetail(model: CinemaModel,state: DetailState) {
    val film = state.film
    val site = model.catalog.find(film.site)
    val list = key(film.identity) { rememberLazyListState() }
    val threshold = with(LocalDensity.current) { 132.dp.roundToPx() }
    val raised by remember(list,threshold) { derivedStateOf { list.firstVisibleItemIndex > 0 || list.firstVisibleItemScrollOffset > threshold } }
    var download by remember { mutableStateOf(false) }
    var showSources by remember { mutableStateOf(false) }
    val revision by model.store.revision.collectAsState()
    val favorite = remember(revision,film.identity) { model.store.savedFilms("favorites").contains(film.identity) }
    val downloadable = remember(film,state.line,site) { model.canDownload(state) }
    val others = remember(film.identity,model.page.current) {
        model.page.current.films.filter { it.site == film.site && it.id != film.id }.take(12)
    }
    val navPad = phoneBottom.asPaddingValues().calculateBottomPadding()
    Box(Modifier.fillMaxSize()) {
        FeedList(Modifier.fillMaxSize(),list,enabled=model.screen == Screen.Detail && !download && !showSources,
            bottom=navPad + 12.dp,contentPadding = PaddingValues(bottom = navPad + 30.dp)) {
            item("film") {
                FilmHeader(model,state,favorite, if (site == null) null else ({
                    showSources = true
                    if (state.alternatives.isEmpty()) model.findSources()
                }),if (downloadable) ({ download = true }) else null)
            }
            item("about") {
                Column(Modifier.padding(horizontal = LocalLayout.current.edge)) {
                    if (state.error.isNotEmpty()) Hint(state.error)
                    if (model.playbackIssue.isNotBlank()) Hint(model.playbackIssue,"重试播放") { model.play(model.currentPlayback()) }
                    BiliDetailAccess(model,state)
                    Credits(model,film)
                    if (film.lines.size > 1) Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
                        Text("线路",Modifier.padding(end = 10.dp),style = typography.labelLarge,color = palette.onSurfaceVariant)
                        Box(Modifier.weight(1f)) { Tags(film.lines.map { it.name },state.line) { model.chooseLine(it) } }
                    }
                }
            }
            if (!state.loading && state.error.isBlank() && shouldAggregateInline(film,site)) item("aggregated") {
                AggregatedSourcesSection(model,state,modifier = Modifier.padding(horizontal = LocalLayout.current.edge, vertical = 6.dp))
            }
            if (film.lines.isNotEmpty()) item("episodes") {
                Column(Modifier.fillMaxWidth().padding(horizontal = LocalLayout.current.edge).padding(top = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    EpisodeShelf(model,film,state.line,state.index) { index -> model.play(model.currentPlayback(index)) }
                }
            }
            if (others.isNotEmpty()) item("recommendations") {
                Spacer(Modifier.height(24.dp))
                HomeSection("同站推荐")
                LazyRow(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(others,key = { it.identity }) { CatalogPoster(model,it,Modifier.width(121.dp)) }
                }
            }
        }
        LensBar(model,Screen.Detail,if (raised) film.name else site?.name ?: "影片详情",{ model.back() },raised) { onCanvas ->
            LensButton(Icons.Outlined.Search,"搜索同名作品",onCanvas=onCanvas) { model.searchFor(film.name,"") }
            if (raised && film.lines.isNotEmpty()) LensButton(Icons.Filled.PlayArrow,"播放当前选集",true) { model.play(model.currentPlayback()) }
        }
    }
    if (download) SaveEpisodes(model,state) { download = false }
    if (showSources) ChooseFilmSource(model,state) { showSources = false }
}
