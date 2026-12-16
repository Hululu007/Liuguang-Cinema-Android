package cn.liuguang.cinema

import androidx.compose.ui.geometry.Offset
import cn.liuguang.cinema.ui.FaceDownGate
import cn.liuguang.cinema.ui.TiltFilter
import cn.liuguang.cinema.data.*
import org.junit.Assert.*
import org.junit.Test

class PhoneMotionTest {
    @Test fun gravityRebasesAndRejectsImpulses() {
        val filter = TiltFilter()
        assertNull(filter.update(0f,0f,0f,0,1L))
        assertEquals(Offset.Zero,filter.update(0f,9.8f,0f,0,50_000_000L))
        val first = checkNotNull(filter.update(3f,9.2f,0f,0,110_000_000L))
        assertTrue(first.x in 0.02f..0.6f)
        assertNull(filter.update(0f,9.8f,0f,0,90_000_000L))
        assertNull(filter.update(0f,9.8f,15f,0,120_000_000L))
        assertEquals(Offset.Zero,filter.update(9.8f,0f,0f,1,130_000_000L))
        assertEquals(Offset.Zero,filter.update(9.8f,0f,0f,1,1_800_000_000L))
    }
    @Test fun pauseRequiresFaceUpThenStableInversion() {
        val gate = FaceDownGate()
        fun sample(ms:Long,z:Float = -9.81f) = gate.update(0f,0f,z,ms)
        for (i in 0L..1400L step 100) assertFalse(sample(i))
        assertFalse(sample(1500,9.8f))
        for (i in 1600L..2100L step 100) assertFalse(sample(i))
        assertFalse(sample(2200,0.5f))
        for (i in 2300L..3100L step 100) assertFalse(sample(i))
        assertTrue(sample(3200))
        for (i in 3300L..5200L step 100) assertFalse(sample(i))
        assertFalse(sample(5300,9.8f))
        assertFalse(sample(5400))
        assertFalse(sample(6700))
    }
    @Test fun liveTuneDoesNotCarryHeadersOrOffsets() {
        val a = Channel("A","新闻",listOf("https://example.org/1","https://example.org/2"))
        val b = Channel("B","新闻",listOf("https://example.org/3"),tvgId = "two")
        val queue = Broadcast(listOf(a,b),"fixture",mapOf("two" to listOf(Programme("two","天气",500,1000))))
        val old = LiveCodec.playback(a,1,queue).copy(headers = mapOf("Test" to "a"),start = 20000)
        val fresh = checkNotNull(LiveCodec.tune(old,1))
        assertEquals("天气",queue.at(1,999)?.title)
        assertNull(queue.at(1,1000))
        assertNotEquals(a.key,b.key)
        assertEquals(b.urls.first(),fresh.episode.url)
        assertEquals(0L,fresh.start)
        assertTrue(fresh.live && fresh.headers.isEmpty())
        assertSame(queue,fresh.broadcast)
        assertNull(LiveCodec.tune(old,2))
    }
    @Test fun sameTitleRemakesRequireConfirmation() {
        val film = Film("x","1","再见",year = "2008")
        assertFalse(film.sameWorkAs(film.copy(site = "y",year = "2026")))
        assertTrue(film.sameWorkAs(film.copy(site = "z",name = " 再见 ")))
        assertFalse(film.sameWorkAs(film.copy(name = "再见 第二季")))
    }
}
