package cn.liuguang.cinema.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.MediaExtras
import kotlinx.coroutines.*
import org.json.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.testTag


@Composable fun Live(model: CinemaModel) {
    val layout = LocalLayout.current
    val store = model.store
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val repos by model.catalog.entries.collectAsState()
    var changes by remember { mutableIntStateOf(0) }
    val local = remember(changes) { store.array("live").objects().map { LiveSource(it.text("name"), it.text("url"), it.text("epg"), it.text("inline")) } }
    val all = remember(local, repos) { (local + repos.flatMap { it.lives }).distinctBy { it.key } }
    var id by rememberSaveable { mutableStateOf(store.string("live.source")) }
    val source = remember(all, id) { all.find { it.key == id } ?: all.firstOrNull() }
    var list by remember(source) { mutableStateOf<List<Channel>>(emptyList()) }
    var epg by remember(source) { mutableStateOf<Map<String,List<Programme>>>(emptyMap()) }
    var error by remember(source) { mutableStateOf("") }
    var epgError by remember(source) { mutableStateOf("") }
    var busy by remember(source) { mutableStateOf(false) }
    var force by remember { mutableIntStateOf(0) }
    var pick by rememberSaveable { mutableStateOf("") }
    var group by rememberSaveable { mutableStateOf("全部") }
    var query by rememberSaveable { mutableStateOf("") }
    var later by rememberSaveable { mutableStateOf(false) }
    var jump by rememberSaveable { mutableStateOf<Long?>(null) }
    var search by rememberSaveable { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    var manage by remember { mutableStateOf(false) }
    var editGuide by remember { mutableStateOf(false) }
    var override by remember(source) { mutableStateOf(source?.let { store.string("guide." + it.key) }.orEmpty()) }
    var edited by remember(source) { mutableStateOf("") }
    var remove by remember { mutableStateOf<LiveSource?>(null) }
    var favorite by remember { mutableStateOf(store.array("live.favorites").strings().toSet()) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var input by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var epgUrl by remember { mutableStateOf("") }
    var validation by remember { mutableStateOf("") }
    var checking by remember { mutableStateOf<Job?>(null) }
    var verified by remember { mutableStateOf<Pair<String,LiveCodec.Listing>?>(null) }
    fun insert(url: String, inline: String, listing: LiveCodec.Listing) {
        val row = JSONObject().put("name", name.trim().ifBlank { if (url.isEmpty()) "本地列表" else url.label() })
            .put("url", url).put("inline", inline).put("epg", epgUrl.trim())
        val value = LiveSource(row.text("name"), url, row.text("epg"), inline)
        store.put("live", JSONArray(listOf(row) + store.array("live").objects().filterNot {
            it.text("url") == url && it.text("inline") == inline
        }))
        id = value.key
        verified = value.key to listing
        store.put("live.source", id)
        changes++
        force++
        group = "全部"; query = ""; search = false; later = false
        pick = ""
        name = ""; input = ""; epgUrl = ""
        adding = false
    }
    fun checkList(url: String = "", uri: android.net.Uri? = null, pasted: String = "") {
        checking?.cancel()
        adding = true
        validation = ""
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val text = if (uri == null) pasted else MediaExtras.readText(context, uri)
                val listing = LiveCodec.channels(LiveSource("",url,inline = text), bypassCache = true)
                ensureActive()
                if (adding || model.showing(Screen.Live)) insert(url,text,listing)
            } catch (ex: Exception) {
                if (ex is CancellationException) throw ex
                validation = ex.forUser()
            } finally {
                if (checking === currentCoroutineContext().job) checking = null
            }
        }
        checking = job
        job.start()
    }
    val selectFile = rememberLauncherForActivityResult(ReadDocument()) { uri ->
        if (uri != null) checkList(uri = uri)
    }
    val activePage = model.showing(Screen.Live)
    var loaded by remember(source) { mutableIntStateOf(-1) }
    var epgLoadedUrl by remember(source) { mutableStateOf("") }
    var epgJob by remember(source) { mutableStateOf<Job?>(null) }
    val preferredLines = remember(source) { mutableStateMapOf<String, Int>() }
    LaunchedEffect(source,force,activePage) {
        if (!activePage) checking?.cancel()
        if (!activePage || source == null || loaded == force) return@LaunchedEffect
        val activeForce = force
        val bypass = activeForce > 0
        busy = true
        error = ""
        epgError = ""
        val upfrontGuide = override.ifBlank { source.epg }
        fun startGuide(url: String) {
            if (url.isBlank()) {
                epgJob?.cancel()
                epg = emptyMap()
                epgLoadedUrl = ""
                return
            }
            if (!bypass && epgLoadedUrl == url && epg.isNotEmpty()) return
            epgJob?.cancel()
            val peerOnly = source.publicOnly && override.isBlank()
            epgJob = scope.launch {
                try {
                    val map = LiveCodec.guideIndexFrom(url, peerOnly, bypassCache = bypass)
                    ensureActive()
                    epg = map
                    epgLoadedUrl = url
                    epgError = ""
                } catch (ex: Exception) {
                    if (ex is CancellationException) throw ex
                    epgError = "节目单更新失败，直播可继续使用"
                }
            }
        }
        if (upfrontGuide.isNotBlank()) startGuide(upfrontGuide)
        try {
            val prepared = verified
            verified = null
            val listing = if (prepared?.first == source.key && source in local) prepared.second
                else LiveCodec.channels(source, bypassCache = bypass)
            ensureActive()
            if (activeForce != force) return@LaunchedEffect
            list = withContext(Dispatchers.Default) {
                listing.channels.onEach { it.key }
            }
            if (group != "收藏" && list.none { it.group == group }) group = "全部"
            loaded = activeForce
            busy = false
            val finalGuide = upfrontGuide.ifBlank { listing.guide }
            if (finalGuide != upfrontGuide) startGuide(finalGuide)
        } catch (ex: Exception) { if (ex is CancellationException) throw ex else error = ex.forUser() }
        finally { busy = false }
    }
    LaunchedEffect(activePage) { while (activePage && isActive) { now = System.currentTimeMillis(); delay(30000) } }
    val groups = remember(list) { (listOf("全部", "收藏") + list.map { it.group }).distinct() }
    val filter = query.trim()
    val matches by produceState<Map<String,Programme>>(emptyMap(),epg,filter,now) {
        value = emptyMap()
        if (filter.isNotBlank()) value = withContext(Dispatchers.Default) {
            buildMap {
                for ((key,rows) in epg) {
                    ensureActive()
                    val entry = rows.firstOrNull { it.end > now && it.title.contains(filter,true) }
                        ?: rows.lastOrNull { it.end <= now && it.title.contains(filter,true) }
                    if (entry != null) put(key,entry)
                }
            }
        }
    }
    fun match(station: Channel): Programme? {
        if (matches.isEmpty()) return null
        matches[station.tvgId]?.let { return it }
        matches[station.name]?.let { return it }
        val normId = LiveCodec.normalizeChannelKey(station.tvgId)
        if (normId.isNotEmpty()) matches["~$normId"]?.let { return it }
        val normName = LiveCodec.normalizeChannelKey(station.name)
        if (normName.isNotEmpty()) matches["~$normName"]?.let { return it }
        return null
    }
    val shown = remember(list,group,filter,favorite,matches) { list.filter {
        (group == "全部" || group == "收藏" && it.key in favorite || it.group == group) &&
            (it.name.contains(filter,true) || match(it) != null)
    } }
    val selected = remember(pick, list) { if (pick.isEmpty()) null else list.firstOrNull { it.key == pick } }
    val savedCount = remember(list,favorite) { if (favorite.isEmpty()) 0 else list.count { it.key in favorite } }
    val compact = layout.compactCatalog
    val dual = layout.wide && layout.height >= 420.dp
    fun programmes(channel: Channel) = LiveCodec.programmesFor(epg, channel)
    fun select(value: LiveSource) {
        id = value.key
        store.put("live.source", id)
        pick = ""; group = "全部"; query = ""; search = false; manage = false; later = false
    }
    fun toggle(channel: Channel) {
        val key = channel.key
        favorite = if (key in favorite) favorite - key else favorite + key
        store.put("live.favorites", JSONArray(favorite.toList()))
    }
    fun tune(channel: Channel, line: Int? = null) {
        val chosenLine = (line ?: preferredLines[channel.key] ?: 0).coerceIn(0, (channel.urls.size - 1).coerceAtLeast(0))
        if (line != null) preferredLines[channel.key] = chosenLine
        val queue = if (channel in shown && shown.size > 1) shown else list
        model.play(LiveCodec.playback(channel,chosenLine,Broadcast(queue,source?.key.orEmpty(),epg)))
    }
    fun openFile() {
        runCatching { selectFile.launch(arrayOf("*/*")) }.onFailure { model.alert("系统没有文件选择器，可订阅直播链接或从仓库读取") }
    }
    BackHandler(activePage && (pick.isNotEmpty() || selected != null && !dual || search)) {
        if (pick.isNotEmpty()) pick = ""
        else if (!dual && selected != null) pick = ""
        else { search = false; query = ""; pick = ""; jump = null }
    }
    if (!layout.rail && source == null) {
        val state = rememberLazyListState()
        val scrolled by remember(state) { derivedStateOf {
            state.firstVisibleItemIndex > 0 || state.firstVisibleItemScrollOffset > 90
        } }
        val sky = LocalDaylight.current
        val surface = sky.unifiedHeaderSurface
        FollowHeader(model,Screen.Live,scrolled)
        Box(Modifier.fillMaxSize()) {
            FeedList(Modifier.fillMaxSize(),state,enabled=model.screen == Screen.Live,bottom=phoneDockClearance,
                contentPadding = PaddingValues(bottom = phoneDockClearance)) {
                item {
                    RoomCover("television","电视直播","M3U  ·  TXT  ·  JSON  ·  XMLTV",
                        mark = { BroadcastDate(now,it) },
                        footer = { CinemaButton("订阅直播链接",Icons.Outlined.AddLink) { validation = ""; adding = true } })
                }
                item {
                    Column(Modifier.padding(horizontal = layout.edge),verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Section("其他导入方式")
                        Panel {
                            RoomEntry("导入本地列表","选择 M3U、TXT 或 JSON 文件",Icons.Outlined.FolderOpen,LocalPositive.current) { openFile() }
                            RoomEntry("从仓库读取","导入包含直播频道的仓库",Icons.Outlined.Layers,palette.tertiary,true) { model.go(Screen.Sources) }
                        }
                        Text("频道支持收藏和快速换台。添加节目单后可查看播出进度，部分频道还支持回看。",
                            Modifier.padding(6.dp),style = typography.bodyMedium,color = palette.onSurfaceVariant)
                    }
                }
            }
            if (scrolled) {
                Column(Modifier.align(Alignment.TopCenter).fillMaxWidth()) {
                    Box(Modifier.fillMaxWidth().windowInsetsTopHeight(WindowInsets.safeDrawing).background(surface))
                    Box(Modifier.fillMaxWidth().height(10.dp).background(
                        Brush.verticalGradient(listOf(surface.copy(alpha = .78f), Color.Transparent))))
                }
            }
        }
    } else if (!layout.rail && source != null) {
        val last = remember(source) { if (store.flag("private")) "" else store.string("live.last." + source.key) }
        val prior = remember(list,last) { if (last.isBlank()) null else list.find { it.key == last } }
        val state = key(source.key,search) { rememberLazyListState() }
        val openGuide = { edited = override; editGuide = true }
        val focus = remember { FocusRequester() }
        LaunchedEffect(search,selected,activePage) { if (activePage && search && selected == null) focus.requestFocus() }
        val showAfter = later && !search && epg.isNotEmpty()
        val clock = prior?.let { ch -> programmes(ch).firstOrNull { now in it.start until it.end } }
        val numbers = remember(list) { list.mapIndexed { i,ch -> ch.key to (i+1) }.toMap() }
        val atTop by remember(state) { derivedStateOf { state.firstVisibleItemIndex == 0 } }
        val sky = LocalDaylight.current
        val surface = sky.unifiedHeaderSurface
        fun scrollToGroup() = scope.launch {
            val index = if (atTop || search || compact) 0 else 1
            if (layout.reduce) state.scrollToItem(index) else state.animateScrollToItem(index)
        }
        val onCanvas = selected != null || search || compact || !atTop
        FollowHeader(model,Screen.Live,onCanvas)
        Column(Modifier.fillMaxSize()) {
            if (selected != null || search) {
                Row(Modifier.fillMaxWidth().headerSurface(feather = 10.dp, divider = true)
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
                    .padding(horizontal = 10.dp,vertical = 4.dp),verticalAlignment = Alignment.CenterVertically) {
                    LensButton(Icons.Outlined.ChevronLeft,"返回",onCanvas=true) { if (selected != null) pick = "" else { search = false; query = "" } }
                    Text(if (selected == null) "搜索直播" else "节目单与线路",Modifier.weight(1f).padding(start = 12.dp),
                        style = typography.titleMedium,color = palette.onSurface)
                    LensButton(Icons.Outlined.EditCalendar,"设置节目单",onCanvas=true,action = openGuide)
                }
            } else if (compact) CompactStationBar(source.name,{ manage=true },{ group="全部"; search=true },
                { force++ },{ validation=""; adding=true })
            else Spacer(Modifier.fillMaxWidth().background(if (onCanvas) surface else ink)
                .windowInsetsTopHeight(WindowInsets.safeDrawing))
            if (search && selected == null) QuickSearch(query,"频道名或节目名",
                Modifier.padding(horizontal = layout.edge,vertical = 10.dp).fillMaxWidth().focusRequester(focus)) {
                query = it
                scope.launch { state.scrollToItem(0) }
            }
            if (selected != null) ProgrammeGuide(model,selected,programmes(selected),now,jump,openGuide) { tune(selected,it) }
            else FeedList(Modifier.fillMaxSize().consumeWindowInsets(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)),state,
                enabled=model.screen == Screen.Live,bottom=phoneDockClearance,tvBack=!search,
                contentPadding = PaddingValues(bottom = phoneDockClearance)) {
                if (!search && !compact) item("cover") {
                    RoomCover("television",prior?.name ?: "电视直播", when {
                        busy -> "正在更新频道"
                        clock != null -> "正在播出  ·  " + clock.title
                        prior != null -> "上次收看  ·  " + prior.group
                        list.isEmpty() -> ""
                        else -> "${list.size} 个频道  ·  $savedCount 个收藏"
                    },compact = true,mark = { BroadcastDate(now,it) },tools = {
                        LensButton(Icons.Outlined.Search,"搜索频道") { group = "全部";search = true }
                        LensButton(Icons.Outlined.Refresh,"刷新频道") { force++ }
                        LensButton(Icons.Outlined.Add,"添加直播源") { validation = ""; adding = true }
                    },footer = {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (prior != null) CinemaButton("继续收看",Icons.Outlined.PlayArrow) { tune(prior) }
                            CinemaButton(source.name,Icons.Outlined.ExpandMore,Modifier.weight(1f,false),active = prior == null) { manage = true }
                        }
                    })
                }
                stickyHeader("groups") {
                    Column(Modifier.fillMaxWidth().headerSurface(feather = 10.dp, divider = true)) {
                        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
                        if (list.isNotEmpty()) Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
                            CategoryStrip(groups,groups.indexOf(group),Modifier.weight(1f)) { group = groups[it]; scrollToGroup() }
                            if (!atTop && !search && !compact) Tool(Icons.Outlined.Search,"搜索频道") { group = "全部";search = true }
                        }
                    }
                }
                if (error.isNotEmpty()) item { Box(Modifier.padding(horizontal = layout.edge)) { Hint(error,"重新加载") { force++ } } }
                if (epgError.isNotEmpty()) item {
                    Text(epgError,Modifier.padding(horizontal = layout.edge),color = palette.onSurfaceVariant,style = typography.bodySmall)
                }
                if (compact && !search && prior != null) item("last-channel") {
                    Row(Modifier.fillMaxWidth().padding(horizontal=12.dp).heightIn(min=48.dp).focusRing().clip(radius)
                        .clickable { tune(prior) },verticalAlignment=Alignment.CenterVertically,
                        horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Outlined.PlayCircle,"继续收看",tint=palette.secondary)
                        Text("上次收看  "+prior.name,Modifier.weight(1f),style=typography.titleSmall,maxLines=1,overflow=TextOverflow.Ellipsis)
                    }
                }
                if (list.isNotEmpty()) item("time") {
                    val scale = androidx.compose.ui.platform.LocalDensity.current.fontScale
                    val narrow = layout.width < 324.dp * scale
                    Row(Modifier.fillMaxWidth().padding(start = if(narrow) layout.edge else 16.dp,end = 6.dp),verticalAlignment = Alignment.CenterVertically) {
                        if (!search && epg.isNotEmpty()) {
                            Box(Modifier.weight(1f)) {
                                Tags(listOf(if (compact) "直播中" else "正在播出", "接下来"),
                                    if (showAfter) 1 else 0) { later = it == 1 }
                            }
                        } else Text(if (search) "匹配 ${shown.size} 个频道" else source.name,Modifier.weight(1f),
                            style = typography.titleMedium,maxLines = 1,overflow = TextOverflow.Ellipsis)
                        if (!search && narrow) Tool(Icons.Outlined.EditCalendar,"节目单设置",openGuide)
                        else if (!search) TextButton(openGuide) {
                            Icon(Icons.Outlined.EditCalendar,null,Modifier.size(18.dp))
                            if (layout.width >= 380.dp && androidx.compose.ui.platform.LocalDensity.current.fontScale <= 1.2f)
                                Text(" 节目单设置") else Text(" 设置")
                        }
                    }
                }
                if (shown.isEmpty() && !busy && error.isEmpty()) item {
                    Box(Modifier.padding(horizontal = 18.dp)) {
                        Hint(if (group == "收藏" && query.isBlank()) "轻触频道旁的爱心即可收藏。" else "没有符合条件的频道。")
                    }
                }
                items(shown,key = { it.key }) { ch ->
                    val hit = match(ch)
                    val show = hit ?: programmes(ch).firstOrNull { if (showAfter) it.start > now else now in it.start until it.end }
                    ChannelRow(ch,numbers[ch.key] ?: 1,show,now,ch.key in favorite,ch.key == last,showAfter,
                        { tune(ch) },{ jump = show?.start; pick = ch.key },{ toggle(ch) })
                }
            }
        }
    } else {
        val split = dual
        val rows = key(source?.key,group,search) { rememberLazyListState() }
        val active = selected?.takeIf { it in shown } ?: if (split) shown.firstOrNull() else null
        val focus = remember { FocusRequester() }
        val guide = { edited = override; editGuide = true }
        val numbers = remember(list) { list.mapIndexed { i,ch -> ch.key to (i+1) }.toMap() }
        val mainList = active == null || split
        LaunchedEffect(search,mainList,activePage) {
            if (activePage && search && mainList) { withFrameNanos { }; runCatching { focus.requestFocus() } }
        }
        Column(Modifier.fillMaxSize().padding(horizontal = layout.edge)
            .padding(bottom=if(layout.tablet) 4.dp else 0.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min=54.dp), verticalAlignment = Alignment.CenterVertically) {
                if (!mainList) Tool(Icons.Outlined.ChevronLeft,"返回频道") { pick = "" }
                if (source == null) Text("电视直播",Modifier.weight(1f),style = typography.headlineMedium)
                else {
                    Row(Modifier.weight(1f).heightIn(min=48.dp).focusRing().clip(radius)
                        .clickable(role = Role.Button,onClickLabel="切换直播源") { manage = true },
                        horizontalArrangement=Arrangement.spacedBy(9.dp),verticalAlignment=Alignment.CenterVertically) {
                        Icon(Icons.Outlined.LiveTv,null,tint=palette.tertiary)
                        Text(source.name,Modifier.weight(1f,false),style=typography.titleLarge,maxLines=1,overflow=TextOverflow.Ellipsis)
                        Icon(Icons.Outlined.ExpandMore,"切换直播源",Modifier.size(19.dp))
                    }
                    if(split && !layout.tv && !search) {
                        Text(now.broadcastTime(),style=typography.titleLarge,fontFamily=LocalFonts.current.family("time"))
                        Spacer(Modifier.width(20.dp))
                    }
                    Tool(if(search) Icons.Outlined.SearchOff else Icons.Outlined.Search,if(search) "结束搜索" else "搜索频道") {
                        search = !search; query = ""; pick = ""
                        if(search) group = "全部"
                    }
                    Tool(Icons.Outlined.EditCalendar,"设置节目单",guide)
                    Tool(Icons.Outlined.Refresh,"刷新频道") { force++ }
                    Tool(Icons.Outlined.Add,"添加直播源") { adding=true; validation="" }
                }
            }
            if (source == null) {
                WideLiveWelcome(model,now,{ validation=""; adding=true },::openFile)
            } else {
                if (search && mainList) QuickSearch(query,"频道名或节目名",Modifier.fillMaxWidth().focusRequester(focus)) {
                    query = it; pick = ""
                    scope.launch { rows.scrollToItem(0) }
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (error.isNotEmpty()) Hint(error,"重新加载") { force++ }
                if (epgError.isNotEmpty()) Text(epgError, color=palette.onSurfaceVariant, style=typography.bodySmall)
                if (list.isNotEmpty() && mainList && !search) {
                    CategoryStrip(groups,groups.indexOf(group),Modifier.fillMaxWidth()) { group=groups[it]; pick=""; jump=null }
                }
                Row(Modifier.weight(1f).padding(top=4.dp),horizontalArrangement=Arrangement.spacedBy(layout.gap)) {
                    if (mainList) {
                        val size = if(split) Modifier.weight(if(layout.tv) .98f else .85f) else Modifier.fillMaxWidth()
                        FeedList(size.fillMaxHeight(),state=rows,viewport=Modifier.testTag("live-stations"),
                            enabled=model.screen == Screen.Live,tvBack=!search && (selected == null || dual),
                            contentPadding=PaddingValues(start=4.dp,end=4.dp,top=5.dp,bottom=18.dp),
                            verticalArrangement=Arrangement.spacedBy(6.dp)) {
                            if (shown.isEmpty() && list.isNotEmpty()) item {
                                Hint(if(group=="收藏") "选择频道旁的爱心即可收藏。" else "未找到匹配频道。")
                            }
                            items(shown,key = { it.key }) { ch ->
                                val slot = match(ch) ?: programmes(ch).firstOrNull { now in it.start until it.end }
                                val choose = { pick=ch.key; jump=slot?.start }
                                StationTile(ch,numbers[ch.key] ?: 1,slot,now,active==ch,ch.key in favorite,
                                    preview=if(layout.tv && split) choose else null,
                                    select={ if(layout.tv && split && (slot == null || now in slot.start until slot.end)) tune(ch) else choose() },
                                    play={ tune(ch) },favorite={ toggle(ch) })
                            }
                        }
                    }
                    if (active != null) {
                        Box(Modifier.weight(1.38f).fillMaxHeight().padding(bottom=14.dp)
                            .glass(largeRadius,Optic.Card).testTag("live-guide")) {
                            ProgrammeGuide(model,active,programmes(active),now,
                                if (active.key == pick) jump else null,guide) { tune(active,it) }
                        }
                    }
                }
            }
        }
    }
    if (manage) Form("切换直播源", { manage = false }) {
        all.forEach { item ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    Entry(item.name,if (item in local) "自行添加" else "来自仓库",
                        if (item == source) Icons.Outlined.CheckCircle else Icons.Outlined.LiveTv) { select(item) }
                }
                if (item in local) Tool(Icons.Outlined.DeleteOutline,"移除列表") { manage = false; remove = item }
            }
        }
        Action("添加直播列表",Icons.Outlined.Add) { manage = false; adding = true; validation = "" }
    }
    if (editGuide && source != null) Form("频道节目单", { editGuide = false }) {
        Text("只应用到「${source.name}」。留空时使用直播源提供的节目单。",style = typography.bodyMedium)
        Field("XMLTV 或 XMLTV.GZ 链接",edited,paste = true) { edited = it }
        val access = !LocalNetwork.address(edited) || localAccess("读取此节目单需要本地网络权限。")
        Action("保存并刷新",Icons.Outlined.Refresh,true,access && (edited.isBlank() || edited.trim().web())) {
            override = edited.trim()
            store.put("guide." + source.key,override)
            editGuide = false
            force++
        }
    }
    if (adding) Form("添加直播列表", { checking?.cancel(); adding = false }) {
        Field("名称（选填）", name, limit = 80) { name = it }
        Field("列表链接或 M3U、TXT、JSON 内容",input,lines = 2,limit = 65537,paste = true) {
            checking?.cancel()
            validation = ""
            input = it
        }
        Field("XMLTV 节目单（选填）", epgUrl) { epgUrl = it }
        if (validation.isNotBlank()) Text(validation, color = palette.error)
        val tooLong = input.length > 65536
        if (tooLong) Text("内容较长，请改用文件导入",color = palette.error)
        val address = input.trim()
        val link = address.web()
        val access = !LocalNetwork.address(epgUrl) || localAccess("读取此节目单需要本地网络权限。")
        val network = !link || !LocalNetwork.address(address) || localAccess("读取此直播列表需要本地网络权限。")
        val valid = checking == null && access && (epgUrl.isBlank() || epgUrl.trim().web())
        Action(if (checking != null) "正在读取频道…" else if (link) "添加链接" else "添加列表",
            Icons.Outlined.Add,true,address.isNotEmpty() && !tooLong && network && valid) {
            if (link) checkList(address) else checkList(pasted = address)
        }
        Action("从文件导入", Icons.Outlined.FolderOpen, enabled = valid) { openFile() }
        Action("从仓库导入多份列表",Icons.Outlined.Layers,enabled = checking == null) {
            adding = false
            model.go(Screen.Sources)
        }
    }
    remove?.let { item ->
        Confirm("移除直播列表？", item.name, "移除", { remove = null }) {
            store.put("live", JSONArray(store.array("live").objects().filterNot {
                it.text("url") == item.url && it.text("inline") == item.inline
            }))
            store.put("guide." + item.key,null)
            store.put("live.last." + item.key,null)
            changes++; remove = null; pick = ""
        }
    }
}
