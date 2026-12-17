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
    private var mean = 0.0
    private var jitter = 0.0
    private var cooldown = 0L
    private var last = Long.MIN_VALUE
    private var lastRate = 0L

    fun rebuffer(now: Long) {
        cooldown = now + if (weak) 28_000 else 16_000
    }

    fun factor(now: Long, rate: Long, reserveMs: Long): Float {
        if (rate <= 0) return .6f
        if (mean == 0.0 || now - last > 32_000) {
            mean = rate.toDouble()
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
        val full = if (live) 6000 else if (weak) 20_000 else 14_000
        val health = (reserveMs.toDouble() / full).coerceIn(0.0, 1.0)
        val ramp = (mean / rate).coerceIn(.46, 1.0)
        val stability = (1 - jitter * .55).coerceIn(.68, 1.0)
        val margin = if (now < cooldown) .70 else .84 + .32 * health
        return (margin * stability * ramp).coerceIn(.35, 1.16).toFloat()
    }
}

/** Soft target for the current rendition. The underlying allocator still enforces the
 * device budget. An unknown bitrate uses the original baseline until a track is known. */
internal fun BufferPlan.targetBytes(bitsPerSecond: Int, speed: Float, depleted: Boolean): Int {
    if (live || bitsPerSecond <= 0 || ceiling <= bytes) return bytes
    val seconds = if (depleted || weak) 15 else 10
    val payload = (bitsPerSecond.toLong() * seconds * speed.coerceIn(1f,3f) / 8).toLong()
    return (payload + 2L * MIB).coerceIn(bytes.toLong(),ceiling.toLong()).toInt()
}

/** Only used for VOD. Owned by one ExoPlayer and accessed on its playback thread. */
internal class StreamLoadControl(private val plan: BufferPlan, private val base: LoadControl) : LoadControl {
    private var video: ExoTrackSelection? = null
    private var allocator: Allocator? = null
    private var held = false
    private var bufferedBytes = 0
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
        allocator = base.getAllocator(playerId)
        video = null
        held = false
        target = plan.bytes
    }

    override fun onTracksSelected(parameters: LoadControl.Parameters, trackGroups: TrackGroupArray,
                                  trackSelections: Array<out ExoTrackSelection?>) {
        base.onTracksSelected(parameters, trackGroups, trackSelections)
        video = trackSelections.firstOrNull { it?.trackGroup?.type == C.TRACK_TYPE_VIDEO }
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
        target = plan.targetBytes(rate,parameters.playbackSpeed,parameters.rebuffering)
    }

    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean {
        if (!base.shouldContinueLoading(parameters)) return false
        update(parameters)
        // Leave room for segment granularity. Never wait for a byte drop if little playable
        // media remains, especially after a seek or on a large interleaved MP4 sample.
        held = when {
            parameters.bufferedDurationUs < 1_000_000 * parameters.playbackSpeed -> false
            bufferedBytes >= target -> true
            bufferedBytes <= target * .82 -> false
            else -> held
        }
        return !held
    }

    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean {
        update(parameters)
        if (base.shouldStartPlayback(parameters)) return true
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
