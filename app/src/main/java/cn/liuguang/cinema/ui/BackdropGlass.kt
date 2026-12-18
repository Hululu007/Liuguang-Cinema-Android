package cn.liuguang.cinema.ui

import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.*
import androidx.compose.ui.layout.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.unit.*

/**
 * Keep the page and navigation as siblings. The page is recorded once, and only
 * the portion under the dock is composited into the blurred navigation layer.
 * Never record the reader itself (or a SurfaceView). Do not pass a mutable
 * DrawScope as Density to a nested recording.
 */
internal class PageLayer(val layer: GraphicsLayer,val density: Density) {
    var origin by mutableStateOf(Offset.Zero)
    var paused by mutableStateOf(false)
    var recorded by mutableStateOf(false)
}

@Composable internal fun rememberPageLayer(active: Boolean): PageLayer? {
    if (Build.VERSION.SDK_INT < 31 || !active || !LocalGlass.current.dynamic ||
        !LocalView.current.isHardwareAccelerated || LocalInspectionMode.current) return null
    val layer = rememberGraphicsLayer()
    val local = LocalDensity.current
    return remember(layer,local.density,local.fontScale) {
        PageLayer(layer,Density(local.density,local.fontScale))
    }
}

internal fun Modifier.pageLayer(page: PageLayer?) = if (page == null) this else
    onGloballyPositioned { page.origin = it.positionInRoot() }.drawWithContent {
        if (page.paused || size.isEmpty() || !drawContext.canvas.nativeCanvas.isHardwareAccelerated) drawContent()
        else {
            val bounds = IntSize(size.width.toInt(),size.height.toInt())
            val direction = layoutDirection
            page.layer.record(page.density,direction,bounds) { this@drawWithContent.drawContent() }
            if (!page.recorded) page.recorded = true
            drawLayer(page.layer)
        }
    }

@Composable internal fun BoxScope.GlassSample(page: PageLayer) {
    var origin by remember { mutableStateOf(Offset.Zero) }
    val radius = with(LocalDensity.current) { 13.dp.toPx() }
    val soften = remember(radius) { BlurEffect(radius,radius,TileMode.Clamp) }
    Box(Modifier.matchParentSize().clip(glassPill).onGloballyPositioned { origin = it.positionInRoot() }
        .graphicsLayer { renderEffect = soften; clip = true }
        .drawBehind {
            if (drawContext.canvas.nativeCanvas.isHardwareAccelerated && page.recorded) {
                val offset = page.origin - origin
                translate(offset.x,offset.y) { drawLayer(page.layer) }
            }
        })
}
