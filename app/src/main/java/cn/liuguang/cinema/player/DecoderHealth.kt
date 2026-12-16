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
