package cn.liuguang.cinema

import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer

/** Count timestamp anomalies in the player's own FLV response. Read tag headers
 * already in memory, skip audio/video bodies, and never retain stream bytes. */
internal class FlvClockProbe {
    private class Track {
        var first = -1L
        var last = -1L
        var count = 0
        var backward = 0
        var gap = 0
        var maxBack = 0L
        var maxGap = 0L
        var repeats = 0
        var wraps = 0
        private var positive = 0
        private val spacing = sortedMapOf<Int,Int>()
        fun accept(pts: Long) {
            if (first < 0) first = pts
            if (last >= 0) {
                val delta = pts-last
                if (delta < 0) { backward++; maxBack = maxOf(maxBack,-delta) }
                if (delta == 0L) repeats++
                if (positive < 32 && delta in 1..100) {
                    positive++
                    val n = delta.toInt()
                    spacing[n] = (spacing[n] ?: 0) + 1
                }
                if (delta > 300) { gap++; maxGap = maxOf(maxGap,delta) }
                if (kotlin.math.abs(kotlin.math.abs(delta)-16_777_216L)<1500L) wraps++
            }
            count++
            last = pts
        }
        fun summary() = "$count/${last-first}/$backward/$gap/$maxBack/$maxGap/$repeats/$wraps-${spacing.entries.joinToString(",") { "${it.key}x${it.value}" }}"
    }
    private val active = java.util.concurrent.atomic.AtomicBoolean()
    private val audio = Track()
    private val video = Track()
    private var bytesToSkip = 9L
    private var length = 0
    private var previous = 0
    private var badSize = 0
    private var readWaitMs = 0L
    private var total = 0L
    private var codecs = 0L
    private var longest = 0
    private var paired = 0
    private var repeatA = 0
    private var repeatV = 0
    private val header = IntArray(17)

    @Synchronized private fun consume(data: Buffer, start: Long, end: Long, waitMs: Long) {
        readWaitMs = maxOf(readWaitMs,waitMs)
        total += end-start
        var offset = start
        while (offset < end) {
            if (bytesToSkip > 0) {
                val n = minOf(bytesToSkip,end-offset)
                bytesToSkip -= n
                offset += n
                continue
            }
            header[length++] = data[offset++].toInt() and 255
            if (length < header.size) continue
            length = 0
            fun u24(i:Int) = (header[i] shl 16) or (header[i+1] shl 8) or header[i+2]
            if ((header[0] shl 24) or u24(1) != previous) badSize++
            val size = u24(5)
            previous = size+11
            if (size < 2) {
                header[0] = header[15+size]
                if (size == 0) header[1] = header[16]
                length = 2-size
                continue
            }
            bytesToSkip = size-2L
            val stamp = (header[11].toLong() shl 24) or u24(8).toLong()
            val track = header[4] and 31
            // Repeated decoder configuration is not a sample and may use a different timestamp.
            if (track == 8 && header[15] ushr 4 == 10 && header[16] != 1) continue
            if (track == 9 && header[15] and 15 == 7 && header[16] != 1) continue
            when (track) {
                8 -> {
                    codecs = codecs or (1L shl (header[15] ushr 4))
                    repeatA = if (audio.last == stamp) repeatA+1 else 0
                    audio.accept(stamp)
                }
                9 -> {
                    codecs = codecs or (1L shl (16+(header[15] and 15)))
                    repeatV = if (video.last == stamp) repeatV+1 else 0
                    video.accept(stamp)
                }
            }
            if (kotlin.math.abs(audio.last-video.last)<=100) {
                if (repeatA>=6 && repeatV>=5) paired++
                longest = maxOf(longest,minOf(repeatA,repeatV))
            }
        }
    }

    fun inspect(response: Response): Response {
        val body = response.body ?: return response
        if (!active.compareAndSet(false,true)) return response
        val forwarding = object : ForwardingSource(body.source()) {
            override fun read(sink: Buffer, byteCount: Long): Long {
                val start = sink.size
                val before = android.os.SystemClock.elapsedRealtime()
                val n = super.read(sink,byteCount)
                if (n>0) consume(sink,start,start+n,android.os.SystemClock.elapsedRealtime()-before)
                return n
            }
        }
        return response.newBuilder().body(forwarding.buffer().asResponseBody(body.contentType(),body.contentLength())).build()
    }

    @Synchronized fun summary() = if (!active.get()) "" else
        " timeA=${audio.summary()} timeV=${video.summary()} av=${audio.last-video.last} malformed=$badSize bytes=$total idleRead=$readWaitMs paired=$paired/$longest codec=$codecs"
}
