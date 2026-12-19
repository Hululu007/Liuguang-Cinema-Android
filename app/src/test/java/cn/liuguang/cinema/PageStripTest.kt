package cn.liuguang.cinema

import cn.liuguang.cinema.ui.PageStrip
import cn.liuguang.cinema.ui.Slide
import kotlin.math.roundToInt
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PageStripTest {
    private val pages = Screen.primary

    @Test fun neighbouringEdgesAlwaysMeetOnBothDirectionsAndOddWidths() {
        val random = kotlin.random.Random(184)
        var stage = Slide.resting(Screen.Mine)
        repeat(170) {
            val target = pages.random(random)
            val before = stage.visible()
            stage = stage.towards(target,pages)
            assertEquals(before,stage.visible())
            assertTrue(stage.panes.size <= pages.size)
            assertEquals(stage.panes.size,stage.panes.map { it.page }.distinct().size)
            for (width in listOf(361,1080,1439,2160)) for (tick in 0..51) {
                val t = tick/51f
                var edge = 0
                for (i in stage.panes.indices) {
                    val l = (stage.edge(i,t)*width).roundToInt()
                    val r = (stage.edge(i+1,t)*width).roundToInt()
                    val x = (stage.x(i,t)*width).roundToInt()
                    assertEquals(edge,l)
                    assertTrue(l <= r)
                    if (r > l) assertTrue(l >= x-1 && r <= x+width+1)
                    edge = r
                }
                assertEquals(width,edge)
            }
            stage.progress = random.nextFloat()
        }
    }

    @Test fun rapidTapTravelsAtMostOneViewportAndDoesNotFinishAbandonedTarget() {
        val strip = PageStrip(Screen.Mine)
        strip.request(Screen.Live,pages)
        assertEquals(listOf(Screen.Live,Screen.Mine),strip.slide.panes.map { it.page })
        strip.slide.progress = .063f
        val before = strip.slide.visible()
        val indicator = strip.indicator(pages)
        strip.request(Screen.Home,pages)
        assertEquals(before,strip.slide.visible())
        assertEquals(indicator,strip.indicator(pages),.00001f)
        for (frame in 0..120) {
            strip.slide.progress = frame/120f
            val active = strip.slide.visible()
            assertTrue((active.firstOrNull { it.page == Screen.Live }?.coverage ?: 0f) <= .064f)
            assertEquals(frame/120f,active.firstOrNull { it.page == Screen.Home }?.coverage ?: 0f,.00001f)
        }
        assertEquals(Screen.Home,strip.slide.visible().single().page)
    }

    @Test fun dockScrubTracksTheFingerAcrossTabsAndClampsEdges() = runBlocking {
        val strip = PageStrip(Screen.Home)
        strip.begin(Screen.Home)
        for (at in listOf(-1f,.17f,.91f,1f,1.33f,2.75f,4f,4.6f,3.6f,1.13f,.56f)) {
            strip.scrub(at,pages)
            assertEquals(at.coerceIn(0f,4f),strip.indicator(pages),.0001f)
            assertTrue(strip.slide.panes.size <= 2)
            assertEquals(strip.slide.panes.size,strip.slide.panes.map { it.page }.toSet().size)
        }
        assertEquals(Screen.Home,strip.releaseDock(-980f,180f,650f,pages))
        strip.settle(Screen.Home,pages,true,false)
        strip.begin(Screen.Home)
        strip.scrub(2.17f,pages)
        assertEquals(Screen.Library,strip.releaseDock(940f,180f,650f,pages))
        strip.settle(Screen.Library,pages,true,false)
        assertEquals(Screen.Library,strip.slide.visible().single().page)
    }

    @Test fun cancelledScrubAndInterruptedJumpPreserveTheOriginalScenes() = runBlocking {
        val strip = PageStrip(Screen.Home)
        strip.request(Screen.Mine,pages)
        strip.scrub(2.2f,pages)
        assertEquals(0f,strip.slide.visible().single().x,0f)
        strip.slide.progress = .36f
        strip.begin(Screen.Home)
        assertEquals(1.44f,strip.indicator(pages),.0001f)
        strip.scrub(1.46f,pages)
        assertEquals(listOf(Screen.Home,Screen.Mine),strip.slide.panes.map { it.page })
        assertEquals(1.46f,strip.indicator(pages),.0001f)
        strip.cancelDrag()
        strip.settle(Screen.Home,pages,true,false)
        assertEquals(Screen.Home,strip.slide.visible().single().page)
        strip.begin(Screen.Home)
        strip.scrub(2.5f,pages)
        strip.cancelDrag()
        strip.settle(Screen.Home,pages,true,false)
        assertEquals(Screen.Home,strip.slide.visible().single().page)
    }

    @Test fun flingThresholdAndCancellationKeepTheCorrectRoute() = runBlocking {
        val strip = PageStrip(Screen.Mine)
        strip.width = 800
        strip.begin(Screen.Mine)
        strip.drag(-100f,pages)
        assertEquals(0f,strip.slide.visible().single().x,0f)
        strip.drag(220f,pages)
        assertEquals(Screen.Mine,strip.release(50f,600f))
        strip.settle(Screen.Mine,pages,true,false)
        strip.begin(Screen.Mine)
        strip.drag(150f,pages)
        assertEquals(Screen.Library,strip.release(700f,600f))
        strip.settle(Screen.Library,pages,true,false)
        assertEquals(Screen.Library,strip.slide.visible().single().page)
        assertEquals(3f,strip.indicator(pages),0f)
        assertEquals(0f,strip.slide.visible().single().x,0f)
    }
}
