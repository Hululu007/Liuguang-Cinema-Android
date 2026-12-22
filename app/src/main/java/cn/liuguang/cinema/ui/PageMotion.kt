package cn.liuguang.cinema.ui

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.Modifier
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.Screen

/** Distinct spatial choreography per interaction surface, unified by shared easing and corner continuity. */
internal enum class TransitionStyle { Card, Menu, Pill }

/** Bounds in fractions of the navigation container, independent of status, fold or IME insets. */
internal data class MenuOrigin(
    val parent: Screen,
    val page: Screen,
    val bounds: Rect,
    val cornerDp: Float = 21f,
    val style: TransitionStyle = TransitionStyle.Menu
) {
    fun frame(size: Size, progress: Float): Rect {
        val p = progress.coerceIn(0f, 1f)
        val px = when (style) {
            TransitionStyle.Pill -> (p * (1.16f - .16f * p)).coerceIn(0f, 1f)
            TransitionStyle.Card, TransitionStyle.Menu -> p
        }
        val py = when (style) {
            TransitionStyle.Card -> (p * (.88f + .12f * p)).coerceIn(0f, 1f)
            TransitionStyle.Pill, TransitionStyle.Menu -> p
        }
        val remX = 1f - px
        val remY = 1f - py
        return Rect(size.width * bounds.left * remX, size.height * bounds.top * remY,
            size.width * (1f - (1f - bounds.right) * remX), size.height * (1f - (1f - bounds.bottom) * remY))
    }

    /** Full source rectangle in pixels. Kept whole so a tapped cover or menu row is never cropped. */
    fun sourceSize(size: Size): Size =
        Size((size.width * bounds.width).coerceAtLeast(0f), (size.height * bounds.height).coerceAtLeast(0f))

    /**
     * Uniform content scale during the tiled reveal. Matches the expanding container's
     * larger normalized axis at every progress point so the scaled page always fills
     * the whole rounded card/menu rectangle with zero transparent edge gap and zero stretch.
     */
    fun contentScale(progress: Float): Float {
        val p = progress.coerceIn(0f, 1f)
        val remaining = 1f - p
        val widthFraction = bounds.width + (1f - bounds.width) * p
        val heightFraction = bounds.height + (1f - bounds.height) * p
        return maxOf(widthFraction, heightFraction, 1f - (1f - maxOf(bounds.width, bounds.height)) * remaining)
            .coerceIn(.20f, 1f)
    }

    fun sourceRect(size: Size): Rect = frame(size, 0f)

    fun contentScale(size: Size, progress: Float): Float {
        if (size.width <= 0f || size.height <= 0f) return contentScale(progress)
        val rect = frame(size, progress)
        return maxOf(rect.width / size.width, rect.height / size.height).coerceIn(.20f, 1f)
    }

    fun revealScale(progress: Float): Float = contentScale(progress)

    fun cornerAt(progress: Float): Float {
        val p = progress.coerceIn(0f, 1f)
        val settle = 1f - smoothCurve(p)
        if (style != TransitionStyle.Card) return cornerDp * settle
        val midBloom = 4f * p * (1f - p) * 7f
        return (cornerDp + midBloom) * settle
    }
}

internal fun smoothCurve(progress: Float): Float {
    val p = progress.coerceIn(0f, 1f)
    return p * p * (3f - 2f * p)
}

/** Tiled reveals use a short smoothstep ramp at both ends of travel. At progress 0
 * the layer is completely transparent, so detaching it cannot flash a stale crop. */
internal fun menuRevealAlpha(progress: Float): Float {
    val p = progress.coerceIn(0f, 1f)
    return smoothCurve((p / .14f).coerceIn(0f, 1f))
}

/** Only a synchronous menu navigation can attach an origin. Do not reuse a tap after
 * opening a dialog, switching root tabs, refreshing data or navigating through a deep link. */
internal class MenuNavigation(private val current: () -> Screen) {
    var container: LayoutCoordinates? = null
    private var pending: MenuOrigin? = null
    private val origins = mutableMapOf<Int, MenuOrigin>()

    fun bounds(source: LayoutCoordinates?): Rect? {
        val host = container ?: return null
        if (!host.isAttached || host.size.width <= 0 || host.size.height <= 0 || source?.isAttached != true) return null
        val rect = try {
            val sameRoot = runCatching { source.findRootCoordinates() === host.findRootCoordinates() }.getOrDefault(false)
            if (sameRoot) host.localBoundingBoxOf(source, clipBounds = true)
            else {
                // Dialog/overlay windows have their own root. Window coordinates keep
                // the origin usable when the sheet covers the same display without
                // ever mixing incompatible coordinate spaces.
                val origin = source.localToWindow(Offset.Zero)
                val hostOrigin = host.localToWindow(Offset.Zero)
                val left = origin.x - hostOrigin.x
                val top = origin.y - hostOrigin.y
                Rect(left, top, left + source.size.width, top + source.size.height)
            }
        } catch (_: RuntimeException) {
            return null
        }
        if (rect.width <= 0f || rect.height <= 0f || !rect.left.isFinite() || !rect.top.isFinite() ||
            !rect.right.isFinite() || !rect.bottom.isFinite()) return null
        val left = (rect.left / host.size.width).coerceIn(0f, 1f)
        val top = (rect.top / host.size.height).coerceIn(0f, 1f)
        val right = (rect.right / host.size.width).coerceIn(0f, 1f)
        val bottom = (rect.bottom / host.size.height).coerceIn(0f, 1f)
        if (right <= left || bottom <= top) return null
        return Rect(left, top, right, bottom)
    }

    fun open(source: LayoutCoordinates?, action: () -> Unit, cornerDp: Float = 20f,
             style: TransitionStyle = TransitionStyle.Menu) {
        val page = current()
        val normalized = bounds(source)
        pending = null
        action()
        val next = current()
        if (page != next && normalized != null) pending = MenuOrigin(page, next, normalized, cornerDp, style)
    }

    fun preview(stack: List<Screen>): MenuOrigin? = origins[stack.size]?.takeIf {
        stack.size >= 2 && it.parent == stack[stack.size - 2] && it.page == stack.last()
    }

    fun resolve(stack: List<Screen>, reduced: Boolean): MenuOrigin? {
        val next = pending
        pending = null
        origins.keys.removeAll { level ->
            level > stack.size || level < 2 || origins[level]?.page != stack[level - 1] || origins[level]?.parent != stack[level - 2]
        }
        if (reduced || stack.size < 2 || stack.last() == Screen.Player) return null
        if (next != null && next.parent == stack[stack.lastIndex - 1] && next.page == stack.last()) origins[stack.size] = next
        return origins[stack.size]
    }
}

internal val LocalMenuNavigation = staticCompositionLocalOf<MenuNavigation?> { null }

@Composable internal fun Modifier.menuAction(action: () -> Unit): Modifier =
    menuAction(TransitionStyle.Menu, 20f, action)

@Composable internal fun Modifier.menuAction(
    style: TransitionStyle,
    cornerDp: Float = 20f,
    action: () -> Unit
): Modifier {
    val owner = LocalMenuNavigation.current ?: return clickable(role = Role.Button, onClick = action)
    val coords = remember { arrayOfNulls<LayoutCoordinates>(1) }
    return onPlaced { coords[0] = it }.pressFeedback()
        .clickable(interactionSource = null, indication = null, role = Role.Button) {
            owner.open(coords[0], action, cornerDp, style)
        }
}

private class MenuOutline(private val bounds: Rect, private val cornerDp: Float, private val scale: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val safeScale = scale.coerceAtLeast(.01f)
        val radius = minOf(with(density) { cornerDp.coerceAtLeast(0f).dp.toPx() } / safeScale,
            bounds.height / 2f, bounds.width / 2f).coerceAtLeast(0f)
        return if (radius <= .001f) Outline.Rectangle(bounds)
        else Outline.Rounded(RoundRect(bounds, CornerRadius(radius)))
    }
}

// Emphasized deceleration for forward travel; return keeps the shorter, symmetric
// spatial path. The same easing is inverted precisely for predictive back.
internal val pageEase = CubicBezierEasing(0.18f, 0.88f, 0.22f, 1f)
internal val returnEase = CubicBezierEasing(.22f, .28f, .27f, 1f)
internal val panelEase = CubicBezierEasing(.20f, .22f, .18f, 1f)

/** Invert the timed return easing to keep the visible edge at the system gesture's progress. */
internal fun backTime(progress: Float): Float {
    val p = progress.coerceIn(0f, 1f)
    if (p == 0f || p == 1f) return p
    var low = 0f
    var high = 1f
    repeat(24) {
        val mid = (low + high) * .5f
        if (returnEase.transform(mid) < p) low = mid else high = mid
    }
    return (low + high) * .5f
}

internal fun movingCorner(progress: Float): Float {
    val p = progress.coerceIn(0f, 1f)
    val settle = ((p - .72f) / .28f).coerceIn(0f, 1f)
    return (21f + 11f * (1f - (2f * p - 1f) * (2f * p - 1f))) * (1f - settle * settle * (3f - 2f * settle))
}

internal fun ShellMotion.moves(incoming: Boolean) = when (this) {
    ShellMotion.Forward, ShellMotion.Peer -> incoming
    ShellMotion.Backward -> !incoming
    ShellMotion.None -> false
}

/** All travel and masking run in the same render layer. The rest of the scene does
 * not observe frame updates, allocate bitmaps, remeasure lists, or change opacity. */
@Composable internal fun Modifier.pageTravel(
    scope: AnimatedVisibilityScope,
    motion: ShellMotion, direction: Int, origin: MenuOrigin?, page: Screen, parent: Screen,
    moving: Boolean = true
): Modifier {
    val peer = motion == ShellMotion.Peer
    val tv = LocalLayout.current.tv
    val progress = if (moving) scope.transition.animateFloat(transitionSpec = {
        pageTiming(targetState == EnterExitState.Visible, tv, peer, origin != null, origin?.style)
    }, label = "页面行程") { state -> if (state == EnterExitState.Visible) 1f else 0f }
    else remember { mutableFloatStateOf(1f) }
    return pageTravelLayer(progress, peer, direction, origin, page, parent, visible = moving)
}

internal fun pageTiming(
    opening: Boolean,
    tv: Boolean,
    peer: Boolean,
    menu: Boolean,
    style: TransitionStyle? = null
) = tween<Float>(
    when {
        tv -> 178
        peer -> 250
        menu && style == TransitionStyle.Card -> if (opening) 318 else 252
        menu && style == TransitionStyle.Pill -> if (opening) 258 else 212
        menu -> if (opening) 276 else 228
        opening -> 267
        else -> 226
    }, easing = if (opening) pageEase else returnEase
)

@Composable internal fun Modifier.pageTravelLayer(
    progress: State<Float>, peer: Boolean, direction: Int, origin: MenuOrigin?, page: Screen, parent: Screen,
    visible: Boolean = true
): Modifier {
    val layout = LocalLayout.current
    val reduced = layout.reduce
    val tv = layout.tv
    val surface = LocalHeaderSurface.current
    val threshold = origin?.let { (1f - .025f / it.bounds.top.coerceAtLeast(.05f)).coerceIn(.5f, .98f) } ?: .5f
    if (visible && surface != null && page != parent) LaunchedEffect(progress, page, parent, threshold) {
        snapshotFlow { progress.value >= threshold }.collect { covered ->
            surface.top = if (covered) page else parent
        }
    }
    return interactiveFrames().graphicsLayer {
        if (!visible || reduced) {
            alpha = 1f
            clip = false
            shape = RectangleShape
            translationX = 0f
            translationY = 0f
            scaleX = 1f
            scaleY = 1f
            shadowElevation = 0f
            return@graphicsLayer
        }
        val p = progress.value.coerceIn(0f, 1f)
        val remaining = 1f - p
        clip = p < .9999f
        if (origin != null) {
            // Expand the complete source rectangle to the viewport. The page content
            // scales uniformly to cover the expanding bounds without distortion or empty edges.
            val frame = origin.frame(size, p)
            alpha = if (frame.width < 1f || frame.height < 1f) 0f else menuRevealAlpha(p)
            val scale = origin.contentScale(size, p).coerceAtLeast(.01f)
            val overflowX = (size.width * scale - frame.width).coerceAtLeast(0f)
            val clipLeft = (overflowX * .5f) / scale
            transformOrigin = TransformOrigin(0f, 0f)
            translationX = frame.left - overflowX * .5f
            translationY = frame.top
            scaleX = scale
            scaleY = scale
            shape = if (!clip) RectangleShape else MenuOutline(
                Rect(clipLeft, 0f, clipLeft + frame.width.coerceAtLeast(0f) / scale,
                    frame.height.coerceAtLeast(0f) / scale),
                origin.cornerAt(p), scale)
            val peakElevation = when (origin.style) {
                TransitionStyle.Card -> 16.dp
                TransitionStyle.Pill -> 10.dp
                TransitionStyle.Menu -> 6.dp
            }
            shadowElevation = if (clip && !tv) minOf(1f, remaining * 4f, p * 4f) * peakElevation.toPx() else 0f
        } else {
            alpha = 1f
            transformOrigin = TransformOrigin(.5f, .5f)
            val travel = if (tv) 54.dp.toPx().coerceAtMost(size.width) else size.width
            translationX = remaining * (if (peer) direction else 1) * travel
            scaleX = 1f - (if (peer || tv) 0f else .035f) * remaining
            scaleY = scaleX
            shape = if (!clip || peer) RectangleShape else RoundedCornerShape(movingCorner(p).dp)
            shadowElevation = if (clip && !tv && !peer) minOf(1f, remaining * 5f, p * 5f) * 2.dp.toPx() else 0f
        }
    }
}
