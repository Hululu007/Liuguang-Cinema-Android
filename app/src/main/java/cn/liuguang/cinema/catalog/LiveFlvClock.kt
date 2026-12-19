package cn.liuguang.cinema.catalog

import java.io.InputStream
import java.io.OutputStream

internal class LiveFlvClock private constructor() {
    companion object {
        private const val LOOKAHEAD = 19 // PreviousTagSize + Tag header + 4 bytes of codec data
        private val fps = intArrayOf(24,25,30,50,60,90,120)

        // The verified nine-byte FLV header was already sent on the control pipe.
        // Never size a buffer from a tag. Skip large payloads in place and carry at most 18 bytes.
        fun copy(input: InputStream,output: OutputStream) {
            val clock = LiveFlvClock()
            val bytes = ByteArray(32*1024)
            var previous = 0
            var next = 0
            var carry = 0
            var parse = true
            while (!Thread.currentThread().isInterrupted) {
                val count = input.read(bytes,carry,bytes.size-carry)
                if (count < 0) {
                    if (carry > 0) output.write(bytes,0,carry)
                    return
                }
                val end = carry + count
                while (parse && end-next >= LOOKAHEAD) {
                    val type = bytes.u(next+4)
                    val size = bytes.uint24(next+5)
                    if ((bytes.u(next) shl 24 or bytes.uint24(next+1)) != previous ||
                        bytes.uint24(next+12) != 0 || (type != 18 && !clock.media(bytes,next,type,size))) {
                        // Unsupported, filtered or malformed. Do not search payloads for another header.
                        parse = false
                        break
                    }
                    previous = 11+size
                    next += 15+size
                }
                val send = if (parse) minOf(end,next) else end
                if (send > 0) output.write(bytes,0,send)
                if (parse) next -= send
                carry = end-send
                if (carry > 0) bytes.copyInto(bytes,0,send,end)
            }
        }

        private fun ByteArray.u(i: Int) = this[i].toInt() and 255
        private fun ByteArray.uint24(i: Int) = (u(i) shl 16) or (u(i+1) shl 8) or u(i+2)
    }

    private val votes = IntArray(fps.size)
    private var samples = 0
    private var audioSteps = 0
    private var started = false
    private var alternating = 0
    private var lastWasAudio = false
    private var refined = false
    private var rate = 0
    private var frames = 0
    private var audioTime = -1L
    private var videoTime = -1L
    private var audioRepeats = 0
    private var videoRepeats = 0
    private var audioBase = 0L
    private var videoBase = 0L
    private var audioIndex = 0L
    private var videoIndex = 0L

    private fun media(b: ByteArray,p: Int,type: Int,size: Int): Boolean {
        if (size < 2) return false
        val audio = type == 8
        val codec = b.u(p+15)
        val packet = b.u(p+16)
        if (audio) {
            if (codec ushr 4 != 10) return false
            if (packet == 0) {
                // AAC-LC with 1024 samples per access unit. Reject explicit frequencies and short frames.
                if (size < 4 || b.u(p+17) ushr 3 != 2 || b.u(p+18) and 4 != 0) return false
                val frequency = ((b.u(p+17) and 7) shl 1) or (b.u(p+18) ushr 7)
                val hz = when (frequency) { 4 -> 44100; 3 -> 48000; else -> return false }
                if (rate != 0 && rate != hz) return false
                rate = hz
                return true
            }
            if (packet != 1 || size < 3) return false
        } else {
            if (type != 9 || codec and 15 != 7 || size < 5) return false
            if (packet != 1) return packet == 0 || packet == 2
        }
        val raw = (b.u(p+11).toLong() shl 24) or b.uint24(p+8).toLong()
        if (frames == 0 && !frozen(audio,raw)) return true

        // Repair DTS only. Preserve AAC/AVC headers, composition offsets and payloads byte-for-byte.
        val time = if (audio) {
            audioTime = audioBase + (++audioIndex)*1_024_000L/rate
            audioTime
        } else {
            if (!refined && audioIndex>=128) {
                // Refine a short initial estimate after three seconds. Continue at
                // the last frame so changing the denominator cannot jump the clock.
                refined = true
                val observed = fromCounts(videoIndex,audioIndex)
                if (observed != null && observed != frames) {
                    frames = observed
                    videoBase = videoTime
                    videoIndex = 0
                }
            }
            val expected = videoBase + (++videoIndex)*1000L/frames
            // Nudge the cadence for fractional frame rates without snapping to audio packet boundaries.
            val limit = maxOf(2L,180L/frames)
            val drift = audioTime-expected
            val correction = if (kotlin.math.abs(drift)>55) drift.coerceIn(-limit,limit) else 0L
            videoBase += correction
            videoTime = expected + correction
            videoTime
        }
        b[p+8] = (time ushr 16).toByte()
        b[p+9] = (time ushr 8).toByte()
        b[p+10] = time.toByte()
        b[p+11] = (time ushr 24).toByte()
        return true
    }

    private fun fromCounts(v: Long,a: Long): Int? {
        val estimate = v*rate / (1024.0*a)
        val nearest = fps.minBy { kotlin.math.abs(it-estimate) }
        return nearest.takeIf { kotlin.math.abs(it-estimate) <= it*.18 }
    }

    private fun begin(frequency: Int): Boolean {
        frames = frequency
        audioBase = audioTime
        videoBase = videoTime
        return true
    }

    private fun frozen(audio: Boolean,time: Long): Boolean {
        // A relay may start on a plateau, without enough clean steps to vote.
        // Look at the previous two runs BEFORE accepting the first broken
        // boundary. All-zero timestamps alone are not a reason to rewrite.
        if (rate > 0 && audioRepeats >= 6 && videoRepeats >= 5 && audioTime==videoTime &&
            time-audioTime >= 65_000) {
            fromCounts(videoRepeats+1L,audioRepeats+1L)?.let { return begin(it) }
        }
        val prior = if (audio) audioTime else videoTime
        if (prior>=0 && time-prior in 1L..80L) started = true
        if (time != prior) alternating = 0 else if (lastWasAudio != audio) alternating++
        lastWasAudio = audio
        if (audio) {
            if (rate > 0 && audioTime >= 0 && audioSteps < 4 &&
                time-audioTime in 1_024_000L/rate..(1_024_000L+rate-1)/rate) audioSteps++
            audioRepeats = if (time == audioTime) audioRepeats+1 else 0
            audioTime = time
        } else {
            val step = time-videoTime
            if (videoTime >= 0 && samples < 12 && step in 8..42) {
                for (i in fps.indices) {
                    if (step in (1000L/fps[i])..((999L+fps[i])/fps[i])) {
                        votes[i]++
                        samples++
                        break
                    }
                }
            }
            videoRepeats = if (step == 0L) videoRepeats+1 else 0
            videoTime = time
        }
        // Large absolute starts, wraparound, a single discontinuity or a frozen video alone
        // are all insufficient. Require a measured cadence and a simultaneous sustained plateau.
        if (rate == 0 || audioRepeats < 6 || videoRepeats < 5 ||
            kotlin.math.abs(audioTime-videoTime)>100) return false
        // The very first frame can be a partial interval. A long, tightly
        // interleaved run at a common frozen value can then establish a cadence
        // using the independently decoded AAC frequency.
        if (started && audioTime==videoTime && alternating>=10 && audioRepeats>=10 &&
            (samples < 2 || votes.max()*2<=samples)) {
            fromCounts(videoRepeats+1L,audioRepeats+1L)?.let { return begin(it) }
        }
        val best = votes.indices.maxBy { votes[it] }
        if (votes[best]*2 <= samples) return false
        if (votes[best] < 2) {
            // A 24 fps stream may stall just after its first video interval.
            // Require independent AAC cadence and tight interleaving as corroboration.
            val expected = audioRepeats * 1024L * fps[best] / rate
            if (audioSteps < 2 || kotlin.math.abs(videoRepeats-expected)>1) return false
        }
        return begin(fps[best])
    }
}
