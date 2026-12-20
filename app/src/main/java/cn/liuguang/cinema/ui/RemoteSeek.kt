package cn.liuguang.cinema.ui

/** An UP can be routed to a different focus owner after a drawer or window
 * changes. Synthetic DPAD pairs can carry a fresh down time on release. */
internal class RemotePress(private val code: Int, private val device: Int, val started: Long) {
    fun matches(key: Int, source: Int, down: Long, time: Long): Boolean =
        code == key && device == source && time >= started &&
            (down == started || down == time || down == 0L)
}

/**
 * Position is a function of elapsed time, not Android's device-specific repeat rate.
 * A DOWN/UP-only remote and a very fast repeating remote follow the same timeline.
 * Release ends the motion. The caller still needs a separate confirmation to seek.
 */
internal class RemoteSeek(
    code: Int, device: Int, val started: Long, val previous: Long?,
    position: Long, stepMs: Long, private val forward: Boolean, private val fine: Boolean,
    private val holdMs: Long, downTime: Long = started
) {
    val press = RemotePress(code,device,downTime)
    private val origin = (previous ?: position).coerceAtLeast(0L)
    private val step = if (fine) 1_000L else stepMs.coerceIn(1_000L,180_000L)

    fun mark(now: Long, duration: Long): Long {
        val length = duration.coerceAtLeast(0)
        val start = origin.coerceAtMost(length)
        val held = (now - started).coerceIn(0L,MAX_HOLD) - holdMs
        val ticks = if (held < 0) 0L else 1L + held / TICK
        val units = if (fine) ticks else
            minOf(ticks,5L) + (ticks-5L).coerceIn(0L,8L)*2 + (ticks-13L).coerceAtLeast(0L)*4
        val distance = step*(1L + units)
        return if (forward) start + minOf(distance,length-start) else maxOf(0L,start-distance)
    }

    // Never leave a scheduled task running after a remote disconnects without UP.
    fun nextTick(now: Long): Long? {
        val elapsed = (now-started).coerceAtLeast(0L)
        return when {
            elapsed >= MAX_HOLD -> null
            elapsed < holdMs -> holdMs-elapsed
            else -> TICK - (elapsed-holdMs) % TICK
        }
    }

    private companion object {
        const val TICK = 160L
        const val MAX_HOLD = 30_000L
    }
}
