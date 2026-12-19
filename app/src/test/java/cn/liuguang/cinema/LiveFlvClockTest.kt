package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.LiveFlvClock
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

class LiveFlvClockTest {
    private data class Tag(val audio: Boolean,val time: Long,val data: ByteArray)
    private fun stamp(out: DataOutputStream,time: Long) {
        out.writeByte((time ushr 16).toInt())
        out.writeByte((time ushr 8).toInt())
        out.writeByte(time.toInt())
        out.writeByte((time ushr 24).toInt())
    }
    private fun packets(frames: Int=240, fps: Int=60, rate: Int=44100): List<Tag> {
        val aac = byteArrayOf(0xaf.toByte(),0,if (rate==44100) 0x12 else 0x11,if (rate==44100) 0x10 else 0x90.toByte())
        val meta = listOf(Tag(true,0,aac),Tag(false,0,byteArrayOf(0x17,0,0,0,0)))
        val audio = (0 until frames).map { n ->
            Tag(true,n*1024000L/rate,byteArrayOf(0xaf.toByte(),1,n.toByte(),0,1))
        }
        val video = (0 until frames*1024*fps/rate).map { n ->
            Tag(false,n*1000L/fps,byteArrayOf(0x27,1,0,0,33,n.toByte())+ByteArray(if(n==8) 70000 else 61){ it.toByte() })
        }
        return meta + (audio+video).sortedBy { it.time }
    }
    private fun encode(tags: List<Tag>) = ByteArrayOutputStream().also { data ->
        DataOutputStream(data).use { out ->
            out.writeInt(0)
            for (tag in tags) {
                out.writeInt((if (tag.audio) 8 else 9) shl 24 or tag.data.size)
                stamp(out,tag.time)
                out.write(byteArrayOf(0,0,0))
                out.write(tag.data)
                out.writeInt(11+tag.data.size)
            }
        }
    }.toByteArray()

    private fun copy(bytes: ByteArray, chunk: Int=8192): ByteArray {
        val input = object: ByteArrayInputStream(bytes) {
            override fun read(buf: ByteArray,off: Int,len: Int) = super.read(buf,off,minOf(chunk,len))
        }
        val dest = ByteArrayOutputStream()
        LiveFlvClock.copy(input,dest)
        return dest.toByteArray()
    }

    @Test fun normalStreamAndLargeStartingTimeRemainIdenticalAcrossAnyReadBoundary() {
        for (origin in listOf(0L,44_568_961L,16_777_000L,4_294_967_000L)) {
            val reference = encode(packets().mapIndexed { i,t -> if (i<2) t else t.copy(time=origin+t.time) })
            for (chunk in listOf(1,7,15,19,257,8192,65536)) assertArrayEquals(reference,copy(reference,chunk))
        }
    }

    @Test fun brokenInterleavedClocksRepairOnlyMediaTimestampsAtTwoCadences() {
        for ((fps,rate) in listOf(30 to 44100,60 to 44100,30 to 48000,24 to 44100)) {
            val raw = packets(1200,fps,rate)
            val damaged = raw.map { tag ->
                val dts = when {
                    tag.time < (if (fps==24) 55 else 170) -> tag.time
                    tag.time < 970 -> if(fps==24) 55 else 170
                    tag.time < 1000 -> 65706
                    else -> 16777216L*(tag.time/1000) + tag.time%1000
                }
                tag.copy(time=dts)
            }
            val bytes = encode(damaged)
            val result = copy(bytes,13)
            assertEquals(bytes.size,result.size)
            assertArrayEquals(result,copy(bytes))
            val times = mutableMapOf<Boolean,Long>()
            var changed = 0
            var p = 0
            for ((i,tag) in damaged.withIndex()) {
                val t = p+8
                fun u(offset: Int) = result[t+offset].toLong() and 255
                val time = (u(3) shl 24) or (u(0) shl 16) or (u(1) shl 8) or u(2)
                if (time != tag.time) {
                    changed++
                    assertTrue(i>1)
                    bytes.copyInto(result,t,t,t+4)
                }
                if (raw[i].time>600) {
                    val prev = requireNotNull(times[tag.audio])
                    assertTrue("packet $i at $time after $prev", time-prev in 1..55)
                    assertTrue("drift $i",kotlin.math.abs(time-raw[i].time)<450)
                }
                times[tag.audio] = time
                p += 15+tag.data.size
            }
            assertTrue(changed>100)
            assertTrue(kotlin.math.abs(times.getValue(true)-times.getValue(false))<115)
            assertArrayEquals(bytes,result)
        }
    }

    @Test fun irregularFirstStepCannotLeaveTwoTracksFrozenForSeconds() {
        val raw = packets(500,24)
        val irregular = raw.map { if(it.time > 0) it.copy(time=25) else it }
        val output = copy(encode(irregular),31)
        var p = 0
        val times = mutableMapOf<Boolean,Long>()
        for (tag in raw) {
            fun u(n:Int) = output[p+n].toLong() and 255L
            val time=(u(11) shl 24) or (u(8) shl 16) or (u(9) shl 8) or u(10)
            if (tag.time>650) {
                assertTrue("clock stuck at $time",time>requireNotNull(times[tag.audio]))
                assertTrue(kotlin.math.abs(time-tag.time)<490)
            }
            times[tag.audio]=time
            p+=15+tag.data.size
        }
    }

    @Test fun flatLeadInFollowedByClockBoundaryCannotPoisonThePlaybackOrigin() {
        for (fps in listOf(24,30,60)) {
            val tags = packets(720,fps).map { tag ->
                val stamp = if (tag.time < 1100) 0L else if (tag.time < 1500) 65536L else 16_777_216L
                tag.copy(time=stamp)
            }
            val input = encode(tags)
            val out = copy(input,1)
            val clocks = mutableMapOf<Boolean,Long>()
            var p = 0
            for (tag in tags) {
                fun u(n: Int)=out[p+n].toLong() and 255L
                val time=(u(11) shl 24) or (u(8) shl 16) or (u(9) shl 8) or u(10)
                assertTrue("fps=$fps leaked timestamp $time",time in 0..17000)
                clocks[tag.audio]=time
                p+=15+tag.data.size
            }
            assertTrue("no progress",clocks.values.min() > 14000)
            assertTrue(kotlin.math.abs(clocks.getValue(true)-clocks.getValue(false))<110)
        }
    }

    @Test fun unsupportedOrMalformedStreamsAndIsolatedSpikesPassThrough() {
        val good = packets(110,30)
        val zeroVideo = good.map { if (it.audio) it else it.copy(time=0) }
        val spike = good.mapIndexed { i,t -> if (i==18) t.copy(time=16777216) else t }
        val unsupported = good.map { t ->
            if(t.audio) t.copy(time=0,data=byteArrayOf(0x2f,1,2,3,4)) else t.copy(time=0)
        }
        for (tags in listOf(spike,zeroVideo,unsupported,good.filter { it.audio })) {
            val bytes=encode(tags)
            assertArrayEquals(bytes,copy(bytes,7))
        }
        // Neither a frozen track nor a pair of all-zero synthetic timestamps
        // establishes a cadence. Repeated config tags cannot count as samples.
        val flat = encode(good.map { it.copy(time=0) })
        assertArrayEquals(flat,copy(flat))
        val replay = encode(good.flatMap { listOf(good[0],good[1],it) })
        assertArrayEquals(replay,copy(replay))
        val broken=encode(good.map { it.copy(time=0) }).apply { this[0] = 1 }
        for (end in listOf(1,9,14,15,18,39,broken.size-7,broken.size)) {
            val bytes=broken.copyOf(end)
            assertArrayEquals(bytes,copy(bytes,2))
        }
    }
}
