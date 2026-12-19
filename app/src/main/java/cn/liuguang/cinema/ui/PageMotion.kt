package cn.liuguang.cinema.ui

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.Screen

/** Bounds in fractions of the navigation container, independent of status, fold or IME insets. */
internal data class MenuOrigin(val parent: Screen, val page: Screen, val bounds: Rect) {
    fun frame(size: Size, progress: Float): Rect {
        val left = 1f - progress.coerceIn(0f,1f)
        return Rect(size.width*bounds.left*left, size.height*bounds.top*left,
            size.width*(1f-(1f-bounds.right)*left), size.height*(1f-(1f-bounds.bottom)*left))
    }
}

/** Close the last few pixels onto the original row. A non-empty crop at zero would
 * replace a whole row of unrelated text/icons on the exact frame the layer is removed. */
internal fun menuAperture(frame: Rect, progress: Float, anchor: Float = .5f): Rect {
    val t = (progress / .20f).coerceIn(0f,1f)
    if (t >= 1f) return frame
    // Contract the width faster than the height near the end so the last visible
    // region matches an icon, never a white horizontal stroke through the label.
    val remainingX = 1f-t*t*(3f-2f*t)
    val remainingY = (1f-t)*(1f-t)
    val x = (frame.width*remainingX).coerceAtLeast(0f)
    val y = frame.height*.5f*remainingY
    return Rect(frame.left+x*anchor,frame.top+y,frame.right-x*(1f-anchor),frame.bottom-y)
}

/** Only a synchronous menu navigation can attach an origin. Do not reuse a tap after
 * opening a dialog, switching root tabs, refreshing data or navigating through a deep link. */
internal class MenuNavigation(private val current: () -> Screen) {
    var container: LayoutCoordinates? = null
    private var pending: MenuOrigin? = null
    private val origins = mutableMapOf<Int,MenuOrigin>()

    fun bounds(source: LayoutCoordinates?): Rect? {
        val host = container
        return if (source?.isAttached == true && host?.isAttached == true &&
            host.size.width > 0 && host.size.height > 0 && source.findRootCoordinates() === host.findRootCoordinates()) {
            val rect = host.localBoundingBoxOf(source,clipBounds=true)
            if (rect.isEmpty) null else Rect(rect.left/host.size.width,rect.top/host.size.height,
                rect.right/host.size.width,rect.bottom/host.size.height)
        } else null
    }

    fun open(source: LayoutCoordinates?, action: () -> Unit) {
        val page = current()
        val normalized = bounds(source)
        pending = null
        action()
        val next = current()
        if (page != next && normalized != null) pending = MenuOrigin(page,next,normalized)
    }

    fun preview(stack: List<Screen>): MenuOrigin? = origins[stack.size]?.takeIf {
        stack.size >= 2 && it.parent == stack[stack.size-2] && it.page == stack.last()
    }

    fun resolve(stack: List<Screen>, reduced: Boolean): MenuOrigin? {
        val next = pending
        pending = null
        origins.keys.removeAll { level ->
            level > stack.size || origins[level]?.page != stack[level-1] || origins[level]?.parent != stack[level-2]
        }
        if (reduced || stack.size < 2 || stack.last() == Screen.Player) return null
        if (next != null && next.parent == stack[stack.lastIndex-1] && next.page == stack.last()) origins[stack.size] = next
        return origins[stack.size]
    }
}

internal val LocalMenuNavigation = staticCompositionLocalOf<MenuNavigation?> { null }

@Composable internal fun Modifier.menuAction(action: () -> Unit): Modifier {
    val owner = LocalMenuNavigation.current ?: return clickable(role=Role.Button,onClick=action)
    val coords = remember { arrayOfNulls<LayoutCoordinates>(1) }
    return onPlaced { coords[0] = it }.pressFeedback()
        .clickable(interactionSource=null,indication=null,role=Role.Button) { owner.open(coords[0],action) }
}

private class MenuOutline(private val bounds: Rect, private val fraction: Float, private val scale: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val radius = minOf(with(density) { movingCorner(fraction).dp.toPx() } / scale, bounds.height/2,bounds.width/2)
        return Outline.Rounded(RoundRect(bounds,CornerRadius(radius)))
    }
}

// A gentle pickup, then a longer deceleration. Return covers a shorter interval
// with the same spatial path, and has no fade or secondary movement underneath.
internal val pageEase = CubicBezierEasing(.21f,.32f,.23f,1f)
internal val returnEase = CubicBezierEasing(.22f,.28f,.27f,1f)
internal val panelEase = CubicBezierEasing(.20f,.22f,.18f,1f)

/** Invert the timed return easing to keep the visible edge at the system gesture's progress. */
internal fun backTime(progress: Float): Float {
    val p = progress.coerceIn(0f,1f)
    if (p == 0f || p == 1f) return p
    var low = 0f
    var high = 1f
    repeat(12) {
        val mid = (low+high)*.5f
        if (returnEase.transform(mid) < p) low = mid else high = mid
    }
    return (low+high)*.5f
}

internal fun movingCorner(progress: Float): Float {
    val p = progress.coerceIn(0f,1f)
    val settle = ((p-.72f)/.28f).coerceIn(0f,1f)
    return (21f + 11f * (1f-(2f*p-1f)*(2f*p-1f))) * (1f-settle*settle*(3f-2f*settle))
}

internal fun ShellMotion.moves(incoming: Boolean) = when (this) {
    ShellMotion.Forward,ShellMotion.Peer -> incoming
    ShellMotion.Backward -> !incoming
    ShellMotion.None -> false
}

/** All travel and masking run in the same render layer. The rest of the scene does
 * not observe frame updates, allocate bitmaps, remeasure lists, or change opacity. */
@Composable internal fun Modifier.pageTravel(
    scope: AnimatedVisibilityScope,
    motion: ShellMotion, direction: Int, origin: MenuOrigin?,page: Screen,parent: Screen,
    moving: Boolean = true
): Modifier {
    val peer = motion == ShellMotion.Peer
    val tv = LocalLayout.current.tv
    val progress = if (moving) scope.transition.animateFloat(transitionSpec = {
        pageTiming(targetState == EnterExitState.Visible,tv,peer,origin != null)
    },label="页面行程") { state -> if (state == EnterExitState.Visible) 1f else 0f }
    else remember { mutableFloatStateOf(1f) }
    return pageTravelLayer(progress,peer,direction,origin,page,parent,visible=moving)
}

internal fun pageTiming(opening: Boolean,tv: Boolean,peer: Boolean,menu: Boolean) = tween<Float>(
    when {
        tv -> 178
        peer -> 250
        menu -> if (opening) 292 else 244
        opening -> 267
        else -> 226
    },easing=if (opening) pageEase else returnEase
)

@Composable internal fun Modifier.pageTravelLayer(
    progress: State<Float>, peer: Boolean, direction: Int, origin: MenuOrigin?, page: Screen, parent: Screen,
    visible: Boolean = true
): Modifier {
    val tv = LocalLayout.current.tv
    val top = if (LocalLayout.current.rail) null else WindowInsets.safeDrawing
    val layoutDirection = androidx.compose.ui.platform.LocalLayoutDirection.current
    val surface = LocalHeaderSurface.current
    val threshold = origin?.let { (1f - .025f/it.bounds.top.coerceAtLeast(.05f)).coerceIn(.5f,.98f) } ?: .5f
    if (visible && surface != null && page != parent) LaunchedEffect(progress,page,parent,threshold) {
        snapshotFlow { progress.value >= threshold }.collect { covered ->
            surface.top = if (covered) page else parent
        }
    }
    return interactiveFrames().graphicsLayer {
        if (!visible) return@graphicsLayer
        val p = progress.value.coerceIn(0f,1f)
        val remaining = 1f-p
        clip = p < .9999f
        if (origin != null) {
            // Move the new page's header out of the tapped row. A screen-space mask
            // on an otherwise stationary page would first show an unrelated middle row.
            val leading = minOf(.5f,32.dp.toPx() / (origin.bounds.width * size.width).coerceAtLeast(1f))
            val frame = menuAperture(origin.frame(size,p),p,
                if (layoutDirection == LayoutDirection.Rtl) 1f-leading else leading)
            // An empty platform outline disables clipping. Cull it instead of exposing the whole layer.
            alpha = if (frame.height < 1f || frame.width < 1f) 0f else 1f
            val scale = 1f - (1f-maxOf(.86f,origin.bounds.width,origin.bounds.height))*remaining
            val inset = minOf((top?.getTop(this) ?: 0)*remaining, (size.height*scale-frame.height).coerceAtLeast(0f))
            transformOrigin = TransformOrigin(0f,0f)
            translationX = frame.left
            translationY = frame.top-inset
            scaleX = scale
            scaleY = scale
            shape = if (!clip) RectangleShape else MenuOutline(Rect(0f,inset/scale,
                frame.width.coerceAtLeast(0f)/scale,(frame.height.coerceAtLeast(0f)+inset)/scale),p,scale)
        } else {
            transformOrigin = TransformOrigin(.5f,.5f)
            val travel = if (tv) 54.dp.toPx().coerceAtMost(size.width) else size.width
            translationX = remaining * (if (peer) direction else 1) * travel
            scaleX = 1f - (if (peer || tv) 0f else .035f)*remaining
            scaleY = scaleX
            shape = if (!clip || peer) RectangleShape else RoundedCornerShape(movingCorner(p).dp)
        }
        shadowElevation = if (clip && origin == null && !tv && !peer) minOf(1f,remaining*5f,p*5f)*2.dp.toPx() else 0f
    }
}
