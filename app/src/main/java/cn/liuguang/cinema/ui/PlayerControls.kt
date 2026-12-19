package cn.liuguang.cinema.ui

import android.content.pm.ActivityInfo
import androidx.compose.foundation.*
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Pause
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.automirrored.outlined.VolumeOff
import androidx.compose.material.icons.automirrored.outlined.SpeakerNotes
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.automirrored.outlined.PlaylistPlay
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.*
import coil3.compose.AsyncImage
import kotlinx.coroutines.*

private fun Modifier.onPointerEvent(type: PointerEventType, callback: AwaitPointerEventScope.(PointerEvent) -> Unit): Modifier =
    pointerInput(type) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.type == type) callback(event)
            }
        }
    }
@Composable private fun RemoteControl(label: String,image: androidx.compose.ui.graphics.vector.ImageVector,action: () -> Unit) {
    Row(Modifier.heightIn(min=48.dp).focusRing(controlRadius,Optic.Cinema).clip(controlRadius)
        .clickable(role=androidx.compose.ui.semantics.Role.Button,onClick=action).padding(horizontal=10.dp),
        horizontalArrangement=Arrangement.spacedBy(6.dp),verticalAlignment=Alignment.CenterVertically) {
        Icon(image,null,Modifier.size(22.dp),tint=pearl)
        Text(label,style=typography.titleSmall,color=pearl,maxLines=1)
    }
}

@Composable private fun TvTransport(state: Overlay,item: Playback) {
    if (item.live) Text("直播", Modifier.background(palette.primary,controlRadius).padding(8.dp),color=palette.onPrimary)
    else RemoteControl("${state.speed}×",Icons.Outlined.Speed) { state.drawer=Drawer.Speed }
    if (item.film.lines.size>1 || item.currentLine.episodes.size>1 || item.stations.size>1)
        RemoteControl(if(item.live) "频道" else "选集",Icons.AutoMirrored.Outlined.PlaylistPlay) { state.drawer=Drawer.Episodes }
    if (state.canSwitch(item)) RemoteControl("换源",Icons.Outlined.SwapHoriz) { state.drawer=Drawer.Sources }
    RemoteControl(if(item.audio) "歌词" else "字幕",Icons.Outlined.ClosedCaption) { state.captions() }
    if (!item.audio) RemoteControl("弹幕",Icons.Outlined.Forum) { state.captions(comments=true) }
    RemoteControl(if(item.audio) "音轨" else "画质",Icons.Outlined.Tune) { state.drawer=Drawer.Tracks }
    if (!item.audio) RemoteControl("比例",Icons.Outlined.AspectRatio) {
        state.ratio=(state.ratio+1)%ratios.size
        state.model.alert(ratios[state.ratio].first)
        state.touch()
    }
    RemoteControl(if(state.muted) "恢复声音" else "静音",if(state.muted) Icons.AutoMirrored.Outlined.VolumeOff else Icons.AutoMirrored.Outlined.VolumeUp) { state.mute() }
}

@Composable internal fun BoxScope.PlayerControls(state: Overlay, item: Playback, activity: MainActivity, focus: FocusRequester,
                                                pointing: (Boolean) -> Unit) {
    val layout = LocalLayout.current
    val service = state.engine
    val compact = layout.width < 430.dp || layout.tv
    val media = item.currentLine.episodes
    val time = state.preview ?: state.pos
    val over = Modifier.onPointerEvent(PointerEventType.Enter) { pointing(true) }
        .onPointerEvent(PointerEventType.Exit) { pointing(false) }
    DisposableEffect(Unit) { onDispose { pointing(false); state.hover = null } }
    Row(Modifier.align(Alignment.TopCenter).fillMaxWidth().glass(largeRadius,Optic.Cinema).then(over), verticalAlignment = Alignment.CenterVertically) {
        Tool(Icons.AutoMirrored.Outlined.ArrowBack, "返回") { state.close() }
        Text(item.title,Modifier.weight(1f),maxLines=1,overflow=TextOverflow.Ellipsis,
            style=if (layout.tv) typography.titleLarge else typography.titleMedium)
        if(layout.tv && layout.wide) {
            val details = listOfNotNull(if(item.film.lines.size>1) item.currentLine.name.take(14) else null,
                state.pictureHeight.takeIf { it>0 }?.let { "${it}P" },service.options.engine.uppercase())
                .filter(String::isNotBlank).joinToString("  ·  ")
            Text(if(state.preview!=null) "确定定位  ·  返回取消" else details,Modifier.widthIn(max=layout.width*.41f),
                style=typography.labelMedium,color=pearl.copy(.89f),maxLines=1,overflow=TextOverflow.Ellipsis)
        }
        if (!layout.tv && !item.audio) {
            if (!compact) Tool(Icons.Outlined.LockOpen, "锁定画面") { state.locked = true; state.touch() }
            Tool(Icons.Outlined.PictureInPictureAlt, "画中画") { activity.pip() }
        }
        Tool(Icons.Outlined.MoreHoriz, "更多播放选项") { state.drawer = Drawer.More }
    }
    if (layout.height >= 330.dp) Row(Modifier.align(Alignment.Center).then(over),
        horizontalArrangement = Arrangement.spacedBy(if (compact) 26.dp else 44.dp), verticalAlignment = Alignment.CenterVertically) {
        val channels = item.live && item.stations.size > 1
        if (channels || service.canAdvance(-1)) Tool(Icons.Outlined.SkipPrevious, if (channels) "上一频道" else if (item.audio) "上一首" else "上一集") { state.tune(item,-1) }
        PlayButton(state, focus)
        if (channels || service.canAdvance(1)) Tool(Icons.Outlined.SkipNext, if (channels) "下一频道" else if (item.audio) "下一首" else "下一集") { state.tune(item,1) }
    }
    Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().glass(largeRadius,Optic.Cinema).padding(horizontal = 5.dp).then(over)) {
        val rtl = androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl
        if (!item.live && state.duration > 0) Row(Modifier.fillMaxWidth().padding(horizontal = 9.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(formatTime(time), color = Color.White, style = typography.labelMedium, fontFamily = LocalFonts.current.family("time"))
            TimeRail(state, Modifier.weight(1f).padding(horizontal = 8.dp)
                .onPointerEvent(PointerEventType.Move) { event ->
                    val cursor = event.changes.firstOrNull()
                    if (cursor?.type == PointerType.Mouse && !cursor.pressed && size.width > 0) {
                        val slot = railThumbSlot.toPx()
                        val fraction = ((cursor.position.x-slot/2)/(size.width-slot).coerceAtLeast(1f)).coerceIn(0f,1f)
                        state.hover = ((if (rtl) 1f-fraction else fraction) * state.duration).toLong()
                    }
                }.onPointerEvent(PointerEventType.Exit) { state.hover = null })
            Text(formatTime(state.duration), color = Color.White, style = typography.labelMedium, fontFamily = LocalFonts.current.family("time"))
        }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 12.dp)) {
            if (layout.height < 330.dp) PlayButton(state, focus)
            if (layout.tv) { TvTransport(state,item); return@Row }
            if (item.live) Text("直播", Modifier.background(palette.primary, controlRadius).padding(8.dp), color = palette.onPrimary)
            else TextButton({ state.drawer = Drawer.Speed }, Modifier.focusRing()) { Text("${state.speed}×", color = Color.White) }
            if (item.film.lines.size > 1 || media.size > 1 || item.stations.size > 1) TextButton({ state.drawer = Drawer.Episodes }, Modifier.focusRing()) {
                Text(if (item.live) "频道" else "选集", color = Color.White)
            }
            Tool(if (state.showComments && state.comments.isNotEmpty()) Icons.AutoMirrored.Outlined.SpeakerNotes else Icons.Outlined.ClosedCaption,
                "字幕与弹幕") { state.captions() }
            Tool(Icons.Outlined.Tune, "清晰度与音轨") { state.drawer = Drawer.Tracks }
            if (!item.audio) Tool(Icons.Outlined.AspectRatio, "画面比例") {
                state.ratio = (state.ratio + 1) % ratios.size
                state.model.alert(ratios[state.ratio].first)
                state.touch()
            }
            if (!layout.tv && !item.audio && activity.canRotate) Tool(Icons.Outlined.ScreenRotation, "旋转屏幕") {
                state.expanded = false
                activity.requestedOrientation = if (layout.width < layout.height) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                state.touch()
            }
            Tool(if (state.muted) Icons.AutoMirrored.Outlined.VolumeOff else Icons.AutoMirrored.Outlined.VolumeUp, if (state.muted) "恢复声音" else "静音") {
                state.mute()
            }
        }
    }
}

@Composable internal fun PlayButton(state: Overlay, focus: FocusRequester,small: Boolean = false) {
    val playing = state.engine.playing
    val ended = state.engine.ended
    val sky = LocalDaylight.current
    val layout = LocalLayout.current
    val size = when { small || layout.height < 332.dp -> 48.dp; layout.width < 420.dp -> 62.dp; else -> 70.dp }
    val face = if (ended) 2 else if (playing) 1 else 0
    Box(Modifier.focusRequester(focus).size(size).focusRing(CircleShape,Optic.Cinema)
        .clip(CircleShape).glass(CircleShape,Optic.Cinema,sky.cinemaFill)
        .clickable(role = androidx.compose.ui.semantics.Role.Button,
            onClickLabel = if (ended) "重播" else if (playing) "暂停" else "播放",onClick = state::toggle),
        contentAlignment = Alignment.Center) {
        Box(Modifier.size(size-9.dp).glass(CircleShape,Optic.Cinema,sky.choice),contentAlignment = Alignment.Center) {
            Crossfade(face,animationSpec = tween(if (layout.reduce) 0 else 135,easing = glide),label = "播放状态") { icon ->
                Icon(when (icon) { 2 -> Icons.Outlined.Replay; 1 -> Icons.Filled.Pause; else -> Icons.Filled.PlayArrow },
                    when (icon) { 2 -> "重播"; 1 -> "暂停"; else -> "播放" },Modifier.size(size*.53f),tint = sky.onChoice)
            }
        }
    }
}

@Composable internal fun Preview(item: Playback, mark: Long, network: Boolean, modifier: Modifier, original:Long=mark) {
    val context = LocalContext.current
    var frame by remember(item) { mutableStateOf<android.graphics.Bitmap?>(null) }
    val second = original / 1000
    LaunchedEffect(item, second) {
        delay(115)
        frame = MediaExtras.preview(context, item, second * 1000, network)
    }
    Column(modifier.clip(radius).glass(radius,Optic.Cinema).padding(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        frame?.let { Image(it.asImageBitmap(), null, Modifier.width(168.dp).heightIn(max = 106.dp).clip(controlRadius), contentScale = ContentScale.Fit) }
        Text(formatTime(mark), Modifier.padding(horizontal = 12.dp, vertical = 4.dp), color = Color.White, style = typography.titleMedium,
            fontFamily = LocalFonts.current.family("time"))
    }
}

@Composable internal fun AudioBackdrop(item: Playback, state: Overlay, pip: Boolean) {
    val context = LocalContext.current
    val layout = LocalLayout.current
    val song by produceState(MediaExtras.Song(), item) { value = MediaExtras.song(context, item) }
    val lyrics = state.lyrics
    val active = TimedText.indexAt(lyrics, state.pos - state.captionOffset)
    val sideBySide = layout.width >= 640.dp && layout.width > layout.height && !pip
    val album = @Composable {
        Column(Modifier.widthIn(max = if (sideBySide) layout.width * .4f else 380.dp).padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (song.cover != null) AsyncImage(song.cover, null, Modifier.sizeIn(maxWidth = 286.dp, maxHeight = layout.height * .44f)
                .aspectRatio(1f).clip(largeRadius), contentScale = ContentScale.Crop)
            else Artwork(item.film, true, Modifier.heightIn(max = layout.height * .4f).aspectRatio(1f).clip(largeRadius))
            Text(song.title.ifBlank { item.title }, style = typography.headlineMedium, color = Color.White, textAlign = TextAlign.Center, maxLines = 2)
            Text(song.artist.ifBlank { item.film.actor }, style = typography.bodyMedium, color = Color.LightGray)
        }
    }
    val lines = @Composable {
        Column(Modifier.widthIn(max = if (sideBySide) layout.width * .5f else 620.dp).padding(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (lyrics.isEmpty()) Text("从「字幕与弹幕」导入歌词或在线匹配", color = Color.LightGray, textAlign = TextAlign.Center)
            else for (i in active - 2..active + 2) {
                val selected = i == active
                Text(lyrics.getOrNull(i)?.text.orEmpty(), color = if (selected) Color.White else Color.White.copy(.5f),
                    style = if (selected) typography.titleLarge else typography.bodyMedium, fontWeight = if (selected) FontWeight.Bold else null,
                    textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0xff26384e),Color(0xff0a0d15)))), contentAlignment = Alignment.Center) {
        if (sideBySide) Row(verticalAlignment = Alignment.CenterVertically) { album(); lines() }
        else if (pip || !state.showText || lyrics.isEmpty()) album()
        else Column(horizontalAlignment = Alignment.CenterHorizontally) {
            if (layout.height > 700.dp) Text(item.title, color = Color.White, style = typography.titleLarge)
            lines()
        }
    }
}
