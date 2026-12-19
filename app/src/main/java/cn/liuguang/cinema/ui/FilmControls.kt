@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.automirrored.outlined.VolumeOff
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.automirrored.outlined.PlaylistPlay
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.data.*
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.delay

private val shadow = Shadow(Color.Black.copy(.8f), Offset(0f,1.5f),4f)

@Composable private fun FilmAction(priority: Int, label: String, image: ImageVector? = null, prominent: Boolean = false,
                                    onClick: () -> Unit) {
    val sky = LocalDaylight.current
    val glass = if (prominent) Modifier.glass(glassPill,Optic.Cinema,sky.choice) else Modifier
    val text = if (prominent) sky.onChoice else pearl
    Box(Modifier.layoutId(priority).heightIn(min = 48.dp).widthIn(min = 54.dp).focusRing(glassPill,Optic.Cinema).clip(glassPill)
        .clickable(role = Role.Button,onClick = onClick),contentAlignment = Alignment.Center) {
        Row(glass.padding(vertical = 8.dp,horizontal = if (prominent) 13.dp else 8.dp),
            verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            if (image != null) Icon(image,null,Modifier.size(20.dp),tint = text)
            Text(label,color = text,style = typography.labelLarge.copy(shadow = if (prominent) null else shadow),fontWeight = FontWeight.SemiBold,
                maxLines = 1,overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable private fun ClockText() {
    val formatter = remember { DateTimeFormatter.ofPattern("HH:mm") }
    val time by produceState(LocalTime.now().format(formatter)) {
        while (true) {
            val now = LocalTime.now()
            value = now.format(formatter)
            delay((60-now.second)*1000L)
        }
    }
    Text(time,color = pearl.copy(.85f),style = typography.labelMedium,
        fontFamily = LocalFonts.current.family("time"),modifier = Modifier.padding(end = 10.dp))
}

@Composable internal fun BoxScope.FilmControls(state: Overlay, item: Playback, focus: FocusRequester) {
    val layout = LocalLayout.current
    val portrait = layout.width < layout.height
    val small = layout.height < 332.dp || layout.small && layout.height < 365.dp
    val service = state.engine
    val model = state.model
    val density = LocalDensity.current
    val font = density.fontScale
    val direction = LocalLayoutDirection.current
    val safe = WindowInsets.safeDrawing.union(WindowInsets.systemGestures)
    val centerX = if (portrait || layout.width < 520.dp) 0.dp else with(density) {
        ((safe.getRight(this,direction) - safe.getLeft(this,direction)) * .5f).toDp()
    }
    val short = portrait || layout.width < 690.dp || font > 1.18f
    val multiple = item.currentLine.episodes.size > 1 || item.stations.size > 1
    val canSelect = multiple || item.film.lines.size > 1
    val activeSite = model.catalog.find(item.film.site)?.name
    val info = listOfNotNull(if (item.cast != null) model.receiver.status else activeSite,item.currentLine.name.takeIf { item.film.lines.size > 1 },
        state.pictureHeight.takeIf { it > 0 }?.let { "${it}P" },
        if (item.live || state.engine.rollingWindow) "直播" else null).filter(String::isNotBlank).distinct().joinToString("  ·  ")
    val brightness = LocalDaylight.current
    fun tune(step: Int) = state.tune(item,step)
    @Composable fun Sources() {
        if (state.canSwitch(item)) FilmAction(2,"换源",if (short) null else Icons.Outlined.SwapHoriz) { state.drawer = Drawer.Sources }
        if (canSelect) FilmAction(0,when {
            item.live -> "频道"
            !multiple -> "线路"
            else -> "选集"
        }, if (short) null else Icons.AutoMirrored.Outlined.PlaylistPlay, prominent = true) { state.drawer = Drawer.Episodes }
    }
    Row(Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(horizontal = 4.dp),verticalAlignment = Alignment.CenterVertically) {
        LensButton(Icons.AutoMirrored.Outlined.ArrowBack,"返回") { state.close() }
        Column(Modifier.weight(1f).padding(horizontal = 9.dp),verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(item.title,style = typography.titleMedium.copy(shadow = shadow),fontWeight = FontWeight.Bold,color = Color.White,
                maxLines = 1,overflow = TextOverflow.Ellipsis)
            if (!small && info.isNotEmpty()) Text(info,style = typography.labelSmall,color = pearl.copy(.84f),
                maxLines = 1,overflow = TextOverflow.Ellipsis)
        }
        if (!short) ClockText()
        if (small) LensButton(Icons.Outlined.LockOpen,"锁定画面") { state.locked = true; state.touch() }
        if (item.cast != null) LensButton(Icons.Outlined.CastConnected,"管理投屏",true) { state.drawer = Drawer.Cast }
        else if (!portrait || layout.width >= 360.dp) LensButton(Icons.Outlined.Cast,"投屏") { state.drawer = Drawer.Cast }
        if (layout.width > 328.dp) LensButton(Icons.Outlined.PictureInPictureAlt,"画中画") { state.activity.pip() }
        LensButton(Icons.Outlined.MoreHoriz,"更多播放选项") { state.drawer = Drawer.More }
    }
    if (!small) {
        Box(Modifier.align(Alignment.CenterStart)) {
            LensButton(Icons.Outlined.LockOpen,"锁定画面") { state.locked = true; state.touch() }
        }
        if (!portrait && !item.live && !state.engine.rollingWindow) Box(Modifier.align(Alignment.CenterEnd)) {
            LensButton(if (state.muted) Icons.AutoMirrored.Outlined.VolumeOff else Icons.AutoMirrored.Outlined.VolumeUp,
                if (state.muted) "恢复声音" else "静音",state.muted) { state.mute() }
        }
        if (!service.buffering && service.failure.isBlank()) Row(Modifier.align(Alignment.Center).absoluteOffset(x = centerX, y = (-9).dp),
            verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(if (portrait) 10.dp else 32.dp)) {
            if (item.live && multiple || item.index > 0)
                LensButton(Icons.Outlined.SkipPrevious,if (item.live) "上个频道" else "上一集") { tune(-1) }
            else if (!item.live && state.duration > 0) LensButton(Icons.Outlined.Replay10,"后退十秒") { state.seek(state.pos-10000) }
            else Spacer(Modifier.size(48.dp))
            PlayButton(state,focus)
            if (item.live && multiple || item.index < item.currentLine.episodes.lastIndex)
                LensButton(Icons.Outlined.SkipNext,if (item.live) "下个频道" else "下一集") { tune(1) }
            else if (!item.live && state.duration > 0) LensButton(Icons.Outlined.Forward10,"快进十秒") { state.seek(state.pos+10000) }
            else Spacer(Modifier.size(48.dp))
        }
    }
    Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = if (portrait) 0.dp else 8.dp)) {
        if (!item.live && state.duration > 0L) Row(Modifier.fillMaxWidth().padding(horizontal = 9.dp),
            verticalAlignment = Alignment.CenterVertically) {
            val label = typography.labelMedium.copy(shadow = shadow,fontFamily = LocalFonts.current.family("time"))
            Text(formatTime(state.preview ?: state.pos),color = Color.White,style = label,maxLines = 1)
            TimeRail(state,Modifier.weight(1f).padding(horizontal = 10.dp))
            Text(formatTime(state.duration),color = Color.White,style = label,maxLines = 1)
        }
        Row(Modifier.fillMaxWidth().glass(glassPill,Optic.Cinema,brightness.cinemaFill)
            .padding(horizontal = if (short) 3.dp else 8.dp,vertical = 2.dp),verticalAlignment = Alignment.CenterVertically) {
            if (small) PlayButton(state,focus)
            // Measure the natural width of each full label, including the active speed
            // and large fonts. Lower-priority actions are also in the More drawer.
            TransportActions(Modifier.weight(1f),short) {
                if (!item.live) FilmAction(1,if (state.speed == 1f) "倍速" else "${state.speed}×",
                    if (short) null else Icons.Outlined.Speed) { state.drawer = Drawer.Speed }
                FilmAction(3,"画质",if (short) null else Icons.Outlined.HighQuality) { state.drawer = Drawer.Tracks }
                FilmAction(4,"字幕",if (short) null else Icons.Outlined.ClosedCaption) { state.captions() }
                FilmAction(5,"弹幕",if (short) null else Icons.Outlined.Forum) { state.captions(comments = true) }
                if (!short && !item.live)
                    FilmAction(7,"定时",Icons.Outlined.Bedtime) { state.drawer = Drawer.Schedule }
                Sources()
                if (!portrait) Box(Modifier.layoutId(6)) {
                    LensButton(Icons.Outlined.AspectRatio,"画面比例") {
                        state.ratio = (state.ratio+1)%ratios.size
                        model.alert(ratios[state.ratio].first)
                        state.touch()
                    }
                }
            }
            if (portrait && state.activity.canRotate) LensButton(Icons.Outlined.ScreenRotation,"转为横屏") { state.landscape() }
            LensButton(Icons.Outlined.FullscreenExit,"退出全屏") { state.portrait() }
        }
    }
}

@Composable private fun TransportActions(modifier: Modifier, compact: Boolean, items: @Composable () -> Unit) {
    Layout(content = items, modifier = modifier) { buttons, constraints ->
        val space = (if (compact) 1.dp else 4.dp).roundToPx()
        val cells = buttons.map { it.measure(Constraints(maxHeight = constraints.maxHeight)) }
        var remaining = constraints.maxWidth
        val selected = mutableListOf<Int>()
        for (i in buttons.indices.sortedBy { buttons[it].layoutId as Int }) {
            val required = cells[i].width + if (selected.isEmpty()) 0 else space
            if (required > remaining) continue
            selected += i
            remaining -= required
        }
        val height = (selected.maxOfOrNull { cells[it].height } ?: 0).coerceIn(constraints.minHeight,constraints.maxHeight)
        layout(constraints.maxWidth,height) {
            val extra = remaining / (selected.size + 1)
            var x = extra
            for (i in selected.sorted()) {
                val cell = cells[i]
                cell.placeRelative(x,(height-cell.height)/2)
                x += cell.width + extra + space
            }
        }
    }
}
