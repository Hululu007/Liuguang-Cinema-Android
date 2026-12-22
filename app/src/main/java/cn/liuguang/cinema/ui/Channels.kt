package cn.liuguang.cinema.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.pager.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.activity.compose.BackHandler
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.*
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import kotlinx.coroutines.flow.drop
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.widgets.*
import kotlinx.coroutines.*
import kotlin.math.abs

@Composable fun Channels(model: CinemaModel) {
    val store = model.store
    val installed = if (model.showing(Screen.Channel)) store.string("widgets") else null
    val library = remember(store,installed) { if (installed == null) emptyList() else WidgetEngine.installed(store) }
    val layout = LocalLayout.current
    var boards by remember { mutableStateOf(Board.load(store)) }
    var current by remember { mutableStateOf(store.string("board.active")) }
    val board = boards.find { it.id == current } ?: boards.firstOrNull()
    var manage by remember { mutableStateOf(false) }
    var edit by remember { mutableStateOf<Shelf?>(null) }
    var drop by remember { mutableStateOf<Board?>(null) }
    var rearrange by remember { mutableStateOf(false) }
    var version by remember { mutableIntStateOf(0) }
    fun persist(items: List<Board>, active: String = board?.id.orEmpty()) {
        Board.save(store,items)
        boards = items; current = active; store.put("board.active",active)
    }
    fun set(rows: List<Shelf>) {
        if (board != null) persist(boards.map { if (it.id == board.id) it.copy(shelves = rows) else it })
    }
    fun move(i: Int, target: Int) {
        if (board == null || target !in board.shelves.indices || i == target) return
        val data = board.shelves.toMutableList()
        data.add(target,data.removeAt(i))
        set(data)
    }
    val tv = LocalTvFocus.current
    LaunchedEffect(tv?.channelMenu) {
        if (tv?.channelMenu==true && model.screen==Screen.Channel) {
            tv.channelMenu=false
            manage=true
        }
    }
    val compact = layout.width < 350.dp * LocalDensity.current.fontScale
    val spacious = layout.rail && layout.width - layout.safeTv*2 >= 795.dp * LocalDensity.current.fontScale.coerceAtMost(1.16f)
    BackHandler(model.screen == Screen.Channel && (rearrange || tv != null && !tv.inHeader)) {
        if (rearrange) rearrange = false else tv?.top()
    }
    val remote = Modifier.tvRelease(board?.id,enabled=tv != null && model.screen==Screen.Channel && !manage) {
        manage = true
    }
    val layoutTools = @Composable {
        if (compact) Tool(if (rearrange) Icons.Outlined.Done else Icons.Outlined.Tune,
            if (rearrange) "完成" else "调整布局") { rearrange = !rearrange }
        else TextButton({ rearrange = !rearrange },Modifier.focusRing(controlRadius)) { Text(if (rearrange) "完成" else "调整布局") }
        Tool(Icons.Outlined.Add,"添加小部件") {
            if (board!=null && board.shelves.size < 24) edit = Shelf("继续观看","history")
            else model.alert("每个频道最多添加 24 个小部件")
        }
    }
    Column(Modifier.fillMaxSize().testTag("channel-page").then(remote)) {
        Row(Modifier.fillMaxWidth().padding(horizontal=layout.edge,vertical=5.dp).heightIn(min=52.dp),
            verticalAlignment=Alignment.CenterVertically, horizontalArrangement=Arrangement.spacedBy(if (compact) 0.dp else 6.dp)) {
            Text(if (spacious && board!=null) board.title else if(compact) "频道" else "我的频道", Modifier.weight(1f), style=if(compact) typography.titleLarge else typography.headlineMedium,
                maxLines=1, overflow=TextOverflow.Ellipsis)
            Row(Modifier.then(if(tv==null) Modifier else Modifier.focusProperties { up=tv.tab }.focusGroup()),
                verticalAlignment=Alignment.CenterVertically, horizontalArrangement=Arrangement.spacedBy(if (layout.rail) 10.dp else 0.dp)) {
                Box(Modifier.testTag("channel-tools").then(if (tv==null) Modifier else Modifier.focusRequester(tv.channelTools))) {
                    if (layout.rail) Action("管理频道",Icons.Outlined.Settings) { manage=true }
                    else Tool(Icons.Outlined.Settings,"管理频道") { manage = true }
                }
                if (layout.rail) Action("组件库",Icons.Outlined.Widgets) { model.go(Screen.Widgets) }
                else Tool(Icons.Outlined.Widgets,"组件库") { model.go(Screen.Widgets) }
                if(spacious && board!=null) layoutTools()
                Tool(Icons.Outlined.Refresh,"刷新片单") { version++ }
            }
        }
        Column(Modifier.fillMaxSize().padding(horizontal = layout.edge)) {
            if (board == null) Hint("还没有频道。创建一个空白频道，或直接添加流光放映室。","管理频道") { manage = true }
            else {
                if (boards.size > 1) Tags(boards.map { it.title },boards.indexOf(board)) {
                    current = boards[it].id; store.put("board.active",current)
                }
                if (!spacious) Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(board.title,Modifier.weight(1f),style = if(compact) typography.titleMedium else typography.titleLarge,
                        maxLines = if(compact) 2 else 1,overflow = TextOverflow.Ellipsis)
                    layoutTools()
                }
                if (board.shelves.isEmpty()) Hint("先选择本地记录、收藏或已安装组件的片单。","添加小部件") { edit = Shelf("继续观看","history") }
                val state = key(board.id) { rememberLazyListState() }
                LaunchedEffect(state) {
                    snapshotFlow { model.reselect }.drop(1).collect {
                        if (model.showing(Screen.Channel) && board.shelves.isNotEmpty()) {
                            if (layout.reduce) state.scrollToItem(0) else state.animateScrollToItem(0)
                        }
                    }
                }
                val paired = spacious && !rearrange && board.shelves.size >= 2 &&
                    board.shelves[0].style == 5 && board.shelves[1].style == 7
                val doubleHeight = if(layout.tv) (layout.height * .43f).coerceIn(212.dp,326.dp)
                                   else (layout.width * .253f).coerceIn(216.dp,316.dp)
                val renderShelf = @Composable { i:Int, shelf:Shelf, height:Dp? ->
                    Column {
                        Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
                            if (rearrange && !layout.tv) Box(Modifier.size(44.dp).pointerInput(board,i) {
                                var delta = 0f
                                detectDragGesturesAfterLongPress(onDragStart = { delta = 0f }, onDragEnd = {
                                    if (abs(delta) > 34.dp.toPx()) move(i,if (delta > 0) i+1 else i-1)
                                }) { change, amount -> change.consume(); delta += amount.y }
                            },contentAlignment = Alignment.Center) { Icon(Icons.Outlined.DragHandle,"长按上下拖动排序") }
                            Text(shelf.title,Modifier.weight(1f),style = typography.titleMedium,maxLines = 1,overflow = TextOverflow.Ellipsis)
                            if (rearrange) {
                                if (i > 0) Tool(Icons.Outlined.ArrowUpward,"上移") { move(i,i-1) }
                                if (i+1 < board.shelves.size) Tool(Icons.Outlined.ArrowDownward,"下移") { move(i,i+1) }
                            }
                            Tool(if (rearrange) Icons.Outlined.Edit else Icons.Outlined.MoreHoriz,"编辑小部件") { edit = shelf }
                        }
                        if (rearrange) {
                            Text(Shelf.styles[shelf.style] + " · " + listOf("小","中","大")[shelf.size], color = palette.onSurfaceVariant)
                            HorizontalDivider(Modifier.padding(top = 10.dp))
                        } else ShelfData(model,shelf,library,version,height) { edit = shelf }
                    }
                }
                val localArt = board.shelves.any { it.widget.isEmpty() && it.module in setOf("spotlight","pair","cities") }
                CinemaIllustrations(localArt) {
                    FeedList(state=state,enabled=model.screen == Screen.Channel && !rearrange,bottom=phoneDockClearance,
                        verticalArrangement=Arrangement.spacedBy(layout.gap),
                        contentPadding=PaddingValues(bottom=phoneDockClearance)) {
                        if (paired) item("paired-"+board.id) {
                            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(layout.gap)) {
                                for (i in 0..1) key(board.shelves[i].id) {
                                    Box(Modifier.weight(if(i==0) .552f else .448f)) { renderShelf(i,board.shelves[i],doubleHeight) }
                                }
                            }
                        }
                        val skip = if(paired) 2 else 0
                        items(board.shelves.size-skip,key={ board.shelves[it+skip].id }) { offset ->
                            val i = offset+skip
                            renderShelf(i,board.shelves[i],null)
                        }
                    }
                }
            }
        }
    }
    if (manage) {
        var name by remember { mutableStateOf("") }
        Form("管理频道",{ manage = false }) {
            Field("频道名称",name,limit = 60) { name = it }
            Buttons {
                Action("新建",Icons.Outlined.Add,true,boards.size < 24 && name.isNotBlank()) {
                    val value = Board(name.trim(),emptyList())
                    persist(boards + value,value.id); manage = false
                }
                Action("添加放映室",enabled = boards.size < 24) {
                    val value = Board.cinema(name.trim().ifBlank { "流光放映室" })
                    persist(boards + value,value.id); manage = false
                }
            }
            boards.forEach { value ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { Entry(value.title,"${value.shelves.size} 个小部件", Icons.Outlined.Dashboard) {
                        current = value.id; store.put("board.active",current); manage = false
                    } }
                    if (name.isNotBlank()) Tool(Icons.Outlined.DriveFileRenameOutline,"使用新名称") {
                        persist(boards.map { if (it.id == value.id) it.copy(title = name.trim()) else it })
                        name = ""
                    }
                    Tool(Icons.Outlined.DeleteOutline,"删除频道") { drop = value; manage = false }
                }
            }
        }
    }
    drop?.let { value ->
        Confirm("删除频道？","将删除「${value.title}」的布局，保留所有组件。","删除",{ drop = null }) {
            val next = boards.filterNot { it.id == value.id }
            persist(next,next.firstOrNull()?.id.orEmpty()); drop = null
        }
    }
    edit?.let { value ->
        if (board == null) return@let
        val existing = board.shelves.any { it.id == value.id }
        EditShelf(value,existing,library,{ edit = null }) { next ->
            set(when {
                next == null -> board.shelves.filterNot { it.id == value.id }
                existing -> board.shelves.map { if (it.id == value.id) next else it }
                else -> board.shelves + next
            })
            edit = null
        }
    }
}

@Composable private fun EditShelf(original: Shelf, existing: Boolean, library: List<Widget>, dismiss: () -> Unit, save: (Shelf?) -> Unit) {
    var shelf by remember(original) { mutableStateOf(original) }
    val sources = library.filter { it.modules.any { m -> m.type != "search" } }
    val widget = sources.find { it.id == shelf.widget }
    val modules = widget?.modules.orEmpty().filter { it.type != "search" }
    val selected = modules.find { it.id == shelf.module }
    val local = Shelf.local.keys.toList()
    Form(if (existing) "编辑小部件" else "添加小部件",dismiss) {
        Field("标题",shelf.title,limit = 60) { shelf = shelf.copy(title = it) }
        Text("数据源",style = typography.titleMedium)
        Tags(listOf("本机") + sources.map { it.name },if (shelf.widget.isEmpty()) 0 else sources.indexOf(widget)+1) {
            val w = sources.getOrNull(it-1)
            val m = w?.modules?.firstOrNull { m -> m.type != "search" }
            shelf = shelf.copy(widget = w?.id.orEmpty(),module = m?.id ?: "history",digest = w?.digest.orEmpty(),params = emptyMap(),
                title = if (existing) shelf.title else m?.title ?: "继续观看")
        }
        if (shelf.widget.isBlank()) Tags(Shelf.local.values.toList(),local.indexOf(shelf.module)) {
            shelf = shelf.copy(module = local[it],title = if (existing) shelf.title else Shelf.local.getValue(local[it]))
        } else if (widget == null) Text("已移除原组件，请重新选择。",color = palette.error)
        else {
            Tags(modules.map { it.title },modules.indexOf(selected)) {
                val next = modules[it]
                shelf = shelf.copy(module = next.id,title = if (existing) shelf.title else next.title,params = emptyMap())
            }
            if (selected != null) WidgetFields(selected,shelf.params,true) { shelf = shelf.copy(params = it) }
            if (shelf.digest != widget.digest) Text("组件版本已改变。保存将确认使用 ${widget.version}。")
        }
        Text("卡片布局",style = typography.titleMedium)
        Tags(Shelf.styles,shelf.style) { shelf = shelf.copy(style = it) }
        Text("尺寸",style = typography.titleMedium)
        Tags(listOf("小","中","大"),shelf.size) { shelf = shelf.copy(size = it) }
        Toggle("显示副标题",checked = shelf.subtitle) { shelf = shelf.copy(subtitle = it) }
        Toggle("显示序号",checked = shelf.numbered) { shelf = shelf.copy(numbered = it) }
        Buttons {
            Action("保存",Icons.Outlined.Check,true,shelf.title.isNotBlank() && (shelf.widget.isBlank() || selected != null)) {
                val filters = selected?.form(shelf.params,true).orEmpty().filterKeys { name ->
                    selected?.fields?.any { it.name == name && it.extras.isNotEmpty() } == true
                }
                save(shelf.copy(digest = widget?.digest.orEmpty(),params = filters))
            }
            if (existing) Action("移除小部件", Icons.Outlined.DeleteOutline) { save(null) }
        }
    }
}

@Composable private fun ShelfData(model: CinemaModel, shelf: Shelf, library: List<Widget>, revision: Int, pairedHeight: Dp?, edit: () -> Unit) {
    val context = LocalContext.current
    val widget = library.find { it.id == shelf.widget && it.digest == shelf.digest }
    val module = widget?.modules?.find { it.id == shelf.module && it.type != "search" }
    var rows by remember(shelf) { mutableStateOf<List<WidgetRow>?>(null) }
    var error by remember(shelf) { mutableStateOf("") }
    var category by remember { mutableStateOf<WidgetRow?>(null) }
    var target by remember { mutableStateOf<Pair<Module,Map<String,String>>?>(null) }
    val shown = model.showing(Screen.Channel)
    val local = shelf.widget.isEmpty()
    val refresh = if (local && shelf.module !in listOf("history","favorites")) true else shown
    LaunchedEffect(shelf,revision,target,refresh,widget) {
        if (!refresh) return@LaunchedEffect
        error = ""
        try {
            rows = if (shelf.widget.isEmpty()) Shelf.offline(shelf.module,model.store)
            else if (widget == null || module == null) throw UserProblem("来源已移除或版本更新，请编辑后重新确认。")
            else {
                val m = target?.first ?: module
                val params = if (target == null) m.form(shelf.params,true) else m.form(target!!.second,false)
                WidgetEngine.run(context,widget,m,params)
            }
        } catch (ex: Exception) { if (ex is CancellationException) throw ex else error = ex.forUser() }
    }
    if (target != null) TextButton({ target = null }) { Text("返回分类") }
    val data = rows
    when {
        error.isNotEmpty() -> Hint(error,"编辑小部件",edit)
        data == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
        data.isEmpty() -> Hint("这个栏目暂时没有内容。")
        else -> ShelfLayout(shelf,data,pairedHeight) { row ->
            if (row.category) category = row
            else if (row.film.site == "widget") model.searchFor(row.film.name,"")
            else model.open(row.film)
        }
    }
    category?.let { entry -> if (widget != null) CategoryForm(widget,entry,{ category = null }) {
        target = it to entry.params; category = null
    } }
}

@Composable private fun ShelfLayout(shelf: Shelf, data: List<WidgetRow>, pairedHeight:Dp?, open: (WidgetRow) -> Unit) {
    val width = listOf(116,150,186)[shelf.size].dp
    val layout = LocalLayout.current
    fun film(i: Int): Film {
        val original = data[i].film
        return original.copy(name = (if (shelf.numbered) "${i+1}  " else "") + original.name,
            remark = if (shelf.subtitle) original.remark else "",year = if (shelf.subtitle) original.year else "")
    }
    if (shelf.style >= 5) {
        val perPage = if (shelf.style==7) minOf(data.size,if(layout.wide && pairedHeight==null) 4 else 2) else 1
        val pages = (data.size+perPage-1)/perPage
        val pager = rememberPagerState { pages }
        val scope = rememberCoroutineScope()
        val height = pairedHeight ?: listOf(178,222,272)[shelf.size].dp
        fun stepPage(d: Int) {
            if (pages <= 1) return
            scope.launch {
                val index = Math.floorMod(pager.currentPage + d, pages)
                if (layout.reduce) pager.scrollToPage(index) else pager.animateScrollToPage(index)
            }
        }
        val pagerKeys = if (!layout.tv || pages <= 1) Modifier else Modifier.onPreviewKeyEvent { event ->
            if (event.type != androidx.compose.ui.input.key.KeyEventType.KeyDown) false
            else when (event.nativeKeyEvent.keyCode) {
                android.view.KeyEvent.KEYCODE_DPAD_LEFT -> if (shelf.style != 7) { stepPage(-1); true } else false
                android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> if (shelf.style != 7) { stepPage(1); true } else false
                else -> false
            }
        }
        HorizontalPager(pager,Modifier.fillMaxWidth().then(pagerKeys),pageSpacing = 12.dp) { i ->
            val item = film(i)
            val action = { open(data[i]) }
            when (shelf.style) {
                5 -> Hero(item,Modifier.fillMaxWidth().height(height),if (item.site == "widget") "搜索片源" else "打开",action)
                6 -> Row(Modifier.height(height).fillMaxWidth().focusRing(largeRadius,Optic.Card).clip(largeRadius).glass(largeRadius,Optic.Card)
                    .clickable(onClick = action),verticalAlignment = Alignment.CenterVertically) {
                    Artwork(item,false,Modifier.fillMaxWidth(.42f).fillMaxHeight())
                    Column(Modifier.weight(1f).padding(15.dp),verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(item.name,style = typography.titleLarge,maxLines = 2)
                        Text(item.subtitle,style = typography.bodyMedium,maxLines = 2)
                        Text(item.description,style = typography.bodySmall,maxLines = 2,overflow = TextOverflow.Ellipsis)
                    }
                }
                else -> {
                    val count = minOf(perPage,data.size-i*perPage)
                    Row(Modifier.height(height).fillMaxWidth(),horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        repeat(count) { d ->
                            val index = i*perPage+d
                            Box(Modifier.weight(1f).fillMaxHeight().focusRing(radius,Optic.Card).clip(radius).clickable { open(data[index]) }) {
                                Artwork(film(index),false,Modifier.fillMaxSize())
                                Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(androidx.compose.ui.graphics.Color.Black.copy(.58f)).padding(12.dp)) {
                                    Text(film(index).name,style = typography.titleMedium,color = androidx.compose.ui.graphics.Color.White,maxLines = 2,overflow = TextOverflow.Ellipsis)
                                    if (shelf.subtitle) Text(film(index).subtitle,color = androidx.compose.ui.graphics.Color.White,style = typography.labelMedium,maxLines = 1)
                                }
                            }
                        }
                    }
                }
            }
        }
        if (pages > 1) Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.Center) {
            fun step(d: Int) { scope.launch {
                val index = Math.floorMod(pager.currentPage+d,pages)
                if (layout.reduce) pager.scrollToPage(index) else pager.animateScrollToPage(index)
            } }
            Tool(Icons.AutoMirrored.Outlined.KeyboardArrowLeft,"上一张") { step(-1) }
            Text("${pager.currentPage + 1} / $pages",style = typography.labelMedium)
            Tool(Icons.AutoMirrored.Outlined.KeyboardArrowRight,"下一张") { step(1) }
        }
    } else LazyRow(horizontalArrangement = Arrangement.spacedBy(layout.gap)) {
        items(data.size) { i ->
            val value = film(i)
            when (shelf.style) {
                0, 1 -> Poster(value,Modifier.width(if (shelf.style == 0) width*1.62f else width),wide = shelf.style == 0) { open(data[i]) }
                2 -> Row(Modifier.width(width*2.15f).focusRing(radius,Optic.Card).clip(radius).clickable { open(data[i]) },verticalAlignment = Alignment.CenterVertically) {
                    Artwork(value,false,Modifier.width(width*.7f).height(width))
                    Column(Modifier.weight(1f).padding(12.dp)) {
                        Text(value.name,style = typography.titleMedium,maxLines = 2)
                        Text(value.subtitle,style = typography.bodySmall,maxLines = 2)
                    }
                }
                3 -> Column(Modifier.width(width).focusRing(radius,Optic.Card).clip(radius).clickable { open(data[i]) }) {
                    Artwork(value,false,Modifier.size(width))
                    Text(value.name,style = typography.titleMedium,maxLines = 1,overflow = TextOverflow.Ellipsis)
                    if (shelf.subtitle) Text(value.subtitle,style = typography.bodySmall,maxLines = 1)
                }
                else -> Box(Modifier.width(width*2)) { Panel { Entry(value.name,value.subtitle,Icons.Outlined.FormatListNumbered) { open(data[i]) } } }
            }
        }
    }
}
