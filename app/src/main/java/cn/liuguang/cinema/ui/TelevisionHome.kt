package cn.liuguang.cinema.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.link.LinkService
import cn.liuguang.cinema.player.PlaybackService
import kotlinx.coroutines.delay

import android.view.KeyEvent as NativeKey

/** Up/down selects a shelf. Right can extend this shelf, never open a card. */
@Composable internal fun TelevisionHome(model: CinemaModel) {
    val layout = LocalLayout.current
    if (!layout.rail) {
        Box(Modifier.fillMaxSize().testTag("tv-home")) { CompactHome(model) }
        return
    }
    val site = model.selected
    val focus = checkNotNull(LocalTvFocus.current)
    val repos by model.catalog.entries.collectAsState()
    val live = repos.onlyLive()
    val page = model.page
    val books by model.store.libraryRevision.collectAsState()
    val recent = remember(books) { if(model.store.flag("private")) emptyList() else
        model.store.bookmarked("history").filter { model.store.resume(it).let { r -> r.position>0 && !r.finished } }
            .recentWorks(25) }
    val groups = remember(page.home) {
        val all = page.home.categories.distinctBy { it.id }
        if (page.home.films.isNotEmpty() || all.isEmpty()) listOf(Category("","精选推荐")) + all.filter { it.id.isNotBlank() }
        else all
    }
    var history by rememberSaveable(site?.hash) { mutableStateOf(false) }
    // The TV shelf opens history without visiting Library. Trigger once per
    // visit, never in response to a received progress edit or a reordered card.
    LaunchedEffect(history,model.screen,site?.hash) {
        if (history && model.screen == Screen.Home && site != null && !model.store.flag("private")) {
            if (LinkService.sendingProgress) PlaybackService.instance.value?.persist()
            LinkService.requestProgress()
        }
    }
    val resume = history && recent.isNotEmpty()
    val current = if (resume) -1 else groups.indexOfFirst { it.id==page.category }.coerceAtLeast(0)
    val shelf = if (resume) "继续观看" else groups.getOrNull(current)?.name ?: "全部影片"
    val films = if(resume) recent else page.current.films
    val generation by model.catalog.generation.collectAsState()
    var anchors by rememberSaveable(site?.hash,generation) { mutableStateOf<Map<String,String>>(emptyMap()) }
    val id = if(resume) "history" else "site:"+page.category
    val index = remember(films,anchors[id]) { films.indexOfFirst { it.identity == anchors[id] }.coerceAtLeast(0) }
    val state = key(site?.hash,current,page.filters) { rememberLazyListState(index) }
    val feed = rememberFeed(state,horizontal = true)
    fun pick(pos:Int) {
        val chosen = films.getOrNull(pos) ?: return
        if (anchors[id] == chosen.identity) return
        anchors = LinkedHashMap(anchors).apply {
            remove(id)
            put(id,chosen.identity)
            if (size>12) remove(keys.first())
        }
    }
    val movie = films.getOrNull(index)
    var menu by remember { mutableStateOf(false) }
    LaunchedEffect(focus.shelfMenu) {
        if(focus.shelfMenu) { focus.shelfMenu=false; menu=true }
    }
    var filter by remember { mutableStateOf(false) }
    var inShelf by remember { mutableStateOf(false) }
    var moving by remember { mutableStateOf(false) }
    val request = remember { FocusRequester() }
    val groupFocus = focus.categories
    val label = if (current+1 < groups.size) groups[current+1].name else ""
    val canFilter = !resume && site?.filterable==true && page.home.filtersFor(page.category).any { it.options.isNotEmpty() }
    val density = LocalDensity.current.fontScale
    val full = layout.height >= 480.dp && density <= 1.4f
    val choose: (Int)->Unit = { i ->
        history = i==-1
        moving=true
        if(i>=0) model.changeShelf(groups[i].id)
    }
    fun open(film: Film, play: Boolean) {
        if(model.screen!=Screen.Home) return
        focus.restoreShelf = true
        model.open(film,playNow=play && film.target(site)==CatalogTarget.Video)
    }
    LaunchedEffect(model.screen,site?.hash,films.isEmpty(),page.loading,moving,menu,filter) {
        if(model.screen!=Screen.Home || menu || filter || !moving && !focus.restoreShelf) return@LaunchedEffect
        if(films.isEmpty() && page.loading) return@LaunchedEffect
        withFrameNanos { }
        if (movie!=null && state.layoutInfo.visibleItemsInfo.none { it.index==index }) state.scrollToItem(index)
        withFrameNanos { }
        val ok = runCatching { if (movie==null) groupFocus.requestFocus() else request.requestFocus() }.getOrDefault(false)
        if (!ok) focus.top()
        focus.restoreShelf=false
        moving=false
    }
    // Only cycle a few highlights while the user is still in the navigation bar.
    // Media previews, clicks and directory requests are always explicit.
    val browse = focus.inHeader && !menu && !filter && !model.picker && !layout.reduce &&
        model.screen == Screen.Home && !resume && films.size>1 && index<6 && !page.loading && !site.toolPage(films)
    LaunchedEffect(browse,index,films) {
        if (browse) {
            delay(9300)
            val next = (index+1)%minOf(6,films.size)
            pick(next)
            if (state.layoutInfo.visibleItemsInfo.none { it.index==next }) state.animateScrollToItem(next)
        }
    }
    BackHandler(!focus.inHeader && !menu && !filter && !model.picker && model.screen==Screen.Home) {
        focus.top()
    }
    val keys = Modifier.tvRelease(site?.hash,
        enabled=model.screen==Screen.Home && !model.picker && !menu && !filter && site!=null) {
        menu=true
    }.onPreviewKeyEvent { event ->
        val native = event.nativeKeyEvent
        val code = native.keyCode
        if (model.screen!=Screen.Home || model.picker || menu || filter) false
        else if (event.type != KeyEventType.KeyDown) false
        else if(inShelf && code==NativeKey.KEYCODE_DPAD_LEFT && index==0) {
            if (native.repeatCount==0) groupFocus.requestFocus()
            true
        }
        else if (inShelf && (code==NativeKey.KEYCODE_DPAD_DOWN || code==NativeKey.KEYCODE_PAGE_DOWN)
            && current<groups.lastIndex) { if(native.repeatCount==0) choose(current+1); true }
        else if (inShelf && (code==NativeKey.KEYCODE_DPAD_UP || code==NativeKey.KEYCODE_PAGE_UP)) {
            if (native.repeatCount==0) {
                if (current>0 || current==0 && recent.isNotEmpty()) choose(current-1)
                else if (full && movie!=null) focus.primary.requestFocus() else focus.top()
            }
            true
        } else false
    }
    Box(Modifier.fillMaxSize().then(keys).testTag("tv-home")) {
        TvBackdrop(movie,if(live) "television" else LocalDaylight.current.landing,Modifier.matchParentSize())
        val edge = layout.safeTv
        val front = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(top=layout.tvBarHeight,bottom=edge*.48f)
        if(site==null) TvWelcome(model,live,front.padding(horizontal=edge))
        else Column(front) {
            if (full) Box(Modifier.weight(1f).padding(horizontal=edge).fillMaxWidth()) {
                if(movie!=null) {
                    val last = remember(books,movie.identity) { model.store.resume(movie) }
                    TvBillboard(movie,movie.target(site),last,focus,Modifier.fillMaxSize().focusProperties { down=request },
                        {open(movie,true)},{open(movie,false)})
                } else if (page.loading) CircularProgressIndicator(Modifier.align(Alignment.CenterStart),color=pearl)
                else Box(Modifier.align(Alignment.CenterStart)) { CatalogProblem(model) }
            }
            TvShelfHead(shelf,if(movie!=null) "${index+1} / ${films.size}" else "",canFilter,label,
                Modifier.padding(horizontal=edge).focusRequester(groupFocus).focusProperties { if(movie!=null) down=request }, { menu=true },{ filter=true },
                { if (current<groups.lastIndex) choose(current+1) })
            if (movie!=null) {
                val size = if (full) Modifier.height((layout.height*.242f).coerceIn(123.dp,235.dp))
                    else Modifier.weight(1f)
                TvShelf(model,films,index,state,request,size.fillMaxWidth().onFocusChanged { inShelf=it.hasFocus }.then(feed.input),
                    ::pick, ::open)
            } else if (!full) Box(Modifier.weight(1f).padding(horizontal=edge)) { CatalogProblem(model) }
            if(page.loading && !resume) LinearProgressIndicator(Modifier.fillMaxWidth().height(3.dp))
            if(movie!=null && page.problem.isNotEmpty() && !resume) CatalogProblem(model)
        }
        FeedNavigation(feed,next = if (!resume && page.more && page.problem.isEmpty()) page.current.page + 1 else null,
            loading = page.loading, enabled = model.screen == Screen.Home && !model.picker && !menu && !filter && !moving,
            television = true, minimumItems = films.size, tvBack = !focus.inHeader,
            onTop = { pick(0); focus.top() }) {
            if (model.screen == Screen.Home && model.page === page && !model.picker && !resume && inShelf)
                model.load(more = true)
        }
    }
    if (filter) FilterPanel(model,page.home.filtersFor(page.category)) { filter=false }
    if (menu) CinemaSheet("浏览片架",{ menu=false }) {
        val selected = remember { FocusRequester() }
        val initialIndex = (if (recent.isNotEmpty()) current + 1 else current).coerceAtLeast(0)
        val scroll = rememberLazyListState(initialIndex)
        LaunchedEffect(Unit) {
            scroll.scrollToItem(initialIndex)
            withFrameNanos {}
            runCatching { selected.requestFocus() }
        }
        LazyColumn(Modifier.weight(1f,false),state=scroll,verticalArrangement=Arrangement.spacedBy(4.dp)) {
            if(recent.isNotEmpty()) item { ShelfOption("继续观看",resume,selected) { menu=false; choose(-1) } }
            itemsIndexed(groups) { i,category ->
                ShelfOption(category.name,current==i,selected) { menu=false; choose(i) }
            }
            if (canFilter) item { Entry("筛选","选择本分类的条件",Icons.Outlined.FilterList) { menu=false; filter=true } }
            if (site != null && SiteAccounts.eligible(site) && !model.store.flag("private")) {
                item { Entry("仓库账号授权","统一管理当前仓库的网盘与 B 站复用",Icons.Outlined.VerifiedUser) { menu=false; model.openUnifiedAuth(site) } }
            }
            item { Entry("刷新片单","重新加载当前分类",Icons.Outlined.Refresh) { menu=false; history=false; model.load() } }
        }
    }
}

@Composable private fun ShelfOption(title:String, on:Boolean, request:FocusRequester, pick:()->Unit) {
    Row(Modifier.fillMaxWidth().then(if(on) Modifier.focusRequester(request) else Modifier)
        .heightIn(min=54.dp).focusRing().clip(radius).clickable(role=Role.Button,onClick=pick)
        .padding(horizontal=15.dp,vertical=9.dp),verticalAlignment=Alignment.CenterVertically) {
        Text(title,Modifier.weight(1f),style=typography.titleLarge,color=if(on) palette.primary else palette.onSurface)
        if(on) Icon(Icons.Outlined.CheckCircle,"当前片架",tint=palette.primary)
    }
}

@Composable private fun TvShelfHead(name:String, count:String, filter:Boolean, next:String, modifier:Modifier,
                                   choose:()->Unit, showFilter:()->Unit, move:()->Unit) {
    Row(modifier.fillMaxWidth().heightIn(min=48.dp),verticalAlignment=Alignment.CenterVertically) {
        Row(Modifier.widthIn(max=LocalLayout.current.width*.44f).heightIn(min=48.dp)
            .focusRing(controlRadius,Optic.Cinema).clip(controlRadius).clickable(role=Role.Button,onClick=choose)
            .padding(end=10.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(9.dp)) {
            Box(Modifier.size(5.dp,23.dp).background(LocalDaylight.current.lightTrack,glassPill))
            Text(name,Modifier.weight(1f,false),style=typography.titleLarge,color=pearl,maxLines=1,overflow=TextOverflow.Ellipsis)
            Icon(Icons.Outlined.ExpandMore,"浏览片架",Modifier.size(23.dp),tint=pearl.copy(.84f))
        }
        if(count.isNotEmpty()) Text(count,style=typography.labelMedium.copy(fontFamily=LocalFonts.current.family("time")),
            color=pearl.copy(.74f),maxLines=1)
        if(filter) TvIcon(Icons.Outlined.FilterList,"筛选",action=showFilter)
        Spacer(Modifier.weight(1f))
        if(next.isNotEmpty()) Row(Modifier.heightIn(min=48.dp).widthIn(max=LocalLayout.current.width*.25f)
            .focusRing(controlRadius,Optic.Cinema).clip(controlRadius).clickable(role=Role.Button,onClick=move)
            .padding(horizontal=7.dp),verticalAlignment=Alignment.CenterVertically) {
            Text(next,Modifier.weight(1f,false),style=typography.titleSmall,color=pearl.copy(.81f),maxLines=1,overflow=TextOverflow.Ellipsis)
            Icon(Icons.Outlined.KeyboardArrowDown,"下一片架",Modifier.size(22.dp),tint=pearl)
        }
    }
}
