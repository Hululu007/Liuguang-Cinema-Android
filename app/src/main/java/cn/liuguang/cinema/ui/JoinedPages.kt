package cn.liuguang.cinema.ui

import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.*

internal class PageStrip<T : Any>(initial: T) {
    var slide by mutableStateOf(Slide.resting(initial))
        private set
    var dragging by mutableStateOf<T?>(null)
        private set
    var releaseId by mutableIntStateOf(0)
        private set
    var width = 0
    private var origin = slide
    private var dragSign = 0
    private var velocity = 0f

    fun indicator(order: List<T>): Float = if (slide.panes.size > 1) slide.index
        else order.indexOf(slide.goal.page).coerceAtLeast(0).toFloat()

    fun begin(selected: T) {
        origin = slide
        dragging = selected
        dragSign = 0
        velocity = 0f
    }

    /** Move by physical finger distance, including a reversal during an interrupted jump. */
    fun drag(pixels: Float, order: List<T>) {
        if (dragging == null || width <= 0 || pixels == 0f || !pixels.isFinite()) return
        val travel = (if (dragSign == 0) 0f else slide.progress*slide.distance*dragSign) - pixels/width
        if (travel == 0f) {
            slide = origin
            dragSign = 0
            return
        }
        val sign = travel.sign.toInt()
        if (sign != dragSign) {
            val current = origin.visible()
            val page = if (current.size > 1) {
                (if (sign > 0) current.last() else current.first()).page
            } else order.getOrNull(order.indexOf(current.single().page)+sign)
            if (page == null) {
                slide = origin
                dragSign = 0
                return
            }
            slide = origin.towards(page,order,sign)
            dragSign = sign
        }
        slide.progress = (abs(travel)/slide.distance.coerceAtLeast(.0001f)).coerceIn(0f,1f)
    }

    /** Stable on the current pair. Rebase the coordinate only at a crossed tab centre. */
    fun scrub(index: Float, order: List<T>) {
        if (dragging == null || !index.isFinite() || order.isEmpty()) return
        val at = index.coerceIn(0f,order.lastIndex.toFloat())
        if (at == indicator(order)) return
        val moving = slide
        if (moving.panes.size > 1) {
            val a = moving.fromIndex
            val b = moving.toIndex.toFloat()
            if (a != b && at > min(a,b) && at < max(a,b)) {
                moving.progress = (at-a)/(b-a)
                return
            }
        }
        val low = floor(at).toInt()
        val high = ceil(at).toInt()
        slide = if (low == high) Slide.resting(order[low])
            else Slide(listOf(Pane(order[low],0f,0f,1f),Pane(order[high],1f,1f,1f)),1,
                low.toFloat(),high,at-low)
    }

    fun releaseDock(speed: Float,cell: Float,threshold: Float,order: List<T>): T {
        val visible = slide.visible()
        val dest = when {
            speed > threshold -> visible.maxBy { order.indexOf(it.page) }
            speed < -threshold -> visible.minBy { order.indexOf(it.page) }
            else -> visible.maxBy { it.coverage }
        }
        return finish(dest.page,speed/cell.coerceAtLeast(1f))
    }

    fun cancelDrag() {
        if (dragging == null) return
        velocity = 0f
        dragging = null
        releaseId++
    }

    fun release(pixelsPerSecond: Float, threshold: Float): T {
        val visible = slide.visible()
        val dest = when {
            -pixelsPerSecond > threshold -> visible.last()
            pixelsPerSecond > threshold -> visible.first()
            else -> visible.maxBy { it.coverage }
        }
        return finish(dest.page,-pixelsPerSecond / width.coerceAtLeast(1))
    }

    private fun finish(page: T,speed: Float): T {
        velocity = speed.coerceIn(-6f,6f)
        dragging = null
        releaseId++
        return page
    }

    // A tap can stage the new layout in the same snapshot as the route change.
    fun request(target: T,order: List<T>) {
        if (dragging == null && slide.goal.page != target) slide = slide.towards(target,order)
    }

    suspend fun settle(target: T, order: List<T>, immediate: Boolean, tv: Boolean) {
        if (dragging == target && !immediate) return
        if (dragging == null && slide.panes.size == 1 && slide.goal.page == target) { velocity = 0f; origin = slide; return }
        dragging = null
        val release = releaseId
        if (!immediate) {
            val run = slide.takeIf { it.goal.page == target && it.progress == 0f } ?: slide.towards(target,order)
            val distance = run.distance
            if (distance > .0001f) {
                slide = run
                // Move on the route commit, then advance once per display tick.
                // The first tick of a tween used to repeat the commit position.
                val clock = StripTravel(distance,velocity*run.direction,tv)
                val scale = kotlin.coroutines.coroutineContext[androidx.compose.ui.MotionDurationScale]
                var last = 0L
                var t = 0f
                if (velocity == 0f && distance >= .95f) {
                    t = clock.advance(0f,6f,scale?.scaleFactor ?: 1f)
                    run.progress = clock.position(t)
                }
                while (t < 1f && dragging == null && release == releaseId && slide === run) {
                    withFrameNanos { now ->
                        if (dragging == null && release == releaseId && slide === run) {
                            val delta = if (last==0L) 8f else (now-last)/1_000_000f
                            last = now
                            t = clock.advance(t,delta,scale?.scaleFactor ?: 1f)
                            run.progress = clock.position(t)
                            velocity = clock.velocity(t)*run.direction
                        }
                    }
                }
            }
            if (dragging != null || release != releaseId || (distance > .0001f && slide !== run)) return
        }
        velocity = 0f
        slide = Slide.resting(target)
        origin = slide
    }
}

private class LastContent<T>(var value: T)

/** Keep the outgoing list and scroll state on their own side of the seam when a
 * shared query changes. Discard the reference as soon as its page leaves the strip. */
@Composable internal fun <T> pageContent(active: Boolean, value: T): T {
    val committed = remember { LastContent(value) }
    if (active) SideEffect { committed.value = value }
    return if (active) value else committed.value
}

/** The selected key owns interaction and semantics. Displacements are read only
 * from the graphics layers. The content is measured once at its final bounds. */
@Composable internal fun <T : Any> JoinedPages(
    selected: T, order: List<T>, modifier: Modifier = Modifier, enabled: Boolean = true,
    reduced: Boolean = LocalLayout.current.reduce, onSwipe: ((T) -> Unit)? = null, wrap: Boolean = false,
    strip: PageStrip<T> = remember { PageStrip(selected) },retained: Set<T> = emptySet(),
    content: @Composable (T) -> Unit
) {
    val tv = LocalLayout.current.tv
    val drag = strip.dragging
    val threshold = with(LocalDensity.current) { 520.dp.toPx() }
    val latest by rememberUpdatedState(selected)
    val callback by rememberUpdatedState(onSwipe)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val state = rememberDraggableState { delta -> strip.drag(delta,order) }
    val canSwipe = enabled && !tv && !reduced && onSwipe != null && order.size > 1
    LaunchedEffect(selected,order,drag,strip.releaseId,enabled,reduced,tv) {
        if (enabled && drag == selected) return@LaunchedEffect
        strip.settle(selected,order,reduced || !enabled,tv)
    }
    val gesture = if (!canSwipe) Modifier else Modifier
        .onSizeChanged { strip.width = it.width }
        .draggable(state,Orientation.Horizontal,reverseDirection=rtl,onDragStarted = { strip.begin(latest) },onDragStopped = { speed ->
            if (strip.dragging == latest) {
                val destination = strip.release(speed,threshold)
                if (destination != latest) callback?.invoke(destination)
            }
        })
    val run = strip.slide
    Box(modifier.clipToBounds().then(gesture)) {
        val keys = if (retained.isEmpty()) run.panes.map { it.page }
            else order.filter { page -> page in retained || run.panes.any { it.page == page } }
        keys.forEach { page ->
            key(page) {
                val index = run.panes.indexOfFirst { it.page == page }
                // Unplaced pages retain state without recording invisible display lists.
                val traveling = Modifier.layout { measurable,constraints ->
                    val child = measurable.measure(constraints)
                    layout(child.width,child.height) { if (index >= 0) child.place(0,0) }
                }.graphicsLayer {
                    if (index < 0) return@graphicsLayer
                    val width = size.width.roundToInt()
                    val t = run.progress
                    val left = (run.edge(index,t)*width).roundToInt()
                    val right = (run.edge(index+1,t)*width).roundToInt()
                    val x = (run.x(index,t)*width).roundToInt().coerceIn(right-width,left)
                    val start = if (left == 0) 0 else left-x
                    val end = if (right == width) width else right-x
                    translationX = if (left >= right) width.toFloat() else (if (rtl) -x else x).toFloat()
                    clip = true
                    shape = if (left >= right || (start == 0 && end == width)) RectangleShape
                        else if (rtl) PaneClip(width-end,width-start) else PaneClip(start,end)
                    val coverage = (run.edge(index + 1, t) - run.edge(index, t)).coerceIn(0f, 1f)
                    val calm = reduced || tv
                    val scale = if (calm) 1f else .992f + .008f * coverage
                    transformOrigin = TransformOrigin(.5f, .5f)
                    scaleX = scale
                    scaleY = scale
                }
                val bounds = if (wrap) Modifier.fillMaxWidth() else Modifier.fillMaxSize()
                Box(bounds.then(traveling).pageInput(selected == page)) { content(page) }
            }
        }
    }
}
