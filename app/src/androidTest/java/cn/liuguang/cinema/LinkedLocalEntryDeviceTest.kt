package cn.liuguang.cinema

import android.os.Build
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.catalog.DirectoryForeground
import cn.liuguang.cinema.catalog.DirectoryTransportDeviceTest
import cn.liuguang.cinema.catalog.componentId
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.link.LinkedLocalEntry
import cn.liuguang.cinema.ui.CinemaTheme
import cn.liuguang.cinema.ui.LocalEntryPrompt
import cn.liuguang.cinema.ui.SpiderActionRequest
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import java.util.UUID

/** Exercise the phone UI and a component's own Activity on an empty AVD.
 * Use a separate in-memory queue. Never create a peer or modify a live session. */
class LinkedLocalEntryDeviceTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val ui = createAndroidComposeRule<MainActivity>()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() {
            assumeTrue(InstrumentationRegistry.getArguments().getString("verifyPhoneEntry") == "1")
            assumeTrue(BuildConfig.DEBUG && Build.FINGERPRINT.contains("sdk") &&
                runner.targetContext.packageName == "cn.liuguang.cinema.qa.debug")
        }
    }).around(ui)

    private fun button(text: String): SemanticsNodeInteraction {
        val matcher = hasText(text) and hasClickAction()
        ui.waitUntil(10_000) {
            ui.onAllNodes(matcher).fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
        }
        return ui.onNode(matcher)
    }

    private fun nativeButton(text: String) = runBlocking {
        withTimeout(12_000) {
            while (true) {
                val root = runner.uiAutomation.rootInActiveWindow
                if (root != null && root.packageName == runner.targetContext.packageName) {
                    val node = root.findAccessibilityNodeInfosByText(text).singleOrNull {
                        it.text?.toString() == text && it.isEnabled && it.isClickable && it.isVisibleToUser
                    }
                    if (node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) break
                }
                delay(85)
            }
        }
    }

    @Test fun cancelDeclineReviewAndConfirmNativeWindow() {
        val host = ui.activity
        val model = host.model
        ui.waitUntil(15_000) { model.ready && DirectoryForeground.available() }
        val catalog = model.catalog
        val store = model.store
        val original = catalog.entries.value
        fun blank() = store.array("repos").length() == 0 && !store.flag("private") &&
            !store.flag("link.enabled") && store.json("link.peer").length() == 0 &&
            Account.read(store).isEmpty() && store.string("bili.session").isEmpty() &&
            store.string("bili.profile").isEmpty() && store.json(SiteAccounts.KEY).length() == 0
        check(original.isEmpty() && blank() && model.spiderAction == null && model.managingSite == null)
        val site = Site("qa-handoff-" + UUID.randomUUID(),"editor","受控目录",3,
            "csp_WindowProbe","https://test.invalid/component.jar")
        val temporary = listOf(Repository(site.source,"受控目录",JSONObject(),listOf(site),emptyList()))
        val denied = "local.directory.denied." + site.componentId
        check(store.string(denied).isEmpty() && store.string(site.componentId).isEmpty())
        val queue = LinkedLocalEntry()
        val session = Any()
        val jobs = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var surface: ComposeView? = null
        fun detach() {
            surface?.let { view ->
                (view.parent as? ViewGroup)?.removeView(view)
                view.disposeComposition()
            }
            surface = null
        }
        check(catalog.entries.compareAndSet(original,temporary))
        try {
            val digest = runBlocking {
                catalog.review(site,DirectoryTransportDeviceTest().archive(41791)).also { catalog.trust(site,it) }
            }
            fun home() = runBlocking { catalog.query(site,CatalogRequest("home")).films.single().id }
            check(home() == "options-1-1")
            val raw = """{"actionId":"ui-window","type":"msg","mark":717,"msg":"请在应用内操作"}"""
            fun offer() = jobs.async {
                queue.offer(session,SpiderActionRequest(site,"播放设置",raw)) { catalog.siteGrant(site) == digest }
            }
            ui.runOnIdle {
                model.go(Screen.Link)
                surface = ComposeView(host).also { view ->
                    view.setContent {
                        CinemaTheme(model) {
                            Column(Modifier.systemBarsPadding()) { LocalEntryPrompt(model,queue) }
                        }
                    }
                    host.addContentView(view,ViewGroup.LayoutParams(-1,-1))
                }
            }
            val cancelled = offer()
            button("查看本站操作").assertIsDisplayed()
            val stale = checkNotNull(queue.pending.value)
            runBlocking { cancelled.cancelAndJoin() }
            ui.onNodeWithText("查看本站操作").assertDoesNotExist()
            check(!queue.take(stale,true) { error("cancelled entry reopened") })
            val declined = offer()
            button("拒绝本次接力").performClick()
            check(runBlocking { withTimeout(5000) { declined.await() } } == LinkedLocalEntry.Receipt.Declined)
            check(model.spiderAction == null && home() == "options-1-1")
            val accepted = offer()
            button("查看本站操作").performClick()
            check(runBlocking { withTimeout(5000) { accepted.await() } } == LinkedLocalEntry.Receipt.Taken)
            ui.runOnIdle {
                detach()
                check(model.spiderAction?.payload == raw && queue.pending.value == null)
            }
            button("在本站继续").performScrollTo().performClick()
            button("取消").performClick()
            check(model.spiderAction?.resume == null && home() == "options-1-1")
            button("在本站继续").performScrollTo().performClick()
            button("继续").performClick()
            nativeButton("打开下一步")
            nativeButton("应用三路读取")
            // The Activity resumes before the component finishes persisting
            // its options. Wait for the UI to observe DirectoryDismissed,
            // which follows Catalog.spiderAction's cache invalidation.
            ui.waitUntil(15_000) { DirectoryForeground.available() && model.spiderAction == null }
            check(home() == "options-3-2") { "native window closed without applying both settings" }
        } finally {
            queue.clear(session)
            jobs.cancel()
            runner.runOnMainSync {
                detach()
                if (model.spiderAction?.site === site) model.dismissSpiderAction()
            }
            runBlocking {
                try {
                    if (catalog.find(site.hash) === site) catalog.revoke(site)
                } finally {
                    store.put(denied,null)
                    check(catalog.entries.compareAndSet(temporary,original))
                    catalog.discardStaging()
                    store.flush()
                }
            }
            check(store.string(site.componentId).isEmpty() && catalog.entries.value.isEmpty() && blank())
        }
    }
}
