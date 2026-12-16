package cn.liuguang.cinema

import android.os.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.Casting
import cn.liuguang.cinema.player.PlaybackService
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Pair with WinUIPlaybackQA running the AndroidCast scenario on this emulator's host. */
class ComputerCastDeviceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val model get() = ui.activity.model
    private val service get() = requireNotNull(PlaybackService.instance.value)
    private fun report(text: String) {
        InstrumentationRegistry.getInstrumentation().sendStatus(0,Bundle().apply { putString("stream","\nQA $text\n") })
    }
    private fun await(name: String,condition: PlaybackService.() -> Boolean) {
        try { ui.waitUntil(22000) { ui.runOnUiThread { PlaybackService.instance.value?.condition() == true } } }
        catch (ex: ComposeTimeoutException) {
            report(ui.runOnUiThread { "timeout step=$name screen=${model.screen} receiver=${model.receiver.status} " +
                PlaybackService.instance.value?.run { "playing=${player.isPlaying} pos=${player.currentPosition} reason=$failure" } })
            throw ex
        }
    }
    @Test fun handoff() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("desktopCast") == "1")
        check(BuildConfig.DEBUG && ui.activity.packageName.endsWith(".debug") && Build.FINGERPRINT.contains("sdk"))
        ui.waitUntil(12000) { model.ready }
        check(model.catalog.entries.value.isEmpty() && !model.store.flag("link.enabled"))
        val grant = File(ui.activity.filesDir,"pair.cast")
        ui.runOnIdle {
            model.store.put("engine","ijk")
            model.store.put("decoder","soft")
            model.go(Screen.Cast)
        }
        ui.onNodeWithText("接收电脑投屏").performClick()
        ui.onNodeWithText("改用电脑投屏链接",substring = true).performClick()
        ui.waitUntil(48000) { grant.isFile && grant.length() > 55 }
        val uri = grant.readText().trim()
        assertTrue(grant.delete())
        check(Casting.address(uri) == false)
        ui.onNode(hasSetTextAction()).performTextInput(uri)
        ui.onNodeWithText("在手机播放").performScrollTo().performClick()
        ui.onNode(hasText("在手机播放") and hasAnyAncestor(isDialog())).performClick()
        try {
            await("pc-seek") { player.isPlaying && current?.cast != null && player.currentPosition in 30500L..40000L }
            ui.runOnIdle {
                assertEquals(0f,service.player.volume,.0001f)
                assertNotNull(service.exo)
                report("PC seek reached ${service.player.currentPosition} ms on muted EXO")
                service.player.pause()
                service.player.seekTo(18000L)
            }
            await("pc-resume") { player.isPlaying && player.currentPosition in 18100L..26000L }
            report("phone paused at 18000 ms and PC resumed")
            ui.runOnIdle { model.go(Screen.Cast) }
            await("pc-change") { current?.title == "换片测试" && player.isPlaying && player.currentPosition in 42500L..54000L }
            ui.runOnIdle {
                assertEquals(0f,service.player.volume,.0001f)
                assertEquals(Screen.Cast,model.screen)
                assertEquals("已连接电脑",model.receiver.status)
                service.player.pause()
                service.player.seekTo(48000L)
            }
            ui.waitUntil(16000) { ui.runOnUiThread {
                model.screen == Screen.Cast && model.playback == null && PlaybackService.instance.value?.current == null
            } }
            ui.runOnIdle {
                check(model.receiver.status != "已连接电脑" && !model.receiver.connecting)
                check(Screen.Player !in model.stack)
            }
            report("PC changed item without stealing foreground and reclaimed paused playback")
        } finally { ui.runOnIdle { model.receiver.cancel(); PlaybackService.instance.value?.end() } }
    }
}
