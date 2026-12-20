package cn.liuguang.cinema.ui

import android.view.KeyEvent as AndroidKey
import android.view.InputDevice
import android.view.ViewConfiguration
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ClosedCaption
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.*
import cn.liuguang.cinema.data.LiveCodec
import cn.liuguang.cinema.data.Playback

/** A TV box may identify itself as a tablet. Do not change its saved layout or
 * reinterpret regular typing, pointer input or a handset's volume keys. */
internal fun KeyEvent.playbackRemote(): Boolean {
    val native = nativeKeyEvent
    if (type != KeyEventType.KeyDown || native.repeatCount != 0) return false
    return when (native.keyCode) {
        AndroidKey.KEYCODE_DPAD_CENTER,AndroidKey.KEYCODE_MENU,AndroidKey.KEYCODE_CAPTIONS,
        AndroidKey.KEYCODE_GUIDE,AndroidKey.KEYCODE_MEDIA_REWIND,AndroidKey.KEYCODE_MEDIA_FAST_FORWARD,
        AndroidKey.KEYCODE_F11 -> true
        AndroidKey.KEYCODE_DPAD_LEFT,AndroidKey.KEYCODE_DPAD_RIGHT,
        AndroidKey.KEYCODE_DPAD_UP,AndroidKey.KEYCODE_DPAD_DOWN ->
            native.isFromSource(InputDevice.SOURCE_DPAD)
        else -> false
    }
}

/** Dispatch only the release of a control pressed in this player and layer. */
internal fun Overlay.releasedControl(event: KeyEvent): Boolean {
    val native = event.nativeKeyEvent
    if (event.type == KeyEventType.KeyDown && native.repeatCount == 0) controlPress = native.remotePress()
    if (event.type != KeyEventType.KeyUp || !controlPress.matches(native)) return false
    controlPress = null
    return !native.isCanceled
}

private fun Overlay.timeline(event: KeyEvent, item: Playback, focused: Boolean): Boolean {
    val native = event.nativeKeyEvent
    val code = native.keyCode
    val key = event.key
    if (remotePreview && key.isConfirm()) {
        // A cancelled press or the release of an unrelated OK must not commit.
        if (event.type == KeyEventType.KeyDown && native.repeatCount == 0) seeking = null
        if (releasedControl(event) && engine.current === item) preview?.let(::seek)
        return true
    }
    val media = code == AndroidKey.KEYCODE_MEDIA_FAST_FORWARD || code == AndroidKey.KEYCODE_MEDIA_REWIND
    val fine = remotePreview && (key == Key.DirectionUp || key == Key.DirectionDown)
    val arrow = key == Key.DirectionLeft || key == Key.DirectionRight
    if (!media && !fine && !(arrow && (focused || !controls || railFocused || remotePreview))) return false
    if (item.live || engine.rollingWindow || duration <= 0 || !player.isCurrentMediaItemSeekable) return false
    val current = seeking
    if (event.type == KeyEventType.KeyUp) {
        if (current != null && current.press.matches(native)) {
            seeking = null
            previewRemote(if (native.isCanceled) current.previous else current.mark(native.eventTime,duration))
        }
        return true
    }
    if (event.type == KeyEventType.KeyDown && native.repeatCount == 0 && engine.current === item) {
        val forward = code == AndroidKey.KEYCODE_MEDIA_FAST_FORWARD || key == Key.DirectionRight || key == Key.DirectionUp
        val press = RemoteSeek(code,native.deviceId,native.eventTime,preview,player.currentPosition,
            step,forward,fine,ViewConfiguration.getLongPressTimeout().toLong(),native.downTime)
        seeking = press
        previewRemote(press.mark(native.eventTime,duration))
        touch()
    }
    return true
}

internal fun Overlay.tune(item: Playback, delta: Int) {
    if (engine.current != item) return
    if (item.live && item.stations.size > 1)
        model.play(LiveCodec.tune(item, Math.floorMod(item.stationIndex+delta,item.stations.size)))
    else if (engine.canAdvance(delta)) engine.advance(delta)
    touch()
}

internal fun Overlay.handleKey(
    event: KeyEvent, item: Playback, tv: Boolean, focused: Boolean, actionFocus: FocusRequester,
    resizable: Boolean
): Boolean {
    val key = event.key
    val code = event.nativeKeyEvent.keyCode
    if (tv) {
        if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0) controlPress = null
        // Handle complete pairs before a slider, drawer or scrollable can eat BACK.
        if (key == Key.Back || key == Key.Escape) {
            if (releasedControl(event)) close()
            return true
        }
        if (code == AndroidKey.KEYCODE_MENU) {
            if (releasedControl(event)) {
                if (drawer != null) dismissDrawer()
                else if (!locked) {
                    tvTool = if (controls) focusedTvTool else ""
                    quickOptions()
                }
            }
            return true
        }
        if (drawer == null && !locked) {
            if (tvDigits(event,item)) return true
            if (timeline(event,item,focused)) return true
            if (resizable && code == AndroidKey.KEYCODE_F11) {
                if (releasedControl(event)) {
                    preview = null
                    tvSize()
                }
                return true
            }
        }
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
            AndroidKey.KEYCODE_CAPTIONS -> { tvTool = Icons.Outlined.ClosedCaption.name; captions(); return true }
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
        !tv && arrow && (focused || !controls || preview != null) &&
            !item.live && duration > 0 && player.isCurrentMediaItemSeekable -> {
            val delta = if (key == Key.DirectionLeft) -step else step
            val mark = ((preview ?: player.currentPosition.coerceAtLeast(0)) + delta).coerceIn(0,duration)
            seek(mark)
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
