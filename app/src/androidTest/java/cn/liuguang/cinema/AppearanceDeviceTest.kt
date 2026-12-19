package cn.liuguang.cinema

import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.Appearance
import cn.liuguang.cinema.data.TextSizes
import cn.liuguang.cinema.player.DanmakuStyle
import java.io.File
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Runs on the disposable offline emulator profile. Never capture a physical phone. */
class AppearanceDeviceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val args get() = InstrumentationRegistry.getArguments()
    private fun report(text: String) = runner.sendStatus(0,Bundle().apply { putString("stream","\nQA $text\n") })

    private fun snap(name: String) {
        if (args.getString("saveGuestFrames") != "1") return
        val bitmap = ui.onRoot().captureToImage().asAndroidBitmap()
        val scaled = Bitmap.createScaledBitmap(bitmap,432,432*bitmap.height/bitmap.width,true)
        val out = File(runner.targetContext.cacheDir,"appearance-frames").apply { mkdirs() }
        try {
            File(out,"$name.png").outputStream().use { check(scaled.compress(Bitmap.CompressFormat.PNG,100,it)) }
        } finally {
            if (scaled !== bitmap) scaled.recycle()
            bitmap.recycle()
        }
    }

    private fun visible(tag: String): SemanticsNodeInteraction {
        ui.onNodeWithTag("settings-list").performScrollToNode(hasTestTag(tag))
        return ui.onNodeWithTag(tag).performScrollTo().assertIsDisplayed()
    }

    private fun progress(tag: String) = ui.onNodeWithTag(tag).fetchSemanticsNode()
        .config[SemanticsProperties.ProgressBarRangeInfo]

    private fun adjust(tag: String, value: Float) {
        visible(tag)
        assertEquals(0,progress(tag).steps)
        ui.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.SetProgress) { check(it(value)) }
        ui.waitForIdle()
    }

    @Test fun continuousSizeAndSystemPair() {
        assumeTrue(args.getString("appearanceQA") == "1")
        check(BuildConfig.BUILD_TYPE == "debug" && Build.HARDWARE == "ranchu" &&
            runner.targetContext.packageName == "cn.liuguang.cinema.qa.debug")
        val model = ui.activity.model
        ui.waitUntil(18000) { model.ready }
        val vault = model.store
        ui.runOnIdle {
            check(model.catalog.entries.value.isEmpty())
            model.tilt = false
            model.appearance = "system"
            model.go(Screen.Settings)
        }
        visible("theme-summerLight").performClick()
        visible("theme-summerNight").performClick()
        ui.runOnIdle {
            check(model.appearance == "system")
            check(vault.string(Appearance.DARK) == "summerNight" && vault.string(Appearance.LIGHT) == "summerLight")
        }
        visible("theme-system")
        snap("themes")
        ui.onNodeWithTag("theme-system").performClick()
        visible("theme-classicDark").performClick()
        ui.runOnIdle { check(model.appearance == "classicDark") }
        visible("theme-system").performClick()
        ui.runOnIdle { check(model.appearance == "system" && model.systemDark == "summerNight" && model.systemLight == "summerLight") }
        report("system-pair=ok")
        visible("font-sample")
        val scale = visible("font-scale")
        val start = model.textScale
        val before = scale.fetchSemanticsNode().boundsInWindow
        val previous = vault.revision.value
        scale.performTouchInput {
            down(center)
            moveTo(Offset(width*.62f,center.y))
            moveTo(Offset(width*.8f,center.y))
        }
        ui.waitForIdle()
        val mid = progress("font-scale").current
        val after = scale.fetchSemanticsNode().boundsInWindow
        assertEquals(start,model.textScale,0f)
        assertEquals(previous,vault.revision.value)
        assertEquals(before,after)
        check(mid > start*100+5)
        report("live-preview=ok current=$mid anchor=${after.center.y} writes=0")
        scale.performTouchInput { up() }
        ui.waitForIdle()
        assertEquals(mid/100f,model.textScale,.0001f)
        assertEquals(model.textScale,TextSizes.scale(vault.string("scale")),0f)
        adjust("font-scale",115.37f)
        assertEquals(1.1537f,model.textScale,.0001f)
        visible("font-sample")
        snap("font")
        ui.onNodeWithText("输入百分比").performScrollTo().performClick()
        val decimal = ui.onNodeWithTag("font-percent")
        decimal.performScrollTo().assertIsDisplayed().performTextReplacement("126")
        ui.onNodeWithTag("apply-font-percent").assertIsNotEnabled()
        decimal.performTextReplacement("104.75")
        decimal.assertTextContains("104.75")
        ui.onNodeWithTag("apply-font-percent").assertIsEnabled().assertIsDisplayed().performClick()
        ui.waitForIdle()
        assertEquals(1.0475f,model.textScale,.0001f)
        report("custom-percent=ok")
        val baseline = model.textScale
        val rev = vault.revision.value
        val slider = visible("font-scale")
        slider.performTouchInput {
            down(center)
            moveTo(Offset(width*.78f,center.y))
            moveTo(Offset(width*.89f,center.y))
        }
        ui.waitForIdle()
        check(progress("font-scale").current > baseline*100 + 4)
        slider.performTouchInput { cancel() }
        ui.waitForIdle()
        report("cancel saved=${model.textScale} current=${progress("font-scale").current} writes=${vault.revision.value-rev}")
        assertEquals(baseline,model.textScale,0f)
        assertEquals(100f*baseline,progress("font-scale").current,.001f)
        assertEquals(rev,vault.revision.value)
        adjust("font-scale",125f)
        ui.runOnIdle { model.appearance = "summerNight" }
        visible("font-sample")
        snap("night")
        ui.runOnIdle { check(model.back()); model.go(Screen.Caption) }
        fun verify(tag: String,value: Float) {
            adjust(tag,value)
            val saved = DanmakuStyle.read(vault)
            report("setting=$tag shown=${progress(tag).current} stored=${saved.size},${saved.alpha},${saved.advanceMs}")
            assertEquals(24.37f,saved.size,.0001f)
        }
        verify("dm-size",24.37f)
        verify("dm-opacity",66.2f)
        verify("dm-time",-1234f)
        val style = DanmakuStyle.read(vault)
        assertEquals(24.37f,style.size,.0001f)
        assertEquals(169,style.alpha)
        assertEquals(-1234,style.advanceMs)
        visible("dm-size")
        snap("comments")
        ui.onNodeWithTag("topic-Caption-subtitles").performClick()
        adjust("subtitle-size",20.75f)
        assertEquals(20.75f,TextSizes.subtitle(vault.string("subSize")),.0001f)
        snap("subtitle")
        report("fractional-sizes=ok")
        ui.runOnIdle {
            check(model.back())
            model.go(Screen.Settings)
        }
        visible("font-scale")
        assertEquals(125f,progress("font-scale").current,.001f)
        ui.onNodeWithText("恢复默认").performScrollTo().performClick()
        ui.waitForIdle()
        assertEquals(1f,model.textScale,0f)
        report("size-reset=ok")
    }
}
