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
import androidx.compose.material.icons.automirrored.outlined.PlaylistPlay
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
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.foundation.selection.selectable

/** The pane must focus the tab that was opened. LazyRow normally focuses
 * the first visible item, even when the user chose the second shortcut. */
@Composable internal fun TvCaptionTabs(comments: Boolean, select: (Boolean) -> Unit) {
    val first = remember { FocusRequester() }
    val second = remember { FocusRequester() }
    LaunchedEffect(Unit) { (if (comments) second else first).requestFocus() }
    Row(Modifier.fillMaxWidth().focusGroup(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        listOf("字幕","弹幕").forEachIndexed { index,label ->
            val tab = index == 1
            val active = tab == comments
            Box(Modifier.weight(1f).heightIn(min=52.dp).focusRequester(if (tab) second else first)
                .focusRing(controlRadius).clip(controlRadius)
                .background(if (active) palette.primaryContainer else palette.surfaceVariant)
                .selectable(active,role=Role.Tab) { select(tab) }.padding(8.dp),
                contentAlignment=Alignment.Center) {
                Text(label,style=typography.titleMedium,
                    color=if (active) palette.onPrimaryContainer else palette.onSurfaceVariant)
            }
        }
    }
}

/** Ten-foot controls sit under the picture, leaving the middle of the frame free. */
@Composable internal fun BoxScope.TvPlayback(state: Overlay, item: Playback, focus: FocusRequester, resizable: Boolean) {
    val layout = LocalLayout.current
    val compact = layout.height < 510.dp || layout.width < 610.dp || resizable && !state.expanded || LocalDensity.current.fontScale>1.34f
    val engine = state.engine
    val next = item.live && item.stations.size>1 || engine.canAdvance(1)
    val prior = item.live && item.stations.size>1 || engine.canAdvance(-1)
    val tv = LocalDaylight.current
    val top = state.tvTarget("back")
    val rail = state.tvTarget("rail")
    val size = state.tvTarget("size")
    val caption = state.tvTarget(Icons.Outlined.ClosedCaption.name)
    val episodes = item.hasChoices
    val speed = !item.live && !engine.rollingWindow
    val action = state.tvTarget(when {
        episodes -> Icons.AutoMirrored.Outlined.PlaylistPlay.name
        speed -> Icons.Outlined.Speed.name
        else -> Icons.Outlined.Tune.name
    })
    val hasTime = !item.live && state.duration>0L
    val canSeek = hasTime && !engine.rollingWindow && state.player.isCurrentMediaItemSeekable
    LaunchedEffect(item,state.controls,state.drawer,state.expanded) {
        if (!state.controls || state.drawer != null) return@LaunchedEffect
        val tool = state.tvTool
        state.tvTool = ""
        val target = when {
            state.remotePreview && canSeek -> rail
            tool.isNotEmpty() -> state.tvTarget(tool)
            else -> focus
        }
        // A dynamic action (for example source selection) may disappear while its
        // sheet is open. Never leave the remote on an unattached focus target.
        if (!runCatching { target.requestFocus() }.getOrDefault(false)) focus.requestFocus()
    }
    LaunchedEffect(state.remotePreview,canSeek) {
        if (state.remotePreview && canSeek && state.controls && state.drawer == null) rail.requestFocus()
    }
    val line = listOfNotNull(
        item.currentLine.name.takeIf { it.isNotBlank() && it != item.title && item.film.lines.size>1 },
        state.pictureHeight.takeIf { it>0 }?.let { "${it}P" },engine.options.engine.uppercase()
    ).joinToString("   ·   ")
    Row(Modifier.align(Alignment.TopCenter).fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,
        horizontalArrangement=Arrangement.spacedBy(13.dp)) {
        TvIcon(Icons.AutoMirrored.Outlined.ArrowBack,"返回",Modifier.tvAnchor(state,"back").focusProperties { down=if(canSeek) rail else focus }) { state.close() }
        if(item.live || engine.rollingWindow) Text("直播",style=typography.labelLarge,color=tv.lightTrack)
        Text(line,Modifier.weight(1f),color=pearl.copy(.92f),style=typography.titleMedium,
            maxLines=1,overflow=TextOverflow.Ellipsis)
        if (state.digits.isEmpty()) TvClock()
    }
    Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().testTag("tv-player"),
        verticalArrangement=Arrangement.spacedBy(if(compact) 0.dp else 5.dp)) {
        if (hasTime) TvTimelineRow(state, top, rail, focus, pearl)
        Row(Modifier.fillMaxWidth().focusProperties { up=if(canSeek) rail else top; down=action },verticalAlignment=Alignment.CenterVertically,
            horizontalArrangement=Arrangement.spacedBy(15.dp)) {
            Box(Modifier.focusProperties {
                left = caption
                if (resizable) right = size else if (!prior && !next) right = action
            }.onFocusChanged { state.playFocused = it.hasFocus }
                .tvConfirm(state.preview == null && state.drawer == null && state.digits.isEmpty(),
                    item, state::toggle) { state.quickOptions() }) { PlayButton(state,focus,compact) }
            Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(2.dp)) {
                val hint = state.remotePreview || state.railFocused || state.playFocused && resizable
                if (!compact || !hint) Text(item.title,style=if(compact) typography.titleLarge else typography.headlineMedium,color=pearl,
                    fontWeight=FontWeight.Bold,maxLines=1,overflow=TextOverflow.Ellipsis)
                if (!compact || hint) {
                    val label = when {
                        state.remotePreview -> "↑ +1 秒   ↓ −1 秒   ·   确定定位   返回取消"
                        state.railFocused && canSeek -> "左右预览，长按加速   ·   确定定位   返回取消"
                        resizable && !state.expanded -> "← 字幕弹幕   → 全屏" + if (canSeek) "   ↑ 进度" else ""
                        item.live -> if(item.stations.size>1) "上下键换台" else ""
                        else -> listOfNotNull("← 字幕弹幕",if (canSeek) "↑ 进度" else null,
                            if (episodes) "↓ 选集" else "↓ 工具",if (resizable) "→ 退出全屏" else "长按确定 菜单").joinToString("   ")
                    }
                    if (label.isNotEmpty()) Text(label,color=pearl.copy(.79f),style=typography.bodyMedium,
                        maxLines=if (compact && hint || state.remotePreview) 2 else 1,overflow=TextOverflow.Ellipsis)
                }
            }
            if (resizable) TvIcon(if (state.expanded) Icons.Outlined.FullscreenExit else Icons.Outlined.Fullscreen,
                if (state.expanded) "退出全屏" else "全屏",
                Modifier.tvAnchor(state,"size").focusProperties { left=focus },action=state::tvSize)
            if (prior) TvIcon(Icons.Outlined.SkipPrevious,when { item.live -> "上一频道"; item.audio -> "上一首"; else -> "上一集" },
                Modifier.tvAnchor(state,"prior")) { state.tune(item,-1) }
            if (next) TvIcon(Icons.Outlined.SkipNext,when { item.live -> "下一频道"; item.audio -> "下一首"; else -> "下一集" },
                Modifier.tvAnchor(state,"next")) { state.tune(item,1) }
        }
        Row(Modifier.fillMaxWidth().onPreviewKeyEvent {
                // The full-width slider is geometrically closer than the play
                // button to tools on the far right of a scrolled toolbar.
                if (it.key != Key.DirectionUp) false
                else {
                    if (it.type == KeyEventType.KeyDown) focus.requestFocus()
                    true
                }
            }.focusProperties { up=focus }
            .horizontalScroll(rememberScrollState()).focusGroup(),
            horizontalArrangement=Arrangement.spacedBy(if(layout.width>1000.dp) 15.dp else 6.dp),
            verticalAlignment=Alignment.CenterVertically) {
            if (episodes)
                TvAction(state,if(item.live) "频道" else "选集",Icons.AutoMirrored.Outlined.PlaylistPlay) { state.drawer=Drawer.Episodes }
            if (speed) TvAction(state,if(state.speed==1f) "倍速" else "${state.speed}×",Icons.Outlined.Speed) { state.drawer=Drawer.Speed }
            TvAction(state,if(item.audio) "音轨" else "画质",Icons.Outlined.Tune) { state.drawer=Drawer.Tracks }
            if(state.canSwitch(item)) TvAction(state,"换源",Icons.Outlined.SwapHoriz) { state.drawer=Drawer.Sources }
            TvAction(state,if(item.audio) "歌词" else "字幕",Icons.Outlined.ClosedCaption) { state.captions() }
            if (!item.audio) TvAction(state,"弹幕",Icons.Outlined.Forum) { state.captions(comments=true) }
            if (!item.audio) TvAction(state,"比例",Icons.Outlined.AspectRatio) {
                state.ratio=(state.ratio+1)%ratios.size
                state.model.alert(ratios[state.ratio].first)
                state.touch()
            }
            TvAction(state,"更多",Icons.Outlined.MoreHoriz) { state.drawer=Drawer.More }
        }
    }
}

private fun Modifier.tvAnchor(state: Overlay, target: String) =
    focusRequester(state.tvTarget(target)).onFocusChanged {
        if (it.isFocused) state.focusedTvTool = target
        else if (state.focusedTvTool == target) state.focusedTvTool = ""
    }

@Composable private fun TvAction(state:Overlay,label:String,icon:ImageVector,modifier:Modifier=Modifier,onClick:()->Unit) {
    var over by remember { mutableStateOf(false) }
    val active by animateFloatAsState(if(over) 1f else 0f,
        tween(if(LocalLayout.current.reduce) 0 else 130,easing=glide),label="电视工具")
    val color=lerp(pearl,ink,active)
    Row(modifier.tvAnchor(state,icon.name).onFocusChanged { over=it.isFocused }.heightIn(min=48.dp)
        .clip(glassPill).background(lerp(Color.White.copy(.115f),pearl,active))
        .clickable(role=Role.Button) {
            onClick()
            if(state.drawer!=null) state.tvTool=icon.name
        }.padding(horizontal=15.dp),
        horizontalArrangement=Arrangement.spacedBy(8.dp),verticalAlignment=Alignment.CenterVertically) {
        Icon(icon,null,Modifier.size(22.dp),tint=color)
        Text(label,style=typography.titleSmall,color=color,maxLines=1)
    }
}

@Composable private fun TvTimelineRow(state:Overlay,top:FocusRequester,rail:FocusRequester,focus:FocusRequester,pearl:Color) {
    val time = state.preview ?: state.pos
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
        val style = typography.titleMedium.copy(fontFamily = LocalFonts.current.family("time"))
        Text(formatTime(time),color=pearl,style=style)
        TimeRail(state,Modifier.weight(1f).padding(horizontal=16.dp).tvAnchor(state,"rail")
            .onPreviewKeyEvent {
                // The Material slider maps vertical keys to small value changes.
                // On TV, up and down leave the timeline without submitting a seek.
                if(it.key!=Key.DirectionDown && it.key!=Key.DirectionUp) false
                else {
                    if(it.type==KeyEventType.KeyDown && state.preview==null) {
                        if(it.key==Key.DirectionDown) focus.requestFocus() else top.requestFocus()
                    }
                    true
                }
            }.focusProperties { up=top; down=focus })
        Text(formatTime(state.duration),color=pearl,style=style)
    }
}
