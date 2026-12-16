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

private val sections = listOf(
    "观影" to listOf(Screen.PlayerSettings,Screen.Settings,Screen.Caption,Screen.Ai),
    "片源和设备" to listOf(Screen.Sources,Screen.Link,Screen.Cast,Screen.Widgets),
    "我的服务" to listOf(Screen.Server,Screen.Cloud,Screen.Bili,Screen.Downloads),
    "管理" to listOf(Screen.Data,Screen.About)
)

@Composable internal fun TabletRoom(model:CinemaModel, options:List<Preference>) {
    val layout = LocalLayout.current
    var filter by rememberSaveable { mutableStateOf("") }
    var searching by rememberSaveable { mutableStateOf(false) }
    val byPage = options.associateBy { it.page }
    val left = @Composable {
        Box(Modifier.fillMaxWidth().clip(largeRadius)) { ScreeningRoom(model,insetCard=true) { searching=true } }
        LinkCard(model)
    }
    BoxWithConstraints(Modifier.fillMaxSize().testTag("tablet-room").padding(horizontal=layout.edge)) {
        val split = maxWidth>=780.dp && maxWidth>=685.dp * LocalDensity.current.fontScale.coerceAtMost(1.32f)
        val side=(maxWidth*.392f).coerceIn(340.dp,500.dp)
        Row(Modifier.fillMaxSize(),horizontalArrangement=Arrangement.spacedBy(22.dp)) {
            if(split) Column(Modifier.width(side).fillMaxHeight().verticalScroll(rememberScrollState()),
                verticalArrangement=Arrangement.spacedBy(16.dp)) {
                CompositionLocalProvider(LocalLayout provides layout.copy(width=side)) { left() }
            }
            Column(Modifier.weight(1f)) {
                if(searching) Row(verticalAlignment=Alignment.CenterVertically) {
                    Field("查找设置",filter,Modifier.weight(1f),limit=70) { filter=it }
                    Tool(Icons.Outlined.Close,"结束搜索") { searching=false; filter="" }
                }
                LazyColumn(verticalArrangement=Arrangement.spacedBy(11.dp),
                    contentPadding=PaddingValues(bottom=12.dp)) {
                    if(!split && !searching) item("profile") { left() }
                    if (filter.isNotBlank() && options.none { it.page.title.contains(filter,true) || it.note.contains(filter,true) })
                        item("none") { Hint("没有符合条件的设置。") }
                    sections.forEachIndexed { group, (title,pages) ->
                        val fields=pages.mapNotNull { byPage[it] }.filter {
                            (searching || it.page!=Screen.Downloads && it.page!=Screen.Widgets) &&
                                (it.page.title.contains(filter,true) || it.note.contains(filter,true))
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
    val data = options.associateBy { it.page }
    val day = LocalDaylight.current
    val colors = listOf(day.lightTrack,day.tint,LocalPositive.current,palette.tertiary)
    var term by rememberSaveable { mutableStateOf("") }
    var search by rememberSaveable { mutableStateOf(false) }
    val room = LocalTvFocus.current
    val resume = remember { FocusRequester() }
    val destination = remember(model.screen) { room?.roomTarget }
    val paired = (layout.width-layout.safeTv*2)/LocalDensity.current.fontScale < 782.dp
    LaunchedEffect(model.screen, destination) {
        if (model.screen == Screen.Mine && destination!=null && room?.roomTarget==destination) {
            withFrameNanos { }
            withFrameNanos { }
            if (!runCatching { resume.requestFocus() }.getOrDefault(false)) room.top()
            room.roomTarget=null
        }
    }
    BackHandler(!search && room?.inHeader==false && model.screen==Screen.Mine) { room?.top() }
    val scope = remember { FocusRequester() }
    BackHandler(search) { term=""; search=false }
    Column(Modifier.fillMaxSize().testTag("tv-room").padding(horizontal=8.dp)) {
        if(search) {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Field("查找设置",term,Modifier.weight(1f).then(if(room!=null) Modifier.focusRequester(room.roomFirst) else Modifier).focusRequester(scope),limit=72) { term=it }
                Tool(Icons.Outlined.Close,"结束搜索") { term=""; search=false }
            }
            LaunchedEffect(Unit) { withFrameNanos {}; runCatching { scope.requestFocus() } }
        }
        LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(12.dp),contentPadding=PaddingValues(bottom=22.dp)) {
            if (term.isNotBlank() && options.none { it.page.title.contains(term,true) || it.note.contains(term,true) })
                item { Hint("没有符合条件的设置。") }
            sections.forEachIndexed { g,(title,pages) ->
                val items = pages.mapNotNull { data[it] }.filter { it.page.title.contains(term,true) || it.note.contains(term,true) }
                if(items.isEmpty()) return@forEachIndexed
                item(title) {
                    Row(verticalAlignment=Alignment.CenterVertically,modifier=Modifier.fillMaxWidth().heightIn(min=40.dp)) {
                        Text(title,Modifier.weight(1f),style=typography.titleLarge)
                        if(g==0 && !search) Tool(Icons.Outlined.Search,"查找设置") { search=true }
                    }
                }
                val perRow = if (paired && items.size>2 && items.size!=3) 2 else items.size.coerceIn(1,4)
                items.chunked(perRow).forEachIndexed { block,group ->
                    item("$title$block") {
                        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Max).padding(horizontal=5.dp),horizontalArrangement=Arrangement.spacedBy(16.dp)) {
                            group.forEach { option ->
                                var hot by remember { mutableStateOf(false) }
                                val tint = colors[g]
                                val fill = if(hot) palette.onSurface else palette.surface.copy(.63f)
                                val text = if(hot) palette.surface else palette.onSurface
                                val tile = Modifier.weight(1f).fillMaxHeight().heightIn(min=if(paired) 92.dp else 121.dp)
                                    .then(if (room!=null && !search && g==0 && block==0 && group.first()==option) Modifier.focusRequester(room.roomFirst) else Modifier)
                                    .then(if(destination==option.page) Modifier.focusRequester(resume) else Modifier)
                                    .onFocusChanged { hot=it.isFocused }
                                    .focusRing(radius,Optic.Card).clip(radius).background(fill)
                                    .background(Brush.linearGradient(listOf(tint.copy(if(hot) .25f else .11f),Color.Transparent)))
                                    .clickable(role=Role.Button) { room?.roomTarget=option.page; model.go(option.page) }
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
