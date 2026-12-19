package cn.liuguang.cinema.ui

import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.*

/** Cubic Hermite travel in screen units. Carry a fling's velocity into a
 * retarget, limit any single long frame and arrive with zero velocity. */
internal class StripTravel(private val distance: Float, incoming: Float, tv: Boolean) {
    private val millis = ((if (tv) 182f else 251f)*sqrt(distance)).coerceIn(82f,251f)
    private val slope = when {
        incoming == 0f -> 1.46f
        incoming < 0f -> .88f
        else -> (incoming*millis/(1000*distance.coerceAtLeast(.0001f))).coerceIn(.55f,2.15f)
    }
    fun advance(progress: Float, elapsedMs: Float, durationScale: Float): Float =
        if (durationScale <= 0f || !durationScale.isFinite() || elapsedMs >= 220f) 1f
        else (progress + elapsedMs.coerceIn(0f,32f)/(millis*durationScale)).coerceIn(0f,1f)
    fun position(t: Float) = (t*t*(3-2*t)+slope*t*(1-t)*(1-t)).coerceIn(0f,1f)
    fun velocity(t: Float) = (1-t)*(6*t+slope*(1-3*t))*1000f*distance/millis
}

/** The part of a page that is actually on screen, as fractions of the viewport. */
internal data class Pane<T : Any>(val page: T,val x: Float,val left: Float,val right: Float) {
    val coverage get() = right-left
}

private fun Float.unit() = coerceIn(0f,1f)

/** A tab change translates the visible strip exactly once. An interrupted jump uses
 * the visible portions as its source, never completing an abandoned trip first.
 * If the destination is already visible its two edges expand in place. */
internal class Slide<T : Any>(
    val panes: List<Pane<T>>,val target: Int,
    val fromIndex: Float,val toIndex: Int,initial: Float = 0f
) {
    val goal = panes[target]
    val distance = (1f-goal.coverage).unit()
    val direction = when {
        goal.x > 0f -> 1
        goal.x < 0f -> -1
        else -> (toIndex-fromIndex).sign.toInt()
    }
    var progress by mutableFloatStateOf(initial)
    val index get() = fromIndex+(toIndex-fromIndex)*progress

    fun x(i: Int,t: Float): Float = when {
        i < target -> panes[i].x-goal.left*t
        i > target -> panes[i].x+(1f-goal.right)*t
        else -> goal.x*(1f-t)
    }

    // Adjacent clips use this same function and the same integer rounding.
    fun edge(i: Int,t: Float): Float = when {
        i == 0 -> 0f
        i == panes.size -> 1f
        i <= target -> (panes[i].left-goal.left*t).unit()
        else -> (panes[i].left+(1f-goal.right)*t).unit()
    }

    fun foremost(): T {
        val t = progress
        return panes[panes.indices.maxBy { edge(it+1,t)-edge(it,t) }].page
    }

    fun visible(): List<Pane<T>> {
        val t = progress
        return panes.mapIndexedNotNull { i,pane ->
            val l = edge(i,t)
            val r = edge(i+1,t)
            if (l >= r) null else Pane(pane.page,x(i,t),l,r)
        }
    }

    fun towards(page: T,order: List<T>,sign: Int = 0): Slide<T> {
        val idx = order.indexOf(page).coerceAtLeast(0)
        val start = if (panes.size == 1) order.indexOf(goal.page).coerceAtLeast(0).toFloat() else index
        val keep = visible()
        val existing = keep.indexOfFirst { it.page == page }
        if (existing >= 0) return Slide(keep,existing,start,idx)
        return if (if (sign != 0) sign > 0 else idx >= start)
            Slide(keep+Pane(page,1f,1f,1f),keep.size,start,idx)
        else Slide(listOf(Pane(page,-1f,0f,0f))+keep,0,start,idx)
    }

    companion object {
        fun <T : Any> resting(page: T) = Slide(listOf(Pane(page,0f,0f,1f)),0,0f,0,1f)
    }
}

internal data class PaneClip(val left: Int,val right: Int) : Shape {
    override fun createOutline(size: Size,layoutDirection: LayoutDirection,density: Density) =
        Outline.Rectangle(Rect(left.toFloat(),0f,right.toFloat(),size.height))
}
