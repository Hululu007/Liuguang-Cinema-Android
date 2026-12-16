package cn.liuguang.cinema.player

import kotlin.math.roundToInt

/** The editor uses normalized coordinates of the displayed, rotated video.
 * MediaCodec accepts unrotated pixels in top,left-bottom,right order. */
internal data class ClipRegion(val x: Float,val y: Float,val halfWidth: Float = .195f,val halfHeight: Float = .25f) {
    init {
        require(x.isFinite() && y.isFinite() && halfWidth in .04f.. .49f && halfHeight in .04f.. .49f)
    }
    val centerX = x.coerceIn(halfWidth,1-halfWidth)
    val centerY = y.coerceIn(halfHeight,1-halfHeight)
    fun offsetRects(w: Int,h: Int,rotation: Int): String {
        require(w > 0 && h > 0)
        val (px,py) = when (rotation) {
            0 -> centerX to centerY
            90 -> centerY to 1-centerX
            180 -> 1-centerX to 1-centerY
            270 -> 1-centerY to centerX
            else -> throw IllegalArgumentException("画面方向无效")
        }
        val dx = if (rotation % 180 == 0) halfWidth else halfHeight
        val dy = if (rotation % 180 == 0) halfHeight else halfWidth
        val x0 = ((px-dx)*w).roundToInt().coerceIn(0,w-1)
        val y0 = ((py-dy)*h).roundToInt().coerceIn(0,h-1)
        val x1 = ((px+dx)*w).roundToInt().coerceIn(x0+1,w)
        val y1 = ((py+dy)*h).roundToInt().coerceIn(y0+1,h)
        return "$y0,$x0-$y1,$x1=-6"
    }
}
