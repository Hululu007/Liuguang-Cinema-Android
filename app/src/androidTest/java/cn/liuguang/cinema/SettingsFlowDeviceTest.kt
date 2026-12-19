package cn.liuguang.cinema

import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.LayoutMode
import cn.liuguang.cinema.ui.SettingsDirectory
import java.io.File
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** A clean AOSP tablet shows its system tutorial over the first immersive screen.
 * Limit this to the known tutorial in the disposable emulator profile. */
internal fun dismissGuestTutorial(activity: MainActivity, wait: (() -> Boolean) -> Unit, report: (String) -> Unit) {
    check(BuildConfig.DEBUG && activity.packageName.endsWith(".debug") &&
        Build.FINGERPRINT.contains("sdk"))
    val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
    val info = automation.serviceInfo
    val initial = info.flags
    try {
        info.flags = initial or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        automation.serviceInfo = info
        val start = android.os.SystemClock.elapsedRealtime()
        while (android.os.SystemClock.elapsedRealtime()-start < 4700) {
            for (window in automation.windows) {
                val root = window.root ?: continue
                if (root.packageName?.toString() !in setOf("com.android.systemui","android")) continue
                if (root.findAccessibilityNodeInfosByText("Viewing full screen").isEmpty()) continue
                val button = root.findAccessibilityNodeInfosByText("Got it").singleOrNull { it.isClickable } ?: continue
                check(button.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK))
                wait { automation.windows.none { it.id==window.id } }
                wait { activity.hasWindowFocus() }
                report("Dismissed the AOSP full screen tutorial")
                return
            }
            android.os.SystemClock.sleep(60)
        }
        report("No system tutorial found, window packages=" + automation.windows.map { it.root?.packageName }.distinct())
    } finally {
        info.flags = initial
        automation.serviceInfo = info
    }
}

/** Run separately on the small, phone, tablet and TV fixtures. Only the
 * empty, disposable guest may export a frame. No permission is granted. */
class SettingsFlowDeviceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val args get() = InstrumentationRegistry.getArguments()
    private val model get() = ui.activity.model
    private fun report(text: String) = runner.sendStatus(0,Bundle().apply { putString("stream","\nQA $text\n") })

    private fun snap(name: String) {
        if (args.getString("screens") != "1") return
        ui.waitForIdle()
        // Compose can be idle one rendered frame before the window surface.
        ui.mainClock.advanceTimeBy(400)
        ui.waitForIdle()
        runner.waitForIdleSync()
        val img = checkNotNull(runner.uiAutomation.takeScreenshot())
        val w = if (img.height > img.width) 432 else 860
        val out = Bitmap.createScaledBitmap(img,w,img.height*w/img.width,true)
        try {
            val folder = File(ui.activity.getExternalFilesDir(null),"settings").apply { mkdirs() }
            File(folder,"$name.png").outputStream().use { check(out.compress(Bitmap.CompressFormat.PNG,100,it)) }
        } finally {
            if (out !== img) out.recycle()
            img.recycle()
        }
    }

    private fun press(code: Int) {
        ui.waitUntil(5000) { ui.runOnUiThread { ui.activity.hasWindowFocus() } }
        runner.sendKeyDownUpSync(code)
        ui.waitForIdle()
        if (code != KEYCODE_BACK) {
            val focused = ui.onAllNodes(isFocused()).fetchSemanticsNodes().firstOrNull()
            val tag = focused?.config?.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.TestTag)
            report("key=$code focused=$tag bounds=${focused?.boundsInRoot} owner=${ui.activity.hasWindowFocus()}")
        }
    }

    private fun tag(page: Screen,id: String) = "topic-${page.name}-$id"
    private fun open(page: Screen, group: String? = null) {
        ui.runOnIdle { model.openSetting(page,group) }
        ui.waitUntil(6000) { model.screen == page && model.settingsTarget == null }
        ui.waitForIdle()
    }

    private fun legible(name: String, title: String) {
        val all = mutableListOf<TextLayoutResult>()
        val matcher = hasAnyAncestor(hasTestTag(name)) and hasText(title)
        ui.onNode(matcher,useUnmergedTree=true).assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(all) }
        val text = all.single()
        val message = "$name size=${text.size} lines=${text.lineCount} glyphs=${text.getLineRight(0)} " +
            "overflow=${text.didOverflowWidth}/${text.didOverflowHeight}"
        // Compose can report fractional horizontal overflow on intrinsic
        // widths. Verify actual glyph positions, every line and the last glyph.
        assertFalse(message,text.didOverflowHeight)
        assertEquals(message,title.length,text.getLineEnd(text.lineCount-1,visibleEnd=true))
        for (i in 0 until text.lineCount) {
            assertFalse(message,text.isLineEllipsized(i))
            assertTrue(message,text.getLineLeft(i) >= -1f && text.getLineRight(i) <= text.size.width + 1f)
        }
    }

    @Test fun visitEachGroupAndReturnToMine() {
        val mode = LayoutMode.read(args.getString("settingsMode") ?: "")
        assumeTrue(mode!=LayoutMode.Auto)
        check(BuildConfig.DEBUG && ui.activity.packageName=="cn.liuguang.cinema.qa.debug" &&
            Build.FINGERPRINT.contains("sdk"))
        ui.waitUntil(18000) { model.ready }
        val screen = ui.activity.resources.configuration
        check(model.catalog.entries.value.isEmpty() && !model.store.flag("link.enabled"))
        val before = ui.runOnIdle { model.layoutMode to model.textScale }
        val scale = if (args.getString("enlarge")=="1") 1.25f else 1f
        ui.runOnIdle {
            model.layoutMode = mode
            model.textScale = scale
            model.go(Screen.Mine)
        }
        report("mode=$mode width=${screen.screenWidthDp} height=${screen.screenHeightDp} scale=$scale")
        try {
            if (mode == LayoutMode.Tv) {
                ui.onNodeWithTag("tv-room").assertIsDisplayed()
                ui.waitForIdle()
                dismissGuestTutorial(ui.activity,{
                    ui.waitUntil(5000) { ui.runOnUiThread(it) }
                    ui.waitForIdle()
                },::report)
                ui.waitUntil(5000) { ui.runOnUiThread { ui.activity.hasWindowFocus() } }
            }
            snap("mine")
            val split = mode == LayoutMode.Tablet || mode == LayoutMode.Tv
            val pages = listOf(Screen.PlayerSettings,Screen.Settings,Screen.Caption,Screen.Data,Screen.SystemAdapt,Screen.Ai)
            var count = 0
            for (page in pages) {
                open(page)
                val groups = SettingsDirectory.topics(page)
                val first = tag(page,groups.first().id)
                val nav = ui.onNodeWithTag(first).assertIsSelected().assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                val list = ui.onNodeWithTag("settings-list").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                if (split) assertTrue("navigation must be left of content $nav $list",nav.right <= list.left+1)
                else assertTrue("tabs must be above content $nav $list",nav.bottom <= list.top+1)
                if (mode==LayoutMode.Tv && page==Screen.PlayerSettings) {
                    snap("navigation")
                    ui.onNodeWithTag(first).assertIsFocused()
                    press(KEYCODE_DPAD_DOWN)
                    ui.onNodeWithTag(tag(page,"picture")).assertIsFocused().assertIsNotSelected()
                    press(KEYCODE_DPAD_CENTER)
                    ui.onNodeWithTag(tag(page,"picture")).assertIsSelected()
                    press(KEYCODE_DPAD_RIGHT)
                    ui.onNode(isFocused() and hasAnyAncestor(hasTestTag("settings-list"))).assertExists()
                    press(KEYCODE_DPAD_LEFT)
                    ui.onNodeWithTag(tag(page,"picture")).assertIsFocused()
                }
                for (group in groups) {
                    val name = tag(page,group.id)
                    val tab = ui.onNodeWithTag(name)
                    tab.performClick()
                    ui.waitForIdle()
                    tab.assertIsSelected().assertIsDisplayed()
                    if (page==Screen.PlayerSettings && group.id=="common") snap("first")
                    legible(name,if (split) group.title else group.label)
                    ui.onNodeWithTag("settings-list").assertIsDisplayed()
                    if (page==Screen.PlayerSettings && group.id in setOf("picture","control") ||
                        page==Screen.Settings && group.id=="daily" ||
                        page==Screen.Data && group.id=="storage") snap("${page.name}-${group.id}")
                    if (page==Screen.Settings && group.id=="network") {
                        val listNode = ui.onNodeWithTag("settings-list")
                        listNode.performScrollToNode(hasText("预读参数"))
                        ui.onNodeWithText("并发连接数").assertDoesNotExist()
                        ui.onNodeWithText("预读参数").performScrollTo().performClick()
                        ui.onNodeWithText("并发连接数").performScrollTo().assertIsDisplayed()
                        ui.onNodeWithText("预读分块大小（MB）").performScrollTo().assertIsDisplayed()
                        ui.onNodeWithText("启用预读加速").performScrollTo().performClick()
                        ui.onNodeWithText("预读参数").assertDoesNotExist()
                        ui.onNodeWithText("并发连接数").assertDoesNotExist()
                        ui.onNodeWithText("启用预读加速").performClick()
                        ui.onNodeWithText("预读参数").performScrollTo().assertIsDisplayed()
                    }
                    count++
                }
                report("visited=$page total=$count")
                press(KEYCODE_BACK)
                ui.waitUntil(5000) { model.screen == Screen.Mine }
            }
            open(Screen.PlayerSettings,"network")
            ui.onNodeWithTag(tag(Screen.PlayerSettings,"network")).assertIsSelected().assertIsDisplayed()
            ui.onNodeWithText("线路播放").assertIsDisplayed()
            press(KEYCODE_BACK)
            assertEquals(Screen.Mine,model.screen)
            open(Screen.Settings,"daily")
            ui.onNodeWithTag("settings-filter").performTextReplacement("弱网")
            ui.onNodeWithText("常用播放设置").performScrollTo().performClick()
            ui.onNodeWithTag(tag(Screen.PlayerSettings,"common")).assertIsSelected()
            ui.onNodeWithTag("settings-list").performScrollToNode(hasText("弱网优化"))
            ui.onNodeWithText("弱网优化").performScrollTo().assertIsDisplayed()
            report("mode=$mode topics=$count deepLink=ok")
        } finally {
            ui.runOnIdle {
                model.go(Screen.Home)
                model.layoutMode = before.first
                model.textScale = before.second
            }
        }
    }
}
