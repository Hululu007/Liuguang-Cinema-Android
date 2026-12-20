package cn.liuguang.cinema

import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.LayoutMode
import cn.liuguang.cinema.ui.Daylight
import cn.liuguang.cinema.ui.FeedContinuation
import cn.liuguang.cinema.ui.FeedNavigation
import cn.liuguang.cinema.ui.Layout
import cn.liuguang.cinema.ui.LocalDaylight
import cn.liuguang.cinema.ui.LocalLayout
import cn.liuguang.cinema.ui.rememberFeed
import cn.liuguang.cinema.ui.tvConfirm
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** The viewport and input handling run in a real Compose window. The test
 * intentionally has no catalog, account, server, disk data or network. */
class FeedDeviceTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val runner = InstrumentationRegistry.getInstrumentation()

    @Before fun optIn() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("feed") == "1")
        check(BuildConfig.DEBUG && runner.targetContext.packageName.endsWith(".debug"))
    }
    private fun key(code: Int) {
        runner.sendKeyDownUpSync(code)
        runner.waitForIdleSync()
        ui.waitForIdle()
    }

    @Test fun shortPageSwipesOnceAndNeverOpensOrRepeatsDuringLoading() {
        var calls = 0
        var clicks = 0
        var next by mutableStateOf<Int?>(2)
        var busy by mutableStateOf(false)
        ui.setContent {
            val grid = rememberLazyGridState()
            val feed = rememberFeed(grid)
            Box(Modifier.size(220.dp,180.dp)) {
                LazyVerticalGrid(GridCells.Fixed(1),Modifier.fillMaxSize().testTag("short").then(feed.input),grid) {
                    item { Text("单行",Modifier.fillMaxWidth().height(170.dp).clickable { clicks++ }) }
                }
                FeedNavigation(feed,next,busy,television=false) { calls++; busy = true }
            }
        }
        fun swipe() {
            ui.onNodeWithTag("short").performTouchInput { swipeUp() }
            ui.waitForIdle()
        }
        ui.onNodeWithContentDescription("回到顶部").assertDoesNotExist()
        ui.runOnIdle { assertEquals(0,calls) }
        swipe()
        ui.runOnIdle { assertEquals(1,calls) }
        swipe()
        ui.runOnIdle { assertEquals(1,calls); next=3; busy=false }
        ui.waitForIdle()
        swipe()
        ui.runOnIdle { assertEquals(2,calls); next=null; busy=false }
        ui.waitForIdle()
        swipe()
        ui.runOnIdle { assertEquals(2,calls); assertEquals(0,clicks) }
    }

    @Test fun remoteCanAdvanceAnEmptyFilteredPageWithoutActivatingAnything() {
        val themes = runner.targetContext.assets.open("tokens.json").bufferedReader().use { JSONObject(it.readText()) }
        val day = Daylight(themes.getJSONObject("themes").getJSONObject("classicLight"),"classicLight")
        val layout = Layout(960.dp,540.dp,LayoutMode.Tv,true,"中")
        var next by mutableStateOf<String?>("a")
        val calls = mutableListOf<String>()
        ui.setContent {
            CompositionLocalProvider(LocalLayout provides layout,LocalDaylight provides day) {
                val grid = rememberLazyGridState()
                val feed = rememberFeed(grid)
                Box(Modifier.size(324.dp,168.dp)) {
                    LazyVerticalGrid(GridCells.Fixed(1),Modifier.fillMaxSize().then(feed.input),grid) {
                        item { FeedContinuation("本页没有匹配的媒体",feed) }
                    }
                    FeedNavigation(feed,next=next) {
                        val cursor = checkNotNull(next)
                        calls.add(cursor)
                        next = if (cursor == "a") "b" else null
                    }
                }
                LaunchedEffect(Unit) { withFrameNanos { }; feed.anchor.requestFocus() }
            }
        }
        ui.onNodeWithText("按下方向键继续浏览",substring=true).assertIsFocused()
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        ui.runOnIdle { assertTrue(calls.isEmpty()) }
        key(KeyEvent.KEYCODE_DPAD_DOWN)
        ui.runOnIdle { assertEquals(listOf("a"),calls) }
        key(KeyEvent.KEYCODE_DPAD_DOWN)
        key(KeyEvent.KEYCODE_DPAD_DOWN)
        ui.runOnIdle { assertEquals(listOf("a","b"),calls) }
    }

    @Test fun emptyPageThroughLoadingRestoresFocusUnlessUserMovedAway() {
        val themes = runner.targetContext.assets.open("tokens.json").bufferedReader().use { JSONObject(it.readText()) }
        val day = Daylight(themes.getJSONObject("themes").getJSONObject("classicLight"),"classicLight")
        val layout = Layout(960.dp,540.dp,LayoutMode.Tv,true,"中")
        var page by mutableIntStateOf(1)
        var busy by mutableStateOf(false)
        var opens = 0
        var calls = 0
        ui.setContent {
            CompositionLocalProvider(LocalLayout provides layout,LocalDaylight provides day) {
                val grid = rememberLazyGridState()
                val feed = rememberFeed(grid)
                Column {
                    Text("切换筛选",Modifier.width(324.dp).height(60.dp).focusable())
                    Box(Modifier.size(324.dp,156.dp)) {
                        LazyVerticalGrid(GridCells.Fixed(1),Modifier.fillMaxSize().then(feed.input),grid) {
                            when {
                                busy -> item("busy") { Text("正在翻页") }
                                page < 4 -> item("empty-$page") { FeedContinuation("空页 $page",feed) }
                                else -> item("card") {
                                    Text("可观看",Modifier.fillMaxWidth().height(70.dp).clickable { opens++ })
                                }
                            }
                        }
                        FeedNavigation(feed,next=if (page < 4) page+1 else null,loading=busy) {
                            calls++
                            busy=true
                        }
                    }
                }
                LaunchedEffect(Unit) { withFrameNanos { }; feed.anchor.requestFocus() }
            }
        }
        fun complete(next: Int) {
            ui.runOnIdle { page=next; busy=false }
            ui.waitForIdle()
        }
        ui.onNodeWithText("空页 1",substring=true).assertIsFocused()
        key(KeyEvent.KEYCODE_DPAD_DOWN)
        ui.onNodeWithText("正在翻页").assertIsDisplayed()
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        key(KeyEvent.KEYCODE_DPAD_DOWN)
        complete(2)
        ui.onNodeWithText("空页 2",substring=true).assertIsFocused()
        key(KeyEvent.KEYCODE_DPAD_DOWN)
        key(KeyEvent.KEYCODE_DPAD_UP)
        ui.onNodeWithText("切换筛选").assertIsFocused()
        complete(3)
        ui.onNodeWithText("切换筛选").assertIsFocused()
        key(KeyEvent.KEYCODE_DPAD_DOWN)
        ui.onNodeWithText("空页 3",substring=true).assertIsFocused()
        key(KeyEvent.KEYCODE_DPAD_DOWN)
        complete(4)
        ui.onNodeWithText("可观看").assertIsFocused()
        ui.runOnIdle { assertEquals(3,calls); assertEquals(0,opens) }
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        ui.runOnIdle { assertEquals(1,opens) }
    }

    @Test fun canceledEmptyContinuationCanRetrySameCursorOnNewPress() {
        val themes = runner.targetContext.assets.open("tokens.json").bufferedReader().use { JSONObject(it.readText()) }
        val day = Daylight(themes.getJSONObject("themes").getJSONObject("classicLight"),"classicLight")
        val layout = Layout(960.dp,540.dp,LayoutMode.Tv,true,"中")
        var next by mutableStateOf<Int?>(2)
        var allowed = false
        val attempts = mutableListOf<Int>()
        ui.setContent {
            CompositionLocalProvider(LocalLayout provides layout,LocalDaylight provides day) {
                val grid = rememberLazyGridState()
                val feed = rememberFeed(grid)
                Column {
                    Text("筛选条件",Modifier.width(324.dp).height(60.dp).focusable())
                    Box(Modifier.size(324.dp,156.dp)) {
                        LazyVerticalGrid(GridCells.Fixed(1),Modifier.fillMaxSize().then(feed.input),grid) {
                            if (next != null) item { FeedContinuation("暂无匹配",feed) }
                            else item { Text("本页结果",Modifier.focusable()) }
                        }
                        FeedNavigation(feed,next=next) {
                            attempts.add(checkNotNull(next))
                            // A final check on the screen may cancel the
                            // request without changing either cursor or busy.
                            if (allowed) next=null
                        }
                    }
                }
                LaunchedEffect(Unit) { withFrameNanos { }; feed.anchor.requestFocus() }
            }
        }
        ui.onNodeWithText("暂无匹配",substring=true).assertIsFocused()
        key(KeyEvent.KEYCODE_DPAD_DOWN)
        ui.mainClock.advanceTimeBy(650)
        ui.onNodeWithText("暂无匹配",substring=true).assertIsFocused()
        ui.runOnIdle { assertEquals(listOf(2),attempts); allowed=true }
        key(KeyEvent.KEYCODE_DPAD_UP)
        ui.onNodeWithText("筛选条件").assertIsFocused()
        key(KeyEvent.KEYCODE_DPAD_DOWN)
        ui.onNodeWithText("暂无匹配",substring=true).assertIsFocused()
        ui.runOnIdle { assertEquals(listOf(2),attempts) }
        key(KeyEvent.KEYCODE_DPAD_DOWN)
        ui.onNodeWithText("本页结果").assertIsFocused()
        ui.runOnIdle { assertEquals(listOf(2,2),attempts) }
    }

    @Test fun shortHorizontalShelfOnlyPagesOnForwardInput() {
        var next by mutableIntStateOf(2)
        var clicks = 0
        ui.setContent {
            val input = LocalInputModeManager.current
            val first = remember { FocusRequester() }
            val row = rememberLazyListState()
            val feed = rememberFeed(row,horizontal=true)
            Box(Modifier.size(320.dp,104.dp)) {
                LazyRow(Modifier.fillMaxSize().then(feed.input),row) {
                    items(2) { index ->
                        Text("卡片 $index",Modifier.size(120.dp,88.dp)
                            .then(if (index==0) Modifier.focusRequester(first) else Modifier)
                            .clickable { clicks++ })
                    }
                }
                FeedNavigation(feed,next=next,television=true,minimumItems=2) { next++ }
            }
            LaunchedEffect(Unit) {
                // The real TvNavigation enters keyboard mode before requesting
                // a clickable shelf card. A previous touch test can leave the
                // emulator in touch mode, where clickable alone rejects focus.
                input.requestInputMode(InputMode.Keyboard)
                withFrameNanos { }
                first.requestFocus()
            }
        }
        ui.onNodeWithText("卡片 0").assertIsFocused()
        ui.mainClock.advanceTimeBy(500)
        ui.runOnIdle { assertEquals(2,next) }
        key(KeyEvent.KEYCODE_DPAD_RIGHT)
        ui.onNodeWithText("卡片 1").assertIsFocused()
        ui.mainClock.advanceTimeBy(500)
        ui.runOnIdle { assertEquals(3,next) }
        key(KeyEvent.KEYCODE_DPAD_LEFT)
        ui.onNodeWithText("卡片 0").assertIsFocused()
        ui.runOnIdle { assertEquals(3,next); assertEquals(0,clicks) }
    }

    @Test fun losingWindowFocusCancelsHeldOk() {
        var dialog by mutableStateOf(false)
        var opens = 0
        var holds = 0
        ui.setContent {
            val first = remember { FocusRequester() }
            Text("原操作",Modifier.focusRequester(first).tvConfirm(true,"button",{ opens++ }) { holds++ }.focusable())
            if (dialog) Dialog({ dialog=false }) { Text("其他窗口") }
            LaunchedEffect(Unit) { withFrameNanos { }; first.requestFocus() }
        }
        ui.onNodeWithText("原操作").assertIsFocused()
        val stamp = android.os.SystemClock.uptimeMillis()
        fun send(action: Int) {
            ui.runOnIdle {
                ui.activity.dispatchKeyEvent(KeyEvent(stamp,android.os.SystemClock.uptimeMillis(),action,
                    KeyEvent.KEYCODE_DPAD_CENTER,0,0,-1,0,0,android.view.InputDevice.SOURCE_DPAD))
            }
        }
        send(KeyEvent.ACTION_DOWN)
        ui.runOnIdle { dialog=true }
        ui.onNodeWithText("其他窗口").assertIsDisplayed()
        ui.waitUntil(3000) { ui.runOnUiThread { !ui.activity.hasWindowFocus() } }
        ui.mainClock.advanceTimeBy(android.view.ViewConfiguration.getLongPressTimeout().toLong()+300L)
        ui.runOnIdle { dialog=false }
        ui.waitUntil(3000) { ui.runOnUiThread { ui.activity.hasWindowFocus() } }
        send(KeyEvent.ACTION_UP)
        ui.runOnIdle { assertEquals(0,opens); assertEquals(0,holds) }
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        ui.runOnIdle { assertEquals(1,opens); assertEquals(0,holds) }
    }

    @Test fun restoredPositionDoesNotLoadAndFloatingActionReturnsToStart() {
        var requests = 0
        lateinit var list: LazyListState
        ui.setContent {
            list = rememberLazyListState(32)
            val feed = rememberFeed(list)
            Box(Modifier.size(248.dp,178.dp)) {
                LazyColumn(Modifier.fillMaxSize().then(feed.input),list) {
                    items(35) { Text("行 $it",Modifier.fillMaxWidth().height(56.dp)) }
                }
                FeedNavigation(feed,next=2,television=false) { requests++ }
            }
        }
        ui.onNodeWithContentDescription("回到顶部").assertIsDisplayed().performClick()
        ui.waitForIdle()
        ui.onNodeWithContentDescription("回到顶部").assertDoesNotExist()
        ui.runOnIdle {
            assertEquals(0,requests)
            assertEquals(0,list.firstVisibleItemIndex)
            assertEquals(0,list.firstVisibleItemScrollOffset)
        }
    }

    @Test fun remoteClosesDialogThenReturnsToFirstFocusableRowBeforeExiting() {
        var requests = 0
        var exits = 0
        var dialog by mutableStateOf(false)
        lateinit var list: LazyListState
        ui.setContent {
            list = rememberLazyListState()
            val feed = rememberFeed(list)
            val first = remember { FocusRequester() }
            BackHandler { exits++ }
            Box(Modifier.size(248.dp,172.dp)) {
                LazyColumn(Modifier.fillMaxSize().then(feed.input),list) {
                    items(12) { index ->
                        Text("行 $index",Modifier.fillMaxWidth().height(56.dp)
                            .then(if (index == 0) Modifier.focusRequester(first) else Modifier).focusable())
                    }
                }
                FeedNavigation(feed,next=2,enabled=!dialog,television=true) { requests++ }
            }
            if (dialog) Dialog({ dialog=false }) { Text("弹层") }
            LaunchedEffect(Unit) { withFrameNanos { }; first.requestFocus() }
        }
        ui.onNodeWithText("行 0").assertIsFocused()
        repeat(11) { key(KeyEvent.KEYCODE_DPAD_DOWN) }
        ui.onNodeWithText("行 11").assertIsFocused()
        ui.onNodeWithContentDescription("回到顶部").assertDoesNotExist()
        ui.runOnIdle { assertEquals(1,requests); assertTrue(list.canScrollBackward); dialog=true }
        ui.onNodeWithText("弹层").assertIsDisplayed()
        key(KeyEvent.KEYCODE_BACK)
        ui.onNodeWithText("弹层").assertDoesNotExist()
        ui.runOnIdle { assertTrue(list.canScrollBackward); assertEquals(0,exits) }
        key(KeyEvent.KEYCODE_BACK)
        ui.onNodeWithText("行 0").assertIsFocused()
        ui.runOnIdle { assertFalse(list.canScrollBackward); assertEquals(0,exits) }
        key(KeyEvent.KEYCODE_BACK)
        ui.runOnIdle { assertEquals(1,exits); assertEquals(1,requests) }
    }
}
