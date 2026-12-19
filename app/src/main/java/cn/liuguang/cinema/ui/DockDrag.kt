package cn.liuguang.cinema.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.CinemaModel
import cn.liuguang.cinema.Screen
import kotlin.math.abs

/** Only the lens stretches beyond an end stop. The page never exposes a blank edge. */
internal class DockDrag {
    var held by mutableStateOf(false)
        private set
    var pull by mutableFloatStateOf(0f)
        private set

    fun handle(model: CinemaModel, strip: PageStrip<Screen>, rtl: Boolean, enabled: Boolean): Modifier {
        if (!enabled) return Modifier
        return Modifier.pointerInput(strip,rtl) {
            val order = Screen.primary
            val sign = if (rtl) -1f else 1f
            val threshold = 460.dp.toPx()
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed=false)
                val cell = size.width.toFloat() / order.size
                if (cell <= 0 || strip.dragging != null) return@awaitEachGesture
                val x = if (rtl) size.width-down.position.x else down.position.x
                var at = strip.indicator(order)
                if (abs(x / cell-.5f-at) > .5f) return@awaitEachGesture
                val tracker = VelocityTracker()
                tracker.addPosition(down.uptimeMillis,down.position)
                val start = awaitHorizontalTouchSlopOrCancellation(down.id) { change,_ ->
                    if (strip.dragging == null && !model.picker && model.stack.size == 1) {
                        change.consume()
                    }
                } ?: return@awaitEachGesture
                val source = model.root
                at = strip.indicator(order)
                strip.begin(source)
                pull = 0f
                held = true
                fun move(px: Float) {
                    if (strip.dragging != source) return
                    at = (at+px*sign/cell).coerceIn(-.75f,order.lastIndex+.75f)
                    val bounded = at.coerceIn(0f,order.lastIndex.toFloat())
                    pull = sign*(at-bounded)*.15f
                    strip.scrub(bounded,order)
                }
                try {
                    tracker.addPosition(start.uptimeMillis,start.position)
                    // Include the distance used to disambiguate a tap. Keep the lens under the finger.
                    move(start.position.x-down.position.x)
                    val completed = horizontalDrag(start.id) { change ->
                        tracker.addPosition(change.uptimeMillis,change.position)
                        move(change.positionChange().x)
                        change.consume()
                    }
                    if (completed && strip.dragging == source && source == model.root &&
                        model.stack.size == 1 && !model.picker) {
                        val speed = sign*tracker.calculateVelocity().x
                        val target = strip.releaseDock(speed,cell,threshold,order)
                        if (target != source) model.go(target)
                    }
                } finally {
                    if (strip.dragging == source) strip.cancelDrag()
                    held = false
                }
            }
        }
    }
}
