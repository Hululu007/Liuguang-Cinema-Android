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

/** systemTv verifies automatic Leanback detection. tvMode selects the same layout in
 * Settings on a wide AOSP test profile. Remote keys only after fixture preparation. */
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
    private fun imeVisible() = ui.runOnUiThread {
        androidx.core.view.ViewCompat.getRootWindowInsets(ui.activity.window.decorView)
            ?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) == true
    }
    private fun awaitImeOrHardware(): Boolean {
        // Input focus precedes the system IME. A hardware keyboard may
        // deliberately leave the system IME off for the whole edit.
        val start = android.os.SystemClock.elapsedRealtime()
        ui.waitUntil(3600) { imeVisible() || android.os.SystemClock.elapsedRealtime()-start >= 1800 }
        return imeVisible()
    }
    // InputDispatcher may ignore unmatched releases. Reach the app entry
    // directly to exercise the event left over after changing a window.
    private fun orphanRelease(code:Int) {
        ui.runOnIdle {
            val stamp = android.os.SystemClock.uptimeMillis()
            ui.activity.dispatchKeyEvent(android.view.KeyEvent(stamp-250,stamp,ACTION_UP,code,0,
                0,-1,0,0,android.view.InputDevice.SOURCE_DPAD))
        }
        ui.waitForIdle()
    }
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
        val args = InstrumentationRegistry.getArguments()
        val systemTv = args.getString("systemTv")=="1"
        assumeTrue(systemTv || args.getString("tvMode")=="1")
        check(BuildConfig.DEBUG && ui.activity.packageName.endsWith(".debug") && Build.FINGERPRINT.contains("sdk"))
        if (systemTv) check(ui.activity.packageManager.hasSystemFeature("android.software.leanback"))
        wait { model.ready }
        assertEquals(LayoutMode.Auto,model.layoutMode)
        assertTrue(model.catalog.entries.value.isEmpty() && !model.store.flag("link.enabled"))
        if (!systemTv) {
            check(ui.activity.packageName=="cn.liuguang.cinema.qa.debug")
            check(ui.activity.resources.configuration.screenWidthDp>=840)
            ui.runOnIdle { model.go(Screen.Settings) }
            ui.onNodeWithTag("topic-Settings-display").performClick()
            ui.onNodeWithTag("settings-list").performScrollToNode(hasTestTag("layout-picker"))
            ui.onNodeWithTag("layout-Tv").performScrollTo().assertIsDisplayed().performClick()
            wait { model.layoutMode==LayoutMode.Tv && model.store.string("layoutMode")==LayoutMode.Tv.name }
            ui.runOnIdle { model.back() }
            wait { model.screen==Screen.Home }
            report("Application TV layout on wide AOSP device")
        }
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
        if (!systemTv) dismissGuestTutorial(ui.activity,::wait,::report)
        focus("点播")
        ui.onNodeWithText("立即播放").assertIsDisplayed()
        key(KEYCODE_DPAD_DOWN)
        try { focus("立即播放") } catch (e: Throwable) { photo("home-down"); throw e }
        key(KEYCODE_DPAD_DOWN)
    }
    private fun counts() = runBlocking(Dispatchers.IO) {
        JSONObject(Net.read("http://10.0.2.2:41792/counts").text())
    }
    private fun enterSearch() {
        key(KEYCODE_BACK)
        focus("点播")
        repeat(6) { key(KEYCODE_DPAD_RIGHT) }
        focus("扫码推送")
        key(KEYCODE_DPAD_RIGHT)
        focus("搜索")
        key(KEYCODE_DPAD_CENTER)
        wait { model.screen==Screen.Search }
    }
    @Test fun confirmInputAndSearch() {
        setup()
        enterSearch()
        try {
            fun dismissEditor(phase: String,settle: Boolean) {
                val ime = if (settle) awaitImeOrHardware() else imeVisible()
                key(KEYCODE_BACK)
                try {
                    ui.waitUntil(5000) {
                        !imeVisible() && ui.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isEmpty() &&
                            ui.onAllNodes(hasTestTag("tv-search-input") and isFocused()).fetchSemanticsNodes().size == 1
                    }
                    assertEquals(Screen.Search,model.screen)
                    ui.onNodeWithTag("tv-nine").assertIsDisplayed()
                    focus("片名、演员或导演")
                    assertEquals("灯塔",model.query)
                } catch (e: Throwable) {
                    val fields = ui.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size
                    report("Search Back phase=$phase ime=$ime/${imeVisible()} editors=$fields screen=${model.screen}")
                    throw e
                }
            }
            focus("片名、演员或导演")
            ui.onNode(hasSetTextAction()).assertDoesNotExist()
            val before=counts().getInt("search")
            key(KEYCODE_DPAD_CENTER)
            ui.onNode(hasSetTextAction()).assertIsFocused().performTextInput("灯塔")
            wait { model.query=="灯塔" }
            dismissEditor("immediate",settle=false)
            key(KEYCODE_DPAD_CENTER)
            ui.onNode(hasSetTextAction()).assertIsFocused().assertTextContains("灯塔")
            photo("typing")
            dismissEditor("settled",settle=true)
            assertEquals(before,counts().getInt("search"))
            key(KEYCODE_DPAD_CENTER)
            ui.onNode(hasSetTextAction()).assertIsFocused().performImeAction()
            wait { !model.search.loading && model.search.results.size==2 }
            focus("海的尽头是灯塔")
            val calls=counts().getInt("search")
            assertEquals(2,calls-before)
            key(KEYCODE_DPAD_LEFT)
            focus("全部站点")
            key(KEYCODE_DPAD_RIGHT)
            focus("星海片库")
            key(KEYCODE_DPAD_DOWN)
            focus("海的尽头是灯塔")
            key(KEYCODE_DPAD_LEFT)
            focus("全部站点")
            key(KEYCODE_DPAD_RIGHT)
            focus("星海片库")
            key(KEYCODE_DPAD_CENTER)
            val selected = model.catalog.sites().first { it.name == "星海片库" }
            report("Scope change active=${model.searchScope==selected.hash} total=${model.search.total} rows=${model.search.results.size} loading=${model.search.loading}")
            wait { !model.search.loading && model.search.results.size==1 }
            assertEquals(selected.hash,model.search.results.single().site)
            focus("海的尽头是灯塔")
            key(KEYCODE_DPAD_LEFT)
            focus("星海片库")
            key(KEYCODE_DPAD_LEFT)
            focus("全部站点")
            key(KEYCODE_DPAD_CENTER)
            wait { !model.search.loading && model.search.results.size==2 }
            focus("海的尽头是灯塔")
            key(KEYCODE_DPAD_LEFT)
            focus("全部站点")
            key(KEYCODE_DPAD_LEFT)
            ui.onNodeWithTag("tv-search-input").assertIsFocused()
            key(KEYCODE_DPAD_CENTER)
            ui.onNode(hasSetTextAction()).assertIsFocused()
            dismissEditor("unchanged-result",settle=true)
            assertEquals(calls,counts().getInt("search"))
            key(KEYCODE_BACK)
            wait { model.screen==Screen.Home }
            assertTrue(model.search.results.isEmpty() && model.search.keyword.isEmpty() && model.query.isEmpty())
            assertEquals(0,model.store.array("searches").length())
            report("OK -> input -> Back retained text -> submit -> first result -> scope / all. No duplicates. Private state cleared.")
        } catch(e:Throwable) { photo("typing-error"); throw e }
    }
    private fun assertReadable(tag: String) {
        val lines = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        ui.onNodeWithTag(tag,useUnmergedTree = true).assertIsDisplayed()
            .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(lines) }
        val text = lines.single()
        assertEquals(1,text.lineCount)
        assertFalse(text.isLineEllipsized(0))
        // Wrapped text may retain the paragraph's full constraint width.
        // Measure the painted line including its final visible character.
        assertFalse(text.didOverflowHeight)
        assertEquals(text.layoutInput.text.length,text.getLineEnd(0,visibleEnd = true))
        assertTrue(text.getLineLeft(0) >= -1f)
        assertTrue(text.getLineRight(0) <= text.size.width + 1f)
    }

    @Test fun searchWithNineKeys() {
        setup()
        enterSearch()
        try {
            focus("片名、演员或导演")
            ui.onNodeWithTag("tv-nine").assertIsDisplayed()
            ui.onNode(hasSetTextAction()).assertDoesNotExist()
            val before = counts().getInt("search")
            assertReadable("tv-spelling-hint")
            assertReadable("tv-key-help")
            photo("keypad")
            val list = ui.onNodeWithTag("search-list").getUnclippedBoundsInRoot()
            // The first two rows should fit when a standard wide TV has space.
            if ((list.right-list.left).value in 400f..560f && (list.bottom-list.top).value>=360f) {
                val title = ui.onNodeWithText("城市之光",useUnmergedTree=true).getUnclippedBoundsInRoot()
                report("Current shelf second row ends at ${title.bottom} (viewport ${list.bottom})")
                assertTrue("Partially clipped second row",title.bottom<=list.bottom)
            }
            key(KEYCODE_DPAD_DOWN)
            ui.onNodeWithTag("tv-key-2").assertIsFocused()
            key(KEYCODE_DPAD_RIGHT)
            key(KEYCODE_DPAD_CENTER)
            ui.onNodeWithTag("tv-letter-D").assertIsFocused()
            photo("letters")
            key(KEYCODE_DPAD_LEFT)
            focus("E")
            key(KEYCODE_BACK)
            ui.onNodeWithTag("tv-key-3").assertIsFocused()
            assertEquals("",model.query)
            key(KEYCODE_DPAD_CENTER)
            key(KEYCODE_DPAD_CENTER)
            assertEquals("D",model.query)
            ui.onNodeWithTag("tv-key-3").assertIsFocused()
            key(KEYCODE_8)
            ui.onNodeWithTag("tv-letter-T").assertIsFocused()
            key(KEYCODE_DPAD_CENTER)
            wait { model.query=="DT" }
            ui.waitUntil(5000) { ui.onAllNodesWithTag("tv-prediction-0").fetchSemanticsNodes().isNotEmpty() }
            photo("prediction")
            ui.onNodeWithTag("tv-prediction-0").assert(hasText("海的尽头是灯塔"))
            assertEquals(before,counts().getInt("search"))
            key(KEYCODE_DPAD_RIGHT)
            key(KEYCODE_DPAD_RIGHT)
            ui.onNodeWithTag("tv-prediction-0").assertIsFocused()
            ui.onNodeWithTag("tv-preview-heading").assertIsDisplayed()
            key(KEYCODE_DPAD_DOWN)
            ui.onNodeWithTag("tv-search-result").assertIsFocused()
            key(KEYCODE_DPAD_CENTER)
            wait { model.screen==Screen.Detail && model.detail?.loading==false }
            assertEquals("海的尽头是灯塔",model.detail?.film?.name)
            key(KEYCODE_BACK)
            wait { model.screen==Screen.Search }
            ui.waitUntil(5000) { ui.onAllNodes(hasTestTag("tv-search-result") and isFocused()).fetchSemanticsNodes().isNotEmpty() }
            assertEquals("DT",model.query)
            assertEquals(before,counts().getInt("search"))
            key(KEYCODE_DPAD_UP)
            ui.onNodeWithTag("tv-prediction-0").assertIsFocused()
            key(KEYCODE_DPAD_CENTER)
            wait { !model.search.loading && model.search.results.size == 2 }
            assertEquals("海的尽头是灯塔",model.search.keyword)
            assertEquals(before+2,counts().getInt("search"))
            focus("海的尽头是灯塔")
            assertReadable("tv-source-hint")
            photo("keypad-results")
            key(KEYCODE_BACK)
            wait { model.screen == Screen.Home }
            assertEquals("",model.query)
            report("Nine-key D-pad -> expand, cancel, restore -> DT -> local detail & return -> Chinese title across both sites, no private prediction requests")
        } catch (e: Throwable) { photo("keypad-error"); throw e }
    }

    @Test fun creditsLeadToRealCardsWithoutAnExtraSiteQuery() {
        setup()
        enterSearch()
        val before = counts().getInt("search")
        try {
            for ((code,direction) in listOf(KEYCODE_9 to KEYCODE_DPAD_LEFT, KEYCODE_7 to KEYCODE_DPAD_LEFT,
                KEYCODE_2 to KEYCODE_DPAD_RIGHT)) {
                key(code)
                key(direction)
                key(KEYCODE_DPAD_CENTER)
            }
            assertEquals("XQC",model.query)
            ui.waitUntil(5000) { ui.onAllNodesWithTag("tv-search-result").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("tv-prediction-0").assert(hasText("许晴川"))
            key(KEYCODE_DPAD_RIGHT)
            key(KEYCODE_DPAD_RIGHT)
            ui.onNodeWithTag("tv-prediction-0").assertIsFocused()
            key(KEYCODE_DPAD_DOWN)
            ui.onNode(hasTestTag("tv-search-result") and isFocused()).assertIsDisplayed()
            photo("cast")
            key(KEYCODE_DPAD_CENTER)
            wait { model.screen==Screen.Detail && model.detail?.loading==false }
            assertTrue(model.detail!!.film.actor.contains("许晴川"))
            key(KEYCODE_BACK)
            ui.waitUntil(5000) { ui.onAllNodes(hasTestTag("tv-search-result") and isFocused()).fetchSemanticsNodes().isNotEmpty() }
            assertEquals("XQC",model.query)
            assertEquals(before,counts().getInt("search"))
            report("Cast initials XQC -> real catalog card -> detail and back without remote search")
        } catch (e: Throwable) { photo("cast-error"); throw e }
    }

    @Test fun fourthLetterAndEditing() {
        setup()
        enterSearch()
        val before = counts().getInt("search")
        try {
            key(KEYCODE_9)
            ui.onNodeWithTag("tv-letter-W").assertIsFocused()
            key(KEYCODE_DPAD_DOWN)
            ui.onNodeWithTag("tv-letter-Z").assertIsFocused()
            key(KEYCODE_DPAD_CENTER)
            assertEquals("Z",model.query)
            ui.onNodeWithTag("tv-key-9").assertIsFocused()
            key(KEYCODE_DPAD_DOWN)
            ui.onNodeWithTag("tv-edit-2").assertIsFocused()
            key(KEYCODE_DPAD_LEFT)
            ui.onNodeWithTag("tv-edit-1").assertIsFocused()
            key(KEYCODE_DPAD_CENTER)
            ui.onNodeWithTag("tv-search-input").assertIsFocused()
            assertEquals("",model.query)
            key(KEYCODE_7)
            key(KEYCODE_DPAD_DOWN)
            key(KEYCODE_DPAD_CENTER)
            assertEquals("S",model.query)
            key(KEYCODE_0)
            assertEquals("S0",model.query)
            key(KEYCODE_DEL)
            assertEquals("S",model.query)
            key(KEYCODE_DPAD_DOWN)
            ui.onNodeWithTag("tv-edit-0").assertIsFocused()
            key(KEYCODE_DPAD_CENTER)
            ui.onNodeWithTag("tv-search-input").assertIsFocused()
            assertEquals("",model.query)
            assertEquals(before,counts().getInt("search"))
            key(KEYCODE_BACK)
            wait { model.screen==Screen.Home }
            report("Fourth letters Z/S, erase, clear, zero and DEL retained a valid focus without sending a request")
        } catch (e: Throwable) { photo("editing-error"); throw e }
    }
    @Test fun remoteHistoryAfterScroll() {
        setup()
        ui.runOnIdle {
            settings.set(model.store,"private" to false,"searches" to org.json.JSONArray().put("远山灯塔"))
        }
        enterSearch()
        val before=counts().getInt("search")
        try {
            key(KEYCODE_DPAD_RIGHT)
            focus("远山灯塔")
            repeat(7) { key(KEYCODE_DPAD_DOWN) }
            ui.onNodeWithText("远山灯塔").assertIsNotDisplayed()
            key(KEYCODE_DPAD_LEFT)
            focus("全部站点")
            key(KEYCODE_DPAD_LEFT)
            ui.onNodeWithTag("tv-search-input").assertIsFocused()
            key(KEYCODE_DPAD_RIGHT)
            focus("远山灯塔")
            ui.onNodeWithText("远山灯塔").assertIsDisplayed()
            assertEquals(before,counts().getInt("search"))
            key(KEYCODE_BACK)
            wait { model.screen==Screen.Home }
            report("Scrolled past recent searches, returned through the first column and restored recent searches without querying")
        } catch (e: Throwable) { photo("history-error"); throw e }
    }

    @Test fun menuScopeAndAmbiguousInitials() {
        setup()
        ui.runOnIdle {
            settings.set(model.store,"private" to false,"searches" to org.json.JSONArray().put("神探").put("三体"),
                FilmDiscovery.SUGGEST to false, FilmDiscovery.SITE_HINTS to false)
        }
        enterSearch()
        val before=counts().getInt("search")
        try {
            orphanRelease(KEYCODE_MENU)
            ui.onNodeWithText("搜索范围").assertDoesNotExist()
            ui.onNodeWithTag("tv-search-input").assertIsFocused()
            key(KEYCODE_MENU)
            ui.onNodeWithText("搜索范围").assertIsDisplayed()
            ui.waitUntil(5000) { ui.onAllNodes(hasContentDescription("关闭") and isFocused()).fetchSemanticsNodes().isNotEmpty() }
            key(KEYCODE_BACK)
            ui.waitUntil(5000) { ui.onAllNodesWithText("搜索范围").fetchSemanticsNodes().isEmpty() }
            ui.onNodeWithTag("tv-search-input").assertIsFocused()
            key(KEYCODE_DPAD_CENTER)
            val editor=ui.onNode(hasSetTextAction()).assertIsFocused()
            editor.performTextReplacement("ST")
            editor.performImeAction()
            ui.waitUntil(5000) { ui.onAllNodes(hasTestTag("tv-prediction-0") and isFocused()).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText("三体").assertIsDisplayed()
            ui.onNodeWithText("神探").assertIsDisplayed()
            ui.onNodeWithTag("tv-literal").assertExists()
            assertEquals("ST",model.query)
            assertEquals(before,counts().getInt("search"))
            photo("ambiguous")
            key(KEYCODE_BACK)
            wait { model.screen==Screen.Home }
            report("Menu selected the site picker directly. Two ST matches kept focus on the first suggestion with no automatic request")
        } catch (e: Throwable) { photo("ambiguous-error"); throw e }
    }

    @Test fun immediateImeInitialsAndMixedSpelling() {
        setup()
        enterSearch()
        val before = counts().getInt("search")
        val target = "海的尽头是灯塔"
        try {
            listOf("HDJTSDT","haidejintoushidengta","HaiDJinTShiDT","ＨＤＪＴＳＤＴ").forEachIndexed { n,word ->
                key(KEYCODE_DPAD_CENTER)
                val editor = ui.onNode(hasSetTextAction()).assertIsFocused()
                editor.performTextReplacement(word)
                editor.performImeAction()
                try { wait { !model.search.loading && model.search.keyword==target && model.search.results.size==2 } }
                finally {
                    report("Immediate IME case=${n+1} typed=${model.query == word} submitted=${model.search.keyword == target} rows=${model.search.results.size} calls=${counts().getInt("search")-before}")
                }
                focus(target)
                assertEquals(before+2*(n+1),counts().getInt("search"))
                key(KEYCODE_DPAD_LEFT)
                focus("全部站点")
                key(KEYCODE_DPAD_LEFT)
                focus("片名、演员或导演")
            }
            key(KEYCODE_BACK)
            wait { model.screen==Screen.Home }
            assertEquals(0,model.store.array("searches").length())
            report("Immediate IME initials + pinyin + mixed selection all submitted the Chinese title once per site")
        } catch (e: Throwable) { photo("mixed-error"); throw e }
    }

    @Test fun folderSearchIgnoresPlayAndOpensOnlyOnOk() {
        setup()
        val site = model.catalog.sites().single { it.key=="local-1" }
        val before = counts().getInt("detail")
        ui.runOnIdle { model.go(Screen.Search); model.searchFor("目录测试",site.hash) }
        wait { model.screen==Screen.Search && !model.search.loading && model.search.results.singleOrNull()?.isCatalogFolder==true }
        ui.waitUntil(6000) { ui.onAllNodesWithTag("tv-search-result").fetchSemanticsNodes().isNotEmpty() }
        val tile = ui.onNodeWithTag("tv-search-result").assertIsDisplayed().assertHasClickAction()
        assertEquals("打开目录",tile.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.OnClick].label)
        ui.onNodeWithText("打开目录 · " + site.name).assertIsDisplayed()
        tile.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.RequestFocus)
        tile.assertIsFocused()
        key(KEYCODE_MEDIA_PLAY)
        assertEquals(Screen.Search,model.screen)
        tile.assertIsFocused()
        assertNull(model.spiderAction)
        key(KEYCODE_DPAD_CENTER)
        wait { model.screen==Screen.Folder }
        ui.waitUntil(8000) { ui.onAllNodesWithText("子目录").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("子目录").assertIsDisplayed()
        key(KEYCODE_BACK)
        wait { model.screen==Screen.Search }
        ui.onNodeWithTag("tv-search-result").assertIsFocused()
        assertEquals(before,counts().getInt("detail"))
        report("Search folder ignored media play. OK opened the directory and Back restored its result")
    }

    @Test fun searchUsingRemote() {
        setup()
        ui.runOnIdle {
            settings.set(model.store, "private" to false, "searches" to org.json.JSONArray().put("灯塔"))
        }
        enterSearch()
        try {
            ui.onNodeWithTag("search-scopes").assertIsDisplayed()
            photo("search")
            focus("片名、演员或导演")
            val before = counts().getInt("search")
            key(KEYCODE_DPAD_RIGHT)
            focus("灯塔")
            key(KEYCODE_DPAD_CENTER)
            wait { !model.search.loading && model.search.results.size==2 }
            focus("海的尽头是灯塔")
            photo("results")
            val calls=counts().getInt("search")
            assertEquals(2,calls-before)
            orphanRelease(KEYCODE_MENU)
            orphanRelease(KEYCODE_MEDIA_PLAY)
            ui.onNodeWithTag("search-choices").assertDoesNotExist()
            assertEquals(Screen.Search,model.screen)
            focus("海的尽头是灯塔")
            key(KEYCODE_MENU)
            ui.onNodeWithTag("search-choices").assertIsDisplayed()
            key(KEYCODE_BACK)
            focus("海的尽头是灯塔")
            holdOk()
            ui.onNodeWithTag("search-choices").assertIsDisplayed()
            ui.waitUntil(5000) {
                ui.onAllNodes(isFocused() and hasAnyAncestor(hasTestTag("search-choices"))).fetchSemanticsNodes().isNotEmpty()
            }
            val first=model.catalog.find(model.search.results[0].site)!!
            ui.onNode(isFocused() and hasAnyAncestor(hasTestTag("search-choices"))).assert(hasText(first.name,true))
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

    private fun checkChannelMenu() {
        ui.onNodeWithText("添加放映室").assertIsDisplayed()
        ui.waitUntil(5000) {
            ui.onAllNodes(hasContentDescription("关闭") and isFocused()).fetchSemanticsNodes().isNotEmpty()
        }
        key(KEYCODE_BACK)
        ui.waitUntil(5000) { ui.onAllNodesWithText("添加放映室").fetchSemanticsNodes().isEmpty() }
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
        orphanRelease(KEYCODE_MENU)
        ui.onNodeWithText("添加放映室").assertDoesNotExist()
        key(KEYCODE_MENU)
        checkChannelMenu()
        ui.onNodeWithTag("nav-Channel").assertIsFocused()
        key(KEYCODE_DPAD_DOWN)
        focus("管理频道")
        orphanRelease(KEYCODE_MENU)
        ui.onNodeWithText("添加放映室").assertDoesNotExist()
        key(KEYCODE_MENU)
        checkChannelMenu()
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

    @Test fun nestedDirectoryKeepsRemoteFocusAndSearchOrigin() {
        setup()
        enterSearch()
        val selected=model.selected
        val site=model.catalog.sites().single { it.key=="local-1" }
        ui.runOnIdle { model.open(Film(site.hash,"folder-a","目录测试",vodTag="folder")) }
        fun awaitFocus(label: String) {
            ui.waitUntil(6000) { ui.onAllNodes(isFocused() and hasText(label,true)).fetchSemanticsNodes().isNotEmpty() }
            focus(label)
        }
        awaitFocus("子目录")
        photo("directory")
        key(KEYCODE_DPAD_CENTER)
        awaitFocus("星际环游")
        key(KEYCODE_BACK)
        awaitFocus("子目录")
        key(KEYCODE_DPAD_RIGHT)
        focus("延时目录")
        key(KEYCODE_DPAD_CENTER)
        key(KEYCODE_BACK)
        awaitFocus("延时目录")
        key(KEYCODE_BACK)
        wait { model.screen==Screen.Search }
        assertSame(selected,model.selected)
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
        key(KEYCODE_DPAD_UP)
        focus("查找设置")
        key(KEYCODE_DPAD_CENTER)
        ui.onNode(hasSetTextAction()).assertIsFocused()
        val ime = awaitImeOrHardware()
        key(KEYCODE_BACK)
        if (ime) {
            ui.waitUntil(3500) { !imeVisible() }
            ui.waitForIdle()
            if (ui.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty()) {
                assertEquals(Screen.Mine,model.screen)
                key(KEYCODE_BACK)
            }
        }
        ui.waitUntil(4000) { ui.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isEmpty() }
        ui.onNode(hasSetTextAction()).assertDoesNotExist()
        focus("查找设置")
        assertEquals(Screen.Mine,model.screen)
        key(KEYCODE_BACK)
        focus("我的")
        report("Settings -> appearance -> search settings, IME=$ime -> Back to search button -> Back to tab")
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
        downTo("系统权限与设备适配",9)
        key(KEYCODE_DPAD_RIGHT)
        focus("数据管理")
        key(KEYCODE_DPAD_RIGHT)
        if (!reached("关于流光影院")) key(KEYCODE_DPAD_DOWN)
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
        val about = ui.onNodeWithTag("tv-about-list")
        fun aboutPosition() = about.fetchSemanticsNode().config[
            androidx.compose.ui.semantics.SemanticsProperties.VerticalScrollAxisRange].value()
        if (aboutPosition() > 0f) {
            key(KEYCODE_BACK)
            focus("检查更新")
            assertEquals(Screen.About,model.screen)
            assertEquals(0f,aboutPosition(),.001f)
        }
        key(KEYCODE_BACK)
        wait { model.screen==Screen.Mine }
        focus("关于流光影院")
        report("Remote-only About: release QR and offline licence scroll, Back restores both origins")
    }

    @Test fun rightEdgeAndBack() {
        setup()
        val firstPage = model.page.current.films
        val before = counts()
        val screen = ui.activity.resources.displayMetrics.widthPixels
        fun withinScreen(label: String) {
            val node = ui.onNode(isFocused()).fetchSemanticsNode()
            val bounds = node.boundsInRoot
            val width = node.size.width.toFloat()
            assertTrue("$label bounds=$bounds actual=$width screen=$screen",
                bounds.width>=width*.97f && bounds.left>=screen*.025f && bounds.right<=screen*.975f)
        }
        // An accessibility focus request or restored layout can place the
        // highlight on the last few items without a single right-arrow press.
        ui.onNodeWithTag("tv-shelf-row").performScrollToIndex(9)
        ui.onNode(hasText(firstPage[9].name) and hasAnyAncestor(hasTestTag("tv-shelf-row")))
            .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.RequestFocus)
        ui.mainClock.advanceTimeBy(500)
        ui.waitForIdle()
        focus(firstPage[9].name)
        assertEquals(before.getInt("browse"),counts().getInt("browse"))
        assertEquals(1,model.page.current.page)
        key(KEYCODE_BACK)
        focus("点播")
        key(KEYCODE_DPAD_DOWN)
        key(KEYCODE_DPAD_DOWN)
        focus(firstPage.first().name)
        repeat(9) { i ->
            key(KEYCODE_DPAD_RIGHT)
            focus(firstPage[i+1].name)
            withinScreen("card ${i+2}")
        }
        wait { !model.page.loading && model.page.current.page == 2 }
        assertTrue(model.page.current.films.size > firstPage.size)
        assertEquals(firstPage,model.page.current.films.take(firstPage.size))
        val appended = counts()
        assertEquals(before.getInt("browse")+1,appended.getInt("browse"))
        for (name in listOf("search","detail","play")) assertEquals(before.getInt(name),appended.getInt(name))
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
        key(KEYCODE_BACK)
        focus("点播")
        assertEquals(Screen.Home,model.screen)
        key(KEYCODE_DPAD_DOWN)
        focus("立即播放")
        key(KEYCODE_DPAD_DOWN)
        focus(firstPage.first().name)
        assertEquals(appended.getInt("browse"),counts().getInt("browse"))
        report("Width=$screen. Scrolled to card 10, episode 13 of 1000, returned uncut")
    }
    @Test fun repositoryControl() {
        setup()
        key(KEYCODE_BACK)
        focus("点播")
        orphanRelease(KEYCODE_MENU)
        ui.onNodeWithText("浏览片架").assertDoesNotExist()
        focus("点播")
        key(KEYCODE_MENU)
        ui.onNodeWithText("浏览片架").assertIsDisplayed()
        key(KEYCODE_BACK)
        focus("点播")
        repeat(5) { key(KEYCODE_DPAD_RIGHT) }
        focus("切换仓库或站点")
        orphanRelease(KEYCODE_DPAD_DOWN)
        ui.onNodeWithTag("large-source").assertDoesNotExist()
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
        repeat(4) { key(KEYCODE_DPAD_DOWN) }
        pickerFocus("无图站点")
        key(KEYCODE_DPAD_LEFT)
        pickerFocus(model.catalog.entries.value.first().name)
        key(KEYCODE_DPAD_RIGHT)
        pickerFocus("无图站点")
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
            val loaded = counts().getInt("browse")
            key(KEYCODE_DPAD_UP)
            wait { model.page.category=="" && !model.page.loading }
            val restored = model.page.current
            val after = counts().getInt("browse")
            // Never stringify a complete catalog, its filters or its media addresses on failure.
            assertTrue("Home instance changed, page=${initial.page}/${restored.page} " +
                "cards=${initial.films.size}/${restored.films.size} extraReads=${after-loaded}",initial === restored)
            assertEquals("Returning to a loaded shelf must not fetch again",loaded,after)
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
            focus("投屏")
            key(KEYCODE_DPAD_RIGHT)
            focus("画面解码")
            key(KEYCODE_DPAD_CENTER)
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
            focus("画面解码")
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
