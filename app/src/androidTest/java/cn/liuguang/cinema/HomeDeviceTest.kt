package cn.liuguang.cinema

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.PlaybackService
import kotlinx.coroutines.*
import android.os.SystemClock
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue

/** Only run against a fresh, disposable debug profile and qa/catalog-server.mjs. */
class HomeDeviceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    @get:Rule val preferences = PlaybackTestSettings()
    // Fetch once per activity. Reading the rule's activity inside waitUntil calls
    // waitForIdleSync while the test clock is trying to advance a fling.
    private val model by lazy { ui.activity.model }
    private fun report(message: String) = InstrumentationRegistry.getInstrumentation().sendStatus(0,android.os.Bundle().apply {
        putString("stream","\nQA $message\n")
    })
    private val box = "http://10.0.2.2:41792/box.json"
    private val live = "file:live-test"
    private val dead = box.replace("box.json","gone.json")
    private val slow = box.replace("box.json","slow-box.json")
    private val menus = "file:qa-menus"
    private val fixtures = setOf(box,live,dead,slow,menus)
    private fun ready(block: CinemaModel.() -> Boolean) {
        ui.waitUntil(timeoutMillis = 16000L) { model.block() }
        ui.waitForIdle()
    }
    @Before fun checkFixture() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("catalog") == "1")
        check(BuildConfig.DEBUG && ui.activity.packageName.endsWith(".debug"))
        ready { ready }
        check(CinemaData.catalog.entries.value.all { it.origin in fixtures }) {
            "Use an empty emulator. Other repositories must never participate in this test."
        }
        removeFixtures()
        preferences.set(model.store,"pinnedSites" to org.json.JSONArray())
    }
    @After fun removeFixtures() {
        if (InstrumentationRegistry.getArguments().getString("catalog") != "1" ||
            !BuildConfig.DEBUG || !ui.activity.packageName.endsWith(".debug")) return
        val sites = model.catalog.entries.value.filter { it.origin in fixtures }.flatMap { it.sites }.map { it.hash }.toSet()
        ui.runOnIdle {
            PlaybackService.instance.value?.takeIf { it.current?.film?.site in sites }?.end()
            model.message = ""
        }
        for (repo in model.catalog.entries.value.filter { it.origin in fixtures }) {
            ui.runOnIdle { model.remove(repo) }
            ready { catalog.entries.value.none { it.origin == repo.origin } && !page.loading }
        }
        ui.runOnIdle { model.go(Screen.Home) }
    }
    private fun loadFilms() {
        ui.runOnIdle { model.importSource(box) }
        ready { selected?.key == "local-0" && page.current.films.size >= 12 && !page.loading }
    }
    private fun swipeForward(tag: String) {
        ui.onNodeWithTag(tag).performTouchInput {
            down(percentOffset(.5f,.80f))
            repeat(12) { moveTo(percentOffset(.5f,.80f - (it+1)*.05f),25) }
            moveTo(percentOffset(.5f,.20f),160)
            up()
        }
        ui.waitForIdle()
    }
    private fun loadLive() {
        ui.runOnIdle { model.importSource(live,"""{"name":"直播仓","lives":[{"name":"频道","url":"http://10.0.2.2:41792/live.m3u"}]}""") }
        ready { !busy && catalog.entries.value.any { it.origin == live } && !page.loading }
    }
    // Explicit opt-in only. Never change the network of a phone or a shared test profile.
    @Test fun disconnectedHomeWaitsForForegroundAndOnlyReplaysCurrentSiteOnce() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("reconnect") == "1")
        val shell = InstrumentationRegistry.getInstrumentation().uiAutomation
        fun command(value: String): String =
            android.os.ParcelFileDescriptor.AutoCloseInputStream(shell.executeShellCommand(value))
                .bufferedReader().use { it.readText().trim() }
        check(android.os.Build.HARDWARE == "ranchu" && command("getprop ro.kernel.qemu") == "1")
        val network = requireNotNull(ui.activity.getSystemService(android.net.ConnectivityManager::class.java))
        val wifi = android.net.NetworkCapabilities.TRANSPORT_WIFI
        fun onWifi() = network.getNetworkCapabilities(network.activeNetwork)?.hasTransport(wifi) == true
        check(onWifi()) { "Use a disposable emulator connected only through its virtual Wi-Fi" }
        fun disconnect() {
            command("svc wifi disable")
            ui.waitUntil(12000) { network.activeNetwork == null }
        }
        fun connect() {
            command("svc wifi enable")
            ui.waitUntil(20000) { onWifi() }
        }
        loadFilms()
        val before = counters()
        val second = model.catalog.sites().single { it.key == "local-1" }
        try {
            disconnect()
            ui.runOnIdle { model.load() }
            ready { !page.loading && page.problem.isNotEmpty() }
            assertTrue(model.page.problem.contains("自动重试"))
            ui.runOnIdle { model.go(Screen.Mine) }
            connect()
            Thread.sleep(1600)
            assertEquals(before.getInt("browse"), counters().getInt("browse"))
            ui.runOnIdle { model.go(Screen.Home) }
            ready { !page.loading && page.problem.isEmpty() && page.current.films.isNotEmpty() }
            assertEquals(before.getInt("browse")+1, counters().getInt("browse"))

            disconnect()
            ui.runOnIdle { model.load() }
            ready { !page.loading && page.problem.contains("自动重试") }
            ui.runOnIdle { model.select(second) }
            ready { selected === second && !page.loading && page.problem.contains("自动重试") }
            connect()
            ready { !page.loading && page.problem.isEmpty() && page.current.films.isNotEmpty() }
            Thread.sleep(1400)
            assertTrue(model.page.current.films.all { it.site == second.hash })
            val restored = counters()
            assertEquals(before.getInt("browse")+2, restored.getInt("browse"))
            assertTrue(model.page.recovered && model.page.more && model.page.current.page == 1)
            report("Reconnect: exactly one request per failed site, testing scroll to page 2")
            ui.onNodeWithTag("vod-list").performTouchInput {
                // Drag one viewport, then hold before releasing. A fling can legitimately
                // cross the next page while it is being appended by the local fixture.
                down(percentOffset(.5f,.78f))
                repeat(12) { moveTo(percentOffset(.5f,.78f - (it+1)*.05f),40) }
                moveTo(percentOffset(.5f,.18f),225)
                up()
            }
            ready { !page.loading && page.current.page >= 2 }
            assertFalse(model.page.recovered)
            val after = counters()
            assertEquals(restored.getInt("browse")+1, after.getInt("browse"))
            for (key in listOf("repository", "search", "detail", "play"))
                assertEquals(key, before.getInt(key), after.getInt(key))

            disconnect()
            ui.runOnIdle { model.load() }
            ready { !page.loading && page.problem.contains("自动重试") }
            ui.runOnIdle { model.catalog.share(second, false) }
            ready { page.problem.contains("设置已更新") }
            connect()
            Thread.sleep(1400)
            assertEquals(after.getInt("browse"), counters().getInt("browse"))
            ui.runOnIdle { model.load() }
            ready { !page.loading && page.problem.isEmpty() && page.current.films.isNotEmpty() }
            assertEquals(after.getInt("browse")+1, counters().getInt("browse"))

            ui.runOnIdle { model.select(model.catalog.sites().single { it.key == "local-4" }) }
            ready { !page.loading && page.problem.contains("503") }
            assertFalse(model.page.problem.contains("自动重试"))
            report("Reconnect: one visible reload, no background lookup or stale site, changed config and HTTP 503 stay manual")
        } finally {
            if (!onWifi()) connect()
        }
    }

    @Test fun emptyServerShortcutOpensOnlyItsOwnConnectionForm() {
        check(ui.activity.packageName=="cn.liuguang.cinema.qa.debug" && android.os.Build.FINGERPRINT.contains("sdk"))
        check(Account.read(model.store).isEmpty())
        loadFilms()
        val original = requireNotNull(model.selected)
        val rows = """{"sites":[{"key":"s1","name":"入口甲","type":3,"api":"csp_EmbyDiyGuard"},
            {"key":"s2","name":"入口乙","type":3,"api":"csp_WebDAVGuard"}]}"""
        ui.runOnIdle { model.importSource(live,rows) }
        ready { !busy && catalog.entries.value.any { it.origin==live } }
        ui.runOnIdle { model.go(Screen.Home) }
        for ((id,name) in listOf("s1" to "Emby","s2" to "WebDAV")) {
            val site = model.catalog.sites().single { it.key==id }
            ui.runOnIdle { model.chooseSite(site) }
            ready { screen==Screen.Server && toolProvider==null }
            ui.onNodeWithText("连接$name").assertIsDisplayed()
            ui.onNodeWithText("服务器地址").assertExists()
            ui.onNodeWithContentDescription("关闭").performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithText("连接$name").fetchSemanticsNodes().isEmpty() }
            ui.runOnIdle { model.back() }
            ready { screen==Screen.Home }
            assertEquals(original.hash,model.selected?.hash)
            assertTrue(Account.read(model.store).isEmpty())
        }
        report("Only the requested Emby and WebDAV forms opened. Back preserved the movie source, no account added")
    }

    @Test fun explicitCatalogRefreshReadsNativeHomeAgain() {
        loadFilms()
        val before = counters().getInt("browse")
        ui.runOnIdle { model.load() }
        ready { !page.loading && page.problem.isEmpty() }
        assertEquals(before + 1,counters().getInt("browse"))
        assertTrue(model.page.current.films.all { it.site == model.selected?.hash })
    }
    private fun tapSearchTool(film: Film, action: String) {
        val origin = checkNotNull(model.catalog.find(film.site)).name
        val group = hasTestTag("search-tool")
        // Grouping happens off the UI thread. A small screen may initially
        // show only the summary. The two fixtures here have no merged rows.
        val count = model.search.results.size
        ui.waitUntil(8000) {
            ui.onAllNodes(group or hasText("$count 部",substring=true)).fetchSemanticsNodes().isNotEmpty()
        }
        val tile = hasText(film.name) and hasAnyAncestor(group)
        ui.onNodeWithTag("search-list").performScrollToNode(tile)
        val node = ui.onNode(tile).assertIsDisplayed().assertHasClickAction()
        assertEquals(action,node.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.OnClick].label)
        assertTrue(ui.onAllNodes(hasText("$action · $origin") and hasAnyAncestor(group)).fetchSemanticsNodes().isNotEmpty())
        // A real film with the same display name is allowed to have its own Play button.
        ui.onNode(hasContentDescription("播放" + film.name) and hasAnyAncestor(group)).assertDoesNotExist()
        ui.onNodeWithTag("direct-sources").assertDoesNotExist()
        node.performTouchInput { click() }
    }

    @Test fun independentCommandsAndCategoryCardsKeepSearchAndDoNotOpenDetails() {
        val api = box.replace("box.json","cms/1")
        ui.runOnIdle {
            model.importSource(menus,"""{"sites":[{"key":"menu-1","type":4,"name":"目录","api":"$api","searchable":1}]}""")
        }
        ready { !busy && !page.loading && selected?.key=="menu-1" }
        val site = model.selected!!
        val before = counters().getInt("detail")
        ui.runOnIdle { model.go(Screen.Search); model.searchFor("目录指令测试",site.hash) }
        ready { !search.loading && search.results.size==4 }
        val hits = model.search.results
        assertNull(model.spiderAction)
        assertEquals(4,hits.distinctBy { it.identity }.size)
        assertEquals(2,hits.count { it.isCatalogAction })
        val command = hits.single { it.name=="显示提示" }
        tapSearchTool(command,"打开选项")
        ready { spiderAction != null }
        ui.waitUntil(6000) { ui.onAllNodesWithText("来自模拟站点的提示").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("来自模拟站点的提示").assertIsDisplayed()
        ui.runOnIdle { model.dismissSpiderAction() }
        ready { screen==Screen.Search && spiderAction==null }
        tapSearchTool(hits.single { it.name=="受限操作" },"打开选项")
        ui.waitUntil(6000) { ui.onAllNodesWithText("该操作需要本站提供同源公开地址").fetchSemanticsNodes().isNotEmpty() }
        ui.runOnIdle { model.dismissSpiderAction() }
        ready { screen==Screen.Search && spiderAction==null }
        val folder = hits.single { it.isCatalogFolder }
        val film = hits.single { !it.isCatalogFolder && !it.isCatalogAction }
        assertEquals(folder.id,film.id)
        assertEquals(folder.name,film.name)
        val play = hasContentDescription("播放" + film.name)
        ui.onNodeWithTag("search-list").performScrollToNode(play)
        ui.onNode(play).assertIsDisplayed().assertHasClickAction()
        tapSearchTool(folder,"打开目录")
        ready { screen==Screen.Folder }
        ui.waitUntil(8000) { ui.onAllNodesWithText("子目录").fetchSemanticsNodes().isNotEmpty() }
        ui.runOnIdle { assertTrue(model.back()) }
        ready { screen==Screen.Search }
        assertSame(site,model.selected)
        assertEquals(hits,model.search.results)
        assertEquals(before,counters().getInt("detail"))
    }

    @Test fun browseNestedFolderFromSearchAndReturnWithoutChangingHome() {
        loadFilms()
        val selected=model.selected
        val home=model.page
        val site=model.catalog.sites().single { it.key=="local-1" }
        fun visible(label: String) {
            ui.waitUntil(8000) { ui.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText(label).assertIsDisplayed()
        }
        ui.runOnIdle { model.go(Screen.Search); model.searchFor("目录测试",site.hash) }
        ready { !search.loading && search.results.size==1 }
        val started=model.search.started
        val count=counters().getInt("search")
        val hit=model.search.results.single()
        assertEquals("folder",hit.vodTag)
        tapSearchTool(hit,"打开目录")
        ready { screen==Screen.Folder }
        visible("子目录")
        ui.onNodeWithText("子目录").performClick()
        visible("星际环游")
        ui.onNodeWithText("加载更多").assertDoesNotExist()
        swipeForward("folder-grid")
        visible("林间漫步")
        ui.onAllNodesWithText("星际环游").assertCountEquals(1)
        val before=counters().getInt("browse")
        ui.onNodeWithContentDescription("刷新目录").performClick()
        ui.waitUntil(6000) { ui.onAllNodesWithText("林间漫步").fetchSemanticsNodes().isEmpty() }
        assertTrue(counters().getInt("browse")>before)
        ui.runOnIdle { assertTrue(model.back()) }
        visible("延时目录")
        val refreshed=counters().getInt("browse")
        ui.onNodeWithText("延时目录").performClick()
        ui.waitUntil(5000) { counters().getInt("browse")>refreshed }
        ui.runOnIdle { assertTrue(model.back()) }
        visible("子目录")
        SystemClock.sleep(1480)
        ui.onNodeWithText("返回父目录").assertDoesNotExist()
        ui.onNodeWithText("子目录").assertIsDisplayed()
        ui.runOnIdle { assertTrue(model.back()) }
        ready { screen==Screen.Search }
        assertEquals(started,model.search.started)
        assertEquals(hit,model.search.results.single())
        assertEquals(count,counters().getInt("search"))
        assertSame(selected,model.selected)
        assertSame(home,model.page)
    }

    @Test fun repositorySwitchRestartsSearchAndClearsOldScope() {
        loadFilms()
        val first = requireNotNull(model.selected)
        ui.runOnIdle { model.importSource(live,"""{"sites":[{"key":"other","name":"另一仓","type":1,"api":"http://10.0.2.2:41792/cms/1"}]}""") }
        ready { !busy && selected?.key == "other" && !page.loading }
        val other = requireNotNull(model.selected)
        ui.runOnIdle { model.select(first); model.searchFor("海的尽头是灯塔",first.hash) }
        ready { !search.loading && search.results.isNotEmpty() }
        val started = model.search.started
        ui.runOnIdle { model.select(other) }
        ready { !search.loading && search.started > started && search.results.isNotEmpty() }
        assertEquals("",model.searchScope)
        assertEquals(model.catalog.generation.value,model.search.revision)
        assertTrue(model.search.results.any { it.site == other.hash })
        assertTrue(model.search.results.any { it.site == first.hash })
    }
    @Test fun detailAutomaticallyFindsVerifiedSourcesWithoutDelayingEpisodes() {
        loadFilms()
        ui.runOnIdle { model.open(model.page.current.films.first()) }
        ready { detail?.loading == false && detail?.film?.lines?.isNotEmpty() == true }
        ready { detail?.finding == false && detail?.alternatives?.isNotEmpty() == true }
        assertTrue(model.detail!!.alternatives.all { it.sameWorkAs(model.detail!!.film) && it.lines.isNotEmpty() })
        ui.runOnIdle { model.chooseLine(1) }
        assertEquals(1,model.detail!!.line)
        assertEquals(0,model.detail!!.index)
    }
    @Test fun firstLaunchWithoutRepository() {
        ui.onNodeWithTag("vod-empty").assertIsDisplayed()
        ui.onNodeWithText("导入片源").assertHasClickAction()
        ui.onNodeWithText("本地播放").assertHasClickAction()
        ui.onNodeWithText("连接电脑").assertExists()
        ui.onNodeWithTag("vod-featured").assertDoesNotExist()
        ui.onNodeWithText("导入片源").performClick()
        ready { screen == Screen.Sources }
        ui.onNodeWithText("本地文件").assertExists()
        ui.runOnIdle { model.back() }
        ready { screen == Screen.Home }
        ui.onNodeWithTag("vod-empty").assertIsDisplayed()
    }
    @Test fun multiLineInputRequiresReviewAndKeepsPartialSuccess() {
        ui.onNodeWithText("导入片源").performClick()
        ready { screen == Screen.Sources }
        ui.onNodeWithText("链接或配置文本").performTextReplacement("$box\n$dead\n$box")
        ui.onNodeWithText("批量导入").performScrollTo().performClick()
        ui.onNodeWithText("确认这 2 个仓库地址").assertIsDisplayed()
        ui.onNodeWithText("取消").performScrollTo().performClick()
        ui.waitForIdle()
        assertTrue(model.catalog.entries.value.isEmpty())
        ui.onNodeWithText("批量导入").performScrollTo().performClick()
        ui.onNodeWithText("确认导入").performScrollTo().performClick()
        ready { !busy && selected?.key=="local-0" && !page.loading }
        assertEquals(listOf(box),model.catalog.entries.value.map { it.origin })
        assertTrue(model.message.contains("第 2 个地址未读到内容"))
        ui.runOnIdle { model.back() }
        ready { screen==Screen.Home }
        ui.onNodeWithTag("vod-featured").assertIsDisplayed()
    }

    /** On a disposable phone choose the navigation mode outside the test. Never alter
     * a user's system navigation preferences. Capture both sides of the very same scroll. */
    @Test fun immersiveCatalogSurfaces() {
        val runner = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("header") == "1" && android.os.Build.FINGERPRINT.contains("sdk"))
        val activity = ui.activity
        val window = activity.window
        val before = model.appearance
        val layout = model.layoutMode
        val output = java.io.File(activity.getExternalFilesDir(null),"header").apply { mkdirs() }
        fun capture(theme: String, stage: String, canvas: Boolean) {
            ui.waitForIdle()
            SystemClock.sleep(520)
            val bounds = ui.onNodeWithTag("nav-Home").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val icon = ui.onNodeWithContentDescription("片源管理").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            ui.runOnIdle {
                val view = window.decorView
                val compat = androidx.core.view.WindowCompat.getInsetsController(window,view)
                val bars = checkNotNull(androidx.core.view.ViewCompat.getRootWindowInsets(view))
                val edge = bars.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars() or
                    androidx.core.view.WindowInsetsCompat.Type.displayCutout())
                val light = theme.endsWith("Light")
                report("$theme $stage top=${edge.top} bottom=${edge.bottom} statusDark=${compat.isAppearanceLightStatusBars} navDark=${compat.isAppearanceLightNavigationBars} iconTop=${icon.top} dockBottom=${bounds.bottom}")
                assertEquals("status tone at $stage",light && canvas,compat.isAppearanceLightStatusBars)
                assertEquals("navigation tone at $stage",light,compat.isAppearanceLightNavigationBars)
                assertTrue(icon.top >= edge.top-1)
                assertTrue(bounds.bottom <= view.height - edge.bottom + 1)
            }
            val bitmap = checkNotNull(runner.uiAutomation.takeScreenshot())
            try {
                java.io.File(output,"$theme-$stage.png").outputStream().use {
                    check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it))
                }
            } finally { bitmap.recycle() }
        }
        try {
            ui.runOnIdle { model.layoutMode = LayoutMode.Phone }
            loadFilms()
            ready { !busy }
            ui.runOnIdle { model.message = "" }
            val themes = listOf("classicLight","classicDark","summerLight","summerNight").filter {
                args.getString("palette","all") in listOf("all",it)
            }
            assertTrue(themes.isNotEmpty())
            for (theme in themes) {
                ui.runOnIdle { model.appearance = theme }
                val list = ui.onNodeWithTag("vod-list")
                list.performScrollToIndex(0)
                capture(theme,"cover",false)
                list.performScrollToIndex(9)
                capture(theme,"pinned",true)
                val title = ui.onNodeWithTag("vod-title").fetchSemanticsNode().boundsInRoot
                val tabs = ui.onNodeWithTag("vod-categories").fetchSemanticsNode().boundsInRoot
                assertEquals("tabs meet the title",title.bottom,tabs.top,1f)
                list.performScrollToIndex(0)
                capture(theme,"returned",false)
                ui.onNodeWithText("电影").performClick()
                ready { page.category == "1" && !page.loading }
                ui.onNodeWithTag("vod-featured").assertDoesNotExist()
                capture(theme,"category",true)
                ui.onNodeWithText("推荐").performClick()
                ready { page.category.isEmpty() && !page.loading }
            }
        } finally {
            ui.runOnIdle { model.appearance = before; model.layoutMode = layout }
        }
    }

    @Test fun importedCatalogFiltersPagesAndRestoresPosition() {
        loadFilms()
        ui.onNodeWithTag("vod-empty").assertDoesNotExist()
        ui.onNodeWithTag("vod-featured").assertIsDisplayed()
        ui.onNodeWithText("星海片库").assertIsDisplayed()
        ui.onNodeWithText("电影").performClick()
        ready { page.category == "1" && !page.loading }
        ui.onNodeWithContentDescription("筛选").performClick()
        ui.onNodeWithText("2026").performClick()
        ui.onNodeWithText("英国").performClick()
        ui.onNodeWithText("查看结果").performClick()
        ready { page.filters.size == 2 && page.current.films.isNotEmpty() && !page.loading }
        assertTrue(model.page.current.films.all { it.year == "2026" && it.area == "英国" })
        ui.onNodeWithTag("vod-list").performScrollToIndex(11)
        if (model.page.current.films.size == 12) swipeForward("vod-list")
        ready { page.current.films.size > 12 && !page.loading }
        // Posters, lists and pinned filters have different item indices.
        val list = ui.onNodeWithTag("vod-list")
        val poster = ui.onNodeWithText("海的尽头是灯塔 2")
        list.performScrollToNode(hasText("海的尽头是灯塔 2"))
        // A lazy list can report visibility behind the floating dock or the pinned tabs.
        val regular = ui.onAllNodesWithTag("vod-categories").fetchSemanticsNodes().firstOrNull()
        val top = regular?.boundsInRoot?.bottom ?: list.fetchSemanticsNode().boundsInRoot.top
        val bottom = ui.onNodeWithTag("nav-Home").fetchSemanticsNode().boundsInRoot.top
        val center = poster.fetchSemanticsNode().boundsInRoot.center.y
        val distance = center - (top + bottom) / 2f
        list.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.ScrollBy) { it(0f,distance) }
        ui.waitForIdle()
        val visible = poster.fetchSemanticsNode().boundsInRoot.center.y
        report("catalog tap center=$center -> $visible in $top..$bottom")
        assertTrue(visible in top..bottom)
        poster.assertIsDisplayed().performClick()
        ready { detail?.film?.id == "13" && detail?.loading == false }
        ui.onNodeWithContentDescription("返回").performClick()
        ready { screen == Screen.Home }
        ui.onNodeWithText("海的尽头是灯塔 2").assertIsDisplayed()
        assertEquals(2,model.page.filters.size)
        assertEquals("1",model.page.category)
        val before = model.page
        loadLive()
        assertSame(before,model.page)
        ui.onNodeWithText("海的尽头是灯塔 2").assertIsDisplayed()
        ui.onNodeWithText("电影").assertIsDisplayed()
    }
    @Test fun pinPickAndKeepLayoutPerSite() {
        loadFilms()
        val first = model.selected!!.hash
        val compact = ui.onAllNodesWithTag("compact-home").fetchSemanticsNodes().isNotEmpty()
        val key = if (compact) "catalogLayout.small." else "catalogLayout."
        preferences.set(model.store,key+first to model.store.string(key+first))
        ui.onNodeWithContentDescription("片单布局").performClick()
        ui.onNodeWithText("详细列表").performClick()
        ready { store.string(key+first) == "List" }
        ui.onNodeWithText("星海片库").performClick()
        ui.onNodeWithContentDescription("置顶银幕精选").performClick()
        ui.onNodeWithContentDescription("取消置顶银幕精选").assertExists()
        ui.onNodeWithText("银幕精选").performClick()
        ready { selected?.key == "local-1" && !page.loading }
        assertTrue(model.store.string(key+model.selected!!.hash).isBlank())
        ui.onNodeWithText("银幕精选").performClick()
        ui.onNodeWithText("星海片库").performClick()
        ready { selected?.hash == first && !page.loading }
        ui.onNodeWithContentDescription("片单布局").performClick()
        ui.onNodeWithText("详细列表").assertIsSelected()
        ui.onNodeWithText("竖版海报").performClick()
    }
    @Test fun sourceAndSettingsListsExposeTopOnlyAfterScrolling() {
        assumeTrue(ui.activity.resources.configuration.screenWidthDp < 600)
        loadFilms()
        fun checkTop(tag: String, required: Boolean) {
            val list = ui.onNodeWithTag(tag)
            fun position() = list.fetchSemanticsNode().config[
                androidx.compose.ui.semantics.SemanticsProperties.VerticalScrollAxisRange].value()
            assertEquals(0f,position(),.001f)
            ui.onNodeWithTag("feed-top").assertDoesNotExist()
            list.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.ScrollBy) { it(0f,4000f) }
            ui.waitForIdle()
            if (required) assertTrue("expected $tag to scroll",position()>0f)
            if (position()>0f) {
                ui.onNodeWithTag("feed-top").assertIsDisplayed().assert(hasContentDescription("回到顶部")).performClick()
                ui.waitForIdle()
                assertEquals(0f,position(),.001f)
            }
            ui.onNodeWithTag("feed-top").assertDoesNotExist()
        }
        ui.runOnIdle { model.go(Screen.Sources) }
        ready { screen == Screen.Sources }
        ui.onNodeWithTag("source-manager").performScrollToNode(hasText("站点 6"))
        ui.onNodeWithText("站点 6").performScrollTo().performClick()
        ui.onNodeWithTag("source-manager").performScrollToIndex(0)
        checkTop("source-manager",required=true)
        ui.runOnIdle { model.openSetting(Screen.Settings,"daily") }
        ready { screen == Screen.Settings && settingsTarget == null }
        checkTop("settings-list",required=false)
        assertEquals(Screen.Settings,model.screen)
    }

    @Test fun manageRefreshAndRemoveWithSlowReply() {
        val initial = """{"name":"我的仓库","sites":[{"key":"local-1","name":"银幕","type":1,"api":"./cms/1?old=1"}]}"""
        ui.runOnIdle { model.importSource(dead,initial) }
        ready { selected?.key == "local-1" && !busy && !page.loading }
        val first = model.selected!!.hash
        ui.runOnIdle {
            model.store.put("pinnedSites",org.json.JSONArray().put(first))
            model.catalog.share(model.selected!!,false)
            model.go(Screen.Sources)
        }
        ui.onNodeWithContentDescription("管理我的仓库").performScrollTo().performClick()
        ui.onNodeWithText("仓库名称").performTextReplacement("家庭放映室")
        ui.onNodeWithText("备用地址（可选）").performTextReplacement(box)
        ui.onNodeWithText("定时刷新").performClick()
        ui.onNodeWithText("保存").performScrollTo().performClick()
        ready { catalog.entries.value.singleOrNull()?.name == "家庭放映室" }
        ui.onNodeWithContentDescription("刷新家庭放映室").performScrollTo().performClick()
        ready { catalog.entries.value.firstOrNull()?.usingBackup == true && !busy && !page.loading }
        val current = model.catalog.entries.value.first()
        val second = model.selected!!
        assertTrue(current.automatic)
        assertEquals(dead,second.source)
        assertEquals("local-1",second.key)
        assertNotEquals(first,second.hash)
        assertTrue(second.hash in model.store.array("pinnedSites").strings())
        assertFalse(model.store.flag("share." + second.hash,true))
        ui.onNodeWithText("站点 6").performScrollTo().performClick()
        val manager = ui.onNodeWithTag("source-manager")
        manager.performScrollToNode(hasText("银幕精选"))
        ui.onNodeWithText("银幕精选").assertIsDisplayed()
        manager.performScrollToNode(hasContentDescription("管理家庭放映室"))
        ui.onNodeWithContentDescription("管理家庭放映室").performScrollTo().performClick()
        ui.onNodeWithText("移除仓库").performScrollTo().performClick()
        ui.onNodeWithText("移除").performClick()
        ready { catalog.entries.value.isEmpty() && selected == null }
        val vault = model.store
        val catalog = model.catalog
        runBlocking {
            val old = catalog.import(slow,initial).entries.single()
            val pending = async(Dispatchers.IO) { runCatching { catalog.refresh(old) } }
            delay(180)
            assertFalse(pending.isCompleted)
            catalog.remove(old)
            assertTrue(pending.await().exceptionOrNull() is UserProblem)
            vault.flush()
        }
        ready { catalog.entries.value.isEmpty() }
        assertEquals(0,vault.array("repos").length())
        report("Refresh fallback=1 sameKey=true privateShare=true pinned=true removedDuringRequest=true")
    }

    private fun counters() = runBlocking(Dispatchers.IO) {
        JSONObject(Net.read("http://10.0.2.2:41792/counts").text())
    }
    @Test fun popularMovieSearchIsOptInAndSuspendsWhilePrivate() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("discovery")=="1")
        loadFilms()
        ui.onNode(hasText("搜索") or hasContentDescription("搜索")).performClick()
        ready { screen==Screen.Search }
        val before=counters()
        assertFalse(model.store.flag(FilmDiscovery.SUGGEST))
        assertFalse(model.store.flag(FilmDiscovery.POPULAR))
        ui.onNodeWithText("豆瓣热门电影").assertDoesNotExist()
        val resolver=Net.lookup.provider
        val route=InstrumentationRegistry.getArguments().getString("resolver").orEmpty()
        try {
            if (route.isNotBlank()) Net.lookup.configure(route)
            ui.runOnIdle { model.store.put(FilmDiscovery.POPULAR,true) }
            ui.waitUntil(8500) { ui.onAllNodesWithText("豆瓣热门电影").fetchSemanticsNodes().isNotEmpty() }
            val list=runBlocking { model.discovery.popular() }
            assertTrue(list.isNotEmpty())
            ui.runOnIdle { model.privacy(true) }
            ui.onNodeWithText("豆瓣热门电影").assertDoesNotExist()
            ui.runOnIdle { model.privacy(false) }
            ui.waitUntil(2500) { ui.onAllNodesWithText("豆瓣热门电影").fetchSemanticsNodes().isNotEmpty() }
            assertEquals(before.getInt("search"),counters().getInt("search"))
            val first=ui.onNodeWithText(list.first().title).assertHasClickAction()
            report("Discovery item=${first.getUnclippedBoundsInRoot()} grid=${ui.onNodeWithTag("search-list").getUnclippedBoundsInRoot()}")
            first.assertIsDisplayed()
            ui.waitForIdle()
            first.performTouchInput { click() }
            ui.waitForIdle()
            report("Discovery hit=${model.search.keyword==list.first().title} started=${model.search.started} total=${model.search.total} screen=${model.screen} calls=${counters().getInt("search")-before.getInt("search")}")
            ready { search.keyword==list.first().title && !search.loading }
            assertEquals(2,counters().getInt("search")-before.getInt("search"))
            report("Discovery titles=${list.size} privateHidden=true optIn=true searches=2")
        } finally {
            Net.lookup.configure(resolver)
            ui.runOnIdle { model.privacy(false); model.store.put(FilmDiscovery.POPULAR,null) }
        }
    }

    @Test fun queryAndSelectExactSource() {
        loadFilms()
        val before = counters()
        val begin = SystemClock.elapsedRealtime()
        ui.onNode(hasText("搜索") or hasContentDescription("搜索")).performClick()
        ready { screen == Screen.Search }
        ui.onNodeWithContentDescription("片名、演员或导演").performTextInput("灯塔")
        ui.onNodeWithContentDescription("片名、演员或导演").performImeAction()
        ready { search.results.size >= 2 && !search.loading }
        val found = counters()
        assertEquals(2,found.getInt("search") - before.getInt("search"))
        val searchMs = SystemClock.elapsedRealtime() - begin
        fun checkResultsFocus() {
            ui.waitUntil(3500) {
                ui.runOnUiThread {
                    val view=ui.activity.window.decorView
                    androidx.core.view.ViewCompat.getRootWindowInsets(view)
                        ?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) == false
                }
            }
            ui.onNodeWithContentDescription("片名、演员或导演").assertIsNotFocused()
        }
        checkResultsFocus()
        val direct = ui.onAllNodesWithTag("direct-sources").fetchSemanticsNodes().isNotEmpty()
        val target = if (direct) {
            ui.onNode(hasAnyAncestor(hasTestTag("direct-sources")) and hasText("星海片库")).assertIsDisplayed()
            ui.onNode(hasAnyAncestor(hasTestTag("direct-sources")) and hasText("银幕精选"))
        } else {
            ui.onAllNodesWithText("2 个源")[0].performClick()
            ui.onNode(hasAnyAncestor(hasTestTag("search-choices")) and hasText("银幕精选"))
        }
        val open = SystemClock.elapsedRealtime()
        target.performClick()
        ready { screen == Screen.Detail && detail?.loading == false }
        assertEquals("local-1",model.catalog.find(model.detail!!.film.site)?.key)
        assertEquals("海的尽头是灯塔",model.detail!!.film.name)
        assertEquals(1,model.detail!!.alternatives.size)
        val first = model.detail!!.alternatives.single()
        assertEquals("local-0",model.catalog.find(first.site)?.key)
        val sparseMs = SystemClock.elapsedRealtime() - open
        val partial = counters()
        assertEquals(found.getInt("search"),partial.getInt("search"))
        assertEquals(1,partial.getInt("detail") - before.getInt("detail"))
        val swap = SystemClock.elapsedRealtime()
        ui.runOnIdle { model.open(first,swap = true) }
        ready { detail?.loading == false && detail?.film?.site == first.site }
        assertEquals(1,model.detail!!.alternatives.size)
        assertEquals(36,model.detail!!.film.lines.first().episodes.size)
        val completeMs = SystemClock.elapsedRealtime() - swap
        val next = counters()
        assertEquals(found.getInt("search"),next.getInt("search"))
        assertEquals(partial.getInt("detail"),next.getInt("detail"))
        report("Aggregate UI searchMs=$searchMs searches=2 sparseMs=$sparseMs detail=1 switchMs=$completeMs repeatSearch=0 switchRequests=0")
        ui.runOnIdle { model.back() }
        ready { screen == Screen.Search }
        ui.onAllNodesWithText("星海片库").onFirst().performClick()
        ready { searchScope==first.site && !search.loading && search.results.size==1 }
        ui.onNodeWithText("全部站点").performClick()
        ready { searchScope.isEmpty() && !search.loading && search.results.size==2 }
        assertEquals(found.getInt("search"),counters().getInt("search"))
        ui.onNodeWithContentDescription("片名、演员或导演").performClick().assertIsFocused().performImeAction()
        ready { !search.loading && search.results.size==2 }
        checkResultsFocus()
        assertEquals(2,counters().getInt("search")-found.getInt("search"))
        report("All -> one site -> all reused cached responses, explicit submit refreshed 2 sites")
        ui.onNodeWithContentDescription("清空输入").performClick()
        ready { query.isEmpty() && search.results.isEmpty() }
        ui.onNodeWithText("最近搜索").assertIsDisplayed()
    }
    @Test fun aggregatedPagingOnlyFetchesRequestedPages() {
        loadFilms()
        val before = counters().getInt("search")
        ui.runOnIdle { model.go(Screen.Search); model.searchFor("灯塔") }
        ready { search.results.size == 2 && !search.loading && search.next.size == 2 }
        ui.onNodeWithText("加载更多结果").assertDoesNotExist()
        assertEquals(2,counters().getInt("search")-before)
        swipeForward("search-list")
        ready { search.results.size == 4 && !search.loading }
        ui.onNodeWithText("海的尽头是灯塔 2").assertIsDisplayed()
        assertEquals(4,counters().getInt("search")-before)
        swipeForward("search-list")
        ready { search.results.size == 6 && !search.loading && search.next.isEmpty() }
        ui.onNodeWithText("加载更多结果").assertDoesNotExist()
        swipeForward("search-list")
        ready { !search.loading && search.results.size == 6 && search.next.isEmpty() }
        assertEquals(6,counters().getInt("search")-before)
        report("Swipe pagination requests=2+2+2, no empty probe")
        ui.runOnIdle { model.clearSearch() }
    }

    @Test fun playCompleteSourceWithoutNewLookup() {
        loadFilms()
        ui.runOnIdle {
            model.store.put("decoder","soft")
            model.searchFor("灯塔","")
        }
        ready { !search.loading && search.results.size==2 }
        val before=counters()
        try {
            if (ui.onAllNodesWithTag("direct-sources").fetchSemanticsNodes().isNotEmpty()) {
                ui.onNodeWithContentDescription("播放 · 星海片库").assertIsDisplayed().performClick()
            } else {
                ui.onNodeWithText("2 个源").performClick()
                ui.onNode(hasAnyAncestor(hasTestTag("search-choices")) and hasText("星海片库")).performClick()
                ready { screen==Screen.Detail && detail?.loading==false }
                ui.runOnIdle { model.play(model.currentPlayback(0)) }
            }
            ready { screen==Screen.Player && playback?.film?.name=="海的尽头是灯塔" }
            ui.waitUntil(14000) {
                ui.runOnUiThread { PlaybackService.instance.value?.player?.let { it.currentPosition>1000 && it.isPlaying }==true }
            }
            val service = checkNotNull(PlaybackService.instance.value)
            assertEquals("local-0",model.catalog.find(service.current!!.film.site)?.key)
            assertEquals(36,service.current?.film?.lines?.first()?.episodes?.size)
            assertEquals(before.getInt("search"),counters().getInt("search"))
            assertEquals(before.getInt("detail"),counters().getInt("detail"))
            report("Complete source decoded >1s with 36 episodes, 0 further searches, 0 detail calls")
        } finally {
            ui.runOnIdle { PlaybackService.instance.value?.end(); model.go(Screen.Home) }
        }
    }

    @Test fun filterAndPagePrivateResults() {
        loadFilms()
        val before=counters().getInt("search")
        val history=model.store.string("searches")
        try {
            ui.runOnIdle { model.privacy(true); model.searchFor("灯塔","") }
            ready { search.results.size==2 && !search.loading }
            val site=model.catalog.sites().first { it.key=="local-1" }.hash
            ui.runOnIdle { model.searchFor("灯塔",site) }
            ready { search.results.size==1 && !search.loading }
            assertEquals(site,model.search.results.single().site)
            ui.runOnIdle { model.open(model.search.results.single()) }
            ready { screen==Screen.Detail && detail?.loading==false }
            assertEquals(1,model.detail?.alternatives?.size)
            ui.runOnIdle { model.back(); model.searchFor("灯塔",site,append=true) }
            ready { !search.loading && search.results.size==2 }
            ui.runOnIdle { model.searchFor("灯塔","") }
            ready { !search.loading && search.results.size==3 }
            assertEquals(3,model.search.next[site])
            assertEquals(3,counters().getInt("search")-before)
            ui.runOnIdle { model.searchFor("灯塔","",append=true) }
            ready { !search.loading && search.results.size==5 }
            assertEquals(5,model.search.results.distinctBy { it.identity }.size)
            assertEquals(5,counters().getInt("search")-before)
            ui.runOnIdle { model.go(Screen.Home) }
            assertTrue(model.query.isEmpty() && model.search.results.isEmpty() && model.searchScope.isEmpty())
            ui.runOnIdle { model.searchFor("灯塔","") }
            ready { search.results.size==2 && !search.loading }
            assertEquals(7,counters().getInt("search")-before)
            ui.runOnIdle { model.back() }
            assertTrue(model.query.isEmpty() && model.search.results.isEmpty())
            assertEquals(history,model.store.string("searches"))
            report("Private scope changes and alternate retained, distinct pages 2+1+2, reopen +2, no in-memory or saved history")
        } finally { ui.runOnIdle { model.privacy(false) } }
    }

    @Test fun privateSearchHasNoPriorHistory() {
        val word = "不应显示的历史"
        val original = model.store.string("searches")
        try {
            ui.runOnIdle {
                model.clearSearch()
                model.store.put("searches",org.json.JSONArray().put(word))
                model.store.put("private",true)
                model.go(Screen.Search)
            }
            ready { screen == Screen.Search }
            ui.onNodeWithTag("search-list").assertExists()
            ui.onNodeWithText(word).assertDoesNotExist()
            ui.onNodeWithText("最近搜索").assertDoesNotExist()
            ui.runOnIdle { model.store.put("private",false) }
            ui.waitUntil(5000) { ui.onAllNodesWithText(word).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText(word).assertIsDisplayed()
        } finally {
            ui.runOnIdle {
                model.store.put("searches",original.takeIf { it.isNotBlank() })
                model.store.put("private",false)
            }
        }
    }

    @Test fun automaticRoutesRecoverMissingUrlAtTheMatchingEpisodeOnly() {
        val origin = "http://10.0.2.2:41792"
        ui.runOnIdle {
            preferences.set(model.store,"decoder" to "soft","routes" to "auto")
            model.importSource(live,"""{"sites":[
                {"key":"auto-route","name":"剧场","type":4,"api":"$origin/type4?seed=value","ext":"站点 4 + /"}
            ]}""")
        }
        ready { selected?.key=="auto-route" && !page.loading && page.current.films.isNotEmpty() }
        val source = model.page.current.films.first()
        val film = source.copy(lines=listOf(
            Line("空地址",listOf(Episode("第02集","missing2"))),
            Line("其他集",listOf(Episode("第1集","never-request-this"))),
            Line("剧场",listOf(Episode("第1集","ep_1 +& /"),Episode("第2集","ep_2 +& /")))))
        val prior = counters().getInt("play")
        val start = Playback(film,start=2400)
        try {
            runBlocking { model.catalog.preparePlayback(start,recoverEmpty=false) }
            fail("Manual mode must not switch lines")
        } catch (_: EmptyPlaybackAddress) { }
        assertEquals(prior+1,counters().getInt("play"))
        ui.runOnIdle { model.play(start) }
        ready { screen==Screen.Player && playback?.line==2 && playback?.index==1 }
        val request = requireNotNull(model.playback)
        assertEquals(2400L,request.start)
        assertEquals(2,request.streams.size)
        assertFalse(request.headers.keys.any { it.equals("X-Empty",true) })
        assertTrue(request.stream.contains("/t42/"))
        ui.waitUntil(12_000) {
            ui.runOnUiThread {
                PlaybackService.instance.value?.let {
                    it.player.volume = 0f
                    it.player.currentPosition>3400 && (it.exo?.videoDecoderCounters?.renderedOutputBufferCount ?: 0)>5
                } == true
            }
        }
        assertEquals(prior+3,counters().getInt("play"))
        report("Missing URL: manual stopped after one request. Auto skipped the wrong episode, kept 2400 ms, opened the two correct qualities and decoded video")
    }

    private fun unavailableMedia(code: Int) {
        ui.runOnIdle {
            preferences.set(model.store,"decoder" to "soft","routes" to "auto","engine" to "exo")
            model.importSource(live,"""{"sites":[
                {"key":"http-$code","name":"剧场","type":4,"api":"http://10.0.2.2:41792/type4?seed=value","ext":"站点 4 + /"}
            ]}""")
        }
        ready { selected?.key=="http-$code" && !page.loading && page.current.films.isNotEmpty() }
        val film = model.page.current.films.first().copy(lines=listOf(
            Line("首选",listOf(Episode("第02集","bad$code"))),
            Line("其他集",listOf(Episode("第1集","never-request-this"))),
            Line("空地址",listOf(Episode("第2集","missing2"))),
            Line("剧场",listOf(Episode("第1集","ep_1 +& /"),Episode("第2集","ep_2 +& /")))))
        val prior = counters()
        ui.runOnIdle { model.play(Playback(film,start=2400)) }
        ready { screen == Screen.Player && playback != null }
        ui.waitUntil(16_000) {
            ui.runOnUiThread {
                PlaybackService.instance.value?.let { engine ->
                    engine.player.volume = 0f
                    if (code == 403) engine.failure.isNotBlank()
                    else engine.current?.line == 3 && model.playback?.line == 3 &&
                        engine.player.currentPosition > 3400 && (engine.exo?.videoDecoderCounters?.renderedOutputBufferCount ?: 0)>5
                } == true
            }
        }
        val resolved = requireNotNull(model.playback)
        if (code == 403) {
            assertEquals(0,resolved.line)
            assertTrue(resolved.stream.endsWith("/403.mp4"))
        } else {
            assertEquals(1,resolved.index)
            assertEquals(setOf(0,2),resolved.unavailableLines)
            assertEquals(2400L,resolved.start)
            assertEquals(2,resolved.streams.size)
            assertTrue(resolved.stream.contains("/t42/"))
            assertFalse(resolved.headers.keys.any { it.equals("X-Empty",true) || it.equals("X-First-Only",true) })
        }
        // Wait beyond the automatic redirect delay to catch stale work reopening the original.
        SystemClock.sleep(600)
        val now = counters()
        assertTrue(now.getInt("broken") > prior.getInt("broken"))
        assertEquals(prior.getInt("play") + (if (code == 403) 1 else 3),now.getInt("play"))
        assertEquals(prior.getInt("wrong"),now.getInt("wrong"))
        ui.runOnIdle {
            assertEquals(resolved.line,PlaybackService.instance.value?.current?.line)
            assertEquals(resolved.line,model.playback?.line)
        }
        report("HTTP $code route=${resolved.line} attempts=${now.getInt("play")-prior.getInt("play")} start=${resolved.start} wrong=0")
    }

    @Test fun playerRecovers404AndEmptyWithoutReopeningFailedLines() = unavailableMedia(404)
    @Test fun playerStopsAt403WithoutRequestingAnotherLine() = unavailableMedia(403)

    @Test fun t4PlaybackAndLateResults() {
        val origin = "http://10.0.2.2:41792"
        ui.runOnIdle {
            model.store.put("decoder","soft")
            model.importSource(live,"""{"sites":[
                {"key":"http4","name":"剧场","type":4,"api":"$origin/type4?seed=value","ext":"站点 4 + /"},
                {"key":"fallback","type":1,"api":"$origin/foreign"},
                {"key":"prefix","type":1,"api":"$origin/foreign","playUrl":"json:$origin/playprefix?vid="}
            ]}""")
        }
        ready { selected?.key == "http4" && page.current.films.size == 1 && !page.loading }
        val catalog = model.catalog
        val initial = counters()
        val sites = catalog.sites().associateBy { it.key }
        val film = runBlocking {
            val t4 = sites.getValue("http4")
            val page = catalog.query(t4,CatalogRequest("category","1",1,mapOf("year" to "2026")))
            assertEquals("电影",page.categories.single().name)
            val third = catalog.query(sites.getValue("fallback"),CatalogRequest("detail","3")).films.single()
            assertEquals("3",third.id)
            assertEquals(2,counters().getInt("wrong") - initial.getInt("wrong"))
            val prefix = sites.getValue("prefix")
            val resolved = catalog.preparePlayback(Playback(singleFilm("标识","标识 &+址",prefix.hash)))
            assertTrue(resolved.episode.url.endsWith("/prefix/cinema.mp4"))
            page.films.single()
        }
        assertEquals(2,film.lines.single().episodes.size)
        ui.runOnIdle { model.open(film) }
        ready { detail?.loading == false && detail?.film?.id == "T4-1" }
        ui.runOnIdle { model.play(model.currentPlayback(0)) }
        ui.waitUntil(5000) { counters().getInt("play") > initial.getInt("play") }
        ui.runOnIdle { model.play(model.currentPlayback(1)) }
        ready { screen == Screen.Player && playback?.index == 1 && playback?.stream?.contains("t42") == true }
        assertFalse(model.playback!!.headers.keys.any { it.equals("Cookie",true) })
        assertEquals("Cinema test",model.playback!!.headers["User-Agent"])
        ui.waitUntil(12000) {
            var played = false
            ui.runOnUiThread { played = PlaybackService.instance.value?.player?.currentPosition?.let { it > 1200 } == true }
            played
        }
        val engine = checkNotNull(PlaybackService.instance.value)
        val previous=ui.runOnIdle {
            val item=checkNotNull(engine.current)
            assertEquals(1,item.index)
            assertEquals(listOf("高清原画","节省流量"),item.streams.map { it.name })
            engine.player.pause()
            engine.player.setPlaybackSpeed(1.5f)
            item to engine.player.currentPosition
        }
        val beforeSwitch=counters().getInt("play")
        ui.onNode(hasText("画质") or hasContentDescription("清晰度与音轨") or hasContentDescription("画质")).assertIsDisplayed().performClick()
        ui.onNodeWithText("节省流量").performScrollTo().performClick()
        ui.waitUntil(12_000) {
            ui.runOnUiThread {
                engine.current?.episode?.url?.endsWith("/t42/v240.m3u8")==true && engine.player.playbackState==androidx.media3.common.Player.STATE_READY
            }
        }
        ui.runOnIdle {
            assertFalse(engine.player.playWhenReady)
            assertEquals(1.5f,engine.player.playbackParameters.speed,.01f)
            assertTrue(kotlin.math.abs(engine.player.currentPosition-previous.second)<1500)
            engine.changeStream(previous.first,previous.first.streams.first())
            assertTrue(engine.current?.episode?.url?.endsWith("/t42/v240.m3u8")==true)
            engine.player.play()
        }
        ui.waitUntil(12000) { ui.runOnUiThread { engine.player.currentPosition>previous.second+750 && engine.player.isPlaying } }
        assertEquals(beforeSwitch,counters().getInt("play"))
        ui.runOnIdle {
            assertEquals(1,engine.current?.index)
            assertTrue(engine.advance(-1))
        }
        ready { engine.current?.index == 0 && engine.current?.episode?.url?.contains("t41") == true }
        ui.waitUntil(10000) {
            var progressed = false
            ui.runOnUiThread { progressed = engine.player.currentPosition > 600 && engine.player.isPlaying }
            progressed
        }
        assertEquals(3,counters().getInt("play") - initial.getInt("play"))
        assertTrue(engine.current?.streams?.isEmpty()==true)
        report("T4 typed ext/filter and prefix, paused quality switch, no duplicate lookup, EXO played 2 then 1")
        ui.runOnIdle { engine.end(); model.back() }
    }

    @Test fun slowBrokenAndEmptySitesAreNotFirstLaunch() {
        loadFilms()
        fun switch(key: Int) = ui.runOnIdle { model.select(model.catalog.sites().single { it.key == "local-$key" }) }
        switch(2)
        ready { page.loading }
        ui.onNodeWithTag("vod-empty").assertDoesNotExist()
        switch(1)
        ready { selected?.key == "local-1" && !page.loading && page.current.films.isNotEmpty() }
        val expected = model.selected!!.hash
        val afterOld = android.os.SystemClock.elapsedRealtime() + 3650
        ui.waitUntil(timeoutMillis = 6500) { android.os.SystemClock.elapsedRealtime() >= afterOld }
        assertTrue(model.page.current.films.all { it.site == expected })
        switch(3)
        ready { !page.loading && page.current.films.isEmpty() && page.problem.isBlank() }
        ui.onNodeWithText("这个分类暂时没有影片").assertIsDisplayed()
        ui.onNodeWithTag("vod-empty").assertDoesNotExist()
        switch(4)
        ready { !page.loading && page.problem.isNotBlank() }
        ui.onNodeWithText("重试").assertIsDisplayed()
        ui.onNodeWithText("切换站点").assertIsDisplayed()
        switch(5)
        ready { page.current.films.isNotEmpty() && !page.loading }
        ui.onNodeWithTag("vod-featured").assertIsDisplayed()
        assertTrue(model.page.current.films.all { it.picture.isEmpty() })
        removeFixtures()
        ready { selected == null }
        ui.onNodeWithTag("vod-empty").assertIsDisplayed()
    }
    @Test fun sharedCloudLinkNeverImportsOrStartsWithoutConsent() {
        val raw = "分享文件：https://pan.quark.cn/s/fixture 提取码：z9d2"
        ui.runOnIdle { model.pendingShare = raw }
        ready { pendingShare.isEmpty() && shareInput == raw }
        ui.onNodeWithText("夸克网盘分享").assertIsDisplayed()
        ui.onNodeWithText("查看分享文件").assertHasClickAction()
        ui.onNodeWithText("导入分享的仓库").assertDoesNotExist()
        ui.runOnIdle { model.shareInput = null; model.go(Screen.Cloud) }
        ready { screen == Screen.Cloud }
        ui.onNodeWithText("打开网盘分享").assertIsDisplayed().performClick()
        ready { shareInput == "" }
        ui.onNode(hasSetTextAction()).performTextInput("https://pan.baidu.com/s/1demo")
        ready { shareInput != null }
        ui.onNodeWithText("连接百度网盘").assertHasClickAction()
        ui.runOnIdle {
            model.shareInput = null
            model.go(Screen.Home)
            model.play(Playback(singleFilm("本地验收","https://drive.uc.cn/s/fixture","direct")))
        }
        ready { shareInput?.contains("drive.uc.cn") == true }
        ui.onNodeWithText("用UC 浏览器授权").assertExists()
        ui.onNodeWithContentDescription("返回").performClick()
        ui.onNodeWithText("UC 网盘分享").assertIsDisplayed()
        assertTrue(model.catalog.entries.value.isEmpty())
        assertNull(PlaybackService.instance.value?.current)
        ui.runOnIdle { model.shareInput = null }
        report("Cloud entry: system, cloud page and film all require confirmation, no import or playback")
    }

    @Test fun liveOnlyDoesNotEraseVideoCatalog() {
        loadLive()
        ui.onNodeWithTag("vod-live-only").assertIsDisplayed()
        ui.onNodeWithText("前往直播").assertHasClickAction()
        ui.onNodeWithText("添加点播").assertHasClickAction().performClick()
        ready { screen == Screen.Sources }
        ui.runOnIdle { model.back() }
        ready { screen == Screen.Home }
        loadFilms()
        loadLive()
        assertEquals("local-0",model.selected?.key)
        assertTrue(model.page.current.films.isNotEmpty())
        ui.onNodeWithTag("vod-featured").assertIsDisplayed()
        ui.onNodeWithTag("vod-empty").assertDoesNotExist()
    }
}
