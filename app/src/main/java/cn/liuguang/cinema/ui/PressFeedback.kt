package cn.liuguang.cinema.ui

import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.unit.IntSize

/** Immediate down feedback even in nested scrolling containers. It observes but never
 * consumes the pointer. Selection, long-press, semantics and focus stay with clickable. */
@Composable internal fun Modifier.pressFeedback(enabled: Boolean = true): Modifier =
    if (!enabled || LocalLayout.current.tv) this else then(PressElement(LocalContentColor.current.copy(alpha=.085f),LocalViewConfiguration.current.touchSlop))

private data class PressElement(val tint: Color,val slop: Float): ModifierNodeElement<PressNode>() {
    override fun create() = PressNode(tint,slop)
    override fun update(node: PressNode) { node.tint = tint; node.slop = slop }
}

private class PressNode(var tint: Color,var slop: Float) : Modifier.Node(), PointerInputModifierNode, DrawModifierNode {
    private var id: PointerId? = null
    private var origin = Offset.Zero

    override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) {
        if (pass != PointerEventPass.Initial) return
        val touch = pointerEvent.changes.singleOrNull()
        if (touch == null || !touch.pressed || touch.isConsumed) {
            release()
        } else if (!touch.previousPressed) {
            id = touch.id
            origin = touch.position
            invalidateDraw()
        } else if (id != null && (touch.id != id || (touch.position-origin).getDistanceSquared() > slop*slop)) release()
    }

    override fun onCancelPointerInput() = release()
    override fun onReset() = release()
    private fun release() {
        if (id == null) return
        id = null
        if (isAttached) invalidateDraw()
    }
    override fun ContentDrawScope.draw() {
        drawContent()
        if (id != null) drawRect(tint)
    }
}
