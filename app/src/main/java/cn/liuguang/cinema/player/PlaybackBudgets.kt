@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema.player

import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator

private const val MIB = 1024 * 1024

/** Media3 has already deducted audio, playback speed and time to first byte. Adjust just
 * the remaining video margin. Never interpolate a rendition missing from the playlist. */
internal class QualityMargin(private val weak: Boolean, private val live: Boolean) {
    private val pressure = BufferPressure()
    private var mean = 0.0
    private var jitter = 0.0
    private var cooldown = 0L
    private var last = Long.MIN_VALUE
    private var lastRate = 0L

    fun rebuffer(now: Long) {
        cooldown = now + if (weak) 18_000 else 10_000
    }

    @JvmOverloads fun factor(now: Long, rate: Long, reserveMs: Long, ttfbUs: Long = 0): Float {
        if (rate <= 0) return .6f
        if (mean == 0.0 || now - last > 32_000) {
            mean = rate.toDouble()
            pressure.reset()
            jitter = 0.0
        } else if (lastRate != rate || now - last >= 1000) {
            val change = (rate - mean) / mean
            jitter = .70 * jitter + .30 * kotlin.math.abs(change).coerceAtMost(1.0)
            // React to loss faster than to a short burst on an otherwise slow link.
            mean += (rate - mean) * if (change < 0) .72 else .25
        }
        if (lastRate != rate || now - last >= 1000) {
            last = now
            lastRate = rate
        }
        val ramp = (mean/rate).coerceIn(.46,1.0)
        val stability = (1-jitter*.55).coerceIn(.68,1.0)
        val latency = if (ttfbUs in 1..30_000_000L) ttfbUs / 1000.0 else 0.0
        val reserve = reserveMs.coerceAtLeast(0) / (if (live) 400.0 else 1000.0)
        val safe = pressure.safety(now,reserve,stability,latency,now < cooldown && reserve < 3)
        // AdaptiveTrackSelection has already applied the plan's bandwidth fraction.
        // Avoid double-penalizing steady buffers while staying conservative after a rebuffer.
        val baseline = if (weak) .57 else .76
        val raw = safe * stability * ramp / baseline
        val adjusted = when {
            now < cooldown -> minOf(.72, raw)
            live -> raw.coerceIn(.45, 1.02)
            reserve >= 14.0 -> {
                val boost = 1.02 + ((reserve - 14.0) / 16.0).coerceIn(0.0, 0.10)
                maxOf(raw, boost * stability * ramp).coerceAtMost(1.12)
            }
            reserve >= 6.0 -> {
                val t = ((reserve - 6.0) / 8.0).coerceIn(0.0, 1.0)
                maxOf(raw, (0.90 + 0.15 * t) * stability * ramp).coerceAtMost(1.06)
            }
            else -> raw.coerceAtMost(1.0)
        }
        return adjusted.coerceIn(.42, 1.12).toFloat()
    }
}

/** Soft target for the current rendition. The underlying allocator still enforces the
 * device budget. An unknown bitrate uses the original baseline until a track is known. */
internal fun BufferPlan.targetBytes(bitsPerSecond: Int, speed: Float, depleted: Boolean): Int {
    if (live || bitsPerSecond <= 0 || ceiling <= bytes) return bytes
    val seconds = if (depleted || weak) 20 else 14
    val payload = (bitsPerSecond.toLong() * seconds * speed.coerceIn(1f,3f) / 8).toLong()
    return (payload + 3L * MIB).coerceIn(bytes.toLong(),ceiling.toLong()).toInt()
}

/** Some directories expose an unbounded ICY radio as a regular music track.
 * Wait for playable audio, never a fixed timer. Leave the existing ceiling and
 * the finite VOD and explicitly live TV policies intact. */
internal fun BufferPlan.radioReserveUs(speed: Float, rebuffering: Boolean): Long {
    val ms = when {
        rebuffering -> if (weak) 9_000 else 6_800
        weak -> 5_800
        else -> 4_100
    }
    return minOf(min * 1_000L,(ms * 1_000L * speed.coerceIn(.25f,3f)).toLong())
}

/** Owned by one ExoPlayer and accessed on its playback thread. */
internal class StreamLoadControl(private val plan: BufferPlan, private val base: LoadControl) : LoadControl {
    private var video: ExoTrackSelection? = null
    @Volatile var radio = false
        private set
    private var allocator: Allocator? = null
    private var held = false
    private var bufferedBytes = 0
    @Volatile var guard: LinkGuard? = null
    @Volatile var samples: StreamingSamples? = null
    private val reserve = RebufferReserve(plan)
    private var incident: LinkGuard? = null
    @Volatile var target = plan.bytes
        private set

    // Kotlin's interface delegation leaves Java default methods on the interface.
    // The Media3 compatibility defaults call older overloads which deliberately throw.
    override fun getBackBufferDurationUs(playerId: PlayerId) = base.getBackBufferDurationUs(playerId)
    override fun retainBackBufferFromKeyframe(playerId: PlayerId) = base.retainBackBufferFromKeyframe(playerId)
    override fun getAllocator(playerId: PlayerId) = base.getAllocator(playerId)
    override fun onStopped(playerId: PlayerId) = base.onStopped(playerId)
    override fun onReleased(playerId: PlayerId) = base.onReleased(playerId)
    override fun shouldContinuePreloading(playerId: PlayerId, timeline: Timeline,
        mediaPeriodId: MediaSource.MediaPeriodId, bufferedDurationUs: Long) =
        base.shouldContinuePreloading(playerId,timeline,mediaPeriodId,bufferedDurationUs)

    override fun onPrepared(playerId: PlayerId) {
        base.onPrepared(playerId)
        reserve.reset()
        allocator = base.getAllocator(playerId)
        video = null
        radio = false
        held = false
        target = plan.bytes
    }

    override fun onTracksSelected(parameters: LoadControl.Parameters, trackGroups: TrackGroupArray,
                                  trackSelections: Array<out ExoTrackSelection?>) {
        base.onTracksSelected(parameters, trackGroups, trackSelections)
        video = trackSelections.firstOrNull { it?.trackGroup?.type == C.TRACK_TYPE_VIDEO }
        radio = video == null && trackSelections.any { selection ->
            if (selection?.trackGroup?.type != C.TRACK_TYPE_AUDIO) return@any false
            val metadata = selection.selectedFormat.metadata ?: return@any false
            (0 until metadata.length()).any { metadata[it] is androidx.media3.extractor.metadata.icy.IcyHeaders }
        }
        held = false
    }

    private fun update(parameters: LoadControl.Parameters) {
        bufferedBytes = allocator?.totalBytesAllocated ?: 0
        val format = video?.selectedFormat
        val rate = when {
            format == null -> 0
            format.bitrate > 0 -> format.bitrate
            format.width >= 3200 || format.height >= 1800 -> 60_000_000
            else -> 0
        }
        target = plan.targetBytes(rate,parameters.playbackSpeed,parameters.rebuffering || guard?.active == true)
    }

    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean {
        if (plan.ceiling == plan.bytes) return base.shouldContinueLoading(parameters)
        if (!base.shouldContinueLoading(parameters)) return false
        update(parameters)
        // Leave room for segment granularity. Never wait for a byte drop if little playable
        // media remains, especially after a seek or on a large interleaved MP4 sample.
        held = when {
            parameters.bufferedDurationUs < 2_500_000L * parameters.playbackSpeed -> false
            bufferedBytes >= target -> true
            bufferedBytes <= target * .78 -> false
            else -> held
        }
        return !held
    }

    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean {
        update(parameters)
        val ready = base.shouldStartPlayback(parameters)
        if (radio && bufferedBytes < target && !held)
            return ready && parameters.bufferedDurationUs >= plan.radioReserveUs(parameters.playbackSpeed,parameters.rebuffering)
        val link = guard
        if (link == null || !link.active || link !== incident) {
            reserve.reset()
            incident = link
        }
        if (link?.active == true && !radio && !held && bufferedBytes < target) {
            val need = reserve.required(android.os.SystemClock.elapsedRealtime(),
                parameters.rebuffering,parameters.playbackSpeed)
            if (parameters.bufferedDurationUs < need) return false
        }
        if (ready && !parameters.rebuffering && !radio && !held && bufferedBytes < target) {
            val trace = samples
            val tracks = video
            if (trace != null && tracks != null && tracks.length() > 1) {
                val now = android.os.SystemClock.elapsedRealtime()
                if (!trace.startup.ready(now,trace.latest(now),tracks.selectedFormat.bitrate,
                        parameters.playbackSpeed,parameters.bufferedDurationUs)) return false
            }
        }
        if (ready || held || bufferedBytes >= target) reserve.started()
        if (ready || plan.ceiling == plan.bytes) return ready
        // If the soft limit has stopped loading, waiting for a duration larger than the
        // bytes can hold would deadlock startup. A rebuffer may have raised that limit.
        return (held || bufferedBytes >= target) &&
            parameters.bufferedDurationUs >= 1_000_000 * parameters.playbackSpeed
    }
}

/** Best-effort next episode prefix. All time values here are real playout time, not
 * media time. An ended download needs no bandwidth estimate to share the connection. */
internal object PrefixBudget {
    fun bytes(durationMs: Long, positionMs: Long, bufferedMs: Long, speed: Float,
              bitsPerSecond: Int, estimate: Long, multiplier: Int, quietMs: Long): Long {
        if (durationMs <= 0 || positionMs !in 0 until durationMs || bufferedMs < 0 ||
            quietMs < 4500 || !speed.isFinite() || speed !in .25f..3f) return 0
        val remaining = durationMs - positionMs
        val tail = (remaining / speed).toLong()
        if (tail !in 650..65_000 || positionMs < durationMs * .70) return 0
        val complete = remaining <= bufferedMs + 150
        val load = (bitsPerSecond.coerceAtLeast(1_500_000).toLong() * speed).toLong()
        if (!complete && (bufferedMs / speed < 12_000 || estimate < load * 1.8)) return 0
        // One to three seconds, with an absolute eight MiB cap even on very fast Wi-Fi.
        val budget = (if (complete) 2L else 1L) * multiplier.coerceIn(1,4) * MIB
        val prefix = if (bitsPerSecond > 0) bitsPerSecond.toLong() * 3 / 8 else 2L * MIB
        return minOf(budget, prefix.coerceAtLeast(MIB.toLong()))
    }
}
