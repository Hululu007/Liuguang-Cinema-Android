package cn.liuguang.cinema.player

/**
 * One media selection on the main thread. A network type, link speed advertised
 * by Wi-Fi, an empty buffer on seek or a cache hit cannot arm protection.
 * The only state read by a loader thread is [active].
 */
internal class LinkGuard(private val enabled: Boolean, private val live: Boolean = false) {
    @Volatile var active = false
        private set
    private var at = -1L
    private var previous = 0.0
    private var lossSince = -1L
    private var healthySince = -1L
    private var lastStall = -1L
    private var rapid = false

    fun reset() {
        active = false
        at = -1L
        lastStall = -1L
        rapid = false
        lossSince = -1L
        healthySince = -1L
    }

    fun stall(now: Long) {
        if (!enabled) return
        rapid = lastStall >= 0 && now - lastStall in 0..30_000
        lastStall = now
    }

    fun observe(now: Long, reading: DeliveryMeter.Reading, bufferedMs: Long, speed: Float,
                requiredBps: Long, loading: Boolean, waiting: Boolean): Boolean {
        if (!enabled) return false
        if (at >= 0 && now - at !in 0..6000 || !speed.isFinite() || speed !in .25f..4f) {
            reset()
            return false
        }
        if (at >= 0 && now - at < 200) return active
        val seconds = bufferedMs.coerceAtLeast(0) / (1000.0 * speed)
        val slope = if (at < 0) 0.0 else (seconds - previous) * 1000 / (now - at)
        previous = seconds
        at = now
        val ratio = if (!reading.stale && reading.bps.isFinite() && reading.bps > 0 && requiredBps > 0)
            reading.bps / (requiredBps.toDouble() * speed) else 0.0
        val safety = if (live) 3.0 else 10.0
        val plentiful = ratio >= 1.4 && (!waiting || slope > .15)
        val draining = slope < -.18 && loading
        // With a long progressive response there may be no completed meter sample.
        // Depletion while actually loading is useful evidence even in that case.
        val low = seconds <= safety && (waiting || draining || ratio > 0 && ratio < .96 && loading && slope < .12)
        val pressure = !plentiful && low && (ratio < 1.08 || waiting)
        if (!pressure) lossSince = -1L
        else if (lossSince < 0) lossSince = now
        val delay = when {
            waiting && rapid && ratio < 1.0 -> 0
            waiting && ratio in .001..0.90 -> 550
            waiting -> 1900
            ratio in .001..0.85 -> if (live) 700 else 1200
            else -> if (live) 1600 else 3100
        }
        if (pressure && now - lossSince >= delay) active = true
        if (active) {
            val healthy = !waiting && (plentiful || seconds >= safety && (!loading || slope > .05) ||
                ratio >= 1.12 && seconds > safety * .55 && slope >= -.1)
            if (!healthy) healthySince = -1L
            else if (healthySince < 0) healthySince = now
            if (healthy && now - healthySince >= (if (plentiful) 3200L else 7500L)) reset()
        }
        return active
    }
}

/** Media3 asks many times during a single rebuffer. Count each incident once.
 * Normal start, seek, live edge, ICY and a full allocator keep their own policies. */
internal class RebufferReserve(private val plan: BufferPlan) {
    private var count = 0
    private var last = -1L
    private var inProgress = false

    fun reset() { count = 0; last = -1L; inProgress = false }
    fun started() { inProgress = false }
    fun required(now: Long, rebuffering: Boolean, speed: Float): Long {
        if (!rebuffering || plan.live) { started(); return 0 }
        if (!inProgress) {
            count = if (last >= 0 && now - last in 0..45_000) minOf(3,count + 1) else 1
            last = now
            inProgress = true
        }
        val ms = when (count) { 1 -> 4100; 2 -> 5700; else -> 7500 }
        val rate = speed.takeIf { it.isFinite() && it > 0 }?.coerceIn(.25f,3f) ?: 1f
        return minOf(plan.min * 1000L,(ms * 1000L * rate).toLong())
    }
}
