package cn.liuguang.cinema.ui

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import cn.liuguang.cinema.data.formatTime

/** Keep the built-in slider's keyboard and accessibility behavior, with a much thinner
 * track and separate cached range. The scrub target does not change the playback clock. */
@Composable internal fun TimeRail(state: Overlay,modifier: Modifier = Modifier) {
    DisposableEffect(state) { onDispose { state.railFocused = false } }
    val duration = state.duration.coerceAtLeast(1)
    val mark = state.preview ?: state.pos
    val plan = state.engine.viewing
    val value = (mark.toDouble()/duration).toFloat().coerceIn(0f,1f)
    val buffered = (state.buffered.toDouble()/duration).toFloat().coerceIn(0f,1f)
    val enabled = state.duration > 0 && state.player.isCurrentMediaItemSeekable
    CinemaSlider(value,0f..1f,"播放进度",formatTime(mark) + "，共 " + formatTime(duration),
        onChange = {
            if (state.preview == null) state.touch()
            state.preview = (it.toDouble()*duration).toLong()
        },
        onFinish = { state.preview?.let(state::seek) },
        modifier = modifier.onFocusChanged { state.railFocused = it.hasFocus }.testTag("playback-time"),
        use = RailUse.Playback, enabled = enabled, buffered = buffered,
        highlighted = state.preview != null, onCancel = { state.preview = null }) {
        fun marker(ms: Long,tint: Color) {
            if (ms in 1 until duration) railMark(ms.toFloat()/duration,tint)
        }
        marker(plan.timing.start(duration),pearl)
        marker(plan.timing.credits(duration),pearl)
        marker(plan.loopStart,Color(0xff7aefda))
        marker(plan.loopEnd,Color(0xff7aefda))
    }
}
