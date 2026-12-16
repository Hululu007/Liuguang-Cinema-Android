package cn.liuguang.cinema.ui

import android.view.KeyEvent as AndroidKey
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.*
import cn.liuguang.cinema.data.LiveCodec
import cn.liuguang.cinema.data.Playback

internal fun Overlay.tune(item: Playback, delta: Int) {
    if (engine.current != item) return
    if (item.live && item.stations.size > 1)
        model.play(LiveCodec.tune(item, Math.floorMod(item.stationIndex+delta,item.stations.size)))
    else if (engine.canAdvance(delta)) engine.advance(delta)
    touch()
}

internal fun Overlay.handleKey(
    event: KeyEvent, item: Playback, tv: Boolean, focused: Boolean, actionFocus: FocusRequester
): Boolean {
    val key = event.key
    val code = event.nativeKeyEvent.keyCode
    if (tv) {
        // Handle complete pairs before a slider, drawer or scrollable can eat BACK.
        if (key == Key.Back || key == Key.Escape) {
            if (event.type == KeyEventType.KeyUp && !event.nativeKeyEvent.isCanceled) close()
            return true
        }
        if (code == AndroidKey.KEYCODE_MENU) {
            if (event.type == KeyEventType.KeyUp && !event.nativeKeyEvent.isCanceled) {
                if (drawer != null) dismissDrawer() else quickOptions()
            }
            return true
        }
        if (drawer == null && !locked && tvDigits(event,item)) return true
    }
    val arrow = key == Key.DirectionLeft || key == Key.DirectionRight
    // A Slider also handles KeyUp. During a remote preview, only OK commits the seek.
    if (event.type != KeyEventType.KeyDown) return tv && arrow && preview != null
    val first = event.nativeKeyEvent.repeatCount == 0
    if (key == Key.Escape) { if (first) close(); return true }
    if (drawer != null) return false
    val confirm = key.isConfirm()
    if (locked) {
        if (confirm) { locked = false; touch() }
        return confirm || key == Key.Spacebar
    }
    if (tv && controls) touch()
    if (tv && confirm && focused && preview == null) return false
    if (tv && preview == null && first) {
        when (code) {
            AndroidKey.KEYCODE_GUIDE, AndroidKey.KEYCODE_MEDIA_TOP_MENU -> {
                if (item.hasChoices) { touch(); drawer = Drawer.Episodes } else quickOptions()
                return true
            }
            AndroidKey.KEYCODE_CAPTIONS -> { captions(); return true }
            AndroidKey.KEYCODE_INFO -> { drawer = Drawer.Info; return true }
        }
    }
    val stepBy = when (event.nativeKeyEvent.keyCode) {
        AndroidKey.KEYCODE_CHANNEL_UP, AndroidKey.KEYCODE_PAGE_DOWN -> 1
        AndroidKey.KEYCODE_CHANNEL_DOWN, AndroidKey.KEYCODE_PAGE_UP -> -1
        else -> 0
    }
    if (stepBy != 0 && preview == null && (item.live && item.stations.size > 1 || engine.canAdvance(stepBy))) {
        if (first) tune(item,stepBy)
        return true
    }
    when {
        confirm && preview != null -> preview?.let(::seek)
        confirm && (focused || !controls) -> touch()
        arrow && (focused || !controls || preview != null || tv && railFocused) &&
            !item.live && duration > 0 && player.isCurrentMediaItemSeekable -> {
            val delta = if (key == Key.DirectionLeft) -step else step
            val mark = ((preview ?: player.currentPosition.coerceAtLeast(0)) + delta).coerceIn(0,duration)
            if (tv) { preview = mark; touch() } else seek(mark)
        }
        key == Key.DirectionDown || key == Key.DirectionUp -> when {
            preview != null -> return true
            tv && !controls && item.live && item.stations.size > 1 ->
                tune(item,if (key == Key.DirectionDown) 1 else -1)
            tv && key == Key.DirectionDown && item.hasChoices &&
                (!controls || focused || playFocused) -> {
                if (first) { touch(); drawer = Drawer.Episodes }
            }
            !controls || focused -> { touch(); runCatching { actionFocus.requestFocus() } }
            else -> return false
        }
        key == Key.Spacebar -> if (first) toggle()
        key == Key.M -> if (first) mute()
        key == Key.D -> if (first) { showComments = !showComments; touch() }
        key == Key.I -> drawer = Drawer.Info
        key == Key.P -> drawer = Drawer.Episodes
        key == Key.A -> if (first) { ratio = (ratio + 1) % ratios.size; touch() }
        key == Key.Z || key == Key.X -> { captionOffset += (if (key == Key.Z) -500L else 500L); touch() }
        else -> return false
    }
    return true
}
