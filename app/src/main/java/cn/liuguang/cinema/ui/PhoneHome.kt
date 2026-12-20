package cn.liuguang.cinema.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.catalog.requiresDirectory
import cn.liuguang.cinema.link.LinkService
import kotlinx.coroutines.*

@Composable private fun HomeBar(model: CinemaModel, collapse: State<Float>, modifier: Modifier = Modifier) {
    val site = model.selected
    val layout = LocalLayout.current
    val sky = LocalDaylight.current
    val amount = collapse.value
    // Finish the transition before the poster leaves the title. The last stop is
    // exactly the tab surface so a pinned header and the categories read as one piece.
    val surface = sky.unifiedHeaderSurface
    val top = lerp(ink.copy(.58f), surface, amount)
    val floor = lerp(ink.copy(0f), surface, amount)
    val onCanvas = if (sky.light) top.compositeOver(ink).luminance() > .20f else amount >= .55f
    FollowHeader(model,Screen.Home,onCanvas)
    val content = if (onCanvas) palette.onSurface else pearl
    val optic = if (onCanvas) Optic.Control else Optic.Cinema
    val button = if (onCanvas) palette.surfaceContainerHigh.copy(.72f) else sky.cinemaFill.copy(.48f)
    Row(modifier.fillMaxWidth().testTag("vod-title")
        .background(Brush.verticalGradient(listOf(top,floor)))
        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
        .padding(start = 16.dp,end = 9.dp,bottom = 3.dp).heightIn(min = 56.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).heightIn(min = 48.dp).focusRing(radius,optic).clip(radius)
            .clickable(role = Role.Button,onClickLabel = if (site == null) "片源管理" else "切换仓库或站点") {
                if (site == null) model.go(Screen.Sources) else model.picker = true
            },verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CinemaMark(Modifier.size(27.dp),content)
            Text(site?.name ?: "流光影院", Modifier.weight(1f,false),style = typography.titleLarge,
                color = content,fontWeight = FontWeight.Bold,maxLines = 1,overflow = TextOverflow.Ellipsis)
            if (site != null) Icon(Icons.Outlined.ExpandMore,null,Modifier.size(19.dp),tint = content)
        }
        Spacer(Modifier.width(4.dp))
        if (site != null) {
            if (layout.width < 365.dp || LocalDensity.current.fontScale > 1.3f)
                LensButton(Icons.Outlined.Search,"搜索",onCanvas=onCanvas) { model.go(Screen.Search) }
            else Box(Modifier.height(48.dp).focusRing(glassPill,optic).clip(glassPill)
                .clickable(role = Role.Button) { model.go(Screen.Search) },contentAlignment = Alignment.Center) {
                Row(Modifier.height(40.dp).glass(glassPill,optic,button).padding(horizontal = 13.dp),
                    verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(Icons.Outlined.Search,null,Modifier.size(20.dp),tint = content)
                    Text("搜索",style = typography.labelLarge,color = content)
                }
            }
        }
        if (site == null || layout.width >= 345.dp && LocalDensity.current.fontScale < 1.42f)
            LensButton(Icons.Outlined.History,"观看记录",onCanvas=onCanvas) { model.go(Screen.History) }
        LensButton(Icons.Outlined.Layers,"片源管理",onCanvas=onCanvas) { model.go(Screen.Sources) }
    }
}

internal fun List<Repository>.onlyLive(): Boolean = any { it.lives.isNotEmpty() } && all { it.sites.isEmpty() }

@Composable internal fun Arrival(model: CinemaModel, modifier: Modifier, liveOnly: Boolean, stacked: Boolean) {
    val layout = LocalLayout.current
    val inset = layout.rail || layout.compactCatalog || layout.tv
    val compact = layout.small || layout.height < 465.dp
    Box(modifier.stageEdge(!inset).background(ink)) {
        Backdrop(if (liveOnly) "television" else LocalDaylight.current.landing, Modifier.matchParentSize(),if (liveOnly) Alignment.CenterEnd else Alignment.Center)
        StageShade(Modifier.matchParentSize())
        Column(Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(start = if (compact) 15.dp else 21.dp,end = 16.dp,top = if (inset) 18.dp else 0.dp,
                bottom = if (inset) 18.dp else 41.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (liveOnly) "已导入直播源" else "你的私人影院",style = if (compact) typography.headlineSmall else typography.headlineLarge,color = pearl,fontWeight = FontWeight.Bold)
            Text(when {
                compact && liveOnly -> "可另加点播片源"
                liveOnly -> "当前仓库只有直播，可另加点播片源"
                compact -> "支持 TVBox 仓库"
                else -> "添加 TVBox 仓库，或打开本机影片"
            },style = typography.bodyMedium,color = Color.White.copy(.94f))
            Spacer(Modifier.height(3.dp))
            @Composable fun actions(button: Modifier) {
                if (liveOnly) {
                    CinemaButton("前往直播",Icons.Outlined.LiveTv,button) { model.go(Screen.Live) }
                    CinemaButton("添加点播",Icons.Outlined.Add,button,false) { model.go(Screen.Sources) }
                } else {
                    CinemaButton("导入片源",Icons.Outlined.Add,button) { model.go(Screen.Sources) }
                    LocalOpen(model,button)
                }
            }
            if (!stacked)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) { actions(Modifier.weight(1f,false)) }
            else actions(Modifier)
        }
    }
}

@Composable private fun LocalOpen(model: CinemaModel, modifier: Modifier) {
    val resolver = LocalContext.current.contentResolver
    val open = rememberLauncherForActivityResult(ReadDocument(persist = true)) { uri ->
        if (uri != null) model.work {
            val file = LocalFiles.selected(resolver,listOf(uri)).firstOrNull() ?: throw UserProblem("没有识别出视频或音乐")
            if (LocalFiles.remember(resolver,uri)) LocalFiles.retain(model.store,"files",listOf(file) + model.store.bookmarked("files"))
            model.open(file)
        }
    }
    CinemaButton("本地播放",Icons.Outlined.FolderOpen,modifier,false) {
        runCatching { open.launch(arrayOf("video/*","audio/*")) }.onFailure { model.go(Screen.Local) }
    }
}

@Composable internal fun QuickTool(modifier: Modifier,label: String,icon: ImageVector,tint: Color,action: () -> Unit) {
    Column(modifier.focusRing().clip(radius).clickable(role = Role.Button,onClick = action)
        .padding(vertical = 7.dp),horizontalAlignment = Alignment.CenterHorizontally,verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(45.dp).clip(RoundedCornerShape(16.dp)).glass(RoundedCornerShape(16.dp),Optic.Control,tint.copy(.12f)),
            contentAlignment = Alignment.Center) {
            Icon(icon,null,tint = tint,modifier = Modifier.size(24.dp))
        }
        Text(label,style = typography.labelMedium,maxLines = 2,overflow = TextOverflow.Ellipsis,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center)
    }
}

@Composable internal fun LaunchTools(model: CinemaModel) {
    val compact = LocalLayout.current.width.value / LocalDensity.current.fontScale < 328
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
        QuickTool(Modifier.weight(1f),if (compact) "链接" else "播放链接",Icons.Outlined.AddLink, palette.secondary) { model.promptStream = true }
        QuickTool(Modifier.weight(1f),if (compact) "组件" else "组件库",Icons.Outlined.Widgets,palette.tertiary) { model.go(Screen.Widgets) }
        QuickTool(Modifier.weight(1f),"云盘",Icons.Outlined.CloudQueue,LocalPositive.current) { model.go(Screen.Cloud) }
        QuickTool(Modifier.weight(1f),"投屏",Icons.Outlined.Cast,
            if (LocalGlass.current.light) Color(0xff6c51b7) else Color(0xffc2aeff)) { model.go(Screen.Cast) }
    }
}

@Composable internal fun LinkCard(model: CinemaModel) {
    val status by LinkService.status.collectAsState()
    val revision by model.store.revision.collectAsState()
    val paired = remember(revision) { model.store.string("link.peer").isNotBlank() }
    val connected = status.startsWith("已连接")
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Box(Modifier.fillMaxWidth().heightIn(min = if (LocalLayout.current.height < 805.dp) 130.dp else 164.dp).focusRing(largeRadius,Optic.Card).clip(largeRadius)
            .background(ink).clickable(role = Role.Button,onClickLabel = "站点解析深度联动") { model.go(Screen.Link) }) {
            Backdrop("projector",Modifier.matchParentSize(),Alignment.CenterEnd)
            Box(Modifier.matchParentSize().background(Brush.horizontalGradient(0f to ink.copy(.89f),.46f to ink.copy(.68f),.8f to Color.Transparent)))
            Column(Modifier.align(Alignment.CenterStart).padding(18.dp).fillMaxWidth(.65f),verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.size(7.dp).background(if (connected) Color(0xff71eaba) else Color(0xffffb578), CircleShape))
                    Text(if (paired) status else "跨设备播放",color = pearl.copy(.89f),style = typography.labelSmall,maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                }
                Text(if (paired) "管理电脑联动" else "连接电脑",style = typography.titleLarge,color = Color.White,fontWeight = FontWeight.Bold)
                Text(if (LocalLayout.current.width < 376.dp || LocalDensity.current.fontScale > 1.15f) "同步片库与进度" else "同步片库与观看进度\n用手机辅助电脑读取站点",color = Color.White.copy(.90f),style = typography.bodySmall, maxLines = 3,
                    overflow = TextOverflow.Ellipsis)
            }
            Box(Modifier.align(Alignment.BottomEnd).padding(14.dp).size(32.dp).glass(CircleShape,Optic.Cinema),
                contentAlignment = Alignment.Center) { Icon(Icons.Outlined.ChevronRight,null,tint = pearl) }
        }
    }
}

/** Underline and type weight carry selection even with glass or animation disabled. */
@Composable internal fun CategoryStrip(labels: List<String>, selected: Int, modifier: Modifier = Modifier,onSelect: (Int) -> Unit) {
    val layout = LocalLayout.current
    val state = rememberLazyListState()
    val indicator = LocalDaylight.current.indicator
    val slide = animateFloatAsState(selected.toFloat(),tween(if (layout.reduce) 0 else 230,easing = glide),label = "分类位置")
    LaunchedEffect(selected,labels) {
        if (selected < 0 || selected >= labels.size) return@LaunchedEffect
        val visible = state.layoutInfo.visibleItemsInfo.firstOrNull { it.index == selected }
        if (visible == null || visible.offset < 0 || visible.offset + visible.size > state.layoutInfo.viewportEndOffset) {
            if (layout.reduce || visible == null) state.scrollToItem(selected)
            else state.animateScrollToItem(selected)
        }
    }
    LazyRow(modifier.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
        drawContent()
        val visible = state.layoutInfo.visibleItemsInfo
        val index = slide.value
        val from = visible.find { it.index == index.toInt() }
        val to = visible.find { it.index == index.toInt()+1 }
        if (from != null && selected in labels.indices) {
            val a = from.offset + from.size*.5f
            val b = to?.let { it.offset + it.size*.5f } ?: a
            val t = (index-index.toInt()).coerceIn(0f,1f)
            val center = a + (b-a)*t + state.layoutInfo.beforeContentPadding
            val length = 18.dp.toPx()+(b-a)*t*(1f-t)*.55f
            drawRoundRect(indicator, androidx.compose.ui.geometry.Offset(center-length/2f,size.height-8.dp.toPx()),
                androidx.compose.ui.geometry.Size(length,3.dp.toPx()),androidx.compose.ui.geometry.CornerRadius(2.dp.toPx()))
        }
        val width = 18.dp.toPx()
        if (state.canScrollBackward) drawRect(
            Brush.horizontalGradient(listOf(Color.Transparent, Color.Black), startX = 0f, endX = width),
            topLeft = Offset.Zero, size = Size(width, size.height), blendMode = BlendMode.DstIn
        )
        if (state.canScrollForward) drawRect(
            Brush.horizontalGradient(listOf(Color.Black, Color.Transparent), startX = size.width - width, endX = size.width),
            topLeft = Offset(size.width - width, 0f), size = Size(width, size.height), blendMode = BlendMode.DstIn
        )
    },state,contentPadding = PaddingValues(horizontal = 8.dp)) {
        items(labels.size) { i ->
            val chosen = i == selected
            Column(Modifier.heightIn(min = 48.dp).widthIn(min = 54.dp,max = 200.dp).focusRing().clip(radius).semantics { this.selected = chosen }
                .pressFeedback().clickable(role = Role.Tab) { onSelect(i) }.padding(horizontal = 10.dp),
                verticalArrangement = Arrangement.Center,horizontalAlignment = Alignment.CenterHorizontally) {
                Text(labels[i],color = if (chosen) palette.onSurface else palette.onSurfaceVariant,
                    style = typography.titleMedium, fontWeight = if (chosen) FontWeight.Bold else FontWeight.Normal,maxLines = 1,overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(6.dp))
            }
        }
    }
}

@Composable internal fun FilterPanel(model: CinemaModel, filters: List<Filter>, dismiss: () -> Unit) {
    val page = model.page
    var choices by remember(page.filters) { mutableStateOf(page.filters) }
    Form("筛选",dismiss) {
        filters.forEach { filter ->
            Text(filter.label,style = typography.titleMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                filter.options.forEach { opt ->
                    Tag(opt.name, choices[filter.key].orEmpty() == opt.value) {
                        choices = if (opt.value.isBlank()) choices - filter.key else choices + (filter.key to opt.value)
                    }
                }
            }
        }
        Buttons {
            Action("重置",Icons.Outlined.Restore) { choices = emptyMap() }
            Action("查看结果",Icons.Outlined.Check,true) { model.load(page.category,choices);dismiss() }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun PhoneHome(model: CinemaModel) {
    val site = model.selected
    val repositories by model.catalog.entries.collectAsState()
    val liveOnly = site == null && repositories.onlyLive()
    val page = model.page
    val layout = LocalLayout.current
    val scale = LocalDensity.current.fontScale
    val inset = WindowInsets.safeDrawing.asPaddingValues().calculateTopPadding()
    val revision by model.store.libraryRevision.collectAsState()
    val films = page.current.films
    val history = remember(revision) { model.store.bookmarked("history").recentWorks(14) }
    val state = key(site?.hash,page.category,page.filters) { rememberLazyGridState() }
    var showFilter by rememberSaveable(site?.hash,page.category) { mutableStateOf(false) }
    val tools = remember(site,films) { site.toolPage(films) }
    val landing = page.category.isBlank() && !tools
    val featured = if (landing && site != null && films.isNotEmpty())
        films.take(if (page.home.films.size >= 8) 5 else 1).takeWhile { !it.target(site).tool } else emptyList()
    val remaining = films.drop(featured.size)
    val duplicate = history.size == 1 && featured.firstOrNull()?.identity == history[0].identity &&
        model.store.resume(history[0]).let { !it.finished && it.position > 0 } && model.store.flag("resume",true)
    val filters = page.home.filtersFor(page.category).filter { site?.filterable == true && it.options.isNotEmpty() }
    val menu = if (page.home.films.isEmpty()) page.home.categories else listOf(Category("", "推荐")) + page.home.categories
    var presentation by remember(site?.hash,tools) {
        mutableStateOf(CatalogLayout.saved(model.store,site?.hash,CatalogLayout.default(site,tools)))
    }
    val columns = when {
        presentation == CatalogLayout.List -> 1
        presentation == CatalogLayout.Wide -> if (layout.width < 328.dp || scale > 1.35f) 1 else if (layout.width >= 570.dp) 3 else 2
        layout.width < 285.dp || scale > 1.7f -> 1
        scale > 1.16f || layout.size == "大" || layout.width < 342.dp -> 2
        layout.size == "小" && layout.width >= 390.dp || layout.width >= 504.dp -> 4
        else -> 3
    }
    val compactActions = layout.width < 298.dp + ((scale-1f)*150).dp
    val short = layout.height < 805.dp && site == null && !compactActions
    val heroHeight = (layout.width * (if (site == null) 1.04f else .87f)).coerceIn(314.dp,450.dp) - (if (short) 62.dp else 0.dp) +
        ((scale - 1f).coerceAtLeast(0f)*130f).dp + inset + if (site == null && compactActions) 58.dp else 0.dp
    val density = LocalDensity.current
    val hasHero = site == null || featured.isNotEmpty()
    var navHeight by remember(inset,scale) { mutableStateOf(inset + 59.dp) }
    val travel = with(density) { (heroHeight-navHeight).toPx().coerceAtLeast(1f) }
    // Drive the material with distance, not a delayed timer. Reversing a swipe must
    // reverse the shade at once and a category without a cover must start pinned.
    val collapse = remember(state,hasHero,travel) {
        derivedStateOf(structuralEqualityPolicy()) {
            if (!hasHero || state.firstVisibleItemIndex > 0) 1f
            else {
                val t = ((state.firstVisibleItemScrollOffset / travel - .22f) / .48f).coerceIn(0f,1f)
                t * t * (3f - 2f * t)
            }
        }
    }
    var categoryHeight by remember(scale) { mutableStateOf(48.dp) }
    val showMenu = site != null && menu.isNotEmpty()
    val feed = rememberFeed(state)
    if (showFilter) FilterPanel(model,filters) { showFilter = false }
    val grid = @Composable {
        LazyVerticalGrid(GridCells.Fixed(columns),Modifier.fillMaxSize().testTag("vod-list").then(feed.input),state,
            contentPadding = PaddingValues(top = if (hasHero) 0.dp else navHeight,
                bottom = feed.bottomInset(phoneDockClearance,phoneDockClearance)),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (site == null) {
                full("arrival") { Arrival(model,Modifier.fillMaxWidth().height(heroHeight).testTag(if (liveOnly) "vod-live-only" else "vod-empty"),liveOnly,compactActions) }
                full("open") { LaunchTools(model) }
            } else {
                if (featured.isNotEmpty()) full("cinema") { Spotlight(model,featured,Modifier.fillMaxWidth().height(heroHeight).testTag("vod-featured")) {
                    if (state.firstVisibleItemIndex == 0) state.firstVisibleItemScrollOffset.toFloat() else 0f
                } }
                if (showMenu) full("categories") { Spacer(Modifier.height(categoryHeight)) }
                if (page.filters.isNotEmpty()) full("active-filters") {
                    LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        items(page.filters.entries.toList()) { (key,value) ->
                            val name = filters.find { it.key == key }?.options?.find { it.value == value }?.name ?: value
                            Tag("$name  ×",true) { model.load(page.category,page.filters-key) }
                        }
                    }
                }
            }
            if (history.isNotEmpty() && landing && !duplicate && (!page.loading || films.isNotEmpty())) full("recent") { ResumeRail(model,history) }
            if (site == null) full("link") { LinkCard(model) }
            if (site != null && page.problem.isNotEmpty() && !page.more) full("problem") {
                val trust = site.requiresDirectory && !model.catalog.authorized(site)
                val context = androidx.compose.ui.platform.LocalContext.current
                val verify = model.canVerifyHome(site,page)
                CatalogNotice(if (trust) "启用仓库站点" else "暂时无法加载",
                    page.problem,if (trust) Icons.Outlined.VerifiedUser else Icons.Outlined.CloudOff,
                    if (trust) "启用本站" else if (verify) "到 B 站验证" else "重试",{
                        when {
                            trust -> model.prepareDirectories(target=site)
                            verify -> model.verifyHome(site,page)
                            else -> model.load(more = page.more)
                        }
                    },
                    { model.picker = true })
            }
            if (remaining.isNotEmpty() && (landing || !showMenu)) full("picks") {
                Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { HomeSection(if (tools) site?.name.orEmpty() else "精选片单") }
                    if (!showMenu) LayoutSelector(presentation) { presentation = it; model.store.put("catalogLayout."+site?.hash,it.name) }
                }
            }
            itemsIndexed(remaining,key = { _,item -> item.identity }) { i,film ->
                val column = i%columns
                val left = (16 - 22 * column.toFloat() / columns).dp
                val right = (16 - 22 * (columns - 1 - column).toFloat() / columns).dp
                CatalogPoster(model,film,Modifier.padding(start = left.coerceAtLeast(0.dp),end = right.coerceAtLeast(0.dp)),presentation)
            }
            if (site != null && !page.loading && page.problem.isBlank() && films.isEmpty()) full("empty") {
                val filtered = page.filters.isNotEmpty()
                val settings = if (!filtered) model.driveSettings(site) else null
                if (settings != null) CatalogNotice("当前目录为空",
                    "如需登录，请打开同一仓库的「${settings.name}」。返回后会自动刷新。",Icons.Outlined.Tune,
                    "打开仓内设置",{ model.openDriveSettings(site,settings) },{ model.picker = true },
                    refresh={ model.load() })
                else CatalogNotice(if(filtered) "没有符合条件的影片" else "这个分类暂时没有内容",
                    if(filtered) "试试减少几个筛选条件。" else "可以刷新这个分类，或看看其他站点。",
                    Icons.Outlined.MovieFilter,if (filtered) "清空筛选" else "刷新",
                    { model.load(page.category,emptyMap()) },{ model.picker = true })
            }
            if (page.loading && films.isEmpty()) full("starting") {
                val reduce = layout.reduce
                val shimmerPhase = if (reduce) 0.5f else {
                    val transition = rememberInfiniteTransition(label = "骨架扫光")
                    transition.animateFloat(
                        initialValue = -0.35f,
                        targetValue = 1.35f,
                        animationSpec = infiniteRepeatable(tween(1150, easing = LinearEasing)),
                        label = "扫光进度"
                    ).value
                }
                val baseFill = palette.surfaceVariant.copy(alpha = 0.62f)
                val highlight = palette.onSurface.copy(alpha = if (LocalGlass.current.light) 0.08f else 0.12f)
                fun Modifier.shimmer(shape: Shape): Modifier = this.clip(shape).drawWithCache {
                    onDrawBehind {
                        drawRect(baseFill)
                        if (!reduce && size.width > 0f) {
                            val cx = shimmerPhase * size.width
                            val band = size.width * 0.42f
                            drawRect(Brush.linearGradient(
                                listOf(Color.Transparent, highlight, Color.Transparent),
                                start = androidx.compose.ui.geometry.Offset(cx - band, 0f),
                                end = androidx.compose.ui.geometry.Offset(cx + band, size.height * 0.35f)
                            ))
                        }
                    }
                }
                Column(Modifier.padding(16.dp),verticalArrangement = Arrangement.spacedBy(13.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = palette.secondary)
                        Text("正在读取 " + site?.name.orEmpty(),style = typography.bodyMedium,color = palette.onSurfaceVariant)
                    }
                    Box(Modifier.fillMaxWidth().aspectRatio(1.92f).shimmer(largeRadius))
                    Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        repeat(columns) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Box(Modifier.fillMaxWidth().aspectRatio(.7f).shimmer(radius))
                                Box(Modifier.fillMaxWidth(.74f).height(12.dp).shimmer(glassPill))
                            }
                        }
                    }
                    Action("切换站点",Icons.Outlined.Layers) { model.picker = true }
                }
            }
            if (page.more && page.problem.isNotEmpty()) full("append-error") {
                Box(Modifier.padding(horizontal=16.dp)) { CatalogProblem(model) }
            }
            if (page.loading && films.isNotEmpty()) full("working") {
                Row(Modifier.fillMaxWidth().padding(22.dp),horizontalArrangement = Arrangement.Center) {
                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                }
            }
        }
    }
    Box(Modifier.fillMaxSize().testTag("phone-home")) {
        if (site == null) grid() else PullToRefreshBox(page.loading && films.isNotEmpty() && !page.more,
            onRefresh = { model.load() },modifier = Modifier.fillMaxSize()) { grid() }
        if (showMenu) {
            // Keep the same tab row and its horizontal scroll position while it moves
            // from just under the feature to its pinned position below the title.
            val surface = LocalDaylight.current.unifiedHeaderSurface
            val divider = palette.outlineVariant
            Row(Modifier.fillMaxWidth().offset {
                val limit = navHeight.roundToPx()
                val top = if (hasHero && state.firstVisibleItemIndex == 0)
                    (heroHeight + 12.dp).roundToPx() - state.firstVisibleItemScrollOffset else limit
                IntOffset(0,maxOf(limit,top))
            }.testTag("vod-categories").onSizeChanged { categoryHeight = with(density) { it.height.toDp() } }
                .drawBehind {
                    val alpha = collapse.value
                    if (alpha > 0f) {
                        drawRect(surface.copy(alpha = alpha))
                        val depth = 12.dp.toPx()
                        drawRect(Brush.verticalGradient(listOf(surface.copy(alpha = alpha * .82f), surface.copy(alpha = 0f))),
                            topLeft = Offset(0f, size.height), size = Size(size.width, depth))
                        drawRect(divider.copy(alpha = alpha * .55f),
                            topLeft = Offset(0f, size.height - .5.dp.toPx()), size = Size(size.width, .5.dp.toPx()))
                    }
                },verticalAlignment = Alignment.CenterVertically) {
                CategoryStrip(menu.map { it.name },menu.indexOfFirst { it.id == page.category },Modifier.weight(1f)) {
                    if (menu[it].id != page.category) model.load(menu[it].id, emptyMap())
                }
                LayoutSelector(presentation) { presentation = it; model.store.put("catalogLayout."+site?.hash,it.name) }
                if (filters.isNotEmpty()) Tool(if (page.filters.isEmpty()) Icons.Outlined.FilterList else Icons.Outlined.FilterAlt,"筛选") { showFilter = true }
            }
        }
        HomeBar(model,collapse,Modifier.onSizeChanged { navHeight = with(density) { it.height.toDp() } })
        if (page.loading && !page.more) LinearProgressIndicator(
            Modifier.fillMaxWidth().padding(top = navHeight).height(2.dp),color = signal,trackColor = Color.Transparent)
        NextCatalog(model,state,feed,remaining.size)
    }
}

@Composable private fun CatalogNotice(title: String, explanation: String, image: ImageVector,
                                      action: String, retry: () -> Unit, change: () -> Unit, refresh: (() -> Unit)? = null) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp,vertical = 12.dp)
        .glass(largeRadius,Optic.Card).padding(20.dp),verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(image,null,Modifier.size(36.dp),tint = palette.secondary)
        Text(title,style = typography.titleLarge,fontWeight = FontWeight.Bold)
        Text(explanation,style = typography.bodyMedium,color = palette.onSurfaceVariant)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(9.dp),verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Action(action,primary = true,onClick = retry)
            if (refresh != null) Action("刷新",Icons.Outlined.Refresh,onClick=refresh)
            Action("切换站点",Icons.Outlined.Layers,onClick = change)
        }
    }
}
