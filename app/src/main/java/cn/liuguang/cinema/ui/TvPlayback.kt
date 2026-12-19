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

/** Ten-foot controls sit under the picture, leaving the middle of the frame free. */
@Composable internal fun BoxScope.TvPlayback(state: Overlay, item: Playback, focus: FocusRequester) {
    val layout = LocalLayout.current
    val compact = layout.height < 510.dp || LocalDensity.current.fontScale>1.34f
    val engine = state.engine
    val next = item.live && item.stations.size>1 || engine.canAdvance(1)
    val prior = item.live && item.stations.size>1 || engine.canAdvance(-1)
    val tv = LocalDaylight.current
    val top = remember { FocusRequester() }
    val rail = remember { FocusRequester() }
    val action = remember { FocusRequester() }
    val episodes = item.hasChoices
    val choose = Modifier.focusRequester(action)
    val hasTime = !item.live && state.duration>0L
    val time = state.preview ?: state.pos
    val line = listOfNotNull(
        item.currentLine.name.takeIf { it.isNotBlank() && it != item.title && item.film.lines.size>1 },
        state.pictureHeight.takeIf { it>0 }?.let { "${it}P" },engine.options.engine.uppercase()
    ).joinToString("   ·   ")
    Row(Modifier.align(Alignment.TopCenter).fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,
        horizontalArrangement=Arrangement.spacedBy(13.dp)) {
        TvIcon(Icons.AutoMirrored.Outlined.ArrowBack,"返回",Modifier.focusRequester(top).focusProperties { down=if(hasTime) rail else focus }) { state.close() }
        if(item.live || engine.rollingWindow) Text("直播",style=typography.labelLarge,color=tv.lightTrack)
        Text(line,Modifier.weight(1f),color=pearl.copy(.92f),style=typography.titleMedium,
            maxLines=1,overflow=TextOverflow.Ellipsis)
        if (state.digits.isEmpty()) TvClock()
    }
    Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().testTag("tv-player"),
        verticalArrangement=Arrangement.spacedBy(if(compact) 0.dp else 5.dp)) {
        if (hasTime) Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
            val style = typography.titleMedium.copy(fontFamily = LocalFonts.current.family("time"))
            Text(formatTime(time),color=pearl,style=style)
            TimeRail(state,Modifier.weight(1f).padding(horizontal=16.dp).focusRequester(rail)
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
        Row(Modifier.fillMaxWidth().focusProperties { up=if(hasTime) rail else top; down=action },verticalAlignment=Alignment.CenterVertically,
            horizontalArrangement=Arrangement.spacedBy(15.dp)) {
            Box(Modifier.onFocusChanged { state.playFocused = it.hasFocus }
                .tvConfirm(state.preview == null && state.drawer == null && state.digits.isEmpty(),
                    item, state::toggle) { state.quickOptions() }) { PlayButton(state,focus,compact) }
            Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(2.dp)) {
                Text(item.title,style=if(compact) typography.titleLarge else typography.headlineMedium,color=pearl,
                    fontWeight=FontWeight.Bold,maxLines=1,overflow=TextOverflow.Ellipsis)
                if (!compact) {
                    val label = when {
                        state.preview!=null -> "确定定位   ·   返回取消"
                        item.live -> if(item.stations.size>1) "上下键换台" else ""
                        episodes -> "↓ 选集     ·     菜单 / 长按确定  播放设置"
                        else -> "左右键定位     ·     菜单 / 长按确定  播放设置"
                    }
                    if (label.isNotEmpty()) Text(label,color=pearl.copy(.79f),style=typography.bodyMedium,
                        maxLines=1,overflow=TextOverflow.Ellipsis)
                }
            }
            if (prior) TvIcon(Icons.Outlined.SkipPrevious,when { item.live -> "上一频道"; item.audio -> "上一首"; else -> "上一集" }) { state.tune(item,-1) }
            if (next) TvIcon(Icons.Outlined.SkipNext,when { item.live -> "下一频道"; item.audio -> "下一首"; else -> "下一集" }) { state.tune(item,1) }
        }
        Row(Modifier.fillMaxWidth().focusProperties { up=focus }
            .horizontalScroll(rememberScrollState()).focusGroup(),
            horizontalArrangement=Arrangement.spacedBy(if(layout.width>1000.dp) 15.dp else 6.dp),
            verticalAlignment=Alignment.CenterVertically) {
            if (episodes)
                TvAction(state,if(item.live) "频道" else "选集",Icons.AutoMirrored.Outlined.PlaylistPlay,choose) { state.drawer=Drawer.Episodes }
            if (!item.live && !engine.rollingWindow) TvAction(state,if(state.speed==1f) "倍速" else "${state.speed}×",Icons.Outlined.Speed,if(!episodes) choose else Modifier) { state.drawer=Drawer.Speed }
            TvAction(state,if(item.audio) "音轨" else "画质",Icons.Outlined.Tune,if(!episodes && item.live) choose else Modifier) { state.drawer=Drawer.Tracks }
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

@Composable private fun TvAction(state:Overlay,label:String,icon:ImageVector,modifier:Modifier=Modifier,onClick:()->Unit) {
    var over by remember { mutableStateOf(false) }
    val active by animateFloatAsState(if(over) 1f else 0f,
        tween(if(LocalLayout.current.reduce) 0 else 130,easing=glide),label="电视工具")
    val color=lerp(pearl,ink,active)
    val returnTo = if(state.tvTool==icon.name) Modifier.focusRequester(state.tvRestore) else Modifier
    Row(modifier.then(returnTo).onFocusChanged { over=it.isFocused }.heightIn(min=48.dp)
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
