package cn.liuguang.cinema.ui

import android.view.KeyEvent as NativeKey
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.automirrored.outlined.PlaylistPlay
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.data.*

private data class Shortcut(val page: Drawer, val title: String, val icon: ImageVector)

/** Reuse the same actions on every device. The TV keeps two directional
 * columns, touch targets reflow around the actual drawer and text size. */
@Composable internal fun PlaybackShortcuts(state: Overlay, item: Playback) {
    val layout = LocalLayout.current
    val buttons = buildList {
        add(Shortcut(Drawer.Tracks, if (item.audio) "音轨" else "清晰度",Icons.Outlined.Tune))
        if (!item.live && !state.engine.rollingWindow) add(Shortcut(Drawer.Speed,"倍速",Icons.Outlined.Speed))
        if (item.hasChoices) add(Shortcut(Drawer.Episodes,if (item.live) "频道" else "选集",Icons.AutoMirrored.Outlined.PlaylistPlay))
        add(Shortcut(Drawer.Text,if (item.audio) "歌词" else "字幕弹幕",Icons.Outlined.ClosedCaption))
        if (state.canSwitch(item)) add(Shortcut(Drawer.Sources,"换源",Icons.Outlined.SwapHoriz))
        add(Shortcut(Drawer.Schedule,"定时循环",Icons.Outlined.Bedtime))
        add(if (item.cast != null) Shortcut(Drawer.Cast,"管理投屏",Icons.Outlined.CastConnected)
            else Shortcut(Drawer.Cast,"投屏",Icons.Outlined.Cast))
        add(if (item.audio) Shortcut(Drawer.Video,"播放核心",Icons.Outlined.GraphicEq)
            else Shortcut(Drawer.Video,"画面解码",Icons.Outlined.DisplaySettings))
        add(Shortcut(Drawer.Tools,"播放工具",Icons.Outlined.Build))
        if (layout.tv) add(Shortcut(Drawer.Info,"媒体信息",Icons.Outlined.Info))
    }
    val entry = remember { FocusRequester() }
    val page = buttons.firstOrNull { it.page == state.menuReturn }?.page ?: Drawer.Tracks
    LaunchedEffect(page,layout.tv) {
        if (layout.tv && state.drawer == Drawer.More) entry.requestFocus()
    }
    val font = LocalDensity.current.fontScale.coerceAtLeast(1f)
    val gap = if (layout.tv) 9.dp else 6.dp
    BoxWithConstraints(Modifier.fillMaxWidth().testTag(if (layout.tv) "tv-options" else "play-shortcuts")) {
        val cols = when {
            layout.tv -> 2
            buttons.size in 7..8 && maxWidth >= (77.dp * font + gap) * 4 -> 4
            maxWidth >= (77.dp * font + gap) * 3 -> 3
            else -> 2
        }
        Column(verticalArrangement=Arrangement.spacedBy(gap)) {
            buttons.chunked(cols).forEach { group ->
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(gap)) {
                    group.forEach { button ->
                        key(button.page) {
                            MenuShortcut(button,layout.tv,Modifier.weight(1f)
                                .then(if (layout.tv && page == button.page) Modifier.focusRequester(entry) else Modifier)) {
                                if (state.drawer == Drawer.More) {
                                    if (button.page == Drawer.Text) state.captions() else state.drawer = button.page
                                }
                            }
                        }
                    }
                    if (!layout.tv || group.size > 1) repeat(cols-group.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable private fun MenuShortcut(button: Shortcut, tv: Boolean, modifier: Modifier, click: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val fill by animateColorAsState(
        if (focused) palette.primary else if (tv) palette.primaryContainer else palette.onSurface.copy(.07f),
        tween(if (LocalLayout.current.reduce) 0 else 98),label="快捷菜单")
    val ink = if (focused) palette.onPrimary else if (tv) palette.onPrimaryContainer else palette.onSurface
    val target = modifier.testTag("shortcut-${button.page.name}").heightIn(min=if (tv) 57.dp else 74.dp)
        .onFocusChanged { focused=it.isFocused }.focusRing(controlRadius,Optic.Cinema)
        .clip(controlRadius).background(fill).clickable(role=Role.Button,onClick=click)
        .padding(horizontal=if (tv) 9.dp else 3.dp,vertical=9.dp)
    if (tv) {
        Row(target,horizontalArrangement=Arrangement.spacedBy(8.dp,Alignment.CenterHorizontally),
            verticalAlignment=Alignment.CenterVertically) {
            Icon(button.icon,null,Modifier.size(23.dp),tint=ink)
            Text(button.title,style=typography.titleMedium,color=ink,maxLines=2,overflow=TextOverflow.Ellipsis)
        }
    } else {
        Column(target,horizontalAlignment=Alignment.CenterHorizontally,
            verticalArrangement=Arrangement.spacedBy(6.dp,Alignment.CenterVertically)) {
            Icon(button.icon,null,Modifier.size(23.dp),tint=if (focused) ink else palette.primary)
            Text(button.title,style=typography.labelMedium,color=ink,maxLines=2,overflow=TextOverflow.Ellipsis)
        }
    }
}

/** Give the playing entry initial focus even in a list of hundreds. A page move only
 * changes the highlighted entry. Switching playback always requires an explicit OK. */
@Composable internal fun TvEpisodeChoices(state: Overlay,item: Playback) {
    val model = state.model
    val channels = item.live && item.stations.size > 1
    var line by remember(item) { mutableIntStateOf(item.line) }
    val episodes = item.film.lines[line].episodes
    val selected = when {
        channels -> item.stationIndex
        line == item.line -> item.index
        else -> episodes.indices.singleOrNull { episodes[it].name == item.episode.name } ?: 0
    }
    val fields = if(channels) item.stations.size else episodes.size
    var search by remember(item) { mutableStateOf(false) }
    var term by remember(item) { mutableStateOf("") }
    val order = if (item.live || item.queue != null) item.film.lines[line].episodeIndex.original
        else rememberEpisodeOrder(model,item.film,line)
    val entries = remember(term,line,item,channels,order) {
        if (!channels) indexedEpisodes(item.film.lines[line],term,false,order) else
        (0 until fields).filter { i ->
            term.isBlank() || (i+1).toString() == term ||
                item.stations[i].let { it.name.contains(term,true) || it.group.contains(term,true) }
        }
    }
    var target by remember(item,line,entries) { mutableIntStateOf(entries.indexOf(selected).coerceAtLeast(0)) }
    val list = rememberLazyListState(target)
    val anchor = remember { FocusRequester() }
    val edit = remember { FocusRequester() }
    var jump by remember { mutableIntStateOf(0) }
    val initial = remember { FocusRequester() }
    val density = LocalDensity.current
    LaunchedEffect(line,entries,jump,search) {
        if (state.drawer != Drawer.Episodes) return@LaunchedEffect
        if (search && jump == 0) { edit.requestFocus(); return@LaunchedEffect }
        if (entries.isEmpty()) { initial.requestFocus(); return@LaunchedEffect }
        val viewport = list.layoutInfo.viewportSize.height
        val step = with(density) { 58.dp.roundToPx() }
        if (target != 0 || list.firstVisibleItemIndex != 0)
            list.scrollToItem(target, -((viewport-step)/2).coerceIn(0,2*step))
        withFrameNanos { }
        if(state.drawer == Drawer.Episodes && !runCatching { anchor.requestFocus() }.getOrDefault(false))
            initial.requestFocus()
    }
    Column(Modifier.fillMaxSize().padding(horizontal=10.dp).testTag("tv-episodes"),verticalArrangement=Arrangement.spacedBy(6.dp)) {
        if (item.film.lines.size>1) Tags(item.film.lines.map { it.name },line) { next ->
            if (channels && next!=line) state.chooseEpisode(item,next,0)
            else if (line!=next) { line=next; term=""; search=false }
        }
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
            if (search) OutlinedTextField(term,{ term=it.take(60); jump=0 },
                Modifier.weight(1f).focusRequester(edit),singleLine=true,
                label={ Text(if(channels) "频道或分组" else "集名或编号") })
            else Text(if (entries.isEmpty()) "没有符合条件的项目" else "${target+1} / ${entries.size}     ← → 翻页",
                Modifier.weight(1f),style=typography.bodyMedium,color=palette.onSurfaceVariant,maxLines=1,overflow=TextOverflow.Ellipsis)
            if (!item.live && item.queue == null && episodes.size > 1 && !search) EpisodeSortButton(model,item.film,line,order)
            IconButton({ search=!search; term=""; jump=0 },Modifier.focusRequester(initial).focusRing()) {
                Icon(if(search) Icons.Outlined.Close else Icons.Outlined.Search,if(search) "取消筛选" else "筛选")
            }
        }
        if(entries.isEmpty()) Text("没有找到匹配的内容",color=palette.onSurfaceVariant)
        LazyColumn(Modifier.weight(1f).onPreviewKeyEvent { event ->
            val direction = when(event.nativeKeyEvent.keyCode) {
                NativeKey.KEYCODE_DPAD_LEFT,NativeKey.KEYCODE_PAGE_UP,NativeKey.KEYCODE_CHANNEL_DOWN -> -1
                NativeKey.KEYCODE_DPAD_RIGHT,NativeKey.KEYCODE_PAGE_DOWN,NativeKey.KEYCODE_CHANNEL_UP -> 1
                else -> return@onPreviewKeyEvent false
            }
            if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount % 3 == 0 && entries.isNotEmpty()) {
                val n = list.layoutInfo.visibleItemsInfo.count { it.offset >= 0 && it.offset+it.size<=list.layoutInfo.viewportEndOffset }
                target = (target + direction*n.coerceAtLeast(1)).coerceIn(entries.indices)
                jump++
            }
            true
        },state=list,contentPadding=PaddingValues(vertical=6.dp),verticalArrangement=Arrangement.spacedBy(5.dp)) {
            itemsIndexed(entries,key={ _,i -> i }) { pos,i ->
                val playing = selected==i && (channels || line==item.line)
                val title = if(channels) item.stations[i].name else episodes[i].name
                val label = if(channels) item.stations[i].group else ""
                var highlighted by remember { mutableStateOf(false) }
                val tint = if(highlighted) palette.onPrimary else if(playing) palette.onPrimaryContainer else palette.onSurface
                Row(Modifier.fillMaxWidth().heightIn(min=55.dp)
                    .then(if (target==pos) Modifier.focusRequester(anchor) else Modifier)
                    .onFocusChanged { highlighted=it.isFocused; if(highlighted) target=pos }
                    .semantics { this.selected=playing }.focusRing(controlRadius,Optic.Cinema).clip(controlRadius)
                    .background(if (highlighted) palette.primary else if(playing) palette.primaryContainer else palette.surfaceVariant.copy(.34f))
                    .clickable(role=Role.Button) {
                        if (state.engine.current !== item) return@clickable
                        if (channels) {
                            if (!playing) model.play(LiveCodec.tune(item,i))
                            state.dismissDrawer()
                        } else state.chooseEpisode(item,line,i)
                    }.padding(horizontal=13.dp,vertical=9.dp),
                    verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                    if (playing) Icon(Icons.Outlined.GraphicEq,"正在播放",Modifier.size(23.dp),tint=tint)
                    else if (channels || title != "第${i+1}集") Text((if(channels) i+1 else order.position(i)+1).toString(),color=tint.copy(.73f),style=typography.labelLarge)
                    Text(if(channels) title else remember(title) { episodeDisplayName(title,wide=true) },
                        Modifier.weight(1f).semantics { contentDescription=title },style=typography.titleMedium,fontWeight=if(playing) FontWeight.Bold else FontWeight.Normal,
                        color=tint,maxLines=2,overflow=TextOverflow.Ellipsis)
                    if (label.isNotBlank()) Text(label,Modifier.widthIn(max=86.dp),color=tint.copy(.8f),style=typography.labelMedium,
                        maxLines=1,overflow=TextOverflow.Ellipsis)
                }
            }
        }
    }
}
