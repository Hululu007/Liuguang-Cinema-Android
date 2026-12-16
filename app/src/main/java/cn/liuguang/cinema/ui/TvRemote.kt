package cn.liuguang.cinema.ui

import android.view.KeyEvent as NativeKey
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal fun Key.isConfirm() = this == Key.DirectionCenter || this == Key.Enter || this == Key.NumPadEnter

private class Press {
    var started = -1L
    var pending: Job? = null
    fun cancel() { pending?.cancel(); pending = null; started = -1L }
}

/** Some remotes send a stream of repeat events, others just DOWN and UP.
 * Do not let a held OK click the option that appears underneath, or fire after focus moved. */
@Composable internal fun Modifier.tvConfirm(enabled: Boolean, owner: Any, click: () -> Unit, hold: () -> Unit): Modifier {
    if (!enabled) return this
    val scope = rememberCoroutineScope()
    val press = remember(owner) { Press() }
    val timeout = LocalViewConfiguration.current.longPressTimeoutMillis
    val primary by rememberUpdatedState(click)
    val alternate by rememberUpdatedState(hold)
    DisposableEffect(press) { onDispose { press.cancel() } }
    return onFocusChanged { if (!it.hasFocus) press.cancel() }.onPreviewKeyEvent { e ->
        if (!e.key.isConfirm()) return@onPreviewKeyEvent false
        val event = e.nativeKeyEvent
        when (event.action) {
            NativeKey.ACTION_DOWN -> if (event.repeatCount == 0) {
                press.cancel()
                press.started = event.downTime
                press.pending = scope.launch {
                    delay(timeout)
                    press.cancel()
                    alternate()
                }
            }
            NativeKey.ACTION_UP -> {
                val accept = press.started >= 0 && !event.isCanceled
                val elapsed = event.eventTime - press.started
                press.cancel()
                if (accept) { if (elapsed >= timeout) alternate() else primary() }
            }
        }
        true
    }
}

internal val Playback.hasChoices get() = film.lines.size > 1 || currentLine.episodes.size > 1 || stations.size > 1

internal fun Overlay.quickOptions() {
    if (locked || drawer != null) return
    preview = null
    touch()
    drawer = Drawer.More
}

internal fun Overlay.tvDigits(event: KeyEvent, item: Playback): Boolean {
    val code = event.nativeKeyEvent.keyCode
    val number = when (code) {
        in NativeKey.KEYCODE_0..NativeKey.KEYCODE_9 -> code - NativeKey.KEYCODE_0
        in NativeKey.KEYCODE_NUMPAD_0..NativeKey.KEYCODE_NUMPAD_9 -> code - NativeKey.KEYCODE_NUMPAD_0
        else -> -1
    }
    val total = if (item.live) item.stations.size else item.currentLine.episodes.size
    if (number >= 0 && total > 1) {
        if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0) {
            preview = null
            digits = (if (digits.length < 5) digits else "") + number
            digitsChanged++
        }
        return true
    }
    if (digits.isEmpty()) return false
    if (event.key.isConfirm()) {
        if (event.type == KeyEventType.KeyUp && !event.nativeKeyEvent.isCanceled && engine.current === item) {
            val slot = (digits.toIntOrNull() ?: 0) - 1
            if (slot in 0 until total) {
                digits = ""
                if (!item.live) chooseEpisode(item,item.line,slot)
                else if (slot != item.stationIndex) model.play(LiveCodec.tune(item,slot))
            } else { digits = ""; model.alert("可选编号为 1 到 $total") }
        }
        return true
    }
    if (event.key == Key.Backspace || event.key == Key.DirectionLeft) {
        if (event.type == KeyEventType.KeyDown) { digits = digits.dropLast(1); digitsChanged++ }
        return true
    }
    // System volume, transport and power keys must remain available.
    if (event.type == KeyEventType.KeyDown) digits = ""
    return false
}

@Composable internal fun BoxScope.TvNumberPreview(state: Overlay, item: Playback) {
    val slot = (state.digits.toIntOrNull() ?: 0) - 1
    val name = if (item.live) item.stations.getOrNull(slot)?.name else item.currentLine.episodes.getOrNull(slot)?.name
    val total = if (item.live) item.stations.size else item.currentLine.episodes.size
    Column(Modifier.align(Alignment.TopEnd).padding(LocalLayout.current.safeTv).widthIn(max=310.dp)
        .testTag("tv-digits").clip(radius).background(ink.copy(.94f)).padding(horizontal=22.dp,vertical=14.dp),
        horizontalAlignment=Alignment.End,verticalArrangement=Arrangement.spacedBy(4.dp)) {
        Text(state.digits,style=typography.headlineLarge,fontWeight=FontWeight.Bold,color=LocalDaylight.current.lightTrack)
        Text(name ?: "可选 1–$total",style=typography.titleMedium,color=pearl,maxLines=2,overflow=TextOverflow.Ellipsis)
        Text(if(name==null) "左键删除　返回取消" else "确定播放　返回取消",style=typography.bodyMedium,color=pearl.copy(.79f))
    }
}
