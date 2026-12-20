package cn.liuguang.cinema

import cn.liuguang.cinema.data.LayoutMode
import cn.liuguang.cinema.data.Playback
import cn.liuguang.cinema.data.Resume
import cn.liuguang.cinema.data.singleFilm
import cn.liuguang.cinema.player.HlsBreak
import cn.liuguang.cinema.player.HlsTimeline
import cn.liuguang.cinema.ui.RemoteSeek
import cn.liuguang.cinema.ui.RemotePress
import cn.liuguang.cinema.ui.withStoredPosition
import org.junit.Assert.*
import org.junit.Test

class RemotePlaybackTest {
    @Test fun releasesMustBelongToTheCurrentKeyAndRemote() {
        val key = RemotePress(23,4,500L)
        assertTrue(key.matches(23,4,500L,1240L))
        assertTrue(key.matches(23,4,1240L,1240L))
        assertFalse(key.matches(23,5,500L,1240L))
        assertFalse(key.matches(66,4,500L,1240L))
        assertFalse(key.matches(23,4,490L,1240L))
        assertFalse(key.matches(23,4,490L,490L))
        val delayed = RemoteSeek(22,4,550L,null,15_000L,5_000L,true,false,500L,500L)
        assertTrue(delayed.press.matches(22,4,500L,1250L))
        assertFalse(delayed.press.matches(22,4,123L,1250L))
    }

    @Test fun selectedEpisodeRebasesOnlyAnUnfinishedCheckpoint() {
        val item = Playback(singleFilm("本集","https://media.example/movie.m3u8")).selectEpisode(0,0)
        val timeline = HlsTimeline(90_000L,listOf(HlsBreak(10_000,20_000)),12)
        val checkpoint = Resume("原画","本集",35_000,90_000)
        val selection = item.withStoredPosition(checkpoint)
        assertEquals(35_000L,selection.start)
        assertEquals(90_000L,selection.savedDuration)
        assertEquals(25_000L,timeline.resume(selection.start,selection.savedDuration,true))
        assertSame(item,item.withStoredPosition(null))
        assertSame(item,item.withStoredPosition(checkpoint.copy(completed=true)))
        assertSame(item,item.withStoredPosition(checkpoint.copy(position=0)))
        val live = item.copy(live=true)
        assertSame(live,live.withStoredPosition(checkpoint))
    }

    @Test fun identifyBoxesWithoutOverridingTouchOrManualLayout() {
        assertTrue(LayoutMode.television(true,false,false,false))
        assertTrue(LayoutMode.television(false,true,false,false))
        assertTrue(LayoutMode.television(false,false,true,true))
        assertFalse(LayoutMode.television(false,false,true,false))
        assertFalse(LayoutMode.television(false,false,false,true))
        assertFalse(LayoutMode.television(false,false,false,false))
        assertEquals(LayoutMode.Tablet,LayoutMode.Tablet.resolve(960f,540f,true))
        assertEquals(LayoutMode.Tv,LayoutMode.Auto.resolve(960f,540f,true))
        assertEquals(LayoutMode.Tablet,LayoutMode.Auto.resolve(960f,540f,false))
    }

    private fun press(previous: Long? = null, position: Long = 50_000,
                      forward: Boolean = true, fine: Boolean = false, step: Long = 5_000) =
        RemoteSeek(1,2,100L,previous,position,step,forward,fine,500L)

    @Test fun singleTapAndFineAdjustmentsAreRelativeToThePreview() {
        assertEquals(55_000L,press().mark(100,120_000))
        assertEquals(55_000L,press().mark(599,120_000))
        assertEquals(45_000L,press(forward=false).mark(300,120_000))
        assertEquals(61_000L,press(60_000,fine=true,step=30_000).mark(200,120_000))
        assertEquals(59_000L,press(60_000,forward=false,fine=true).mark(200,120_000))
        assertEquals(55_000L,press(60_000,position=89_000,forward=false).mark(200,120_000))
    }

    @Test fun holdAccumulatesByTimeNotOsRepeatCountAndStopsAtBoundaries() {
        val held = press()
        assertEquals(500L,held.nextTick(100))
        assertEquals(1L,held.nextTick(599))
        assertEquals(160L,held.nextTick(600))
        assertEquals(60_000L,held.mark(600,120_000))
        val target = held.mark(1_400,600_000)
        for (time in 100L..1_400L step 13L) held.mark(time,600_000)
        assertEquals(target,held.mark(1_400,600_000))
        assertEquals(90_000L,target)
        assertEquals(10_000L,held.mark(1_560,600_000)-target)
        assertEquals(20_000L,held.mark(2_680,600_000)-held.mark(2_520,600_000))
        assertEquals(1_000L,press(fine=true).mark(2_680,600_000)-press(fine=true).mark(2_520,600_000))
        assertEquals(60_000L,held.mark(99_000,60_000))
        assertNull(held.nextTick(99_000))
        assertEquals(0L,press(forward=false).mark(99_000,60_000))
        assertEquals(0L,press().mark(100,-1))
        assertEquals(1_000L,press(position=-1,step=0).mark(100,60_000))
        assertEquals(Long.MAX_VALUE,press(position=Long.MAX_VALUE-1).mark(100,Long.MAX_VALUE))
    }
}
