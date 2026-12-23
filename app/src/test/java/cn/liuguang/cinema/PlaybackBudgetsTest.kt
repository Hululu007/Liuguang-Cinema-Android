package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.*
import org.junit.Assert.*
import org.junit.Test

class PlaybackBudgetsTest {
    @Test fun nativeRecoveryNeedsSustainedLossAndSufficientData() {
        val health = NativeVideoHealth()
        var time = 1000L
        var position = 3000L
        fun step(output: Float, reserve: Long = 2500, hz: Float = 60f, progress: Long = 800): Boolean {
            time += 800
            position += progress
            return health.observe(time,position,reserve,60f,hz,output)
        }
        repeat(20) { assertFalse(step(55f)) }
        repeat(20) { assertFalse(step(30f,hz=30f)) }
        repeat(20) { assertFalse(step(15f,400)) }
        repeat(5) { assertFalse(step(25f)) }
        assertFalse(step(15f,progress=15000))
        repeat(5) { assertFalse(step(25f)) }
        health.reset()
        repeat(7) { assertFalse(step(25f)) }
        assertTrue(step(25f))
        health.reset()
        repeat(7) { assertFalse(step(60f,progress=380)) }
        assertTrue(step(60f,progress=380))
    }

    @Test fun nativeQueueRespectsIJKOptionBounds() {
        for (weak in listOf(true,false)) for (live in listOf(true,false)) for (low in listOf(true,false)) {
            var lastResume = 0
            for (factor in 1..4) {
                val p = BufferPlan.plan(factor,live,weak,low,if (low) 48 else 384)
                val q = p.ijkQueue(factor)
                assertTrue(q.bytes in 1..minOf(15*1024*1024,p.bytes))
                assertTrue(q.first in 100..q.next && q.next in lastResume..q.last && q.last <= 5000)
                assertTrue(q.next > lastResume)
                lastResume = q.next
            }
        }
    }
    @Test fun deviceBudgetsAreForwardBoundedAndSpeedAware() {
        for (low in listOf(false,true)) for (size in listOf(32,64,128,192,256,384,512))
            for (live in listOf(true,false)) for (multiplier in 1..4) {
                val p=BufferPlan.plan(multiplier,live,false,low,size)
                for (speed in listOf(.25f,1f,1.5f,3f)) for (rate in listOf(-1,0,120_000,900_000,18_000_000,92_000_000,Int.MAX_VALUE)) {
                    val bytes=p.targetBytes(rate,speed,false)
                    assertTrue(bytes in p.bytes..p.ceiling)
                    assertTrue(bytes <= (size/(if(low) 7 else 3)).coerceIn(8,if(low) 64 else 128)*1024*1024)
                    if(live || low || rate<=0) assertEquals(p.bytes,bytes)
                    assertTrue(p.targetBytes(rate,speed,true)>=bytes)
                }
                val expectedBack = if (live || low) 0 else (15_000 * minOf(multiplier,2)).coerceAtMost(30_000)
                assertEquals(expectedBack,p.back)
            }
        val p=BufferPlan.plan(2,false,false,false,384)
        assertTrue(p.targetBytes(60_000_000,1f,false)>p.bytes)
        assertTrue(p.targetBytes(18_000_000,3f,false)>p.targetBytes(18_000_000,1f,false))
    }

    @Test fun recoveryDoesNotImmediatelyBuyTheHighestRendition() {
        val policy=QualityMargin(false,false)
        val start=policy.factor(0,5_000_000,0)
        val steady=policy.factor(4000,5_000_000,25000)
        assertTrue(steady>start)
        val drop=policy.factor(4500,550_000,1600)
        val burst=policy.factor(5100,8_000_000,2000)
        assertTrue(drop<steady && burst<start)
        policy.rebuffer(6000)
        assertTrue(policy.factor(7100,8_000_000,25000)<=.72f)
        var last=0f
        repeat(32) { last=policy.factor(8000+it*1100L,8_000_000,25000) }
        assertTrue(last>.98f)
        assertEquals(start,QualityMargin(false,false).factor(4000,5_000_000,0),.01f)
        assertTrue(policy.factor(82000,0,2000) in 0f..1f)
    }

    @Test fun noSpeculationAtTheExpenseOfCurrentPlayback() {
        fun bytes(pos:Long=80_000,buffered:Long=15000,speed:Float=1f,estimate:Long=11_000_000,quiet:Long=8000,
                  bitrate:Int=4_000_000) = PrefixBudget.bytes(100_000,pos,buffered,speed,bitrate,estimate,4,quiet)
        assertTrue(bytes()>0)
        assertEquals(0L,bytes(buffered=2000))
        assertEquals(0L,bytes(pos=10000))
        assertEquals(0L,bytes(estimate=5_000_000))
        assertEquals(0L,bytes(speed=3f))
        assertEquals(0L,bytes(quiet=1900))
        assertEquals(0L,bytes(pos=99_900))
        assertEquals(0L,bytes(speed=Float.NaN))
        assertEquals(8L*1024*1024,bytes(buffered=20_000,speed=2f,estimate=0,bitrate=95_000_000))
    }

    @Test fun viewerScopeIsOneDeliberatelyChosenItem() {
        fun movie(url:String,site:String="direct")=Playback(singleFilm("片名",url,site))
        val safe=movie("https://example.org/watch/video.mp4")
        assertTrue(ExternalPlayback.allowed(safe))
        assertTrue(ExternalPlayback.allowed(movie("content://media/external/video/media/37","local")))
        assertFalse(ExternalPlayback.allowed(safe.copy(headers=mapOf("Authorization" to "fixture"))))
        assertFalse(ExternalPlayback.allowed(safe.copy(cacheId="offline")))
        for (url in listOf("file:///storage/a.mp4","https://example.org/v.mp4?signature=test",
                "https://user@example.org/video","https://localhost/film","http://127.0.0.1/film",
                "http://192.168.1.2/movie","https://example.org/token/movie","https://example.org/v.mp4#key",
                "content://media/external/video/media/37","intent://movie"))
            assertFalse(url,ExternalPlayback.allowed(movie(url)))
        assertFalse(ExternalPlayback.allowed(movie("content://docs/tree/root","local")))
        assertFalse(ExternalPlayback.allowed(movie("https://example.org/a.mp4","server:home")))
    }
}
