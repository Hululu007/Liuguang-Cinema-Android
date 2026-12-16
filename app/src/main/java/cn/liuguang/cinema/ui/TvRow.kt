package cn.liuguang.cinema.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp

/** Default TV focus scrolling has a fractional pivot. Whole cells stay aligned to
 * the safe area when moving either way, leaving the glow outside the image. */
@OptIn(ExperimentalFoundationApi::class)
@Composable internal fun TvCellRow(margin: Dp, content: @Composable () -> Unit) {
    val gutter = with(LocalDensity.current) { margin.roundToPx().toFloat() }
    val alignment = remember(gutter) {
        object : BringIntoViewSpec {
            override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
                if (containerSize < size+gutter*2) return 0f
                val start = offset-gutter
                val end = offset+size+gutter-containerSize
                // A focused card may grow by 4%. Do not chase the scale animation.
                val slack = size*.035f + 1f
                return when {
                    start < -slack -> start
                    end > slack -> end
                    else -> 0f
                }
            }
        }
    }
    CompositionLocalProvider(LocalBringIntoViewSpec provides alignment, content=content)
}
