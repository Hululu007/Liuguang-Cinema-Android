package cn.liuguang.cinema

import cn.liuguang.cinema.data.StreamChoice
import cn.liuguang.cinema.player.*
import org.junit.Assert.*
import org.junit.Test

class AdaptiveQualityTest {
    private val best = StreamChoice("1080P 60帧","https://media.example/best",8_000_000,1080,60f)
    private val same = StreamChoice("1080P","https://media.example/same",5_000_000,1080,30f)
    private val low = StreamChoice("720P","https://media.example/low",2_500_000,720)
    private val steps = listOf(best,same,low)
    private val fast = DeliveryMeter.Reading(20e6,.95,50.0,false)
    private val weak = DeliveryMeter.Reading(1.9e6,.7,370.0,false)

    private fun AdaptiveQuality.choose(now: Long, source: StreamChoice = best, reserve: Long = 2000L,
                                       waiting: Boolean = false, sample: DeliveryMeter.Reading = weak,
                                       automatic: Boolean = true, speed: Float = 1f): StreamChoice? =
        next(now,sample,reserve,speed,waiting,automatic,source,0,192_000,steps)

    @Test fun sameResolutionBudgetIncludesAudioAndSkipsNearlyIdenticalRates() {
        val tiny = same.copy(name="1080P 节流",url="https://media.example/small",bps=3_100_000)
        val near = best.copy(url="https://media.example/mirror",bps=7_800_000)
        val choices = SourceLadder.steps(listOf(same,low,best,near,tiny),best.url)
        fun recover(bandwidth: Double, audio: Long): StreamChoice? {
            val q = AdaptiveQuality()
            listOf(0L,100L,200L).forEach(q::stall)
            return q.next(300,DeliveryMeter.Reading(bandwidth,.9,40.0,false),3000L,1f,
                false,true,best,0,audio,choices)
        }
        // Budget ~5.11 Mbps. Only a low-rate audio track leaves room for 5 Mbps video.
        assertSame(same,recover(6_800_000.0,64_000L))
        assertSame(tiny,recover(6_800_000.0,320_000L))
        assertSame(tiny,recover(1_000_000.0,192_000L))
        assertSame(same,recover(0.0,192_000L))
    }

    @Test fun equalBitrateMirrorMustNotDropTheCurrentVariant() {
        val active = best.copy(url="https://media.example/current",fps=30f)
        val ladder = SourceLadder.steps(listOf(best,active,same,low),active.url)
        assertEquals(listOf(active,same,low),ladder)
        val unknown = best.copy(name="无标记",url="https://media.example/unknown",bps=0L)
        assertEquals(listOf(active,same,low),SourceLadder.steps(listOf(unknown,same,active,low),active.url))
    }

    @Test fun qualityControllerDoesNotStepDownToAHigherRate() {
        val costly = low.copy(bps=12_000_000L)
        val q = AdaptiveQuality()
        listOf(0L,4000L,8500L).forEach(q::stall)
        assertNull(q.next(9000,weak,2000L,1f,false,true,best,0,0,listOf(best,costly)))
    }

    @Test fun malformedMeterDataNeverForcesAnUpgrade() {
        val q = AdaptiveQuality()
        val bad = DeliveryMeter.Reading(Double.POSITIVE_INFINITY,3.0,Double.NaN,false)
        assertNull(q.choose(0,same,18000L,sample=bad))
        assertNull(q.choose(68000,same,18000L,sample=bad))
        assertEquals(0L,q.targetBps)
        assertTrue(q.targetMs in 8000L..34000L)
    }

    @Test fun throughputIsByteWeightedBoundedAndExpires() {
        val meter = DeliveryMeter()
        assertTrue(meter.read(100).stale)
        meter.record(1000,1_000_000,1000,180_000)
        meter.record(1200,4,100)
        val read = meter.read(1200)
        assertTrue(read.bps in 7e6..8e6)
        assertEquals(180.0,read.latency,0.0)
        meter.record(1500,8_000_000,1)
        assertTrue(meter.read(1500).bps < 13e6)
        assertFalse(meter.read(13500).stale)
        val stale = meter.read(28500)
        assertTrue(stale.stale)
        assertEquals(meter.read(1500).bps/2,stale.bps,1.0)
    }

    @Test fun labelsAndDuplicatesDoNotInventExtraQuality() {
        val v = listOf(low,same,best,same.copy(url="other"),low.copy(name="重名"),StreamChoice("线路3","backup"))
        assertEquals(steps,SourceLadder.steps(v,same.url))
        assertTrue(SourceLadder.steps(v,"backup").isEmpty())
        assertEquals(2160,SourceLadder.height(StreamChoice("4K 超高清","a")))
        assertEquals(0,SourceLadder.height(StreamChoice("192K","b")))
        val base = StreamChoice("720p","c")
        assertEquals(listOf(base),SourceLadder.steps(listOf(base.copy(url="mirror"),base),base.url))
    }

    @Test fun protectFirstThenSameSizeThenCooldownThenRestore() {
        val q = AdaptiveQuality()
        assertNull(q.choose(1000,waiting=true))
        assertTrue(q.sequential)
        assertNull(q.choose(8999,waiting=true))
        assertEquals(same,q.choose(9000,waiting=true))
        assertNull(q.choose(10_000,same,waiting=true))
        assertNull(q.choose(19_000,same,waiting=true))
        assertNull(q.choose(21_000,same,19000,sample=fast))
        assertNull(q.choose(44_999,same,20000,sample=fast))
        assertEquals(best,q.choose(45_000,same,20000,sample=fast))
        assertNull(q.choose(46_000,waiting=true))
        assertEquals(same,q.choose(54_000,waiting=true))
        assertNull(q.choose(63_000,same,19000,sample=fast))
        assertNull(q.choose(123_000,same,19000,sample=fast))
        assertEquals(best,q.choose(124_000,same,19000,sample=fast))
    }

    @Test fun runningOutNeedsConsecutiveFreshSignals() {
        val q = AdaptiveQuality()
        assertNull(q.choose(0,reserve=6000))
        assertNull(q.choose(1000,reserve=4800))
        assertNull(q.choose(2000,reserve=3600))
        assertNull(q.choose(3000,reserve=2200))
        assertEquals(same,q.choose(4000,reserve=1100))
        val other = AdaptiveQuality()
        for (n in 0..15) assertNull(other.choose(n*1000L,reserve=(6000-400*n).toLong(),sample=weak.copy(stale=true)))
        assertEquals(0L,other.targetBps)
    }

    @Test fun seeksPauseAndManualSelectionCancelTheOldDeficit() {
        val q = AdaptiveQuality()
        assertNull(q.choose(0,waiting=true))
        q.interrupted()
        assertNull(q.choose(9000,waiting=true))
        assertNull(q.choose(25000,waiting=true,automatic=false))
        assertNull(q.choose(26000,waiting=true))
        assertNull(q.choose(31000,waiting=true))
        assertEquals(same,q.choose(34000,waiting=true))
    }

    @Test fun threeRecentStallsCanActOnceButNotWhenBufferIsHealthy() {
        val q = AdaptiveQuality()
        listOf(0L,4000L,8500L).forEach(q::stall)
        assertNull(q.choose(8900,reserve=17000))
        assertEquals(same,q.choose(9300))
        assertNull(q.choose(55000,same))
        val expired = AdaptiveQuality()
        listOf(0L,4000L,8500L).forEach(expired::stall)
        assertNull(expired.choose(71000))
    }

    @Test fun recoveredBandwidthMustCoverSpeedAndAudio() {
        val q = AdaptiveQuality()
        val borderline = fast.copy(bps=18e6)
        assertNull(q.choose(0,same,33000,sample=borderline,speed=2f))
        assertNull(q.choose(65000,same,33000,sample=borderline,speed=2f))
        assertTrue(q.targetBps in 7_500_000..9_200_000)
        val recovered = fast.copy(bps=24e6)
        assertNull(q.choose(70_000,same,33000,sample=recovered,speed=2f))
        assertEquals(best,q.choose(94_000,same,33000,sample=recovered,speed=2f))
    }
}
