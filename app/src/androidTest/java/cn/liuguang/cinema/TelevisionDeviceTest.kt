package cn.liuguang.cinema

import android.os.Build
import android.os.Bundle
import android.view.KeyEvent.*
import androidx.compose.ui.test.*
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import org.json.JSONObject
import cn.liuguang.cinema.player.PlaybackService
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** No forced layout, touch input or app shortcuts after importing the test repository. */
class TelevisionDeviceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    @get:Rule val settings = PlaybackTestSettings()
    private val model get() = ui.activity.model
    private val runner = InstrumentationRegistry.getInstrumentation()
    private fun report(s: String) = runner.sendStatus(0,Bundle().apply { putString("stream","\nQA $s\n") })
    private fun wait(test:()->Boolean) {
        ui.waitUntil(14000) { ui.runOnUiThread(test) }
        ui.waitForIdle()
    }
    private fun photo(name:String) {
        if (InstrumentationRegistry.getArguments().getString("screens")!="1") return
        ui.waitForIdle()
        ui.mainClock.advanceTimeBy(480)
        ui.waitForIdle()
        android.os.SystemClock.sleep(540)
        runner.waitForIdleSync()
        val folder = java.io.File(ui.activity.getExternalFilesDir(null),"remote").apply { mkdirs() }
        val image = checkNotNull(runner.uiAutomation.takeScreenshot())
        try {
            java.io.File(folder,"tv-$name.png").outputStream().use {
                check(image.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it))
            }
        } finally { image.recycle() }
    }
    private fun key(code:Int) { runner.sendKeyDownUpSync(code); ui.waitForIdle() }
    private fun holdOk() {
        val start = android.os.SystemClock.uptimeMillis()
        fun press(action: Int, count: Int) = runner.sendKeySync(android.view.KeyEvent(start,android.os.SystemClock.uptimeMillis(),action,
            KEYCODE_DPAD_CENTER,count,0,-1,0,if (count==1) FLAG_LONG_PRESS else 0,android.view.InputDevice.SOURCE_DPAD))
        press(ACTION_DOWN,0)
        try {
            android.os.SystemClock.sleep(android.view.ViewConfiguration.getLongPressTimeout().toLong()+130)
            press(ACTION_DOWN,1)
            press(ACTION_DOWN,2)
        } finally { press(ACTION_UP,0) }
        ui.waitForIdle()
    }
    private fun focus(value: String) = ui.onNode(isFocused()).assert(hasText(value,true) or hasContentDescription(value,true))
    private fun pickerFocus(value: String) = ui.onNode(isFocused() and hasAnyAncestor(hasTestTag("large-source"))).assert(hasText(value,true))
    private fun setup() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("systemTv")=="1")
        check(BuildConfig.DEBUG && ui.activity.packageName.endsWith(".debug") && Build.FINGERPRINT.contains("sdk"))
        check(ui.activity.packageManager.hasSystemFeature("android.software.leanback"))
        wait { model.ready }
        assertEquals(LayoutMode.Auto,model.layoutMode)
        assertTrue(model.catalog.entries.value.isEmpty() && !model.store.flag("link.enabled"))
        ui.onNodeWithTag("tv-navigation").assertIsDisplayed()
        ui.onNodeWithTag("vod-empty").assertIsDisplayed()
        ui.runOnIdle {
            settings.set(model.store, "decoder" to "soft", "private" to true)
            model.importSource("http://10.0.2.2:41792/box.json")
        }
        val start = android.os.SystemClock.elapsedRealtime()
        try {
            wait { model.selected!=null && model.page.current.films.size>=12 && !model.page.loading }
        } finally {
            ui.runOnUiThread {
                report("Catalog ${android.os.SystemClock.elapsedRealtime()-start}ms, busy=${model.busy}, sites=${model.catalog.entries.value.sumOf { it.sites.size }}, loading=${model.page.loading}, films=${model.page.current.films.size}, pageError=${model.page.problem.isNotEmpty()}")
            }
        }
        focus("点播")
        key(KEYCODE_DPAD_DOWN)
        focus("立即播放")
        key(KEYCODE_DPAD_DOWN)
    }
    private fun counts() = runBlocking(Dispatchers.IO) {
        JSONObject(Net.read("http://10.0.2.2:41792/counts").text())
    }
    @Test fun confirmInputAndSearch() {
        setup()
        key(KEYCODE_BACK)
        repeat(6) { key(KEYCODE_DPAD_RIGHT) }
        focus("搜索")
        key(KEYCODE_DPAD_CENTER)
        wait { model.screen==Screen.Search }
        try {
            focus("片名、演员或导演")
            ui.onNode(hasSetTextAction()).assertDoesNotExist()
            key(KEYCODE_DPAD_CENTER)
            ui.onNode(hasSetTextAction()).assertIsFocused().performTextInput("灯塔")
            wait { model.query=="灯塔" }
            photo("typing")
            key(KEYCODE_BACK)
            ui.waitUntil(5000) { ui.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isEmpty() }
            focus("片名、演员或导演")
            assertEquals("灯塔",model.query)
            val before=counts().getInt("search")
            key(KEYCODE_DPAD_CENTER)
            ui.onNode(hasSetTextAction()).assertIsFocused().performImeAction()
            wait { !model.search.loading && model.search.results.size==2 }
            focus("海的尽头是灯塔")
            val calls=counts().getInt("search")
            assertEquals(2,calls-before)
            key(KEYCODE_DPAD_LEFT)
            focus("全部站点")
            key(KEYCODE_DPAD_DOWN)
            focus("星海片库")
            key(KEYCODE_DPAD_RIGHT)
            focus("海的尽头是灯塔")
            key(KEYCODE_DPAD_LEFT)
            focus("全部站点")
            key(KEYCODE_DPAD_DOWN)
            focus("星海片库")
            key(KEYCODE_DPAD_CENTER)
            wait { !model.search.loading && model.search.results.size==1 }
            focus("海的尽头是灯塔")
            key(KEYCODE_DPAD_LEFT)
            key(KEYCODE_DPAD_UP)
            focus("全部站点")
            key(KEYCODE_DPAD_CENTER)
            wait { !model.search.loading && model.search.results.size==2 }
            focus("海的尽头是灯塔")
            assertEquals(calls,counts().getInt("search"))
            key(KEYCODE_BACK)
            wait { model.screen==Screen.Home }
            assertTrue(model.search.results.isEmpty() && model.search.keyword.isEmpty() && model.query.isEmpty())
            assertEquals(0,model.store.array("searches").length())
            report("OK -> input -> Back retained text -> submit -> first result -> scope / all. No duplicates. Private state cleared.")
        } catch(e:Throwable) { photo("typing-error"); throw e }
    }
    @Test fun searchUsingRemote() {
        setup()
        ui.runOnIdle {
            settings.set(model.store, "private" to false, "searches" to org.json.JSONArray().put("灯塔"))
        }
        key(KEYCODE_BACK)
        focus("点播")
        repeat(6) { key(KEYCODE_DPAD_RIGHT) }
        focus("搜索")
        key(KEYCODE_DPAD_CENTER)
        wait { model.screen==Screen.Search }
        try {
            ui.onNodeWithTag("search-scopes").assertIsDisplayed()
            photo("search")
            focus("片名、演员或导演")
            val before = counts().getInt("search")
            key(KEYCODE_DPAD_DOWN)
            focus("灯塔")
            key(KEYCODE_DPAD_CENTER)
            wait { !model.search.loading && model.search.results.size==2 }
            focus("海的尽头是灯塔")
            photo("results")
            val calls=counts().getInt("search")
            assertEquals(2,calls-before)
            key(KEYCODE_MENU)
            ui.onNodeWithTag("search-choices").assertIsDisplayed()
            key(KEYCODE_BACK)
            focus("海的尽头是灯塔")
            holdOk()
            ui.onNodeWithTag("search-choices").assertIsDisplayed()
            val second=model.catalog.find(model.search.results[1].site)!!
            key(KEYCODE_DPAD_DOWN)
            ui.onNode(isFocused() and hasAnyAncestor(hasTestTag("search-choices"))).assert(hasText(second.name,true))
            key(KEYCODE_DPAD_CENTER)
            wait { model.screen==Screen.Detail && model.detail?.loading==false }
            assertEquals(second.hash,model.detail?.film?.site)
            assertEquals(1,model.detail?.alternatives?.size)
            assertEquals(calls,counts().getInt("search"))
            key(KEYCODE_BACK)
            wait { model.screen==Screen.Search }
            focus("海的尽头是灯塔")
            key(KEYCODE_DPAD_LEFT)
            ui.onNode(isFocused()).assert(hasAnyAncestor(hasTestTag("search-scopes")))
            assertEquals(calls,counts().getInt("search"))
            key(KEYCODE_BACK)
            wait { model.screen==Screen.Home }
            report("Search from recent -> 2 sources. Menu and hold -> second source -> detail -> restored result -> scope. No new searches.")
        } catch (e:Throwable) {
            photo("search-error")
            throw e
        }
    }

    @Test fun channelTab() {
        setup()
        key(KEYCODE_BACK)
        focus("点播")
        val screen=ui.activity.resources.displayMetrics.widthPixels
        for(tab in Screen.primary) {
            val target=ui.onNodeWithTag("nav-${tab.name}").assertIsDisplayed().fetchSemanticsNode()
            assertTrue("Tab clipped $tab",target.boundsInRoot.left>=0 && target.boundsInRoot.right<=screen)
        }
        repeat(2) { key(KEYCODE_DPAD_RIGHT) }
        ui.onNodeWithTag("nav-Channel").assertIsFocused()
        assertEquals(Screen.Home,model.screen)
        key(KEYCODE_DPAD_CENTER)
        wait { model.screen==Screen.Channel }
        ui.onNodeWithTag("nav-Channel").assertIsSelected().assertIsFocused()
        ui.onNodeWithTag("channel-page").assertIsDisplayed()
        assertEquals(1,model.stack.size)
        key(KEYCODE_MENU)
        ui.onNodeWithText("添加放映室").assertIsDisplayed()
        key(KEYCODE_BACK)
        ui.onNodeWithTag("nav-Channel").assertIsFocused()
        key(KEYCODE_DPAD_DOWN)
        focus("管理频道")
        key(KEYCODE_MENU)
        ui.onNodeWithText("添加放映室").assertIsDisplayed()
        key(KEYCODE_BACK)
        focus("管理频道")
        key(KEYCODE_DPAD_RIGHT)
        focus("组件库")
        key(KEYCODE_DPAD_CENTER)
        wait { model.screen==Screen.Widgets }
        ui.onNodeWithText("我的频道").assertDoesNotExist()
        key(KEYCODE_BACK)
        wait { model.screen==Screen.Channel }
        ui.onNodeWithTag("nav-Channel").assertIsFocused()
        photo("channel")
        key(KEYCODE_DPAD_DOWN)
        key(KEYCODE_BACK)
        ui.onNodeWithTag("nav-Channel").assertIsFocused()
        key(KEYCODE_BACK)
        wait { model.screen==Screen.Home }
        report("Channel primary -> tools -> Menu -> Back -> widgets -> Back -> tab -> Home")
    }

    @Test fun focusRoutes() {
        setup()
        key(KEYCODE_DPAD_LEFT)
        focus("浏览片架")
        key(KEYCODE_DPAD_DOWN)
        focus(model.page.current.films.first().name)
        key(KEYCODE_DPAD_DOWN)
        wait { model.page.category=="1" && !model.page.loading }
        key(KEYCODE_DPAD_LEFT)
        focus("浏览片架")
        key(KEYCODE_DPAD_RIGHT)
        focus("筛选")
        key(KEYCODE_DPAD_CENTER)
        ui.onNodeWithText("年份").assertIsDisplayed()
        key(KEYCODE_BACK)
        focus("筛选")
        key(KEYCODE_DPAD_DOWN)
        focus(model.page.current.films.first().name)
        key(KEYCODE_DPAD_CENTER)
        wait { model.screen==Screen.Detail && model.detail?.loading==false }
        key(KEYCODE_DPAD_DOWN)
        focus("第1集")
        key(KEYCODE_DPAD_UP)
        focus("蓝光原画")
        key(KEYCODE_DPAD_RIGHT)
        focus("全部选集")
        key(KEYCODE_DPAD_CENTER)
        ui.onNode(hasText("全部选集") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        key(KEYCODE_BACK)
        focus("全部选集")
        key(KEYCODE_DPAD_LEFT)
        key(KEYCODE_DPAD_CENTER)
        ui.onNodeWithText("切换线路").assertIsDisplayed()
        key(KEYCODE_BACK)
        focus("蓝光原画")
        report("First poster -> shelf heading -> filter. Episode -> line -> all -> Back to trigger")
        key(KEYCODE_BACK)
        wait { model.screen==Screen.Home }
        key(KEYCODE_BACK)
        focus("点播")
        repeat(4) { key(KEYCODE_DPAD_RIGHT) }
        key(KEYCODE_DPAD_CENTER)
        wait { model.screen==Screen.Mine }
        key(KEYCODE_DPAD_DOWN)
        focus("播放设置")
        key(KEYCODE_DPAD_RIGHT)
        focus("外观")
        key(KEYCODE_DPAD_CENTER)
        wait { model.screen==Screen.Settings }
        key(KEYCODE_BACK)
        wait { model.screen==Screen.Mine }
        focus("外观")
        photo("room")
        key(KEYCODE_BACK)
        focus("我的")
        report("Settings -> Back to appearance -> Back to tab")
    }

    @Test fun remoteHelpAndLicenses() {
        setup()
        key(KEYCODE_BACK)
        repeat(4) { key(KEYCODE_DPAD_RIGHT) }
        key(KEYCODE_DPAD_CENTER)
        wait { model.screen==Screen.Mine }
        key(KEYCODE_DPAD_DOWN)
        focus("播放设置")
        fun reached(label: String) =
            ui.onAllNodes(isFocused() and hasText(label,true)).fetchSemanticsNodes().isNotEmpty()
        fun downTo(label:String, limit:Int) {
            for (i in 0 until limit) {
                if (reached(label)) return
                key(KEYCODE_DPAD_DOWN)
            }
            focus(label)
        }
        downTo("数据管理",7)
        key(KEYCODE_DPAD_RIGHT)
        focus("关于流光影院")
        key(KEYCODE_DPAD_CENTER)
        wait { model.screen==Screen.About }
        focus("检查更新")
        photo("about")
        key(KEYCODE_DPAD_RIGHT)
        focus("扫码查看发布页")
        key(KEYCODE_DPAD_CENTER)
        ui.onNodeWithText("在手机上查看发行版").assertIsDisplayed()
        ui.onNodeWithContentDescription("流光影院安卓版官方发布页二维码").assertIsDisplayed()
        photo("update")
        key(KEYCODE_BACK)
        focus("扫码查看发布页")
        downTo("第三方许可原文",9)
        key(KEYCODE_DPAD_CENTER)
        val legal = ui.onNodeWithTag("legal-text")
        try {
            ui.waitUntil(6000) { ui.onAllNodes(hasTestTag("legal-text")).fetchSemanticsNodes().isNotEmpty() }
            photo("reader")
            legal.assertIsDisplayed().assertIsFocused()
        } catch (e: Throwable) {
            photo("reader-error")
            report("Focus while opening licence " + ui.onAllNodes(isFocused(),useUnmergedTree=true).fetchSemanticsNodes()
                .joinToString { node -> "${node.id} ${node.boundsInRoot} ${node.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text)}" })
            throw e
        }
        fun scrollPosition() = legal.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.VerticalScrollAxisRange].value()
        assertEquals(0f,scrollPosition(),.001f)
        key(KEYCODE_DPAD_DOWN)
        ui.waitUntil(3000) { scrollPosition()>0f }
        val advanced = scrollPosition()
        key(KEYCODE_DPAD_UP)
        ui.waitUntil(3000) { scrollPosition()<advanced }
        photo("legal")
        key(KEYCODE_BACK)
        focus("第三方许可原文")
        key(KEYCODE_BACK)
        wait { model.screen==Screen.Mine }
        focus("关于流光影院")
        report("Remote-only About: release QR and offline licence scroll, Back restores both origins")
    }

    @Test fun rightEdgeAndBack() {
        setup()
        val firstPage = model.page.current.films
        val screen = ui.activity.resources.displayMetrics.widthPixels
        fun withinScreen(label: String) {
            val node = ui.onNode(isFocused()).fetchSemanticsNode()
            val bounds = node.boundsInRoot
            val width = node.size.width.toFloat()
            assertTrue("$label bounds=$bounds actual=$width screen=$screen",
                bounds.width>=width*.97f && bounds.left>=screen*.025f && bounds.right<=screen*.975f)
        }
        repeat(9) { i ->
            key(KEYCODE_DPAD_RIGHT)
            focus(firstPage[i+1].name)
            withinScreen("card ${i+2}")
        }
        photo("shelf")
        key(KEYCODE_DPAD_CENTER)
        wait { model.detail?.loading==false && model.screen==Screen.Detail }
        ui.onNodeWithTag("detail-play").assertIsFocused()
        key(KEYCODE_DPAD_DOWN)
        repeat(12) { i ->
            key(KEYCODE_DPAD_RIGHT)
            focus("第${i+2}集")
            withinScreen("episode ${i+2}")
        }
        photo("long-detail")
        key(KEYCODE_BACK)
        wait { model.screen==Screen.Home }
        focus(firstPage[9].name)
        withinScreen("Restored")
        report("Width=$screen. Scrolled to card 10, episode 13 of 1000, returned uncut")
    }
    @Test fun repositoryControl() {
        setup()
        key(KEYCODE_BACK)
        focus("点播")
        key(KEYCODE_MENU)
        ui.onNodeWithText("浏览片架").assertIsDisplayed()
        key(KEYCODE_BACK)
        focus("点播")
        repeat(5) { key(KEYCODE_DPAD_RIGHT) }
        focus("切换仓库或站点")
        photo("source")
        val before = counts()
        val original = model.selected
        holdOk()
        wait { !model.busy && !model.page.loading }
        ui.onNodeWithTag("large-source").assertDoesNotExist()
        assertEquals(1,counts().getInt("repository")-before.getInt("repository"))
        focus("切换仓库或站点")
        assertSame(original,model.selected)
        report("Held source once with repeats -> exactly one repository request, retained site")
        val pages = counts().getInt("browse")
        key(KEYCODE_DPAD_DOWN)
        ui.onNodeWithTag("large-source").assertIsDisplayed()
        pickerFocus("星海片库")
        key(KEYCODE_DPAD_LEFT)
        pickerFocus(model.catalog.entries.value.first().name)
        key(KEYCODE_DPAD_RIGHT)
        pickerFocus("星海片库")
        key(KEYCODE_DPAD_DOWN)
        pickerFocus("银幕精选")
        photo("repositories")
        assertSame(original,model.selected)
        assertEquals(pages,counts().getInt("browse"))
        key(KEYCODE_BACK)
        focus("切换仓库或站点")
        key(KEYCODE_DPAD_CENTER)
        pickerFocus("星海片库")
        key(KEYCODE_DPAD_DOWN)
        key(KEYCODE_DPAD_CENTER)
        wait { !model.picker && model.selected?.name=="银幕精选" && !model.page.loading && model.page.current.films.size>=12 }
        focus("切换仓库或站点")
        assertTrue(counts().getInt("browse")>pages)
        report("Two-pane navigation no request, Back restored selector, OK opened second site")
    }

    @Test fun browseAndReturn() {
        setup()
        try {
            val initial = model.page.current
            focus(initial.films.first().name)
            key(KEYCODE_DPAD_RIGHT)
            focus(initial.films[1].name)
            assertNull(model.detail)
            assertNull(PlaybackService.instance.value?.current)
            ui.onNode(hasText(initial.films[1].name) and hasAnyAncestor(hasTestTag("vod-featured"))).assertIsDisplayed()
            report("Remote focus -> backdrop, no detail/play")
            key(KEYCODE_DPAD_DOWN)
            wait { model.page.category=="1" && !model.page.loading }
            focus(model.page.current.films.first().name)
            key(KEYCODE_DPAD_UP)
            wait { model.page.category=="" && !model.page.loading }
            assertSame(initial,model.page.current)
            focus(initial.films[1].name)
            key(KEYCODE_DPAD_CENTER)
            wait { model.screen==Screen.Detail && model.detail?.loading==false }
            val film = checkNotNull(model.detail).film
            assertEquals(initial.films[1].identity,film.identity)
            ui.onNodeWithTag("tv-detail").assertIsDisplayed()
            ui.onNodeWithTag("detail-play").assertIsFocused()
            key(KEYCODE_BACK)
            wait { model.screen==Screen.Home }
            focus(film.name)
            report("Down/Up restored shelf by identity, Back restored film 2")
            key(KEYCODE_DPAD_CENTER)
            wait { model.detail?.film?.identity==film.identity && model.detail?.loading==false }
            key(KEYCODE_DPAD_DOWN)
            focus("第1集")
            key(KEYCODE_DPAD_RIGHT)
            focus("第2集")
            key(KEYCODE_DPAD_CENTER)
            wait { PlaybackService.instance.value?.run { player.isPlaying && current?.index==1 }==true }
            ui.onNodeWithTag("tv-player").assertIsDisplayed()
            key(KEYCODE_DPAD_CENTER)
            wait { PlaybackService.instance.value?.player?.playWhenReady==false }
            photo("player")
            key(KEYCODE_DPAD_UP)
            focus("播放进度")
            key(KEYCODE_DPAD_DOWN)
            focus("播放")
            key(KEYCODE_DPAD_DOWN)
            ui.onNodeWithText("选集与线路").assertIsDisplayed()
            focus("第2集")
            photo("episodes")
            key(KEYCODE_DPAD_RIGHT)
            assertEquals(1,PlaybackService.instance.value?.current?.index)
            ui.onNode(isFocused()).assert(!hasText("第2集"))
            key(KEYCODE_BACK)
            ui.onNodeWithText("选集与线路").assertDoesNotExist()
            focus("播放")
            report("Down shortcut -> active episode, page right, Back. Position unchanged")
            key(KEYCODE_MENU)
            ui.onNodeWithText("播放菜单").assertIsDisplayed()
            focus("清晰度")
            photo("menu")
            key(KEYCODE_DPAD_RIGHT)
            focus("倍速")
            key(KEYCODE_DPAD_CENTER)
            ui.onNodeWithText("3.0×").assertIsDisplayed()
            focus("原速")
            key(KEYCODE_BACK)
            focus("倍速")
            key(KEYCODE_BACK)
            focus("播放")
            report("Menu > Speed > Back to speed shortcut > Back to play")
            key(KEYCODE_MENU)
            focus("清晰度")
            repeat(3) { key(KEYCODE_DPAD_DOWN) }
            focus("EXO")
            key(KEYCODE_DPAD_DOWN)
            focus("硬解")
            key(KEYCODE_DPAD_DOWN)
            focus("Surface")
            key(KEYCODE_DPAD_RIGHT)
            focus("Texture")
            val original=PlaybackService.instance.value!!.player
            key(KEYCODE_DPAD_CENTER)
            wait { PlaybackService.instance.value?.options?.surface==false }
            assertSame(original,PlaybackService.instance.value!!.player)
            key(KEYCODE_DPAD_LEFT)
            key(KEYCODE_DPAD_CENTER)
            wait { PlaybackService.instance.value?.options?.surface==true }
            assertSame(original,PlaybackService.instance.value!!.player)
            key(KEYCODE_BACK)
            focus("播放")
            report("Menu > decoder > Surface -> Texture -> Surface without reopening EXO")
            holdOk()
            ui.onNodeWithText("播放菜单").assertIsDisplayed()
            focus("清晰度")
            key(KEYCODE_MENU)
            focus("播放")
            assertFalse(ui.runOnIdle { PlaybackService.instance.value!!.player.playWhenReady })
            key(KEYCODE_DPAD_RIGHT)
            key(KEYCODE_DPAD_DOWN)
            focus("选集")
            key(KEYCODE_DPAD_RIGHT)
            focus("倍速")
            key(KEYCODE_DPAD_CENTER)
            focus("原速")
            key(KEYCODE_BACK)
            focus("倍速")
            report("Hold OK did not toggle, toolbar restored to speed")
            key(KEYCODE_3)
            key(KEYCODE_6)
            ui.onNodeWithTag("tv-digits").assertIsDisplayed()
            photo("digits")
            key(KEYCODE_BACK)
            assertEquals(1,PlaybackService.instance.value?.current?.index)
            key(KEYCODE_3)
            key(KEYCODE_5)
            key(KEYCODE_DPAD_LEFT)
            key(KEYCODE_6)
            key(KEYCODE_DPAD_CENTER)
            wait { PlaybackService.instance.value?.run { player.isPlaying && current?.index==35 }==true }
            key(KEYCODE_DPAD_DOWN)
            focus("第36集")
            key(KEYCODE_BACK)
            report("Digits 36 cancel, 35 left 6 OK decoded, Down -> episode 36")
        } finally {
            ui.runOnIdle { PlaybackService.instance.value?.end() }
        }
    }
}
