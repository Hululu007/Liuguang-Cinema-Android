package cn.liuguang.cinema

import android.os.SystemClock
import android.webkit.WebView
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import androidx.lifecycle.viewModelScope
import cn.liuguang.cinema.data.BiliDirectory
import cn.liuguang.cinema.data.BiliVerificationNeeded
import cn.liuguang.cinema.data.Site
import cn.liuguang.cinema.link.LinkedBiliReview
import cn.liuguang.cinema.link.LinkedPrivacy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Exercise the actual search button, official verification WebView and dismissal.
 * Only the input error state is controlled. No login, challenge solution or success is simulated. */
class VerificationDeviceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val model by lazy { ui.activity.model }

    @Test fun searchChallengeOpensAndCancels() = exercise(false)

    @Test fun rendererLossAllowsRetryWithoutLosingSearch() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("terminateOwnRenderer") == "1")
        assumeTrue(android.os.Build.VERSION.SDK_INT >= 29 && android.os.Build.HARDWARE in setOf("ranchu","goldfish"))
        exercise(true)
    }

    @Test fun disconnectDismissesAnOpenReviewAndRejectsThePreviousCallback() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("verifyDialog") == "1")
        check(BuildConfig.DEBUG && ui.activity.packageName.endsWith(".debug"))
        ui.waitUntil(16_000) { model.ready }
        check(!model.store.flag("private") && model.store.string("bili.session").isEmpty())
        val jobs = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val review = LinkedBiliReview()
        val old = Any()
        val fresh = Any()
        var resumed = false
        try {
            assertTrue(review.offer(jobs,old,"公开课","",LinkedPrivacy(emptySet())) { true })
            val notice = requireNotNull(review.pending.value)
            val request = ui.runOnIdle {
                model.go(Screen.Link)
                model.startBiliVerification(notice.query,notice.video,valid={ review.current(notice) },
                    changes=review.pending) { resumed = true }
                checkNotNull(model.biliVerification)
            }
            ui.waitUntil(8_000) { ui.onAllNodesWithText("我已完成验证").fetchSemanticsNodes().size == 1 }
            review.clear(old)
            assertTrue(review.offer(jobs,fresh,"公开课","",LinkedPrivacy(emptySet())) { true })
            review.clear(old)
            ui.waitUntil(8_000) { model.biliVerification == null &&
                ui.onAllNodesWithText("我已完成验证").fetchSemanticsNodes().isEmpty() }
            ui.runOnIdle {
                assertFalse(resumed)
                assertFalse(model.verificationCurrent(request))
                assertTrue(review.current(requireNotNull(review.pending.value)))
                assertTrue(model.store.string("bili.session").isEmpty())
            }
        } finally {
            review.clear(old)
            review.clear(fresh)
            jobs.cancel()
        }
    }

    @Test fun changingPageModeThenInvalidatingTheOperationCannotResumeIt() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("verifyDialog") == "1")
        check(BuildConfig.DEBUG && ui.activity.packageName.endsWith(".debug"))
        check(!model.store.flag("private") && model.store.string("bili.session").isEmpty())
        val keyword = "公开课"
        var resumed = false
        ui.runOnIdle {
            model.go(Screen.Search)
            model.query = keyword
            model.startBiliVerification(keyword,valid={ model.query == keyword }) { resumed = true }
        }
        ui.waitUntil(8_000) { ui.onAllNodesWithText("电脑版").fetchSemanticsNodes().size == 1 }
        val original = ui.runOnIdle { checkNotNull(model.biliVerification) }
        ui.onNodeWithText("电脑版").performClick()
        ui.onNodeWithText("手机版").assertIsDisplayed().performClick()
        ui.onNodeWithContentDescription("刷新页面").performClick()
        ui.runOnIdle {
            assertSame(original,model.biliVerification)
            model.query = "新的搜索"
        }
        ui.waitUntil(5_000) { model.biliVerification == null }
        ui.runOnIdle {
            assertFalse(resumed)
            assertFalse(model.verificationCurrent(original))
            assertTrue(model.store.string("bili.session").isEmpty())
            assertEquals("新的搜索",model.query)
        }
    }

    private fun exercise(rendererTest: Boolean) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("verifyDialog") == "1")
        check(BuildConfig.DEBUG && ui.activity.packageName.endsWith(".debug"))
        ui.waitUntil(16_000) { model.ready }
        check(!model.store.flag("private") && model.store.string("bili.session").isEmpty())
        val keyword = "纪录片"
        ui.runOnIdle {
            model.go(Screen.Search)
            model.query = keyword
            model.searchScope = ""
            val selected = Site("https://example.org/fixture","demo","受控验证",3,"https://example.org/demo.js")
            val initial = SearchState(keyword,revision=model.catalog.generation.value)
            val batch = SearchBatch(model.viewModelScope,initial,listOf(selected),mutableMapOf(),1,
                query={ _,_,_ -> throw BiliVerificationNeeded() },publish={ model.search=it })
            model.startSearchBatch(batch,false,emptyMap())
        }
        repeat(2) {
            val open = ui.onNodeWithText("到 B 站验证")
            ui.waitUntil(8_000) { ui.onAllNodesWithText("到 B 站验证").fetchSemanticsNodes().size == 1 }
            open.performScrollTo().performTouchInput { click() }
            ui.waitUntil(8_000) { model.biliVerification != null }
            ui.onNodeWithText("我已完成验证").assertIsDisplayed()
            SystemClock.sleep(if(it==0) 2_800L else 800L)
            var stale: (() -> Unit)? = null
            if (rendererTest && it == 0) {
                // Only this fresh AVD's test WebView, never the user's browser or device.
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    onView(isAssignableFrom(WebView::class.java)).check { view, error ->
                        if (error != null) throw error
                        check((view as WebView).webViewRenderProcess?.terminate() == true)
                    }
                    ui.waitUntil(8_000) {
                        ui.onAllNodesWithText("重新打开").fetchSemanticsNodes().size == 1
                    }
                    ui.onNodeWithText("重新打开").performClick()
                    SystemClock.sleep(1_200)
                    onView(isAssignableFrom(WebView::class.java)).check { view, error ->
                        if (error != null) throw error
                        val web = view as WebView
                        check(web.webViewRenderProcess != null)
                        val client = web.webViewClient
                        // Exercise the same client before and after dismissal. No
                        // network is issued and no provider response is supplied.
                        val page = object : android.webkit.WebResourceRequest {
                            override fun getUrl() = android.net.Uri.parse("https://www.bilibili.com/")
                            override fun getMethod() = "GET"
                            override fun getRequestHeaders() = emptyMap<String,String>()
                            override fun isForMainFrame() = true
                            override fun hasGesture() = true
                            override fun isRedirect() = false
                        }
                        assertFalse(client.shouldOverrideUrlLoading(web,page))
                        assertNull(client.shouldInterceptRequest(web,page))
                        stale = {
                            assertTrue(client.shouldOverrideUrlLoading(web,page))
                            assertNotNull(client.shouldInterceptRequest(web,page))
                        }
                    }
                }
            }
            ui.onNodeWithText("取消").performClick()
            ui.waitUntil(5_000) { model.biliVerification == null }
            ui.runOnIdle {
                if (rendererTest && it == 0) checkNotNull(stale).invoke()
                assertEquals(Screen.Search,model.screen)
                assertEquals(keyword,model.query)
                assertEquals(BiliDirectory.verification,model.search.problem)
                assertEquals(SearchPhase.Verify,model.search.sites.values.single().phase)
                assertTrue(model.store.string("bili.session").isEmpty())
            }
        }
    }
}
