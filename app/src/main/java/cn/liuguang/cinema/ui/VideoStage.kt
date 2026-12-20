@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.*
import androidx.media3.common.Player
import cn.liuguang.cinema.CinemaModel
import cn.liuguang.cinema.MainActivity
import cn.liuguang.cinema.player.PlaybackService
import kotlin.math.roundToInt

/** Keep the controller, PlayerView, renderer and media clock in the same composition slot.
 * In-app browsing needs no second Activity, overlay window or PiP app-op. */
@Composable internal fun VideoStage(model: CinemaModel, activity: MainActivity, miniature: Boolean, bottom: Dp) {
    val layout=LocalLayout.current
    val density=LocalDensity.current
    var horizontal by rememberSaveable { mutableFloatStateOf(1f) }
    var vertical by rememberSaveable { mutableFloatStateOf(1f) }
    var dragging by remember { mutableStateOf(false) }
    val x=animateFloatAsState(horizontal,if (dragging || layout.reduce) snap() else tween(155,easing=glide),label="小窗吸附")
    val safe=if (miniature) Modifier.safeDrawingPadding().padding(
        start=12.dp,top=12.dp,end=12.dp,bottom=bottom+12.dp) else Modifier
    BoxWithConstraints(Modifier.fillMaxSize().then(safe)) {
        val width=if (miniature) {
            val goal=when {
                layout.tv -> (maxWidth*.30f).coerceIn(220.dp,420.dp)
                layout.tablet -> (maxWidth*.37f).coerceIn(208.dp,340.dp)
                else -> (maxWidth*.54f).coerceIn(172.dp,276.dp)
            }
            minOf(maxWidth,goal,(maxHeight*16f/9f).coerceAtLeast(148.dp))
        } else maxWidth
        val height=if (miniature) minOf(maxHeight,width*9f/16f) else maxHeight
        val roomX=with(density) { (maxWidth-width).toPx().coerceAtLeast(0f) }
        val roomY=with(density) { (maxHeight-height).toPx().coerceAtLeast(0f) }
        val shell=if (!miniature) Modifier.fillMaxSize() else {
            val shape=RoundedCornerShape(14.dp)
            Modifier.absoluteOffset { IntOffset((x.value*roomX).roundToInt(),(vertical*roomY).roundToInt()) }
                .size(width,height).shadow(8.dp,shape).clip(shape).background(Color.Black)
                .border(1.dp,Color.White.copy(.20f),shape).testTag("inline-player")
                .clickable(onClickLabel="打开正在播放的视频",onClick=model::returnToPlayer)
                .pointerInput(roomX,roomY) {
                    fun settle() { dragging=false; horizontal=if (horizontal>=.5f) 1f else 0f }
                    try {
                        detectDragGestures(onDragStart={ horizontal=x.value; dragging=true },
                            onDragEnd=::settle,onDragCancel=::settle) { change,amount ->
                            change.consume()
                            if (roomX>0f) horizontal=(horizontal+amount.x/roomX).coerceIn(0f,1f)
                            if (roomY>0f) vertical=(vertical+amount.y/roomY).coerceIn(0f,1f)
                        }
                    } finally { if (dragging) settle() }
                }
        }
        Box(shell) {
            PlayerScreen(model,activity,miniature)
            if (miniature) MiniControls(model,width)
        }
    }
}

@Composable private fun BoxScope.MiniControls(model: CinemaModel,width: Dp) {
    val service by PlaybackService.instance.collectAsState()
    val engine=service
    // The button acts on playWhenReady, which can change while isPlaying stays
    // false (buffering, focus loss, preparing a new decoder). Track that same
    // intent in the label and icon, including when the engine is replaced.
    val active = engine?.player
    var requested by remember(active) { mutableStateOf(active?.playWhenReady == true) }
    DisposableEffect(active) {
        val listener = object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                requested = playWhenReady
            }
        }
        active?.addListener(listener)
        requested = active?.playWhenReady == true
        onDispose { active?.removeListener(listener) }
    }
    val playing=engine!=null && !engine.ended && requested
    val size=minOf(48.dp,width/3)
    @Composable fun control(id: String, icon: ImageVector, name: String, action: ()->Unit) {
        // Keep the accessible action and its changing name on one stable button.
        // A label on the child glyph can otherwise be merged into the window.
        IconButton(action,Modifier.size(size).focusRing(CircleShape)
            .testTag("inline-$id").semantics { contentDescription = name }) {
            Box(Modifier.size(33.dp).background(Color.Black.copy(.61f),CircleShape),contentAlignment=Alignment.Center) {
                Icon(icon,null,Modifier.size(21.dp),tint=Color.White)
            }
        }
    }
    Row(Modifier.align(Alignment.TopCenter).fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
        control("restore",Icons.Outlined.OpenInFull,"返回播放页",model::returnToPlayer)
        if (engine!=null) {
            val failed=engine.failure.isNotBlank()
            control("toggle",when { failed -> Icons.Outlined.Refresh; playing -> Icons.Outlined.Pause; else -> Icons.Outlined.PlayArrow },
                when { failed -> "重试小窗播放"; playing -> "暂停小窗"; else -> "继续小窗播放" }) {
                when {
                    failed -> engine.retry()
                    engine.ended -> { engine.seekFromUser(0); engine.player.play() }
                    engine.player.playWhenReady -> engine.player.pause()
                    else -> engine.player.play()
                }
            }
        }
        control("close",Icons.Outlined.Close,"关闭小窗并结束播放",model::endVideo)
    }
    if (engine?.buffering==true) LinearProgressIndicator(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(2.dp))
}
