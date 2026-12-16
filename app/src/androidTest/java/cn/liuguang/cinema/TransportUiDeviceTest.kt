package cn.liuguang.cinema

import android.os.Build
import android.os.Bundle
import android.os.SystemClock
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

/** Use a disposable phone with qa/fixture-server.mjs. Exercise visible controls, not engine setters. */
class TransportUiDeviceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val model get() = ui.activity.model
    private val service get() = checkNotNull(PlaybackService.instance.value)
    private fun report(text: String) {
        InstrumentationRegistry.getInstrumentation().sendStatus(0,Bundle().apply { putString("stream","\nQA $text\n") })
    }
    private fun await(block: PlaybackService.() -> Boolean) {
        try { ui.waitUntil(20000) { ui.runOnUiThread { PlaybackService.instance.value?.block() == true } } }
        catch (e: ComposeTimeoutException) {
            report(ui.runOnUiThread {
                PlaybackService.instance.value?.run {
                    "Timed out engine=${options.engine} state=${player.playbackState} pos=${player.currentPosition} play=${player.playWhenReady} line=${current?.line} loading=${player.isLoading} buffered=${player.totalBufferedDuration} duration=${player.duration} failure=$failure"
                } ?: "No player in ${model.screen}"
            })
            throw e
        }
        ui.waitForIdle()
    }
    private fun click(name: String) = ui.onNodeWithText(name).assertIsDisplayed().performClick()
    private fun button(name: String) = ui.onNodeWithContentDescription(name).assertIsDisplayed().performClick()
    private fun checkEngine(kind: String) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("transport") == "1")
        check(BuildConfig.DEBUG && ui.activity.packageName.endsWith(".debug") && Build.FINGERPRINT.contains("sdk"))
        ui.waitUntil(12000) { model.ready }
        check(model.catalog.entries.value.isEmpty() && !model.store.flag("link.enabled"))
        val privateBefore = model.store.flag("private")
        val batch = UUID.randomUUID().toString().take(7)
        val film = Film("ephemeral:ui","control","流光测试 · 暮色列车",lines = listOf("原画","备用").mapIndexed { line,label ->
            Line(label,List(12) { Episode("第${it+1}集","http://10.0.2.2:41791/normal/${batch}x${line}x$it/cinema.mp4") })
        })
        ui.runOnIdle {
            model.store.put("engine",kind)
            model.store.put("decoder","soft")
            model.store.put("speed",1f)
            model.store.put("backgroundMode","pause")
            model.store.put("routes","manual")
            model.store.put("private",true)
            model.play(Playback(film))
        }
        try {
            await { player.isPlaying && player.currentPosition > 450L }
            ui.runOnIdle { assertEquals(kind == "exo",service.exo != null) }
            click("倍速")
            ui.onNodeWithText("播放速度").assertIsDisplayed()
            click("3.0×")
            await { player.playbackParameters.speed == 3f && player.isPlaying }
            val start = ui.runOnUiThread { SystemClock.elapsedRealtime() to service.player.currentPosition }
            SystemClock.sleep(1400)
            val end = ui.runOnUiThread { SystemClock.elapsedRealtime() to service.player.currentPosition }
            val rate = (end.second-start.second).toDouble()/(end.first-start.first)
            report("$kind speed=$rate progress=${end.second-start.second} wall=${end.first-start.first}")
            assertTrue("unexpected playback speed $rate",rate in 2.5..3.55)
            button("暂停")
            await { !player.playWhenReady }
            click("字幕")
            ui.onNodeWithText("导入字幕").assertIsDisplayed()
            button("关闭面板")
            click("弹幕")
            ui.onNodeWithText("导入弹幕").assertIsDisplayed()
            click("匹配在线弹幕")
            ui.onNodeWithText("搜索片名").assertIsDisplayed()
            click("哔哩哔哩")
            ui.onNodeWithText("BV、av 或 ss 编号").assertIsDisplayed()
            button("返回弹幕")
            ui.onNodeWithText("导入弹幕").assertIsDisplayed()
            button("关闭面板")
            val position = ui.runOnUiThread { service.player.currentPosition }
            click("备用")
            await { current?.line == 1 && current?.index == 0 && !buffering && player.duration > 0 }
            ui.runOnIdle {
                assertEquals("same episode pause",false,service.player.playWhenReady)
                assertTrue("same episode progress",abs(service.player.currentPosition - position) < 2000L)
                assertEquals(3f,service.player.playbackParameters.speed,.01f)
            }
            // Verify that the switched decoder can really resume the same episode.
            // Merely reporting READY after a paused seek is insufficient.
            button("播放")
            await { current?.line == 1 && current?.index == 0 && player.isPlaying && player.currentPosition > position+460 }
            button("暂停")
            await { !player.playWhenReady }
            val next = ui.onNodeWithContentDescription("第2集").assertIsDisplayed().assertHasClickAction()
            val bounds = next.fetchSemanticsNode().boundsInRoot
            next.performClick()
            ui.waitForIdle()
            report(ui.runOnUiThread { "second hit=$bounds engineLine=${service.current?.line} index=${service.current?.index} uiIndex=${model.playback?.index}" })
            await { current?.index == 1 && current?.line == 1 && player.isPlaying }
            button("暂停")
            await { !player.playWhenReady }
            val samePlayer = ui.runOnIdle { service.player }
            button("横屏全屏")
            ui.waitUntil(12000) { ui.activity.window.decorView.run { width > height } }
            ui.waitForIdle()
            ui.onNodeWithContentDescription("退出全屏").assertIsDisplayed()
            button("锁定画面")
            ui.onNodeWithText("选集").assertDoesNotExist()
            button("解锁")
            click("选集")
            ui.onNodeWithText("选集与线路").assertIsDisplayed()
            ui.onNodeWithContentDescription("第3集").performScrollTo().assertIsDisplayed().performClick()
            await { current?.index == 2 && current?.line == 1 && player.isPlaying }
            button("暂停")
            await { !player.playWhenReady }
            click("3.0×")
            ui.onNodeWithText("原速").performScrollTo().assertIsDisplayed().performClick()
            await { player.playbackParameters.speed == 1f }
            button("退出全屏")
            ui.waitUntil(12000) { ui.activity.window.decorView.run { width < height } }
            ui.waitForIdle()
            ui.onNodeWithText("倍速").assertIsDisplayed()
            ui.runOnIdle {
                assertSame(samePlayer,service.player)
                assertFalse(service.player.playWhenReady)
                assertEquals(2,service.current!!.index)
                assertEquals("1.0",model.store.string("speed"))
                assertEquals(kind == "exo",service.exo != null)
            }
            report("$kind pausedLineSwitch=ok captionCommentTabs=ok landscapeLock=ok episode=3 portraitReturn=ok")
        } finally {
            ui.runOnIdle { PlaybackService.instance.value?.end(); model.store.put("private",privateBefore) }
        }
    }
    @Test fun exoTransport() = checkEngine("exo")
    @Test fun ijkTransport() = checkEngine("ijk")
}
