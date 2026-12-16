package cn.liuguang.cinema.ui

import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.Painter

/** A local dusk silhouette for the first draw of a remote poster. No extra image request or animation. */
internal class CoverLight(day: Daylight, seed: Int) : Painter() {
    override val intrinsicSize = Size.Unspecified
    private val horizon = lerp(day.lightTrack, day.tint, Math.floorMod(seed, 11) / 14f)
    private val sky = Brush.verticalGradient(listOf(day.skyTop, lerp(day.skyTop,horizon,.68f),ink))
    private val slope = Math.floorMod(seed, 5) * .04f
    private val sun = .73f - slope
    private val rim = day.brightTrack
    override fun DrawScope.onDraw() {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return
        drawRect(sky)
        val glow = Offset(w*sun,h*(.38f+slope*.5f))
        val r = size.minDimension*.084f
        drawCircle(Brush.radialGradient(listOf(rim.copy(.48f),Color.Transparent),glow,r*5f),r*5f,glow)
        drawCircle(pearl.copy(.78f),r,glow)
        repeat(3) { layer ->
            val y = h*(.46f+layer*.14f)
            val shift = if(layer==1) .26f+slope else -.1f+slope
            val ridge = Path().apply {
                moveTo(0f, y)
                cubicTo(w*.25f,y-h*.29f,w*(.63f+shift),y+h*.44f,w,y-h*.11f)
                lineTo(w,h)
                lineTo(0f,h)
                close()
            }
            drawPath(ridge,ink.copy(.34f+layer*.22f))
        }
    }
}
