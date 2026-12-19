@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.automirrored.outlined.VolumeOff
import androidx.compose.material.icons.automirrored.outlined.QueueMusic
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.automirrored.outlined.PlaylistPlay
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import cn.liuguang.cinema.CinemaModel
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.*
import coil3.compose.AsyncImage
import kotlinx.coroutines.delay

@Composable private fun CircularSleeve(item: Playback, art: Any?, active: Boolean, modifier: Modifier) {
    val angle = remember(item.historyKey) { Animatable(0f) }
    val reduce = LocalLayout.current.reduce
    LaunchedEffect(active,reduce,angle) {
        if (active && !reduce) while (true) {
            angle.animateTo(360f,tween(((360f-angle.value)*62).toInt().coerceAtLeast(1),easing = LinearEasing))
            angle.snapTo(0f)
        }
    }
    val tint = LocalDaylight.current.tint
    Box(modifier.wrapContentSize().aspectRatio(1f).shadow(24.dp,CircleShape,clip = false).clip(CircleShape)
        .border(1.dp,pearl.copy(.23f),CircleShape),contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val r = size.minDimension/2
            drawCircle(Brush.sweepGradient(listOf(Color(0xff111518),Color(0xff49484b),Color(0xff101419),
                Color(0xff080a0c),Color(0xff28272c),Color(0xff313740),Color(0xff111518))))
            repeat(20) { index ->
                drawCircle(Color.Black.copy(.55f),r*(.79f + index*.0102f),style = Stroke((r*.004f).coerceAtLeast(1f)))
            }
            drawCircle(tint.copy(.45f),r*.768f,style = Stroke(1.5.dp.toPx()))
            drawCircle(pearl.copy(.36f),r*.969f,style = Stroke(1f))
        }
        Box(Modifier.fillMaxSize(.74f).graphicsLayer { rotationZ = angle.value }.clip(CircleShape)) {
            Backdrop("archive",Modifier.fillMaxSize())
            if (art != null) AsyncImage(art,null,Modifier.fillMaxSize(),contentScale = ContentScale.Crop)
        }
        Box(Modifier.fillMaxSize(.084f).glass(CircleShape,Optic.Cinema,ink.copy(.91f))
            .border(1.dp,pearl.copy(.72f),CircleShape))
    }
}

@Composable private fun LyricLines(state: Overlay, modifier: Modifier, compact: Boolean) {
    val rows = state.lyrics
    val active = TimedText.indexAt(rows,state.pos-state.captionOffset)
    val list = rememberLazyListState()
    val dragged by list.interactionSource.collectIsDraggedAsState()
    var following by remember { mutableStateOf(true) }
    LaunchedEffect(dragged) {
        if (dragged) following = false
        else if (!following) { delay(3500); following = true }
    }
    val reduce = LocalLayout.current.reduce
    LaunchedEffect(active,following,rows) {
        if (following && active in rows.indices) {
            if (reduce || kotlin.math.abs(list.firstVisibleItemIndex-active) > 6) list.scrollToItem(active)
            else list.animateScrollToItem(active)
        }
    }
    BoxWithConstraints(modifier) {
        val gap = (maxHeight/2-29.dp).coerceAtLeast(0.dp)
        LazyColumn(Modifier.fillMaxSize(),list,contentPadding = PaddingValues(vertical = gap)) {
            itemsIndexed(rows) { i, line ->
                val selected = i == active
                Text(line.text,Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(radius)
                    .clickable(role = Role.Button,onClickLabel = "跳到这句歌词") {
                        following = true
                        state.seek(line.start+state.captionOffset)
                    }.padding(horizontal = 10.dp,vertical = 10.dp),
                    color = if (selected) LocalDaylight.current.tint else pearl.copy(.68f),
                    style = if (compact) typography.titleMedium else typography.titleLarge,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
            }
        }
    }
}

@Composable private fun SoundTools(state: Overlay,item: Playback, song: MediaExtras.Song,
                                    compact: Boolean, showLyrics: Boolean, toggleLyrics: () -> Unit, modifier: Modifier) {
    val service = state.engine
    val queue = item.queue
    val mode = queue?.order ?: QueueOrder.Sequence
    val light = LocalDaylight.current
    val plan = service.viewing
    val timed = plan.remaining > 0 || plan.minutesLeft > 0
    fun order() {
        if (queue == null) { state.drawer = Drawer.Schedule; return }
        val next = QueueOrder.entries[(mode.ordinal+1)%QueueOrder.entries.size]
        service.order(next)
        state.model.alert(next.title)
    }
    @Composable fun button(icon: ImageVector, label: String, selected: Boolean = false, action: () -> Unit) {
        IconButton(action,Modifier.size(48.dp)) { Icon(icon,label,tint = if (selected) light.tint else pearl) }
    }
    Column(modifier,verticalArrangement = Arrangement.Center) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(song.title.ifBlank { item.film.name },style = if (compact) typography.titleLarge else typography.headlineSmall,
                    color = pearl, fontWeight = FontWeight.Bold,maxLines = 1,overflow = TextOverflow.Ellipsis)
                Text(song.artist.ifBlank { item.film.actor.ifBlank { if (item.film.site == "local") "本地音乐" else "流光影院" } },
                    style = typography.bodyMedium,color = pearl.copy(.73f),maxLines = 1,overflow = TextOverflow.Ellipsis)
            }
            button(Icons.Outlined.Lyrics, if (showLyrics) "显示唱片" else "显示歌词", showLyrics,toggleLyrics)
        }
        if (!compact) Spacer(Modifier.height(10.dp))
        TimeRail(state,Modifier.fillMaxWidth())
        Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.SpaceBetween) {
            Text(formatTime(state.preview ?: state.pos),style = typography.labelMedium,color = pearl)
            if (service.buffering) Text("缓冲中",style = typography.labelMedium,color = light.tint)
            else if (timed) Text(plan.sleepLabel.replace("集","首"),style = typography.labelMedium,color = light.tint)
            Text(formatTime(state.duration),style = typography.labelMedium,color = pearl.copy(.7f))
        }
        Spacer(Modifier.height(if (compact) 6.dp else 16.dp))
        Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.SpaceBetween,verticalAlignment = Alignment.CenterVertically) {
            button(when (mode) {
                QueueOrder.Shuffle -> Icons.Outlined.Shuffle
                QueueOrder.One -> Icons.Outlined.RepeatOne
                QueueOrder.All -> Icons.Outlined.Repeat
                QueueOrder.Sequence -> if (queue == null) Icons.Outlined.Sync else Icons.AutoMirrored.Outlined.PlaylistPlay
            },if (queue != null) mode.title else "区间循环", mode != QueueOrder.Sequence,{ order() })
            val back = service.canAdvance(-1)
            val next = service.canAdvance(1)
            button(if (back) Icons.Filled.SkipPrevious else Icons.Outlined.Replay10,
                if (back) "上一首" else "后退十秒") { if (back) service.advance(-1) else state.seek(state.pos-10000) }
            val playing = state.player.playWhenReady && !service.ended
            val failed = service.failure.isNotEmpty()
            Box(Modifier.size(if (compact) 56.dp else 68.dp).glass(CircleShape,Optic.Cinema,light.action)
                .clip(CircleShape).clickable(role = Role.Button) { if (failed) service.retry() else state.toggle() },
                contentAlignment = Alignment.Center) {
                Icon(if (failed) Icons.Outlined.Refresh else if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                    if (failed) "重试" else if (playing) "暂停" else "播放",Modifier.size(36.dp),tint = light.onAction)
            }
            button(if (next) Icons.Filled.SkipNext else Icons.Outlined.Forward10,
                if (next) "下一首" else "前进十秒") { if (next) service.advance(1) else state.seek(state.pos+10000) }
            if (queue != null) button(Icons.AutoMirrored.Outlined.QueueMusic,"播放队列") { state.drawer = Drawer.Queue }
            else button(Icons.Outlined.Headphones,"音轨与音质") { state.drawer = Drawer.Tracks }
        }
        if (service.failure.isNotEmpty()) Text(service.failure,style = typography.labelMedium,color = pearl,maxLines = 2,overflow = TextOverflow.Ellipsis)
        if (!compact) Spacer(Modifier.height(18.dp))
        Row(Modifier.fillMaxWidth().glass(glassPill,Optic.Cinema,Color.White.copy(.08f)).padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,verticalAlignment = Alignment.CenterVertically) {
            TextButton({ state.drawer = Drawer.Speed }) { Text("${state.speed}×",color = pearl) }
            button(Icons.Outlined.Bedtime,"定时暂停",timed) { state.drawer = Drawer.Schedule }
            button(Icons.Outlined.Subtitles,"歌词设置") { state.drawer = Drawer.Text }
            button(if (state.muted) Icons.AutoMirrored.Outlined.VolumeOff else Icons.AutoMirrored.Outlined.VolumeUp,
                if (state.muted) "取消静音" else "静音") { state.mute() }
        }
    }
}

@Composable internal fun SoundStage(state: Overlay,item: Playback,modifier: Modifier) {
    val service = state.engine
    val context = LocalContext.current
    val song by produceState(MediaExtras.Song(),item.historyKey) { value = MediaExtras.song(context,item) }
    var lyrics by remember { mutableStateOf(false) }
    val showLyrics = lyrics && state.lyrics.isNotEmpty() && state.showText
    val art = song.cover ?: artworkModel(item.film.picture,item.publicOnly || item.film.publicOnly)
    val light = LocalDaylight.current
    val layout = LocalLayout.current
    fun toggle() {
        if (state.lyrics.isEmpty()) state.drawer = Drawer.Text
        else { lyrics = !showLyrics; state.showText = true }
    }
    Box(modifier.background(ink)) {
        Backdrop(if (light.summer) "aurora" else "archive",Modifier.fillMaxSize().alpha(.68f))
        if (art != null && android.os.Build.VERSION.SDK_INT >= 31)
            AsyncImage(art,null,Modifier.fillMaxSize().alpha(.75f).blur(54.dp),contentScale = ContentScale.Crop)
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(ink.copy(.64f),ink.copy(.50f),ink.copy(.94f)))))
        BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 16.dp,vertical = 6.dp)) {
            val available = maxHeight
            val wide = maxWidth > maxHeight && maxWidth >= 470.dp
            val small = maxHeight < 622.dp || maxWidth < 345.dp || layout.height < 500.dp
            val side = if (wide) (maxWidth*.48f).coerceAtMost(500.dp) else maxWidth.coerceAtMost(482.dp)
            val width = (side - 12.dp).coerceAtLeast(200.dp)
            val q = item.queue
            @Composable fun header() {
                Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
                    LensButton(Icons.Outlined.KeyboardArrowDown,"收起到后台") { state.close() }
                    Column(Modifier.weight(1f),horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(if (q == null) "正在播放" else "播放队列",color = pearl,style = typography.titleMedium,fontWeight = FontWeight.Bold)
                        if (q != null) Text("${q.indexOf(item.film)+1}  /  ${q.songs.size}",color = light.tint,style = typography.labelSmall)
                    }
                    LensButton(Icons.Outlined.MoreHoriz,"更多音乐选项") { state.drawer = Drawer.More }
                }
            }
            @Composable fun sleeve(space: Modifier) {
                JoinedPages(showLyrics,listOf(false,true),space,onSwipe = { if (showLyrics != it) toggle() }) { text ->
                    if (text) LyricLines(state,Modifier.fillMaxSize(),wide || small)
                    else Box(Modifier.fillMaxSize().clickable(role = Role.Button,onClickLabel = "查看歌词",onClick = { toggle() }),
                        contentAlignment = Alignment.Center) {
                        CircularSleeve(item,art,service.playing,Modifier.fillMaxSize(if (wide) .92f else .88f))
                    }
                }
            }
            if (wide) {
                Row(Modifier.fillMaxSize(),verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).fillMaxHeight().padding(end = 12.dp)) { header(); sleeve(Modifier.weight(1f)) }
                    SoundTools(state,item,song,true,showLyrics,{ toggle() },Modifier.width(width).verticalScroll(rememberScrollState()))
                }
            } else {
                Column(Modifier.align(Alignment.Center).width(side).fillMaxHeight()) {
                    header()
                    sleeve(Modifier.fillMaxWidth().weight(1f))
                    SoundTools(state,item,song,small,showLyrics,{ toggle() },Modifier.width(width).align(Alignment.CenterHorizontally)
                        .heightIn(max = (available-58.dp).coerceAtLeast(120.dp)).verticalScroll(rememberScrollState()))
                    Spacer(Modifier.height(if (small) 0.dp else 12.dp))
                }
            }
        }
    }
}

@Composable internal fun MiniMusic(model: CinemaModel, engine: PlaybackService, item: Playback, inset: Dp) {
    val light = LocalDaylight.current
    val playing = engine.player.playWhenReady && !engine.ended
    val mode = remember(item.queue?.order) { item.queue?.order?.title.orEmpty() }
    val art = artworkModel(item.film.picture,item.publicOnly || item.film.publicOnly)
    var position by remember(item.historyKey) { mutableFloatStateOf(0f) }
    LaunchedEffect(item.historyKey,engine,playing) {
        do {
            val player = engine.player
            if (player.duration > 0) position = (player.currentPosition.toFloat() / player.duration).coerceIn(0f,1f)
            delay(800)
        } while (playing && engine.current == item)
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = inset).height(58.dp)
        .shadow(5.dp,glassPill,clip = false).clip(glassPill)
        .glass(glassPill,Optic.Rail,light.rail.copy(.97f))
        .clickable(role = Role.Button,onClickLabel = "展开音乐播放器") { engine.current?.let(model::play) }
        .padding(start = 6.dp,end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(46.dp),contentAlignment = Alignment.Center) {
            Backdrop("archive",Modifier.size(38.dp).clip(CircleShape))
            if (art != null) AsyncImage(art,null,Modifier.size(38.dp).clip(CircleShape),contentScale = ContentScale.Crop)
            val mark = light.mark
            Canvas(Modifier.size(44.dp)) {
                drawCircle(mark.copy(.18f),style = Stroke(2.dp.toPx()))
                drawArc(mark,-90f,position*360f,false,style = Stroke(2.dp.toPx(),cap = StrokeCap.Round))
            }
        }
        Column(Modifier.weight(1f).padding(start = 10.dp)) {
            Text(item.title,style = typography.titleSmall,color = palette.onSurface,maxLines = 1,overflow = TextOverflow.Ellipsis)
            Text(when {
                engine.failure.isNotEmpty() -> "点击重试"
                engine.buffering -> "正在缓冲"
                engine.ended -> "播放完毕"
                !playing -> "已暂停"
                mode.isNotBlank() -> mode
                else -> "正在播放"
            },style = typography.labelSmall,color = palette.onSurfaceVariant,maxLines = 1)
        }
        val retry = engine.failure.isNotBlank()
        IconButton({
            if (retry) engine.retry()
            else if (playing) engine.player.pause()
            else { if (engine.ended) engine.player.seekTo(0); engine.player.play() }
        }) {
            Icon(if (retry) Icons.Outlined.Refresh else if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                if (retry) "重新播放" else if (playing) "暂停" else "播放", tint = light.mark)
        }
        if (engine.canAdvance(1)) IconButton({ engine.advance(1) }) { Icon(Icons.Filled.SkipNext,"下一首",tint = palette.onSurface) }
        IconButton({
            if (engine.current?.cast != null) model.receiver.cancel()
            model.playback = null
            model.playingVisible = false
            engine.end()
        }) { Icon(Icons.Outlined.Close,"停止播放",Modifier.size(19.dp),tint = palette.onSurfaceVariant) }
    }
}
