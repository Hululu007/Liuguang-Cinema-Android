package cn.liuguang.cinema.player

import kotlin.math.roundToLong
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** A deterministic media-time layout. Check both entry and exit so that a long,
 * faster line cannot catch a short one. Pinned and reverse lines share the same lanes. */
internal class DanmakuPlan private constructor(
    val rows: List<Line>, val maxDuration: Long, val lineHeight: Float, val limits: Int
) {
    /** Precompute a safe travel rectangle including the rotated text bounds. */
    class Placement(motion: TimedText.Motion, width: Float, height: Float, horizontal: Float, vertical: Float) {
        private val radians=Math.toRadians(motion.rotation.toDouble())
        private val cosine=kotlin.math.abs(kotlin.math.cos(radians)).toFloat()
        private val sine=kotlin.math.abs(kotlin.math.sin(radians)).toFloat()
        private val rotatedWidth=width*cosine + height*sine
        private val rotatedHeight=height*cosine + width*sine
        val scale=minOf(1f,horizontal/rotatedWidth,vertical/rotatedHeight)
        private val left=scale*rotatedWidth*.5f
        private val top=scale*rotatedHeight*.5f
        private val roomX=(horizontal-2f*left).coerceAtLeast(0f)
        private val roomY=(vertical-2f*top).coerceAtLeast(0f)
        private val firstX=left+motion.startX*roomX
        private val firstY=top+motion.startY*roomY
        private val dx=(motion.endX-motion.startX)*roomX
        private val dy=(motion.endY-motion.startY)*roomY
        fun centerX(fraction: Float)=firstX+dx*fraction
        fun centerY(fraction: Float)=firstY+dy*fraction
    }
    data class Line(val cue: TimedText.Cue, val width: Float, val row: Int, val duration: Long,
                    val placement: Placement? = null) {
        val end = cue.start+duration
        val pinned = cue.mode == TimedText.Cue.TOP || cue.mode == TimedText.Cue.BOTTOM
        fun x(view: Int, stamp: Long): Float {
            if (pinned) return (view-width)*.5f
            val distance = (view+width)*((stamp-cue.start).toFloat()/duration)
            return if (cue.mode==TimedText.Cue.REVERSE) distance-width else view-distance
        }
    }

    fun lastAt(stamp: Long): Int {
        var low=0
        var high=rows.size
        while (low<high) {
            val i=(low+high) ushr 1
            if (rows[i].cue.start<=stamp) low=i+1 else high=i
        }
        return low-1
    }

    companion object {
        suspend fun build(input: List<TimedText.Cue>, style: DanmakuStyle, width: Int, height: Int,
                          lineHeight: Float, density: Float, measure: (String)->Float): DanmakuPlan {
            require(width>0 && height>0 && lineHeight>0)
            val count = (height*style.coverage/lineHeight).toInt().coerceIn(1,100)
            val gap = (11+(3-style.density)*8)*density
            val capacity = intArrayOf(25,60,110,180)[style.density]
            val active = java.util.PriorityQueue<Long>()
            val specials=java.util.PriorityQueue<Long>()
            val tails = arrayOfNulls<Line>(count)
            val lines = ArrayList<Line>()
            var previous = -1L
            var longest = 0L
            val context = currentCoroutineContext()
            for ((i,cue) in input.withIndex()) {
                if (i%128==0) context.ensureActive()
                if (cue.start<previous || !style.accepts(cue)) continue
                previous=cue.start
                while (active.isNotEmpty() && active.element()<=cue.start) active.remove()
                if (active.size>=capacity) continue
                val w = measure(cue.text)
                if (!w.isFinite() || w<=0) continue
                if (cue.mode==TimedText.Cue.SPECIAL) {
                    while (specials.isNotEmpty() && specials.element()<=cue.start) specials.remove()
                    if (specials.size>=minOf(6,count)) continue
                    val motion=cue.motion ?: continue
                    val duration=(cue.end-cue.start).coerceIn(200L,15000L)
                    val area=height*style.coverage
                    val placement=Placement(motion,w,lineHeight,width.toFloat(),area)
                    val line=Line(cue,w,0,duration,placement)
                    lines.add(line)
                    active.add(line.end)
                    specials.add(line.end)
                    longest=maxOf(longest,duration)
                    continue
                }
                val bottom = cue.mode==TimedText.Cue.BOTTOM
                val fixed = bottom || cue.mode==TimedText.Cue.TOP
                val duration = if (fixed) (4000.0/style.speed.coerceIn(.75f,1.5f)).roundToLong()
                    else (8200.0*(width/1280.0).coerceIn(.72,1.35) /
                        (style.speed*(1+w/(width*2.5)).coerceIn(1.0,1.28))).roundToLong()
                for (k in tails.indices) {
                    val lane = if (bottom) tails.lastIndex-k else k
                    val last = tails[lane]
                    if (last!=null && cue.start<last.end) {
                        if (last.pinned || fixed || last.cue.mode!=cue.mode) continue
                        val room = (cue.start-last.cue.start).toDouble()*(width+last.width)/last.duration-last.width
                        val exit = width-(last.end-cue.start).toDouble()*(width+w)/duration
                        if (room<gap || exit<gap) continue
                    }
                    val line=Line(cue,w,lane,duration)
                    tails[lane]=line
                    lines.add(line)
                    longest=maxOf(longest,duration)
                    active.add(line.end)
                    break
                }
            }
            return DanmakuPlan(lines,longest,lineHeight,count)
        }
    }
}
