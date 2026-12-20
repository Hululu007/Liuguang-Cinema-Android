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
    @get:Rule val settings = PlaybackTestSettings()
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val model get() = ui.activity.model
    private val service get() = checkNotNull(PlaybackService.instance.value)
    private fun report(s: String) = runner.sendStatus(0,Bundle().apply { putString("stream","\nQA $s\n") })
    private fun key(code: Int) {
        runner.sendKeyDownUpSync(code)
        runner.waitForIdleSync()
        ui.waitForIdle()
    }
    private fun wait(block: () -> Boolean) {
        try {
            ui.waitUntil(12000) { ui.runOnUiThread(block) }
        } catch (error: ComposeTimeoutException) {
            report(ui.runOnUiThread {
                val playback = PlaybackService.instance.value
                val p = playback?.player
                "Timeout layout=${model.layoutMode} screen=${model.screen} window=${ui.activity.hasWindowFocus()} " +
                    "item=${playback?.current != null} failed=${!playback?.failure.isNullOrBlank()} " +
                    "state=${p?.playbackState} ready=${p?.playWhenReady} playing=${p?.isPlaying} " +
                    "duration=${p?.duration} pos=${p?.currentPosition} seekable=${p?.isCurrentMediaItemSeekable}"
            })
            throw error
        }
    }

    private fun immersiveWindow() {
        ui.waitForIdle()
        if (!ui.activity.packageManager.hasSystemFeature("android.software.leanback"))
            dismissGuestTutorial(ui.activity,::wait,::report)
        wait { ui.activity.hasWindowFocus() }
        ui.waitForIdle()
    }
    private fun focused(matcher: SemanticsMatcher): SemanticsNodeInteraction {
        // Input delivery and the new LazyColumn/AnimatedVisibility focus owner
        // can be separated by a frame. Never send a second key to force the move.
        try {
            ui.waitUntil(3_000) { ui.onAllNodes(isFocused() and matcher).fetchSemanticsNodes().size == 1 }
        } catch (error: ComposeTimeoutException) {
            report(ui.runOnUiThread { "Focus timeout screen=${model.screen} window=${ui.activity.hasWindowFocus()}" })
            ui.onNode(isFocused()).assert(matcher)
            throw error
        }
        return ui.onNode(isFocused()).assert(matcher)
    }
    private fun focusedTool(label: String) =
        focused(hasText(label) and hasAnyAncestor(hasTestTag("tv-player"))).assertIsDisplayed()
    private fun selectedTab(label: String) =
        focused(hasText(label) and hasAnyAncestor(hasTestTag("playback-options")) and isSelected()).assertIsDisplayed()

    private fun remotePress(code: Int, hold: Boolean = false, repeats: Boolean = false, cancel: Boolean = false) {
        val start = SystemClock.uptimeMillis()
        fun send(action: Int, count: Int = 0, flags: Int = 0) {
            runner.sendKeySync(android.view.KeyEvent(start,SystemClock.uptimeMillis(),action,code,count,
                0,-1,0,flags,android.view.InputDevice.SOURCE_DPAD))
        }
        send(ACTION_DOWN)
        try {
            if (hold) {
                SystemClock.sleep(android.view.ViewConfiguration.getLongPressTimeout().toLong()+380L)
                if (repeats) {
                    send(ACTION_DOWN,1,FLAG_LONG_PRESS)
                    send(ACTION_DOWN,2)
                    send(ACTION_DOWN,3)
                }
            }
        } finally {
            send(ACTION_UP,flags=if (cancel) FLAG_CANCELED else 0)
        }
        runner.waitForIdleSync()
        ui.waitForIdle()
    }

    // Simulate the trailing UP of a press consumed by the previous window.
    // InputDispatcher can discard an unmatched release before it reaches the app.
    private fun orphanRelease(code: Int) {
        ui.runOnIdle {
            val stamp = SystemClock.uptimeMillis()
            ui.activity.dispatchKeyEvent(android.view.KeyEvent(stamp-250,stamp,ACTION_UP,code,0,
                0,-1,0,0,android.view.InputDevice.SOURCE_DPAD))
        }
        ui.waitForIdle()
    }

    private fun previewMs(): Long {
        val reading = ui.onNodeWithContentDescription("播放进度").fetchSemanticsNode().config[
            androidx.compose.ui.semantics.SemanticsProperties.StateDescription]
        return reading.substringBefore('，').split(':').fold(0L) { sum, part -> sum*60 + part.toLong() } * 1000
    }

    private fun pausedFilm(layout: LayoutMode, checkPlayer: () -> Unit) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("remote") == "1")
        check(BuildConfig.DEBUG && android.os.Build.FINGERPRINT.contains("sdk"))
        wait { model.ready }
        val initial = ui.runOnIdle {
            val display = ui.activity.resources.configuration
            check(display.screenWidthDp >= 840 && display.screenHeightDp >= 520 &&
                display.screenWidthDp > display.screenHeightDp)
            check(model.catalog.entries.value.isEmpty() && !model.store.flag("link.enabled"))
            check(model.screen == Screen.Home && model.playback == null)
            model.layoutMode
        }
        try {
            ui.runOnIdle {
                model.layoutMode = layout
                settings.set(model.store, "engine" to "exo", "decoder" to "soft", "seek" to "5",
                    "backgroundMode" to "pause", "private" to true, "danmaku" to true, "player.inline" to true)
            }
            if (layout == LayoutMode.Tv) immersiveWindow()
            ui.runOnIdle {
                val id = UUID.randomUUID().toString().take(8)
                val film = Film("ephemeral:tv","remote-$id","遥控测试",lines = listOf(Line("原画",List(3) {
                    Episode("第${it+1}集","http://10.0.2.2:41791/normal/${id}remote$it/cinema.mp4")
                })))
                model.play(Playback(film))
            }
            wait {
                PlaybackService.instance.value?.run { player.isPlaying && player.currentPosition > 420 &&
                    player.duration > 90_000 && player.isCurrentMediaItemSeekable } == true
            }
            ui.runOnIdle { service.player.pause() }
            wait { !service.player.playWhenReady && service.player.videoSize.width > 0 && ui.activity.hasWindowFocus() }
            ui.waitForIdle()
            checkPlayer()
        } finally {
            ui.runOnIdle {
                model.endVideo()
                model.layoutMode = initial
            }
        }
    }

    @Test fun toolRowAndTimelineWithHeldKeys() = pausedFilm(LayoutMode.Tv) {
        val player = ui.runOnIdle { service.player }
        val before = ui.runOnIdle { player.currentPosition }
        focused(hasContentDescription("播放"))
        remotePress(KEYCODE_DPAD_LEFT)
        focusedTool("字幕")
        key(KEYCODE_DPAD_CENTER)
        selectedTab("字幕")
        ui.onNodeWithText("字幕与弹幕").assertIsDisplayed()
        key(KEYCODE_DPAD_DOWN)
        focused(hasText("显示字幕")).assertIsOn()
        key(KEYCODE_DPAD_CENTER)
        focused(hasText("显示字幕")).assertIsOff()
        key(KEYCODE_DPAD_CENTER)
        focused(hasText("显示字幕")).assertIsOn()
        key(KEYCODE_BACK)
        focusedTool("字幕")
        key(KEYCODE_DPAD_RIGHT)
        focusedTool("弹幕")
        key(KEYCODE_DPAD_CENTER)
        selectedTab("弹幕")
        key(KEYCODE_DPAD_DOWN)
        focused(hasText("显示弹幕")).assertIsOn()
        key(KEYCODE_DPAD_CENTER)
        wait { !model.store.flag("danmaku",true) }
        focused(hasText("显示弹幕")).assertIsOff()
        key(KEYCODE_DPAD_CENTER)
        wait { model.store.flag("danmaku",false) }
        focused(hasText("显示弹幕")).assertIsOn()
        key(KEYCODE_BACK)
        focusedTool("弹幕")
        key(KEYCODE_DPAD_UP)
        focused(hasContentDescription("播放"))
        key(KEYCODE_DPAD_UP)
        focused(hasContentDescription("播放进度"))
        remotePress(KEYCODE_DPAD_RIGHT,hold=true)
        val held = previewMs()
        assertTrue("Hold without system repeat did not advance",held > before+5_000)
        orphanRelease(KEYCODE_DPAD_CENTER)
        orphanRelease(KEYCODE_BACK)
        SystemClock.sleep(360)
        assertEquals(held,previewMs())
        assertTrue(abs(ui.runOnIdle { player.currentPosition }-before) < 300L)
        key(KEYCODE_DPAD_UP)
        assertEquals(held+1_000,previewMs())
        key(KEYCODE_DPAD_DOWN)
        assertEquals(held,previewMs())
        remotePress(KEYCODE_DPAD_RIGHT,hold=true,repeats=true,cancel=true)
        assertEquals(held,previewMs())
        remotePress(KEYCODE_DPAD_CENTER,cancel=true)
        assertEquals(held,previewMs())
        key(KEYCODE_BACK)
        focused(hasContentDescription("播放进度"))
        assertEquals(before/1_000*1_000,previewMs())
        remotePress(KEYCODE_DPAD_RIGHT,hold=true,repeats=true)
        val mark = previewMs()
        assertTrue(mark > before+5_000)
        remotePress(KEYCODE_DPAD_CENTER)
        wait { abs(player.currentPosition-mark) < 1_000L }
        remotePress(KEYCODE_DPAD_LEFT,hold=true,repeats=true)
        assertTrue(previewMs() < mark-5_000)
        key(KEYCODE_BACK)
        ui.runOnIdle {
            assertSame(player,service.player)
            assertFalse(player.playWhenReady)
            assertTrue(abs(player.currentPosition-mark) < 1_000L)
            assertEquals(0,service.current?.index)
        }
        report("Tool focus, subtitle and comment switches, hold, fine preview, cancellation, single explicit seek")
    }

    @Test fun tabletRemoteFullscreenAndReturn() = pausedFilm(LayoutMode.Tablet) {
        val player = ui.runOnIdle { service.player }
        val before = ui.runOnIdle { player.currentPosition }
        ui.onNodeWithTag("playback-pane").assertIsDisplayed()
        ui.onNodeWithTag("tv-player").assertDoesNotExist()
        remotePress(KEYCODE_DPAD_RIGHT)
        ui.onNodeWithTag("tv-player").assertIsDisplayed()
        focused(hasContentDescription("全屏")).assertIsDisplayed()
        key(KEYCODE_DPAD_CENTER)
        wait { model.splitPlayer == false }
        immersiveWindow()
        ui.onNodeWithTag("playback-pane").assertDoesNotExist()
        focused(hasContentDescription("播放"))
        key(KEYCODE_DPAD_LEFT)
        focusedTool("字幕")
        key(KEYCODE_DPAD_CENTER)
        selectedTab("字幕")
        key(KEYCODE_DPAD_RIGHT)
        focused(hasText("弹幕")).assertIsNotSelected()
        key(KEYCODE_DPAD_CENTER)
        selectedTab("弹幕")
        ui.onNodeWithText("显示弹幕").assertIsDisplayed()
        key(KEYCODE_BACK)
        focusedTool("字幕")
        ui.onNodeWithTag("playback-options").assertDoesNotExist()
        key(KEYCODE_BACK)
        wait { model.splitPlayer == true }
        focused(hasContentDescription("全屏"))
        ui.onNodeWithTag("playback-pane").assertIsDisplayed()
        key(KEYCODE_F11)
        wait { model.splitPlayer == false }
        key(KEYCODE_DPAD_RIGHT)
        focused(hasContentDescription("退出全屏"))
        key(KEYCODE_DPAD_CENTER)
        wait { model.splitPlayer == true }
        focused(hasContentDescription("全屏"))
        ui.runOnIdle {
            assertEquals(LayoutMode.Tablet,model.layoutMode)
            assertSame(player,service.player)
            assertFalse(player.playWhenReady)
            assertTrue(abs(player.currentPosition-before) < 300L)
        }
        key(KEYCODE_BACK)
        wait { model.screen == Screen.Home }
        ui.onNodeWithTag("inline-player").assertDoesNotExist()
        report("Tablet remote kept preference, fullscreen entry and both exits restored focus and paused clock")
    }

    @Test fun inlineMenuRestoresWithoutOpeningAnotherDrawer() = pausedFilm(LayoutMode.Tv) {
        val player = ui.runOnIdle { service.player }
        key(KEYCODE_DPAD_CENTER)
        wait { player.isPlaying }
        key(KEYCODE_BACK)
        wait { model.screen == Screen.Home && model.playingVisible }
        ui.onNodeWithTag("inline-player").assertIsDisplayed()
        orphanRelease(KEYCODE_MENU)
        ui.onNodeWithTag("inline-player").assertIsDisplayed()
        remotePress(KEYCODE_MENU,cancel=true)
        ui.onNodeWithTag("inline-player").assertIsDisplayed()
        remotePress(KEYCODE_MENU,hold=true,repeats=true)
        wait { model.screen == Screen.Player }
        ui.onNodeWithTag("inline-player").assertDoesNotExist()
        ui.onNodeWithText("播放菜单").assertDoesNotExist()
        focused(hasContentDescription("暂停"))
        ui.runOnIdle { assertSame(player,service.player); assertTrue(player.playWhenReady) }
        report("Cancelled MENU left miniature unchanged. Held MENU returned to playing video once")
    }

    @Test fun directionOkMenuAndBackCanSelectAnotherEpisode() = pausedFilm(LayoutMode.Tv) {
        focused(hasContentDescription("播放"))
        key(KEYCODE_DPAD_LEFT)
        focusedTool("字幕")
        orphanRelease(KEYCODE_MENU)
        focusedTool("字幕")
        remotePress(KEYCODE_MENU,cancel=true)
        focusedTool("字幕")
        key(KEYCODE_MENU)
        focused(hasTestTag("shortcut-Tracks"))
        key(KEYCODE_DPAD_DOWN)
        focused(hasTestTag("shortcut-Episodes"))
        key(KEYCODE_DPAD_CENTER)
        focused(hasAnyAncestor(hasTestTag("tv-episodes")) and isSelected())
        orphanRelease(KEYCODE_BACK)
        focused(hasAnyAncestor(hasTestTag("tv-episodes")) and isSelected())
        key(KEYCODE_BACK)
        focused(hasTestTag("shortcut-Episodes"))
        key(KEYCODE_BACK)
        focusedTool("字幕")
        key(KEYCODE_DPAD_UP)
        focused(hasContentDescription("播放"))
        key(KEYCODE_DPAD_DOWN)
        focused(hasAnyAncestor(hasTestTag("tv-episodes")) and isSelected())
        key(KEYCODE_DPAD_DOWN)
        focused(hasAnyAncestor(hasTestTag("tv-episodes")) and isNotSelected())
        key(KEYCODE_DPAD_CENTER)
        wait { service.current?.index == 1 && service.player.isPlaying && service.player.currentPosition > 450L &&
            service.player.videoSize.width > 0 }
        ui.onNodeWithTag("tv-episodes").assertDoesNotExist()
        report("D-pad OK BACK MENU restored nested menu and toolbar, then played episode 2")
    }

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
            settings.set(model.store, "engine" to "exo", "decoder" to "soft", "seek" to "5",
                "backgroundMode" to "pause", "private" to true)
        }
        immersiveWindow()
        focused(hasText("点播"))
        ui.onNodeWithTag("tv-navigation").assertIsDisplayed()
        for (screen in listOf(Screen.Live,Screen.Channel,Screen.Library,Screen.Mine)) {
            key(KEYCODE_DPAD_RIGHT)
            focused(hasText(screen.title) or hasContentDescription(screen.title))
        }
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
