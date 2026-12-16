package cn.liuguang.cinema

import android.graphics.Rect
import android.os.Bundle
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import androidx.window.layout.FoldingFeature.Orientation
import androidx.window.testing.layout.FoldingFeature
import androidx.window.testing.layout.TestWindowLayoutInfo
import androidx.window.testing.layout.WindowLayoutInfoPublisherRule
import cn.liuguang.cinema.player.PlaybackService
import org.junit.*
import org.junit.Assert.*

/** Supplies a physical hinge rectangle to the real Activity and verifies both content and touch bounds. */
class FoldDeviceTest {
    @get:Rule(order = 0) val folds = WindowLayoutInfoPublisherRule()
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()
    private val model get() = ui.activity.model
    private val runner = InstrumentationRegistry.getInstrumentation()
    private fun group(tag: String) = ui.onNodeWithTag(tag,useUnmergedTree = true)
    private fun bounds(tag: String) = group(tag).fetchSemanticsNode().boundsInRoot
    private fun waitFor(tag: String) {
        ui.waitUntil(12000) { ui.onAllNodesWithTag(tag,true).fetchSemanticsNodes().isNotEmpty() }
        ui.waitForIdle()
    }
    private fun verify(vertical: Boolean, gap: Rect, left: String, right: String) {
        waitFor(left)
        val first = bounds(left)
        val second = bounds(right)
        val clear = if (vertical) first.right <= gap.left+1 && second.left >= gap.right-1
            else first.bottom <= gap.top+1 && second.top >= gap.bottom-1
        assertTrue("Fold $gap occludes $left $first or $right $second",clear)
        assertTrue(first.width > 0f && first.height > 0f && second.width > 0f && second.height > 0f)
        runner.sendStatus(0,Bundle().apply { putString("stream","\nQA $left $first • $gap • $right $second\n") })
    }
    @Test fun foldingKeepsTheSameMediaAndClearsTheHinge() {
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("fold") == "1")
        check(BuildConfig.DEBUG && ui.activity.packageName.endsWith(".debug"))
        ui.waitUntil(15000) { model.ready }
        check(model.catalog.entries.value.isEmpty()) { "An empty debug profile is required" }
        val root = ui.activity.window.decorView
        val rect = Rect(0,0,root.width,root.height)
        val vertical = rect.width() > rect.height()
        val hinge = FoldingFeature(rect,size = 30,orientation = if (vertical) Orientation.VERTICAL else Orientation.HORIZONTAL)
        val info = TestWindowLayoutInfo(listOf(hinge))
        folds.overrideWindowLayoutInfo(info)
        verify(vertical,hinge.bounds,"fold-companion","window-pane")
        ui.runOnIdle {
            model.store.put("decoder","soft")
            model.importSource("http://10.0.2.2:41792/box.json")
        }
        ui.waitUntil(15000) { model.page.current.films.isNotEmpty() && !model.page.loading }
        ui.runOnIdle { model.open(model.page.current.films.first(),playNow = true) }
        try {
            ui.waitUntil(22000) { ui.runOnUiThread { PlaybackService.instance.value?.player?.isPlaying == true } }
            val first = ui.runOnUiThread {
                checkNotNull(PlaybackService.instance.value).player.apply { pause() }
            }
            verify(vertical,hinge.bounds,"video-pane","playback-pane")
            folds.overrideWindowLayoutInfo(TestWindowLayoutInfo())
            ui.waitForIdle()
            ui.waitUntil(7000) { bounds("video-pane").let { if (vertical) it.right > hinge.bounds.left+1 else it.bottom < hinge.bounds.top-1 } }
            folds.overrideWindowLayoutInfo(info)
            verify(vertical,hinge.bounds,"video-pane","playback-pane")
            ui.runOnIdle {
                assertSame(first,PlaybackService.instance.value?.player)
                assertFalse(first.playWhenReady)
                assertEquals(Screen.Player,model.screen)
            }
        } finally {
            folds.overrideWindowLayoutInfo(TestWindowLayoutInfo())
            ui.runOnIdle { PlaybackService.instance.value?.end() }
        }
    }
}
