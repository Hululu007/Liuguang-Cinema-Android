package cn.liuguang.cinema

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlin.math.abs
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Deterministic screenshots of the offline guest UI only. Never capture a phone or a login. */
class NavigationRenderTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val model by lazy { ui.activity.model }
    private fun report(summary: String) =
        runner.sendStatus(0,Bundle().apply { putString("stream","\nQA $summary\n") })

    private fun snap(name: String): Bitmap {
        val image = ui.onRoot().captureToImage().asAndroidBitmap()
        try {
            if (InstrumentationRegistry.getArguments().getString("saveGuestFrames") == "1") {
                val folder = File(runner.targetContext.cacheDir,"motion-frames")
                folder.mkdirs()
                val preview = Bitmap.createScaledBitmap(image,432,432*image.height/image.width,true)
                try {
                    File(folder,"$name.png").outputStream().use { check(preview.compress(Bitmap.CompressFormat.PNG,100,it)) }
                } finally {
                    if (preview !== image) preview.recycle()
                }
            }
            return Bitmap.createScaledBitmap(image,270,270*image.height/image.width,true)
        } finally { if (image.width != 270) image.recycle() }
    }

    // A second horizontal cut just below the radius used to be visible on all three
    // light covers. Estimate the header location from the first transition to the body.
    private fun seam(screen: Screen) {
        val page = snap(screen.name)
        try {
            fun row(y: Int) = (10 until page.width-10 step 3).map { x ->
                val c = page.getPixel(x,y)
                (Color.red(c)+Color.blue(c)+Color.green(c))/3
            }.sorted().let { it[it.size/2] }
            val split = (page.height/7 until page.height*2/3).firstOrNull { y ->
                row(y-2) < 155 && row(y) > 196 && row(y+2) > 196
            } ?: error("No cover boundary on $screen")
            val radius = (24*page.width/ui.activity.resources.configuration.screenWidthDp).coerceAtLeast(7)
            val jumps = (split+radius-3..split+radius+4).map { y -> abs(row(y+1)-row(y)) }
            report("cover=$screen y=$split radius=$radius jumps=${jumps.joinToString()}")
            check(jumps.max() <= 4) { "Band below $screen" }
        } finally { page.recycle() }
    }

    private fun delta(a: Bitmap,b: Bitmap): Int {
        var different = 0
        for (y in 35 until a.height-45 step 2) for (x in 2 until a.width-2 step 2) {
            val p = a.getPixel(x,y)
            val q = b.getPixel(x,y)
            if (abs(Color.red(p)-Color.red(q))+abs(Color.green(p)-Color.green(q))+abs(Color.blue(p)-Color.blue(q)) > 30)
                different++
        }
        return different
    }

    @Test fun controlsStayClearOfBars() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("renderQA") == "1")
        check(BuildConfig.BUILD_TYPE == "debug" && runner.targetContext.packageName == "cn.liuguang.cinema.qa.debug" &&
            android.os.Build.HARDWARE == "ranchu")
        ui.waitUntil(20000) { model.ready }
        ui.runOnIdle { model.go(Screen.Mine) }
        ui.waitForIdle()
        SystemClock.sleep(850)
        // A prepared preferences page must be absent from accessibility and input.
        ui.onNodeWithTag("settings-filter").assertDoesNotExist()
        ui.onNodeWithContentDescription("查找设置").performClick()
        ui.waitForIdle()
        val decor = ui.activity.window.decorView
        val bar = androidx.core.view.ViewCompat.getRootWindowInsets(decor)!!.getInsets(
            androidx.core.view.WindowInsetsCompat.Type.systemBars() or androidx.core.view.WindowInsetsCompat.Type.displayCutout())
        val title = ui.onNodeWithText("查找设置").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        val close = ui.onNodeWithContentDescription("关闭").assertHasClickAction().assertIsDisplayed()
        val box = close.fetchSemanticsNode().boundsInWindow
        report("sheet status=${bar.top} top=${title.top} close=${box.top} right=${decor.width-box.right}")
        check(title.top >= bar.top && box.top >= bar.top && box.right <= decor.width - bar.right + 1f)
        close.performClick()
        ui.waitForIdle()
        ui.onNodeWithText("查找设置").assertDoesNotExist()
        ui.onNodeWithText(Screen.Settings.title).performClick()
        ui.onNodeWithTag("settings-filter").assertIsDisplayed().assertIsNotFocused()
        ui.runOnIdle { model.back() }
        ui.waitForIdle()
        ui.onNodeWithTag("settings-filter").assertDoesNotExist()
        ui.runOnIdle { model.go(Screen.Cloud) }
        ui.onNodeWithContentDescription("添加账号").performClick()
        ui.onNodeWithText("添加网盘账号").assertIsDisplayed()
        ui.onNodeWithContentDescription("关闭").performClick()
        ui.waitForIdle()
        ui.onNodeWithText("添加网盘账号").assertDoesNotExist()
        ui.runOnIdle { check(model.screen == Screen.Cloud && model.back() && model.screen == Screen.Mine) }
    }

    @Test fun coversAndReturn() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("renderQA") == "1")
        check(BuildConfig.DEBUG && runner.targetContext.packageName == "cn.liuguang.cinema.qa.debug" &&
            android.os.Build.HARDWARE == "ranchu")
        ui.waitUntil(20000) { model.ready }
        ui.runOnIdle {
            check(model.catalog.entries.value.isEmpty())
            model.appearance = "classicLight"
            model.tilt = false
        }
        for (page in listOf(Screen.Home,Screen.Live,Screen.Library,Screen.Mine)) {
            ui.runOnIdle { model.go(page) }
            ui.waitForIdle()
            SystemClock.sleep(700)
            if (page != Screen.Mine) seam(page)
        }
        val base = snap("mine-before")
        ui.mainClock.autoAdvance = false
        try {
            ui.onNodeWithText(Screen.Settings.title).performClick()
            ui.mainClock.advanceTimeBy(580)
            check(model.screen == Screen.Settings)
            snap("settings-open").recycle()
            ui.runOnUiThread { model.back() }
            val changes = mutableListOf<Int>()
            var last = 0
            for (ms in listOf(32,96,144,176,208,224,240,256,272,288,304,320,368,512)) {
                ui.mainClock.advanceTimeBy((ms-last).toLong())
                last = ms
                val shot = snap("back-$ms")
                changes += delta(base,shot)
                shot.recycle()
            }
            report("return-deltas=${changes.joinToString()}")
            check(model.screen == Screen.Mine)
            check(changes.first() > 1000)
            check(changes.last() < 350) { "Parent content changed on return" }
            check(changes.drop(2).zipWithNext().all { (a,b) -> b <= a+550 }) { "Reappearing content at end of return" }
            ui.runOnUiThread { model.go(Screen.Home) }
            ui.mainClock.advanceTimeBy(112)
            snap("tab-quarter").recycle()
            ui.mainClock.advanceTimeBy(96)
            snap("tab-end").recycle()
            ui.mainClock.advanceTimeBy(320)
            check(model.screen == Screen.Home)
        } finally {
            ui.mainClock.autoAdvance = true
            base.recycle()
        }
    }
}
