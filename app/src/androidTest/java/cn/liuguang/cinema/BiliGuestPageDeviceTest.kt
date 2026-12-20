package cn.liuguang.cinema

import android.os.Bundle
import android.os.SystemClock
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.liuguang.cinema.catalog.DirectoryForeground
import cn.liuguang.cinema.data.BiliDirectory
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Host foregrounds the already consented, account-free phone through the
 * launcher. Only the real app UI and public lists are used, no login or write. */
class BiliGuestPageDeviceTest {
    @get:Rule val ui = createEmptyComposeRule()
    private val runner = InstrumentationRegistry.getInstrumentation()
    private fun report(message: String) {
        runner.sendStatus(0,Bundle().apply { putString("stream","\nQA $message\n") })
    }

    private fun host(): MainActivity {
        report("foreground-request")
        val end = SystemClock.elapsedRealtime()+25_000L
        var active: MainActivity? = null
        while (active == null && SystemClock.elapsedRealtime() < end) {
            runner.runOnMainSync {
                active = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<MainActivity>().firstOrNull { it.hasWindowFocus() && it.model.ready }
            }
            if (active == null) SystemClock.sleep(100)
        }
        check(DirectoryForeground.available())
        report("foreground-ready")
        return requireNotNull(active)
    }

    private fun shown(matcher: SemanticsMatcher) =
        ui.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()
    private fun waitFor(matcher: SemanticsMatcher) {
        ui.waitUntil(25_000) { shown(matcher) }
    }

    @Test fun discoverRankSearchAndHistory() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("biliGuestUi")=="1")
        check(BuildConfig.DEBUG && runner.targetContext.packageName in setOf(
            "cn.liuguang.cinema.inventoryqa.debug","cn.liuguang.cinema.sitelinkqa.debug","cn.liuguang.cinema.transportqa.debug"))
        val activity = host()
        val model = activity.model
        check(model.store.string("bili.session").isBlank() && !model.store.flag("private"))
        var stage = "discovery"
        var verification = false
        try {
            runner.runOnMainSync { model.go(Screen.Bili) }
            waitFor(hasTestTag("bili-video"))
            report("biliGuest popular=true")
            stage = "top"
            ui.onNodeWithTag("bili-discovery").performTouchInput { swipeUp() }
            waitFor(hasTestTag("feed-top"))
            ui.onNodeWithTag("feed-top").performClick()
            waitFor(hasText("全站排行"))
            report("biliGuest returnToTop=true")
            stage = "ranking"
            ui.onNodeWithText("全站排行").performClick()
            ui.waitForIdle()
            waitFor(hasTestTag("bili-video"))
            report("biliGuest ranking=true")
            stage = "search"
            ui.onNodeWithTag("bili-search").performTextInput("科普")
            ui.onNodeWithTag("bili-search").performImeAction()
            waitFor(hasText("综合搜索 · 科普"))
            ui.waitUntil(30_000) { shown(hasTestTag("bili-video")) || shown(hasText(BiliDirectory.verification)) }
            verification = shown(hasText(BiliDirectory.verification))
            report("biliGuest search=${!verification} verification=$verification")
            if (verification) {
                stage = "openVerification"
                ui.onNodeWithText("前往验证").performClick()
                waitFor(hasText("B 站官方验证"))
                ui.onNodeWithText("我已完成验证").assertIsDisplayed()
                stage = "cancelVerification"
                ui.onNodeWithText("取消").performClick()
                ui.waitUntil(8_000) { !shown(hasText("B 站官方验证")) }
                waitFor(hasText("综合搜索 · 科普"))
                check(shown(hasText("前往验证")) && model.biliVerification == null)
                report("biliGuest verificationOpened=true cancelled=true searchRetained=true")
            }
            stage = "history"
            ui.onNodeWithText("观看记录").performClick()
            waitFor(hasText("仅本机",substring=true))
            report("biliGuest localHistory=true")
            stage = "settings"
            ui.onNodeWithContentDescription("播放偏好").performClick()
            waitFor(hasText("哔哩哔哩播放偏好"))
            report("biliGuest preferencePanel=true")
        } catch (_: Throwable) {
            throw AssertionError("Bili guest page unavailable stage=$stage")
        } finally {
            runner.runOnMainSync { activity.finish() }
        }
        assumeTrue("Bili search requires user verification",!verification)
    }
}
