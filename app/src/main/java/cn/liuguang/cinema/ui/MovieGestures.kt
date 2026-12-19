package cn.liuguang.cinema.ui

import android.os.SystemClock
import android.provider.Settings
import android.view.ViewConfiguration
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.MainActivity
import cn.liuguang.cinema.data.Playback
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.roundToInt

/** Act on the first release. A second nearby release may promote that action to
 * seek or play/pause without holding every single tap for the double-tap timeout. */
internal class MovieTaps(private val minMs: Long, private val maxMs: Long, private val slop: Float) {
    private var at: Long? = null
    private var point = Offset.Zero
    fun reset() { at = null }
    fun double(now: Long, position: Offset): Boolean {
        val previous = at
        if (previous != null && now-previous in minMs..maxMs &&
            (position-point).getDistanceSquared() <= slop*slop) {
            reset()
            return true
        }
        at = now
        point = position
        return false
    }
}

@Composable internal fun Modifier.movieGestures(state: Overlay, activity: MainActivity, item: Playback): Modifier {
    val engine = state.engine
    val player = state.player
    val locked = state.locked
    val adjust = state.store.flag("gestureLight",true)
    val boost = state.store.flag("gestureBoost",true) && !item.live && !locked
    return pointerInput(item,locked,player,boost) {
        val taps = MovieTaps(viewConfiguration.doubleTapMinTimeMillis,viewConfiguration.doubleTapTimeoutMillis,
            ViewConfiguration.get(activity).scaledDoubleTapSlop.toFloat())
        detectTapGestures(
            onPress = {
                try { if (!tryAwaitRelease()) taps.reset() }
                finally { if (boost) engine.endBoost() }
            },
            onLongPress = if (!boost) null else ({ taps.reset(); engine.beginBoost() }),
            onTap = { point ->
                if (locked || !taps.double(SystemClock.uptimeMillis(),point)) {
                    if (state.controls) state.controls = false else state.touch()
                } else when {
                    point.x < size.width/3 && !item.live -> {
                        state.seek(state.pos-state.step)
                        state.gesture = "后退 ${state.step/1000} 秒"
                    }
                    point.x > size.width*2/3 && !item.live -> {
                        state.seek(state.pos+state.step)
                        state.gesture = "快进 ${state.step/1000} 秒"
                    }
                    else -> state.toggle()
                }
            }
        )
    }.pointerInput(item,locked,player,adjust) {
        if (locked) return@pointerInput
        var direction = 0
        var origin = Offset.Zero
        var delta = Offset.Zero
        var reference = 0f
        var mark = 0L
        var changed = false
        try {
            detectDragGestures(
                onDragStart = { from ->
                    origin = from
                    direction = 0
                    delta = Offset.Zero
                    mark = state.pos
                },
                onDragEnd = {
                    if (changed) state.preview?.let(state::seek)
                    changed = false
                },
                onDragCancel = {
                    if (changed) state.preview = null
                    changed = false
                }
            ) { change, amount ->
                if (direction == 0) {
                    direction = when {
                        abs(amount.x) >= abs(amount.y) -> 1
                        !adjust -> -1
                        origin.x < size.width/2 -> 2
                        else -> 3
                    }
                    reference = if (direction == 2) activity.window.attributes.screenBrightness.takeIf { it >= 0f }
                        ?: runCatching { Settings.System.getInt(activity.contentResolver,Settings.System.SCREEN_BRIGHTNESS,128)/255f }.getOrDefault(.5f)
                    else player.volume
                }
                delta += amount
                if (direction == 1 && !item.live && state.duration > 0 && player.isCurrentMediaItemSeekable) {
                    val offset = delta.x / size.width.coerceAtLeast(1) * minOf(state.duration,180000L)
                    state.preview = (mark+offset.toLong()).coerceIn(0,state.duration)
                    state.touch()
                    changed = true
                    change.consume()
                } else if (direction in 2..3) {
                    val level = (reference - delta.y / size.height.coerceAtLeast(1)).coerceIn(0f,1f)
                    if (direction == 2) {
                        activity.window.attributes = activity.window.attributes.apply { screenBrightness = level.coerceAtLeast(.02f) }
                        state.gesture = "亮度  ${(level.coerceAtLeast(.02f)*100).roundToInt()}%"
                    } else {
                        player.volume = level
                        if (level > 0f) state.audioLevel = level
                        state.muted = level == 0f
                        state.gesture = "播放器音量  ${(level*100).roundToInt()}%"
                    }
                    change.consume()
                }
            }
        } finally {
            if (changed) state.preview = null
        }
    }
}

@Composable internal fun BoxScope.GestureFeedback(state: Overlay) {
    val message = state.gesture
    LaunchedEffect(message) {
        if (message.isNotBlank()) { delay(850); if (state.gesture == message) state.gesture = "" }
    }
    val tip = if (state.engine.boosting) "快进中  ${state.player.playbackParameters.speed}×" else message
    if (tip.isNotBlank()) Text(tip,Modifier.align(Alignment.TopCenter).padding(top = 43.dp)
        .glass(glassPill,Optic.Cinema,Color.Black.copy(.79f)).padding(horizontal = 18.dp,vertical = 9.dp),
        color = pearl,style = typography.labelMedium)
}
