package cn.liuguang.cinema.player

import kotlin.math.roundToLong
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** A deterministic media-time layout. Check both entry and exit so that a long,
 * faster line cannot catch a short one. Pinned and reverse lines share the same lanes. */
internal class DanmakuPlan private constructor(
    val rows: List<Line>, val maxDuration: Long, val lineHeight: Float, val limits: Int
) {
    data class Line(val cue: TimedText.Cue, val width: Float, val row: Int, val duration: Long) {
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
            val count = (height*(style.area/100f)/lineHeight).toInt().coerceIn(1,100)
            val gap = (11+(3-style.density)*8)*density
            val capacity = intArrayOf(25,60,110,180)[style.density]
            val active = java.util.PriorityQueue<Long>()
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
