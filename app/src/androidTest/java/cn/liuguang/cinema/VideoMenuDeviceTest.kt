package cn.liuguang.cinema

import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID
import kotlin.math.abs

/** Drive visible controls on the disposable emulator. The fixture is a moving
 * calibration chart. Check the real view type, saved setting and decoded output. */
class VideoMenuDeviceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    @get:Rule val settings = PlaybackTestSettings()
    private val model get() = ui.activity.model
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val service get() = checkNotNull(PlaybackService.instance.value)
    private fun report(text: String) = runner.sendStatus(0,Bundle().apply { putString("stream","\nQA $text\n") })
    private fun wait(test: PlaybackService.() -> Boolean) {
        try { ui.waitUntil(18000) { ui.runOnUiThread { PlaybackService.instance.value?.test()==true } } }
        catch(e: ComposeTimeoutException) {
            report(ui.runOnUiThread { service.run {
                "timeout engine=${options.engine} decoding=${options.decoder} surface=${options.surface} ready=${player.playWhenReady} state=${player.playbackState} pos=${player.currentPosition} size=${player.videoSize.width} frames=${frames()} error=$failure"
            } })
            throw e
        }
        ui.waitForIdle()
    }
    private fun PlaybackService.frames() = ijk?.renderedEvents() ?: exo?.videoDecoderCounters?.renderedOutputBufferCount?.toLong() ?: 0
    private fun output(view: View): View? = ChartProbe.output(view)
    private fun colors(): Int {
        val view = ui.runOnIdle { checkNotNull(output(ui.activity.window.decorView)) }
        return kotlinx.coroutines.runBlocking { ChartProbe.colors(view) }
    }
    private fun expectChart(label:String) {
        val n = colors()
        report("$label chart colors=$n")
        assertTrue("Missing calibration chart $label",n >= 5)
    }
    private fun click(tag:String) {
        ui.onNodeWithTag("play-$tag").performScrollTo().assertIsDisplayed().performClick()
        ui.waitForIdle()
    }
    private fun checkPosition(engine: String, mark:Long, paused:Boolean=true) {
        ui.runOnIdle {
            assertEquals(1,service.current?.index)
            assertEquals(1,service.current?.line)
            assertEquals(engine,service.options.engine)
            assertEquals(!paused,service.player.playWhenReady)
            assertEquals(1.5f,service.player.playbackParameters.speed,.01f)
            assertEquals("",service.failure)
            if (paused) assertTrue("$mark -> ${service.player.currentPosition}",abs(service.player.currentPosition-mark)<1750L)
            assertEquals(model.playback,service.current)
        }
    }
    private fun switches(kind:String,hdr:Boolean=false) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("videoMenu")=="1")
        check(BuildConfig.DEBUG && ui.activity.packageName.endsWith(".debug") && Build.FINGERPRINT.contains("sdk"))
        ui.waitUntil(15000) { model.ready }
        check(model.catalog.entries.value.isEmpty() && !model.store.flag("link.enabled"))
        val id = UUID.randomUUID().toString().take(8)
        val film = Film("ephemeral:ui","menu$id","渲染测试",lines=listOf("原画","备用").mapIndexed { line,label ->
            Line(label,List(3) { Episode("第${it+1}集","http://10.0.2.2:41791/normal/${id}m${line}x$it/cinema.mp4") })
        })
        ui.runOnIdle {
            settings.set(model.store, "engine" to kind, "decoder" to "soft", "render" to "surface",
                "speed" to 1.5f, "private" to true, "backgroundMode" to "pause",
                "routes" to "manual", "color" to if (hdr) "hdr" else "auto")
            model.play(Playback(film,line=1,index=1,start=5200))
        }
        try {
            wait { player.isPlaying && player.currentPosition>5600 && frames()>0 }
            ui.onNodeWithContentDescription("暂停").assertIsDisplayed().performClick()
            wait { !player.playWhenReady && !buffering }
            val before = ui.runOnIdle { service.player }
            val mark = ui.runOnIdle { before.currentPosition }
            ui.onNodeWithTag("cast-devices").assertDoesNotExist()
            ui.onNodeWithContentDescription("更多播放选项").assertIsDisplayed().performClick()
            if (kind=="exo" && !hdr) {
                ui.onNodeWithTag("shortcut-Cast").performScrollTo().assertIsDisplayed().performClick()
                ui.onNodeWithTag("cast-devices").assertIsDisplayed()
                ui.runOnIdle { assertEquals(Screen.Player,model.screen) }
                ui.onNodeWithContentDescription("返回更多选项").performClick()
                ui.onNodeWithTag("cast-devices").assertDoesNotExist()
                ui.onNodeWithTag("shortcut-Tools").performScrollTo().assertIsDisplayed().performClick()
                ui.onNodeWithText("片头片尾").performScrollTo().assertIsDisplayed().performClick()
                ui.onNodeWithContentDescription("返回播放工具").performClick()
                ui.onNodeWithText("片头片尾").assertIsDisplayed()
                ui.onNodeWithContentDescription("返回更多选项").performClick()
                checkPosition(kind,mark)
                ui.runOnIdle { assertSame(before,service.player) }
                report("cast=inline tools=return paused=ok")
            }
            ui.onNodeWithTag("shortcut-Video").performScrollTo().assertIsDisplayed().performClick()
            ui.onNodeWithText("解码方式").assertIsDisplayed()
            ui.onNodeWithText("渲染方式").assertIsDisplayed()
            ui.onNodeWithTag("play-decoder-soft").assertIsSelected()
            expectChart("$kind paused original")
            val deferred = kind=="ijk"
            val initialView = ui.runOnIdle { output(ui.activity.window.decorView) }
            click("render-texture")
            wait { (pendingVideo ?: options).rendering=="texture" && options.surface==(hdr || deferred) && !buffering && player.duration>0 }
            assertEquals("texture",model.store.string("render"))
            ui.onNodeWithTag("play-render-texture").assertIsSelected()
            checkPosition(kind,mark)
            ui.runOnIdle {
                val view = output(ui.activity.window.decorView)
                if(hdr || deferred) assertSame(initialView,view) else assertTrue(view is TextureView)
                assertSame(before,service.player)
            }
            if(hdr) {
                ui.onNodeWithText("HDR 优先已开启，当前使用 Surface").assertIsDisplayed()
                report("HDR preference overrides Texture without reopening")
                return
            }
            if(deferred) {
                ui.onNodeWithText("已保留暂停画面，继续播放时切换").assertExists()
                click("render-surface")
                ui.runOnIdle { assertNull(service.pendingVideo); assertSame(before,service.player) }
                ui.onNodeWithText("已保留暂停画面，继续播放时切换").assertDoesNotExist()
                click("render-texture")
            }
            SystemClock.sleep(420)
            expectChart("$kind paused render")
            click("decoder-auto")
            wait { (pendingVideo ?: options).decoder=="auto" && !buffering && player.duration>0 }
            ui.onNodeWithTag("play-decoder-auto").assertIsSelected()
            assertEquals("auto",model.store.string("decoder"))
            checkPosition(kind,mark)
            if(deferred) {
                ui.runOnIdle {
                    assertSame(before,service.player)
                    assertSame(initialView,output(ui.activity.window.decorView))
                    assertEquals("texture",service.pendingVideo?.rendering)
                    service.player.play()
                    service.player.pause()
                }
                ui.waitForIdle()
                ui.runOnIdle { assertSame(before,service.player); assertNotNull(service.pendingVideo) }
                checkPosition(kind,mark)
            } else assertNotSame(before,ui.runOnIdle { service.player })
            SystemClock.sleep(420)
            expectChart("$kind paused decoder")
            ui.onNodeWithContentDescription("关闭面板").assertIsDisplayed().performClick()
            ui.onNodeWithContentDescription("播放").assertIsDisplayed().performClick()
            wait { player.isPlaying && player.currentPosition>mark+800 && frames()>0 && pendingVideo==null &&
                options.decoder=="auto" && !options.surface && before!==player }
            ui.runOnIdle { assertTrue(output(ui.activity.window.decorView) is TextureView) }
            ui.onNodeWithContentDescription("更多播放选项").assertIsDisplayed().performClick()
            ui.onNodeWithTag("shortcut-Video").performScrollTo().assertIsDisplayed().performClick()
            expectChart("$kind resumed Texture")
            click("decoder-soft")
            wait { player.isPlaying && options.decoder=="soft" && frames()>0 }
            click("render-surface")
            wait { player.isPlaying && !buffering && options.surface && frames()>0 }
            checkPosition(kind,mark,false)
            ui.runOnIdle {
                assertTrue(output(ui.activity.window.decorView) is SurfaceView)
                assertEquals("soft",model.store.string("decoder"))
                assertEquals("surface",model.store.string("render"))
            }
            report("$kind line=2 episode=2 speed=1.5 mark=$mark paused switches and playing return decoded")
        } finally {
            ui.runOnIdle { PlaybackService.instance.value?.end() }
        }
    }
    @Test fun exoOptions() = switches("exo")
    @Test fun ijkOptions() = switches("ijk")
    @Test fun hdrOptions() = switches("exo",true)
}
