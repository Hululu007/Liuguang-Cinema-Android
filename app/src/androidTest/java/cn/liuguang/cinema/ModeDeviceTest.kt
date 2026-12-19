package cn.liuguang.cinema

import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.PlaybackService
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Explicit opt-in. Only disposable AVDs with no user repositories are supported. */
class ModeDeviceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val model get() = ui.activity.model
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val config get() = ui.activity.resources.configuration
    private val raw = "http://10.0.2.2:41792/box.json"
    private fun report(s: String) = runner.sendStatus(0,Bundle().apply { putString("stream","\nQA $s\n") })
    private fun await(block: () -> Boolean) {
        ui.waitUntil(15000) { ui.runOnUiThread(block) }
        ui.waitForIdle()
    }
    private fun setup(large: Boolean=false) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("modeTest") == "1")
        check(BuildConfig.DEBUG && ui.activity.packageName.endsWith(".debug") && Build.FINGERPRINT.contains("sdk"))
        await { model.ready }
        if(large) check(config.screenWidthDp>=940 && config.screenHeightDp>=500)
        check(model.catalog.entries.value.all { it.origin==raw } && !model.store.flag("link.enabled"))
        ui.runOnIdle {
            model.catalog.entries.value.forEach { model.remove(it) }
            model.go(Screen.Home)
            model.layoutMode = LayoutMode.Auto
            model.store.put("layoutMode",LayoutMode.Auto.name)
        }
        await { model.catalog.entries.value.isEmpty() && !model.page.loading }
    }
    private fun loadFilms() {
        ui.runOnIdle { model.importSource(raw) }
        await { model.selected?.key=="local-0" && !model.page.loading && model.page.current.films.size>=12 }
    }
    private fun set(kind: LayoutMode) {
        ui.runOnIdle { model.go(Screen.Settings) }
        ui.onNodeWithTag("topic-Settings-display").performClick()
        if (kind!=LayoutMode.Auto) {
            ui.onNodeWithTag("settings-list").performScrollToNode(hasTestTag("layout-picker"))
            ui.onNodeWithTag("layout-${kind.name}").performScrollTo().assertIsDisplayed().performClick()
            report("layout-$kind after tap=${ui.runOnIdle { model.layoutMode }}")
        } else ui.onNodeWithText("自动切换").performScrollTo().performClick()
        await { model.layoutMode==kind && model.store.string("layoutMode")==kind.name }
        if (kind!=LayoutMode.Auto) ui.onNodeWithTag("layout-${kind.name}").assertIsSelected()
        ui.runOnIdle { model.back() }
        await { model.screen==Screen.Home }
    }
    private fun tag(mode: LayoutMode) = when(mode) {
        LayoutMode.Tv -> "tv-home"
        LayoutMode.Tablet -> "tablet-home"
        LayoutMode.Small -> "compact-home"
        LayoutMode.Phone -> if(config.screenWidthDp>=545 && config.screenHeightDp<465) "compact-home" else "phone-home"
        else -> error("Auto needs resolving")
    }
    @Test fun switchModeWithoutLosingSource() {
        setup()
        ui.onNodeWithTag("vod-empty").assertIsDisplayed()
        val expected = InstrumentationRegistry.getArguments().getString("expected")?.let(LayoutMode::read)
        if (expected!=null) ui.onNodeWithTag(tag(expected)).assertIsDisplayed()
        loadFilms()
        val item = model.selected!!.hash
        val captured = model.page
        var retained = captured.current.films
        fun assertRetained() {
            // A wider viewport can legitimately request the next page. The current page,
            // filters and already loaded items must survive with their original identities.
            val next = model.page
            assertEquals(captured.category,next.category)
            assertEquals(captured.filters,next.filters)
            assertSame(captured.home,next.home)
            assertTrue("Results disappeared",next.current.films.size>=retained.size)
            retained.forEachIndexed { i, film -> assertSame("Film $i",film,next.current.films[i]) }
            retained = next.current.films
        }
        for(mode in listOf(LayoutMode.Small,LayoutMode.Phone,LayoutMode.Tablet,LayoutMode.Tv)) {
            set(mode)
            ui.onNodeWithTag(tag(mode)).assertIsDisplayed()
            if(mode==LayoutMode.Tablet && config.screenWidthDp >= 550 && config.screenHeightDp >= 360) {
                val dock=ui.onNodeWithTag("tablet-dock").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                val root=ui.onRoot().fetchSemanticsNode().boundsInRoot
                assertEquals("Centered between both hands",root.center.x,dock.center.x,2f)
                assertTrue(dock.top>root.center.y)
                report("Tablet dock $dock center=${dock.center.x}")
            }
            ui.onNodeWithTag("vod-empty").assertDoesNotExist()
            ui.onNode(hasContentDescription("搜索") or hasText("搜索")).assertIsDisplayed().assertHasClickAction()
            assertEquals(item,model.selected?.hash)
            assertRetained()
            val tab=ui.onNodeWithTag("nav-Channel").assertIsDisplayed().assertHasClickAction()
            tab.performClick()
            await { model.screen==Screen.Channel }
            tab.assertIsSelected()
            ui.onNodeWithTag("channel-page").assertIsDisplayed()
            assertEquals(listOf(Screen.Channel),model.stack.toList())
            ui.onNode(hasText("组件库") or hasContentDescription("组件库")).performClick()
            await { model.screen==Screen.Widgets }
            ui.onNodeWithText("我的频道").assertDoesNotExist()
            ui.runOnIdle { model.back() }
            await { model.screen==Screen.Channel }
            tab.assertIsSelected()
            ui.onNodeWithTag("nav-Home").assertIsDisplayed().performClick()
            await { model.screen==Screen.Home }
            assertRetained()
            report("${config.screenWidthDp}x${config.screenHeightDp} mode=$mode retained source")
        }
        set(LayoutMode.Auto)
        if(expected!=null) ui.onNodeWithTag(tag(expected)).assertIsDisplayed()
        assertRetained()
        report("Auto restored")
    }
    @Test fun tabletFiltersAndGuide() {
        setup(true)
        set(LayoutMode.Tablet)
        loadFilms()
        ui.onNodeWithTag("tablet-shelf").assertIsDisplayed()
        ui.onNodeWithText("电影").performClick()
        await { model.page.category=="1" && !model.page.loading }
        ui.onNodeWithTag("tablet-filters").assertIsDisplayed()
        ui.onNodeWithText("2026").performScrollTo().performClick()
        ui.onNodeWithText("英国").performScrollTo().performClick()
        assertTrue(model.page.filters.isEmpty())
        ui.onNodeWithText("查看结果").assertIsEnabled().performClick()
        await { !model.page.loading && model.page.filters.size==2 && model.page.current.films.isNotEmpty() }
        assertTrue(model.page.current.films.all { it.year=="2026" && it.area=="英国" })
        ui.runOnIdle { model.open(model.page.current.films.first()) }
        await { model.detail?.loading==false }
        ui.onNodeWithTag("detail-play").assertIsDisplayed()
        ui.onNodeWithText("倒序").assertIsDisplayed().performClick()
        ui.onNodeWithText("正序").assertIsDisplayed()
        ui.onNodeWithContentDescription("查找集数").performClick()
        ui.onNode(hasSetTextAction()).performTextInput("21")
        ui.onNodeWithContentDescription("第21集").assertExists()
        ui.onNodeWithContentDescription("收起查集").performClick()
        ui.onNodeWithText("下载").performScrollTo().assertIsDisplayed().performClick()
        ui.onNodeWithText("离线下载").assertIsDisplayed()
        ui.onNodeWithContentDescription("关闭").performClick()
        ui.runOnIdle { model.back() }
        ui.onNodeWithTag("tablet-filters").assertIsDisplayed()
        ui.runOnIdle { model.go(Screen.Live) }
        ui.waitUntil(17000) { ui.onAllNodesWithTag("current-programme").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("station-2").performClick()
        ui.onNodeWithTag("live-guide").assertIsDisplayed()
        ui.onNodeWithTag("current-programme").assertIsDisplayed()
        assertTrue(ui.onAllNodesWithTag("upcoming-programme").fetchSemanticsNodes().isNotEmpty())
        ui.onNodeWithContentDescription("切换线路").performClick()
        ui.onNodeWithText("线路 2").assertIsDisplayed()
        runner.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        assertNull(PlaybackService.instance.value?.current)
        report("Tablet filter draft, episode 21, batch download, live guide and 2 routes")
    }

    @Test fun tabletDragPreservesPlayer() {
        setup(true)
        set(LayoutMode.Tablet)
        loadFilms()
        ui.runOnIdle {
            model.store.put("decoder","soft")
            model.store.put("tablet.side",.34f)
            model.store.put("tablet.sideFirst",false)
            model.open(model.page.current.films.first(),playNow=true)
        }
        try {
            await { PlaybackService.instance.value?.player?.isPlaying==true }
            val core = ui.runOnIdle { checkNotNull(PlaybackService.instance.value).player.apply { pause() } }
            fun edge() = ui.onNodeWithTag("video-pane",true).fetchSemanticsNode().boundsInRoot.right
            val start=edge()
            val grip=ui.onNodeWithTag("tablet-divider")
            grip.assertIsDisplayed().performTouchInput { swipe(center,center.copy(x=center.x-180f),durationMillis=360L) }
            ui.waitForIdle()
            val enlarged=edge()
            assertTrue("grip $start to $enlarged",enlarged < start - 22f)
            assertTrue(model.store.string("tablet.side").toFloat()>.34f)
            grip.performClick()
            ui.waitForIdle()
            assertEquals(start,edge(),2f)
            assertEquals(.34f,model.store.string("tablet.side").toFloat(),.001f)
            ui.runOnIdle {
                assertSame(core,PlaybackService.instance.value?.player)
                assertFalse(core.playWhenReady)
            }
            fun region(tag:String)=ui.onNodeWithTag(tag,true).fetchSemanticsNode().boundsInRoot
            ui.onNodeWithContentDescription("分栏换边").performClick()
            await { model.store.flag("tablet.sideFirst") }
            assertTrue(region("playback-pane").right <= region("video-pane").left+2f)
            assertEquals(start,region("video-pane").width,2f)
            grip.performTouchInput { swipe(center,center.copy(x=center.x+180f),durationMillis=360L) }
            ui.waitForIdle()
            assertTrue(region("video-pane").width < start-22f)
            grip.performClick()
            ui.onNodeWithContentDescription("分栏换边").performClick()
            await { !model.store.flag("tablet.sideFirst") }
            assertEquals(start,edge(),2f)
            assertTrue(region("video-pane").right <= region("playback-pane").left+2f)
            ui.runOnIdle {
                assertSame(core,PlaybackService.instance.value?.player)
                assertFalse(core.playWhenReady)
            }
            report("Swapped twice and dragged on both sides, $start -> $enlarged -> $start, same paused session")
        } finally {
            ui.runOnIdle { PlaybackService.instance.value?.end() }
        }
    }

    @Test fun televisionStationFocusDoesNotPlay() {
        setup(true)
        set(LayoutMode.Tv)
        loadFilms()
        ui.runOnIdle { model.go(Screen.Live) }
        ui.waitUntil(15000) { ui.onAllNodesWithTag("current-programme").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("station-1").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.RequestFocus)
        ui.waitForIdle()
        ui.onNodeWithTag("station-1").assertIsFocused()
        runner.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
        ui.waitForIdle()
        ui.onNodeWithTag("station-2").assertIsFocused().assertIsSelected()
        ui.onNode(hasText("环球旅行") and hasAnyAncestor(hasTestTag("live-guide"))).assertIsDisplayed()
        ui.onNodeWithTag("current-programme").assertIsDisplayed()
        assertNull(PlaybackService.instance.value?.current)
        runner.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
        try {
            await { model.screen==Screen.Player && PlaybackService.instance.value?.current?.stationIndex==1 &&
                PlaybackService.instance.value?.player?.isPlaying==true }
            report("TV focus preview 1->2 silent, OK played channel 2")
        } finally {
            ui.runOnIdle { PlaybackService.instance.value?.end() }
        }
    }
}
