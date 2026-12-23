package cn.liuguang.cinema

import cn.liuguang.cinema.data.StreamChoice
import cn.liuguang.cinema.player.*
import org.junit.Assert.*
import org.junit.Test

class LinkGuardTest {
    private val fast = DeliveryMeter.Reading(25e6,.97,20.0,false)
    private val slow = DeliveryMeter.Reading(2.8e6,.75,320.0,false)
    private val unknown = DeliveryMeter.Reading(0.0,0.0,0.0,true)

    private fun LinkGuard.update(t: Long, sample: DeliveryMeter.Reading = slow, ms: Long = 4400,
                                 waiting: Boolean = false, loading: Boolean = true, speed: Float = 1f) =
        observe(t,sample,ms,speed,8_000_000,loading,waiting)

    @Test fun armedByDefaultButNoFastPathPenaltyOrFalsePositives() {
        assertTrue(PlaybackOptions().weakNetwork)
        for (enabled in listOf(true,false)) {
            val g = LinkGuard(enabled)
            repeat(35) { assertFalse(g.update(it*500L,fast,9000-230L*it)) }
            repeat(10) { assertFalse(g.update(18_000L+it*500L,unknown,6000-it*300L,loading=false)) }
            repeat(12) { assertFalse(g.update(23_000L+it*500L,slow,35_000L-it*500)) }
            assertFalse(g.update(30_000L,slow,5000))
            assertFalse(g.update(30_500L,slow,4500))
            assertFalse(g.update(31_000L,fast,11_000))
        }
    }

    @Test fun sustainedDepletionReleasesAfterRecoveryAndClearsOnSelectionChange() {
        val g = LinkGuard(true)
        assertFalse(g.update(0))
        assertFalse(g.update(600,ms=3950))
        assertTrue(g.update(1300,ms=3500))
        assertTrue(g.update(1900,fast,3900))
        assertTrue(g.update(2900,fast,5000))
        assertFalse(g.update(5200,fast,9000))
        assertFalse(g.update(6000,ms=5200))
        assertTrue(g.update(7400,ms=4100))
        g.reset()
        assertFalse(g.active)
        assertFalse(g.update(7800,unknown,600))
        val disabled = LinkGuard(false)
        repeat(12) { assertFalse(disabled.update(it*500L,waiting=true)) }
    }

    @Test fun playbackSpeedAndRepeatOutagesUseWallClock() {
        val g = LinkGuard(true)
        val good = fast.copy(bps=13e6)
        assertFalse(g.update(0,good,13_000,speed=2f))
        assertTrue(g.update(1300,good,11_000,speed=2f))
        g.reset()
        g.stall(3000)
        assertFalse(g.update(3000,unknown,0,waiting=true))
        assertFalse(g.update(3900,fast,5500))
        g.stall(9000)
        assertTrue(g.update(9000,unknown,0,waiting=true))
        assertFalse(g.update(20_000,unknown,0,waiting=true))
    }

    @Test fun rebufferReserveIsBoundedPerIncidentAndNeverChargesASeek() {
        val plan = BufferPlan.plan(1,false,false,false,128)
        val r = RebufferReserve(plan)
        assertEquals(0,r.required(0,false,1f))
        repeat(9) { assertEquals(4_100_000L,r.required(it*200L,true,1f)) }
        r.started()
        assertEquals(11_400_000L,r.required(8000,true,2f))
        r.started()
        assertEquals(plan.min*1000L,r.required(13000,true,3f))
        assertEquals(0,r.required(14000,false,1f))
        assertEquals(4_100_000L,r.required(67000,true,1f))
        assertEquals(0,RebufferReserve(plan.copy(live=true)).required(0,true,1f))
    }

    @Test fun onlySlowCurrentTransfersMayExtendTheFirstBufferOnce() {
        val startup = StartupReserve()
        assertFalse(startup.ready(1000,slow,8_000_000,1f,1_200_000))
        assertFalse(startup.ready(2000,null,800_000,1f,3_500_000))
        assertTrue(startup.ready(2500,slow,800_000,1f,3_600_000))
        assertTrue(startup.ready(3000,slow,8_000_000,1f,1_000_000))
        for (reading in listOf(null,unknown,fast,slow.copy(stale=true),slow.copy(bps=Double.NaN))) {
            val normal = StartupReserve()
            assertTrue(normal.ready(0,reading,8_000_000,1f,1_000_000))
            assertTrue(normal.ready(1000,slow,8_000_000,1f,1_000_000))
        }
        val bounded = StartupReserve()
        assertFalse(bounded.ready(0,slow,2_000_000,2f,4_000_000))
        assertTrue(bounded.ready(5000,slow,2_000_000,2f,4_000_000))
    }

    @Test fun transferClockCombinesParallelReadsExcludesIdleAndExpires() {
        val window = TransferWindow()
        window.bytes(100,8000)
        assertNull(window.latest(100))
        window.start(200)
        window.start(250)
        window.bytes(600,1_000_000)
        window.end()
        window.bytes(1800,200_000)
        assertEquals(6e6,window.latest(1800)!!.bps,.01)
        window.end()
        assertNull(window.latest(4500))
        window.start(4900)
        window.bytes(9700,5000)
        assertNull(window.latest(9700))
    }

    @Test fun chooseHighestSustainableQualityAndRestoreWithoutOscillation() {
        val best = StreamChoice("4K","4",16_000_000,2160)
        val lean = StreamChoice("4K","3",9_000_000,2160)
        val hd = StreamChoice("1080p","2",4_000_000,1080)
        val sd = StreamChoice("720p","1",2_000_000,720)
        val steps = listOf(best,lean,hd,sd)
        assertEquals(lean,SourceLadder.sustainable(steps,0,9_256_000,256_000))
        assertEquals(hd,SourceLadder.sustainable(steps,0,9_200_000,256_000))
        assertEquals(sd,SourceLadder.sustainable(steps,0,2_000_000,256_000))
        val q = AdaptiveQuality()
        fun sample(t: Long, active: StreamChoice, reading: DeliveryMeter.Reading, enabled: Boolean, manual: Boolean = false) =
            q.next(t,reading,if (enabled) 500L else 21_000L,1f,enabled,!manual,active,0,256_000,steps,enabled)
        q.stall(4000)
        q.stall(9800)
        assertNull(sample(10_000,best,slow,true,manual=true))
        assertEquals(sd,sample(11_000,best,slow,true))
        assertNull(sample(14_000,sd,fast,false))
        assertNull(sample(30_000,sd,fast,false))
        assertEquals(hd,sample(31_000,sd,fast,false))
        assertNull(sample(32_000,hd,fast,false))
        assertEquals(lean,sample(51_000,hd,fast,false))
    }
}
