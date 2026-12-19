package cn.liuguang.cinema.player

import kotlin.math.abs

internal data class HlsBreak(val startMs:Long, val endMs:Long) {
    val length get() = endMs-startMs
    operator fun contains(position:Long) = position>=startMs && position<endMs
}

/** Times in this object always refer to the original media playlist. Only
 * actual removals change the clock. Unconfirmed repeats remain user actions. */
internal class HlsTimeline(
    val originalMs: Long, val cuts: List<HlsBreak>, val segments:Int,
    val external:Int=0, val suggestions:List<HlsBreak> = emptyList()
) {
    val removedMs = cuts.sumOf { it.length }
    val cleanMs = originalMs-removedMs
    val breaks = cuts.size+external
    val notice get() = "M3U8 已净化 ${breaks} 段插播" +
        if (removedMs>0) " · " + (removedMs / 1000.0).let { if (it%1.0==0.0) it.toLong().toString() else "%.1f".format(java.util.Locale.ROOT,it) } + " 秒" else ""

    fun toOriginal(position:Long):Long {
        var offset=0L
        for (cut in cuts) {
            if (position < cut.startMs-offset) break
            offset+=cut.length
        }
        return (position.coerceIn(0,cleanMs)+offset).coerceAtMost(originalMs)
    }

    fun toClean(position:Long):Long {
        var offset=0L
        for (cut in cuts) {
            if (position<=cut.startMs) break
            offset+=minOf(cut.endMs,position)-cut.startMs
        }
        return position.coerceIn(0,originalMs).minus(offset).coerceIn(0,cleanMs)
    }

    /** A duration of zero marks an explicit seek or cross-source handoff.
     * Never rebase a seek twice, or guess which edition a short delta means. */
    fun resume(position:Long, savedDuration:Long, cleaned:Boolean):Long {
        if (cuts.isEmpty() || savedDuration<=0 || position !in 0..savedDuration) return position
        val before = abs(savedDuration - if (cleaned) originalMs else cleanMs)
        val after = abs(savedDuration - if (cleaned) cleanMs else originalMs)
        if (before>500L || before>=after) return position
        return if (cleaned) toClean(position) else toOriginal(position)
    }
}

internal class HlsEdit(val playlist:String, val timeline:HlsTimeline)
