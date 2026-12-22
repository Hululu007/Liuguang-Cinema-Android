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
import kotlinx.coroutines.delay

private val sections = SettingsDirectory.groups

@Composable internal fun TabletRoom(model:CinemaModel, options:List<Preference>) {
    val layout = LocalLayout.current
    var filter by rememberSaveable { mutableStateOf("") }
    var searching by rememberSaveable { mutableStateOf(false) }
    val byPage = options.mapNotNull { SettingsDirectory.result(it,filter) }.associateBy { it.page }
    val left = @Composable {
        Box(Modifier.fillMaxWidth().clip(largeRadius)) { ScreeningRoom(model,insetCard=true) { searching=true } }
        LinkCard(model)
    }
    BoxWithConstraints(Modifier.fillMaxSize().testTag("tablet-room").padding(horizontal=layout.edge)) {
        val split = maxWidth>=780.dp && maxWidth>=685.dp * LocalDensity.current.fontScale.coerceAtMost(1.32f)
        val side=(maxWidth*.392f).coerceIn(340.dp,500.dp)
        Row(Modifier.fillMaxSize(),horizontalArrangement=Arrangement.spacedBy(22.dp)) {
            if(split) FeedColumn(Modifier.width(side).fillMaxHeight(),enabled=model.screen == Screen.Mine,
                verticalArrangement=Arrangement.spacedBy(16.dp)) {
                CompositionLocalProvider(LocalLayout provides layout.copy(width=side)) { left() }
            }
            Column(Modifier.weight(1f)) {
                if(searching) Row(verticalAlignment=Alignment.CenterVertically) {
                    Field("查找设置",filter,Modifier.weight(1f),limit=70) { filter=it }
                    Tool(Icons.Outlined.Close,"结束搜索") { searching=false; filter="" }
                }
                FeedList(enabled=model.screen == Screen.Mine,verticalArrangement=Arrangement.spacedBy(11.dp),
                    contentPadding=PaddingValues(bottom=12.dp)) {
                    if(!split && !searching) item("profile") { left() }
                    if (filter.isNotBlank() && byPage.isEmpty())
                        item("none") { Hint("没有符合条件的设置。") }
                    sections.forEachIndexed { group, (title,pages) ->
                        val fields=pages.mapNotNull { byPage[it] }.filter {
                            searching || it.page !in SettingsDirectory.shortcuts
                        }
                        if(fields.isNotEmpty()) item(title) {
                            Column(verticalArrangement=Arrangement.spacedBy(9.dp)) {
                                Section(title)
                                Panel { fields.forEachIndexed { i,p -> SettingRow(model,p,group+i) } }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable internal fun TvRoom(model:CinemaModel, options:List<Preference>) {
    val layout = LocalLayout.current
    val day = LocalDaylight.current
    val colors = listOf(day.lightTrack,day.tint,LocalPositive.current,palette.tertiary)
    var term by rememberSaveable { mutableStateOf("") }
    val data = options.mapNotNull { SettingsDirectory.result(it,term,tv=true) }.associateBy { it.page }
    var search by rememberSaveable { mutableStateOf(false) }
    val room = LocalTvFocus.current
    val resume = remember { FocusRequester() }
    val destination = remember(model.screen) { room?.roomTarget }
    val paired = (layout.width-layout.safeTv*2)/LocalDensity.current.fontScale < 782.dp
    val list = rememberLazyListState()
    val columns = if (paired) 2 else 4
    val groups = sections.map { (title,pages) -> title to pages.mapNotNull { data[it] } }
    val searchButton = remember { FocusRequester() }
    var returnToSearch by remember { mutableStateOf(false) }
    fun closeSearch() { term=""; search=false; returnToSearch=true }
    LaunchedEffect(model.screen, destination, paired, returnToSearch) {
        if (model.screen != Screen.Mine) return@LaunchedEffect
        if (returnToSearch) {
            list.scrollToItem(0)
            withFrameNanos { }
            if (!search && !runCatching { searchButton.requestFocus() }.getOrDefault(false)) room?.top()
            returnToSearch=false
            return@LaunchedEffect
        }
        if (destination!=null && room?.roomTarget==destination) {
            withFrameNanos { }
            // A font-size change or a narrower window can move the old card
            // out of the lazy viewport. Mount its row before restoring focus.
            var row = 0
            for ((_,cards) in groups) {
                if (cards.isEmpty()) continue
                row++ // Section title.
                val target = cards.indexOfFirst { it.page == destination }
                if (target >= 0) {
                    val index = row + target/columns
                    if (list.layoutInfo.visibleItemsInfo.none { it.index == index }) list.scrollToItem(index)
                    break
                }
                row += (cards.size+columns-1)/columns
            }
            withFrameNanos { }
            if (!runCatching { resume.requestFocus() }.getOrDefault(false)) room.top()
            room.roomTarget=null
        }
    }
    BackHandler(!search && room?.inHeader==false && model.screen==Screen.Mine) { room?.top() }
    val scope = remember { FocusRequester() }
    BackHandler(search && model.screen==Screen.Mine) { closeSearch() }
    Column(Modifier.fillMaxSize().testTag("tv-room").padding(horizontal=8.dp)) {
        if(search) {
            val focusManager = LocalFocusManager.current
            val keyboard = LocalSoftwareKeyboardController.current
            Row(verticalAlignment=Alignment.CenterVertically) {
                Field("查找设置",term,Modifier.weight(1f).then(if(room!=null) Modifier.focusRequester(room.roomFirst) else Modifier)
                    .focusRequester(scope).onPreviewKeyEvent { event ->
                        if (event.key == Key.DirectionDown && event.type == KeyEventType.KeyDown) {
                            keyboard?.hide()
                            focusManager.moveFocus(FocusDirection.Down)
                            true
                        } else false
                    },limit=72) { term=it }
                Tool(Icons.Outlined.Close,"结束搜索") { closeSearch() }
            }
            LaunchedEffect(Unit) {
                if (model.screen==Screen.Mine && room?.roomTarget==null) {
                    withFrameNanos {}
                    runCatching { scope.requestFocus() }
                }
            }
        }
        FeedList(Modifier.weight(1f),state=list,enabled=model.screen == Screen.Mine && !search,
            verticalArrangement=Arrangement.spacedBy(12.dp),contentPadding=PaddingValues(bottom=22.dp)) {
            if (term.isNotBlank() && data.isEmpty())
                item { Hint("没有符合条件的设置。") }
            groups.forEachIndexed { g,(title,items) ->
                if(items.isEmpty()) return@forEachIndexed
                item(title) {
                    Row(verticalAlignment=Alignment.CenterVertically,modifier=Modifier.fillMaxWidth().heightIn(min=40.dp)) {
                        Text(title,Modifier.weight(1f),style=typography.titleLarge)
                        if(g==0 && !search) Tool(Icons.Outlined.Search,"查找设置",Modifier.focusRequester(searchButton)) { search=true }
                    }
                }
                val perRow = items.size.coerceIn(1,columns)
                items.chunked(perRow).forEachIndexed { block,group ->
                    item("$title$block") {
                        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Max).padding(horizontal=5.dp),horizontalArrangement=Arrangement.spacedBy(16.dp)) {
                            group.forEach { option ->
                                var hot by remember { mutableStateOf(false) }
                                val tint = colors[g % colors.size]
                                val fill = if(hot) palette.onSurface else palette.surface.copy(.63f)
                                val text = if(hot) palette.surface else palette.onSurface
                                val tile = Modifier.weight(1f).fillMaxHeight().heightIn(min=if(paired) 92.dp else 121.dp)
                                    .then(if (room!=null && !search && g==0 && block==0 && group.first()==option) Modifier.focusRequester(room.roomFirst) else Modifier)
                                    .then(if(destination==option.page) Modifier.focusRequester(resume) else Modifier)
                                    .focusProperties {
                                        if (g==0 && block==0 && !search && list.firstVisibleItemIndex==0) up=searchButton
                                    }
                                    .onFocusChanged { hot=it.isFocused }
                                    .focusRing(radius,Optic.Card).clip(radius).background(fill)
                                    .background(Brush.linearGradient(listOf(tint.copy(if(hot) .25f else .11f),Color.Transparent)))
                                    .menuAction { room?.roomTarget=option.page; option.open(model) }
                                    .padding(horizontal=15.dp,vertical=13.dp)
                                val icon = @Composable { Icon(option.icon,null,Modifier.size(28.dp),tint=if(hot) text else palette.secondary) }
                                val label = @Composable {
                                    Text(option.page.title,color=text,style=typography.titleMedium,maxLines=2,overflow=TextOverflow.Ellipsis)
                                    Text(option.note,color=text.copy(.82f),style=typography.bodySmall,maxLines=2,overflow=TextOverflow.Ellipsis)
                                }
                                if(paired && perRow<=2) Row(tile,verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(13.dp)) {
                                    icon()
                                    Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(4.dp)) { label() }
                                } else Column(tile,verticalArrangement=Arrangement.spacedBy(5.dp)) {
                                    icon()
                                    label()
                                }
                            }
                            repeat(perRow-group.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                }
            }
        }
    }
}
