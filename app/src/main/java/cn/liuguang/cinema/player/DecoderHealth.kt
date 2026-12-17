package cn.liuguang.cinema.player

/**
 * Compare decoded playback time with the monotonic clock, only when the video is on
 * screen and data is available. A single busy UI frame, a seek or a slow connection
 * must never change the decoder. All counters are confined to one media session.
 */
internal class DecoderHealth {
    private var lastTime = 0L
    private var lastPosition = 0L
    private var lastFrames = 0
    private var lastBuffer = 0L
    private var lastSpeed = 0f
    private var lag = 0L
    private var misses = 0
    private var blank = 0L
    private var still = 0

    fun reset() {
        lastTime = 0
        lag = 0
        misses = 0
        blank = 0
        still = 0
    }

    fun observe(now: Long, position: Long, frames: Int, buffered: Long, speed: Float): Boolean {
        val elapsed = now - lastTime
        val progress = position - lastPosition
        val rendered = frames - lastFrames
        if (lastTime == 0L || elapsed !in 300L..12000L || speed != lastSpeed || speed !in .5f..2f ||
            lastBuffer < 5000 || buffered < 5000 || lastFrames <= 0 || rendered < 0 ||
            progress < 0 || progress > elapsed * speed + 750) reset()
        if (lastTime > 0) {
            val late = elapsed - (progress / speed).toLong()
            if (late > 520 && late > elapsed / 4) {
                lag += late
                misses++
            } else {
                lag = (lag - elapsed / 3).coerceAtLeast(0)
                if (lag == 0L) misses = 0
            }
            if (rendered == 0) {
                blank += progress
                still++
            } else {
                blank = 0
                still = 0
            }
        }
        lastTime = now
        lastPosition = position
        lastFrames = frames
        lastBuffer = buffered
        lastSpeed = speed
        return (misses >= 2 && lag >= 2100) || (still >= 3 && blank >= 3600)
    }
}

/** IJK reports instantaneous output rates, not Media3's cumulative rendered count.
 * Reject a single low sample, short queue, discontinuity or intentionally slow display.
 */
internal class NativeVideoHealth {
    private var lastTime = 0L
    private var lastPosition = 0L
    private var debt = 0L
    private var samples = 0

    fun reset() { lastTime = 0L; debt = 0L; samples = 0 }

    fun observe(now: Long, position: Long, buffered: Long, source: Float, screen: Float, output: Float): Boolean {
        val target = minOf(source,screen,60f)
        if (source !in 23f..121f || target !in 23f..60f || !output.isFinite() || output < 0 ||
            buffered < 1200 || position < 2000) {
            reset()
            return false
        }
        val elapsed = now - lastTime
        val progress = position - lastPosition
        if (lastTime == 0L || elapsed !in 350..2400 || progress !in 0..(elapsed + 500)) reset()
        if (lastTime != 0L) {
            // Never reopen on mildly uneven 60 Hz output or an isolated GPU pause.
            if (progress < elapsed * .72 || output < target * .72f) {
                debt += elapsed
                samples++
            } else {
                debt = (debt - 2 * elapsed).coerceAtLeast(0)
                if (debt == 0L) samples = 0
            }
        }
        lastTime = now
        lastPosition = position
        return samples >= 6 && debt >= 5200
    }
}
