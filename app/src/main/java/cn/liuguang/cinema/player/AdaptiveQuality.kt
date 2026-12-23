package cn.liuguang.cinema.player

import cn.liuguang.cinema.data.StreamChoice
import cn.liuguang.cinema.data.StreamMetrics
import kotlin.math.pow
import kotlin.math.sqrt

/** Mirrors Windows NetworkThroughputMeter. All rates on this side are bits/s.
 * Owned by the main playback session. Cache hits and idle time are not new samples. */
internal class DeliveryMeter {
    data class Reading(val bps: Double, val stability: Double, val latency: Double, val stale: Boolean)

    private val bytes = LongArray(16)
    private val elapsed = LongArray(16)
    private var cursor = 0
    private var average = 0.0
    private var variance = 0.0
    private var latency = 0.0
    private var last = -1L

    fun record(now: Long, count: Long, ms: Int, ttfbUs: Long = 0) {
        if (count <= 0 || ms <= 0) return
        val duration = maxOf(ms,4).toLong()
        val rate = count * 8000.0 / duration
        last = now
        bytes[cursor] = count
        elapsed[cursor] = duration
        cursor = (cursor+1) % bytes.size
        if (ttfbUs in 1..30_000_000L) {
            val value = ttfbUs / 1000.0
            latency = if (latency == 0.0) value else latency*.8 + value*.2
        }
        if (average == 0.0) { average = rate; return }
        val weight = (count / 262144.0).coerceIn(.15,1.0)
        val bounded = minOf(rate,average*3)
        val alpha = (if (rate < average) .28 else .16) * weight
        average += (bounded-average)*alpha
        val delta = ((bounded-average)/average.coerceAtLeast(1.0)).coerceIn(-3.0,3.0)
        variance += (delta*delta-variance)*.18*weight
    }

    fun read(now: Long): Reading {
        if (last < 0) return Reading(0.0,0.0,latency,true)
        val harmonic = bytes.sumOf { it.toDouble() } * 8000.0 / elapsed.sum()
        val estimate = minOf(average*1.15,harmonic*.65 + average*.35)
        val idle = now-last
        val stale = idle > 12_000
        val decay = if (stale) .5.pow((idle-12_000)/15000.0).coerceAtLeast(.15) else 1.0
        val stability = (1.0 - (latency-400)/2500.0).coerceIn(.55,1.0)/(1+sqrt(variance.coerceAtLeast(0.0)))
        return Reading(estimate*decay,stability,latency,stale)
    }
}

/** Common budget for seamless manifest changes and the much costlier URL switches. */
internal class BufferPressure {
    private var lastTime = -1L
    private var lastBuffer = 0.0
    var slope = 0.0
        private set
    var horizon = 8.0
        private set

    fun reset() { lastTime = -1; slope = 0.0; horizon = 8.0 }

    fun safety(now: Long, seconds: Double, stable: Double, latency: Double, waiting: Boolean): Double {
        if (lastTime >= 0 && now > lastTime) {
            val dt = ((now-lastTime)/1000.0).coerceIn(.2,10.0)
            slope = slope*.65 + ((seconds-lastBuffer)/dt).coerceIn(-4.0,4.0)*.35
        }
        lastBuffer = seconds
        lastTime = now
        val health = (seconds/16).coerceIn(0.0,1.0)
        val rtt = ((latency-120)/150).coerceIn(0.0,6.0)
        val extra = when { waiting -> 5.0; slope < -.25 -> 3.5; else -> 0.0 }
        horizon = (8.0 + (1.0-stable)*14 + rtt + extra - health*2).coerceIn(8.0,34.0)
        val drain = if (slope < -.15) (-slope*.08).coerceAtMost(.14) else 0.0
        val delay = ((latency-250)/3000).coerceIn(0.0,.08)
        val factor = .66 + health*.20 + stable*.06 - drain - delay
        return (if (waiting) factor*.85 else factor).coerceIn(.50,.92)
    }
}

/** Session-local, user override wins. Preserve same-size variants during a downgrade.
 * Labeled mirrors without comparable quality are never treated as automatic choices. */
internal class AdaptiveQuality {
    private val pressure = BufferPressure()
    private var bufferingAt = -1L
    private var deficitAt = -1L
    private var stableAt = -1L
    private var lowerAfter = 0L
    private var raiseAfter = 0L
    private var raisedAt = -1L
    private var handled = 0
    private var penalty = 0
    private var restoring = false
    private val stalls = ArrayDeque<Long>()
    var targetBps = 0L
        private set
    var sequential = false
        private set
    val targetMs get() = (pressure.horizon*1000).toLong()

    fun stall(now: Long) {
        while (stalls.size >= 16) { stalls.removeFirst(); handled = maxOf(0,handled-1) }
        stalls.addLast(now)
    }

    fun interrupted() {
        bufferingAt = -1
        deficitAt = -1
        stableAt = -1
        targetBps = 0
        sequential = false
        pressure.reset()
    }

    fun next(now: Long, delivery: DeliveryMeter.Reading, bufferedMs: Long, rate: Float,
             waiting: Boolean, maySwitch: Boolean, active: StreamChoice?, videoBps: Int, audioBps: Long,
             steps: List<StreamChoice>, protection: Boolean = false): StreamChoice? {
        val speed = if (rate.isFinite() && rate > 0) rate.toDouble().coerceIn(.25,4.0) else 1.0
        val reserve = bufferedMs.coerceAtLeast(0) / (1000.0 * speed)
        val throughput = delivery.bps.takeIf { !delivery.stale && it.isFinite() && it > 0 } ?: 0.0
        val latency = delivery.latency.takeIf { it.isFinite() && it > 0 } ?: 0.0
        val measured = delivery.stability.takeIf { it.isFinite() }?.coerceIn(0.0,1.0) ?: 0.0
        val stable = if (measured == 0.0 && throughput == 0.0 && reserve == 0.0 && latency == 0.0) .85 else measured
        val safety = pressure.safety(now,reserve,stable,latency,waiting)
        targetBps = (throughput*safety/speed).toLong()
        val video = active?.bps?.takeIf { it>0 } ?: videoBps.toLong()
        val required = if (video > 0) (video.toDouble() + audioBps.coerceAtLeast(0))*speed else 0.0
        val ratio = if (required > 0) throughput/required else 0.0
        sequential = waiting || stable < .50 || ratio > 0 && ratio < 1.15 || reserve < pressure.horizon*.45
        if (!maySwitch || active == null || steps.size < 2) {
            bufferingAt = -1; deficitAt = -1; stableAt = -1
            return null
        }
        val index = steps.indexOf(active)
        if (index < 0) return null
        val up = steps.getOrNull(index-1)
        while (stalls.isNotEmpty() && now-stalls.first() > 60_000) {
            stalls.removeFirst()
            handled = maxOf(0,handled-1)
        }
        val severe = waiting && (reserve <= 4.5 || ratio > 0 && ratio < .85)
        val deficit = ratio > 0 && ratio < (if (protection) .92 else .68) && reserve <= 6 &&
            (pressure.slope < -.18 || waiting)
        // Respond early only when actual throughput confirms the deficit.
        val strained = protection && ratio > 0 && ratio < .92 && !delivery.stale
        val burst = stalls.size >= (if (strained) 2 else 3) && stalls.size > handled && reserve <= 4.5 && ratio < .95
        bufferingAt = since(severe,bufferingAt,now)
        deficitAt = since(deficit,deficitAt,now)
        val imminent = !waiting && deficit && pressure.slope < -.30 && reserve <= -pressure.slope*3
        val draining = strained && deficit && pressure.slope < -.32 && reserve <= -pressure.slope*5
        val reduce = severe && now-bufferingAt >= (if (strained) 4000 else 8000) || burst ||
            deficit && now-deficitAt >= (if (draining) 1800 else if (imminent) 3000 else 10000)
        if (now < lowerAfter) handled = stalls.size
        val down = if (reduce && now >= lowerAfter) {
            // Prefer single-step drops to avoid over-compressing quality; jump to sustainable
            // only when severely starved on bandwidth and buffer.
            if (strained && ratio in 0.001..0.55 && reserve < 2.5) SourceLadder.sustainable(steps,index,targetBps,audioBps)
            else SourceLadder.lower(steps,index,targetBps,audioBps)
        } else null
        if (down != null) {
            if (raisedAt >= 0 && now-raisedAt <= 150_000) penalty = minOf(2,penalty+1)
            restoring = protection
            lowerAfter = now + if (strained) 23_000 else 45_000
            raiseAfter = now+(if (restoring) 20_000L else 35_000L)*(1+penalty)
            handled = stalls.size
            interrupted()
            return down
        }
        if (penalty > 0 && now >= lowerAfter+255_000 && !waiting) {
            penalty--
            lowerAfter = now
        }
        val higher = up?.bps ?: 0L
        val ready = higher <= 0 || throughput >= (higher.toDouble()+audioBps.coerceAtLeast(0))*speed*(1.18+penalty*.15)
        val good = !deficit && !waiting && up != null && throughput > 0 && reserve >= pressure.horizon*.75 &&
            stable >= .65 && ready && pressure.slope >= -.05
        stableAt = since(good,stableAt,now)
        val observeMs = if (restoring && higher > 0) 14_000L else 24_000L
        if (good && now-stableAt >= observeMs*(1+penalty) && now >= raiseAfter) {
            raisedAt = now
            restoring = restoring && index > 1
            raiseAfter = now + if (restoring) 20_000 else 35_000
            interrupted()
            return up
        }
        return null
    }
    private fun since(active: Boolean, prior: Long, now: Long) = when {
        !active -> -1L
        prior < 0 -> now
        else -> prior
    }
}

internal object SourceLadder {
    fun height(source: StreamChoice): Int =
        source.height.takeIf { it in 120..16384 } ?: StreamMetrics.labelHeight(source.name)

    /** Match the desktop bandwidth cap at the current resolution. The
     * transport budget includes a separate audio rendition. Once no rate at
     * this height fits, try the lightest rendition before dropping pixels. */
    fun lower(steps: List<StreamChoice>, index: Int, budget: Long, audioBps: Long): StreamChoice? {
        val active = steps.getOrNull(index) ?: return null
        if (index == steps.lastIndex) return null
        if (active.bps <= 0) return steps[index+1]
        val size = height(active)
        val limit = if (budget > 0) (budget - audioBps.coerceAtLeast(0)).coerceAtLeast(0) else Long.MAX_VALUE
        var cheapest: StreamChoice? = null
        for (i in index+1..steps.lastIndex) {
            val candidate = steps[i]
            val rate = candidate.bps
            if (height(candidate) != size) {
                if (cheapest != null) return cheapest
                // With incomplete metadata resolution remains the only signal.
                // Do not move to a known *higher* bitrate during congestion.
                if (rate <= 0 || rate < active.bps) return candidate
                continue
            }
            if (rate <= 0) return cheapest ?: candidate
            if (rate >= active.bps*.90) continue
            if (rate <= limit) return candidate
            if (cheapest == null || rate < cheapest.bps) cheapest = candidate
        }
        return cheapest
    }

    fun sustainable(steps: List<StreamChoice>, index: Int, budget: Long, audioBps: Long): StreamChoice? {
        val active = steps.getOrNull(index) ?: return null
        if (budget <= 0 || active.bps <= 0) return lower(steps,index,budget,audioBps)
        val limit = (budget - audioBps.coerceAtLeast(0)).coerceAtLeast(0)
        var lightest: StreamChoice? = null
        for (i in index+1..steps.lastIndex) {
            val candidate = steps[i]
            if (candidate.bps <= 0 || candidate.bps >= active.bps * .90) continue
            if (candidate.bps <= limit) return candidate
            if (lightest == null || candidate.bps < lightest.bps) lightest = candidate
        }
        return lightest ?: lower(steps,index,budget,audioBps)
    }

    fun steps(choices: List<StreamChoice>, activeUrl: String): List<StreamChoice> {
        val variants = choices.distinctBy { it.url }.filter { it.url.isNotBlank() }
        val active = variants.firstOrNull { it.url == activeUrl } ?: return emptyList()
        // Equal size alone cannot distinguish a different edition, colour space or mirror.
        // Prefer the active URL within ties and require evidence for every automatic step.
        val known = height(active) > 0
        val sorted = variants.filter { if (known) height(it) > 0 else it.bps > 0 && active.bps > 0 }
            .sortedWith(compareByDescending<StreamChoice> { if (known) height(it) else 0 }
                .thenByDescending { it.bps }.thenByDescending { it == active }.thenByDescending { it.fps })
        if (!known) return sorted.distinctBy { it.bps }
        return sorted.groupBy { height(it) }.values.flatMap { group ->
            val rated = group.filter { it.bps > 0 }
            if (rated.size >= 2 && (active !in group || active.bps > 0)) rated.distinctBy { it.bps }
            else if (group.all { it.fps > 0 }) group.sortedByDescending { it == active }
                .sortedByDescending { it.fps }.distinctBy { it.fps }
            else listOf(group.firstOrNull { it == active } ?: group.first())
        }
    }
}
