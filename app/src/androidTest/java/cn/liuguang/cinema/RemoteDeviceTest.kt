package cn.liuguang.cinema

import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.PlaybackService
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID
import kotlin.math.abs

/** Dedicated landscape emulator. Inject real key pairs so KeyUp and focus transitions are covered. */
class RemoteDeviceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val model get() = ui.activity.model
    private val service get() = checkNotNull(PlaybackService.instance.value)
    private fun report(s: String) = runner.sendStatus(0,Bundle().apply { putString("stream","\nQA $s\n") })
    private fun key(code: Int) {
        runner.sendKeyDownUpSync(code)
        ui.waitForIdle()
    }
    private fun wait(block: () -> Boolean) = ui.waitUntil(12000) { ui.runOnUiThread(block) }
    private fun focused(matcher: SemanticsMatcher) =
        ui.onNode(isFocused()).assert(matcher)

    @Test fun navigateReviewConfirmAndTune() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("remote") == "1")
        check(BuildConfig.DEBUG && android.os.Build.FINGERPRINT.contains("sdk"))
        wait { model.ready }
        ui.runOnIdle {
            check(ui.activity.resources.configuration.screenWidthDp >= 840)
            check(model.catalog.entries.value.isEmpty() && !model.store.flag("link.enabled"))
            if(InstrumentationRegistry.getArguments().getString("systemTv") == "1") {
                assertEquals(LayoutMode.Auto,model.layoutMode)
                assertTrue(ui.activity.packageManager.hasSystemFeature("android.software.leanback"))
            } else model.layoutMode = LayoutMode.Tv
            model.store.put("engine","exo")
            model.store.put("decoder","soft")
            model.store.put("seek","5")
            model.store.put("backgroundMode","pause")
            model.store.put("private",true)
        }
        ui.waitForIdle()
        focused(hasText("点播"))
        ui.onNodeWithTag("tv-navigation").assertIsDisplayed()
        repeat(4) { key(KEYCODE_DPAD_RIGHT) }
        focused(hasText("我的"))
        key(KEYCODE_DPAD_CENTER)
        wait { model.screen == Screen.Mine }
        ui.runOnIdle { model.go(Screen.Settings) }
        ui.waitForIdle()
        key(KEYCODE_BACK)
        wait { model.screen == Screen.Mine }
        focused(hasText("我的"))
        report("return focus=我的")
        val id = UUID.randomUUID().toString().take(8)
        fun source(i: Int) = "http://10.0.2.2:41791/normal/${id}tv$i/cinema.mp4"
        val film = Film("ephemeral:tv","episode","光影",lines = listOf(Line("原画", List(3) {
            Episode("第${it+1}集",source(it))
        })))
        ui.runOnIdle { model.play(Playback(film)) }
        try {
            wait { PlaybackService.instance.value?.run { player.isPlaying && player.currentPosition > 420 } == true }
            wait { ui.activity.hasWindowFocus() }
            focused(hasContentDescription("暂停"))
            key(KEYCODE_DPAD_CENTER)
            wait { !service.player.playWhenReady }
            val pos = ui.runOnIdle { service.player.currentPosition }
            key(KEYCODE_DPAD_UP)
            focused(hasContentDescription("播放进度"))
            fun progress(stage: String): String {
                val reading = ui.onNodeWithContentDescription("播放进度").fetchSemanticsNode().config[
                    androidx.compose.ui.semantics.SemanticsProperties.StateDescription]
                report("$stage ui=$reading pos=${ui.runOnIdle { service.player.currentPosition }}")
                return reading
            }
            key(KEYCODE_DPAD_RIGHT)
            val one = progress("right")
            key(KEYCODE_DPAD_RIGHT)
            val two = progress("right twice")
            assertNotEquals(one,two)
            SystemClock.sleep(480)
            assertTrue("KeyUp committed a preview",abs(ui.runOnIdle { service.player.currentPosition }-pos) < 300)
            focused(hasContentDescription("播放进度"))
            key(KEYCODE_BACK)
            wait { model.screen == Screen.Player && !service.player.playWhenReady }
            fun describe(stage: String) {
                val nodes = ui.onAllNodesWithContentDescription("播放进度").fetchSemanticsNodes()
                val focus = ui.onAllNodes(isFocused()).fetchSemanticsNodes()
                val key = androidx.compose.ui.semantics.SemanticsProperties.StateDescription
                report("$stage progress=${nodes.map { it.id to it.config[key] }} focus=${focus.map { it.id }} pos=${ui.runOnIdle { service.player.currentPosition }}")
            }
            describe("down/up back")
            ui.waitUntil(2500) {
                val rail = ui.onAllNodes(hasContentDescription("播放进度") and isFocused()).fetchSemanticsNodes()
                rail.size==1 && rail.single().config[androidx.compose.ui.semantics.SemanticsProperties.StateDescription] != two
            }
            describe("after cancel")
            assertTrue(abs(ui.runOnIdle { service.player.currentPosition }-pos) < 300)
            focused(hasContentDescription("播放进度"))
            assertNotEquals(one,progress("cancel"))
            key(KEYCODE_DPAD_RIGHT)
            assertEquals(one,progress("right again"))
            key(KEYCODE_DPAD_CENTER)
            progress("committed")
            wait { abs(service.player.currentPosition-pos-5000) < 400 }
            report("preview cancel=$pos confirm=${ui.runOnIdle { service.player.currentPosition }}")
            key(KEYCODE_P)
            ui.onNodeWithText("选集与线路").assertIsDisplayed()
            key(KEYCODE_ESCAPE)
            ui.onNodeWithText("选集与线路").assertDoesNotExist()
            key(KEYCODE_PAGE_DOWN)
            wait { service.current?.index == 1 && service.player.isPlaying }
            key(KEYCODE_BACK)
            wait { model.screen == Screen.Mine }
            val channels = List(3) { Channel("测试","频道$it", listOf(source(10+it))) }
            val broadcast = Broadcast(channels,"memory",emptyMap())
            ui.runOnIdle { model.play(LiveCodec.playback(channels.first(),broadcast = broadcast)) }
            wait { PlaybackService.instance.value?.run { current?.stationIndex == 0 && player.isPlaying } == true }
            key(KEYCODE_CHANNEL_DOWN)
            wait { service.current?.stationIndex == 2 && service.player.isPlaying }
            ui.mainClock.advanceTimeBy(3800)
            ui.waitUntil(5000) { ui.onAllNodesWithContentDescription("下一频道").fetchSemanticsNodes().isEmpty() }
            ui.onNodeWithContentDescription("下一频道").assertDoesNotExist()
            key(KEYCODE_DPAD_DOWN)
            wait { PlaybackService.instance.value?.run { current?.stationIndex == 0 && player.isPlaying } == true }
            report("episode=1 channels=0,2,0")
        } finally {
            ui.runOnIdle { PlaybackService.instance.value?.end() }
        }
    }
}
