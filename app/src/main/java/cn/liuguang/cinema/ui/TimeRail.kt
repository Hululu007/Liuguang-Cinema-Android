package cn.liuguang.cinema.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.data.formatTime

/** Keep the built-in slider's keyboard and accessibility behavior, with a much thinner
 * track and separate cached range. The scrub target does not change the playback clock. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun TimeRail(state: Overlay,modifier: Modifier = Modifier) {
    DisposableEffect(state) { onDispose { state.railFocused = false } }
    val duration = state.duration.coerceAtLeast(1)
    val mark = state.preview ?: state.pos
    val plan = state.engine.viewing
    val value = (mark.toDouble()/duration).toFloat().coerceIn(0f,1f)
    val buffered = (state.buffered.toDouble()/duration).toFloat().coerceIn(0f,1f)
    val thickness = if (state.preview != null) 6.dp else 4.dp
    val enabled = state.player.isCurrentMediaItemSeekable
    val sky = LocalDaylight.current
    val fill = remember(sky) { Brush.horizontalGradient(listOf(sky.lightTrack, sky.brightTrack)) }
    val scrub = state.preview != null
    Slider(value,{
        state.preview = (it.toDouble()*duration).toLong()
        state.touch()
    },modifier.onFocusChanged { state.railFocused = it.hasFocus }.heightIn(min = 48.dp).semantics {
        contentDescription = "播放进度"
        stateDescription = formatTime(mark) + "，共 " + formatTime(duration)
    },enabled = enabled, onValueChangeFinished = { state.preview?.let(state::seek) },
        thumb = {
            // The thumb keeps a fixed layout slot while the inner light expands.
            Box(Modifier.size(22.dp).background(sky.lightTrack.copy(if (scrub) .46f else .21f),CircleShape),
                contentAlignment = androidx.compose.ui.Alignment.Center) {
                Box(Modifier.size(if (scrub) 17.dp else 12.dp).background(pearl,CircleShape)
                    .border(1.6.dp,sky.lightTrack,CircleShape))
            }
        },
        track = {
            Canvas(Modifier.fillMaxWidth().height(18.dp)) {
                val at = size.height/2f
                val width = size.width
                val h = thickness.toPx()
                fun progress(end: Float, tint: Color) {
                    if (end > 0) drawLine(tint, Offset(0f,at), Offset(width*end,at),h,StrokeCap.Round)
                }
                fun marker(ms: Long, tint: Color) {
                    if (ms <= 0 || ms >= duration) return
                    val x = width * (ms.toFloat()/duration)
                    drawLine(tint,Offset(x,at-4.5.dp.toPx()),Offset(x,at+4.5.dp.toPx()),1.6.dp.toPx(),StrokeCap.Round)
                }
                drawLine(ink.copy(.58f),Offset(0f,at),Offset(width,at),h + 2.dp.toPx(),StrokeCap.Round)
                progress(1f,Color.White.copy(.26f))
                progress(buffered,Color.White.copy(.40f))
                if (value > 0f) drawLine(fill, Offset(0f,at),Offset(width*value,at),h,StrokeCap.Round)
                marker(plan.timing.start(duration),pearl)
                marker(plan.timing.credits(duration),pearl)
                marker(plan.loopStart,Color(0xff7aefda))
                marker(plan.loopEnd,Color(0xff7aefda))
            }
        })
}
