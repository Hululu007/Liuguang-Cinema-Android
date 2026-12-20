package cn.liuguang.cinema

import android.os.Build
import android.os.Bundle
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.catalog.DirectoryForeground
import cn.liuguang.cinema.catalog.componentId
import cn.liuguang.cinema.catalog.controlledComponentArchive
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import java.util.UUID

/** An already consented blank, read-only AVD only. Opening a first-party
 * login page is not a successful login. Never scan or submit a credential. */
class SiteLoginPageDeviceTest {
    private val ui = createAndroidComposeRule<MainActivity>()
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val args = InstrumentationRegistry.getArguments()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() {
            assumeTrue(args.getString("siteLoginUi") == "1")
            assumeTrue(BuildConfig.DEBUG && Build.FINGERPRINT.contains("sdk") &&
                runner.targetContext.packageName == "cn.liuguang.cinema.qa.debug")
        }
    }).around(ui)

    private fun report(line: String) {
        runner.sendStatus(0,Bundle().apply { putString("stream","\nQA siteLogin $line\n") })
    }

    private fun awaitNode(matcher: SemanticsMatcher): SemanticsNodeInteraction {
        ui.waitUntil(12_000L) {
            // The native component runs in a second process. The host Compose
            // tree disappears while its Activity owns the foreground.
            ui.onAllNodes(matcher).fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
        }
        return ui.onNode(matcher)
    }

    @Test fun openAndCancelOfficialLoginFromSite() = exercise(false)
    @Test fun scriptAccountDialogRequiresHostLogin() = exercise(true)

    @Test fun retainedNativeCommandAndSeventeenFieldSubmission() = exercise(false,true)

    private fun exercise(script: Boolean, editor: Boolean = false) {
        val model = ui.activity.model
        ui.waitUntil(15_000L) { model.ready && DirectoryForeground.available() }
        val store = model.store
        val catalog = model.catalog
        val original = catalog.entries.value
        fun empty() = !store.flag("private") && Account.read(store).isEmpty() &&
            store.string("bili.session").isBlank() && store.string("bili.profile").isBlank() &&
            store.json(SiteAccounts.KEY).length() == 0
        check(original.isEmpty() && store.array("repos").length() == 0 && empty())
        check(model.managingSite == null && model.spiderAction == null)
        val revision = store.siteAccountRevision.value
        val source = "qa-app-" + UUID.randomUUID()
        val site = if (script) Site(source,"script","受控脚本",3,UzVideoSource.API,
            ext=JSONObject().put("uzType",101).put("script","https://example.org/qa.js").put("webSite","https://example.org/"))
            else if (editor) Site(source,"edit","播放设置",3,"csp_WindowProbe","https://test.invalid/component.jar")
            else Site(source,"login","内置登录复验",3,"csp_ProviderPlayback","https://test.invalid/component.jar")
        check(script == site.script)
        val temporary = listOf(Repository(site.source,"受控目录",JSONObject(),listOf(site),emptyList()))
        val denied = "local.directory.denied." + site.componentId
        check(store.string(denied).isEmpty() && store.string(site.componentId).isEmpty())
        ui.runOnIdle { model.go(Screen.Settings) }
        check(catalog.entries.compareAndSet(original,temporary))
        try {
            val jar = runBlocking {
                val bytes = when {
                    script -> "const getClassList = () => ({data:[]})".toByteArray()
                    editor -> cn.liuguang.cinema.catalog.DirectoryTransportDeviceTest().archive(41791)
                    else -> controlledComponentArchive()
                }
                catalog.review(site,bytes).also { catalog.trust(site,it) }
            }
            check(catalog.siteGrant(site) == jar)
            ui.runOnIdle { model.managingSite = site }
            if (editor) {
                val toggle = hasText("优先使用本站的播放方案") and hasClickAction()
                awaitNode(toggle).performScrollTo().assertIsOn().performClick()
                awaitNode(toggle).assertIsOff()
                check(catalog.hostFilesFirst(site))
                ui.runOnIdle { model.managingSite = null }
                ui.waitForIdle()
                ui.runOnIdle { model.managingSite = site }
                awaitNode(toggle).assertIsOff().performScrollTo().performClick()
                awaitNode(toggle).assertIsOn()
                check(!catalog.hostFilesFirst(site))
                report("routing=toggle restored=true")
                fun home() = runBlocking { catalog.query(site,CatalogRequest("home")).films.single().id }
                check(home() == "options-1-1")
                val command = """{"actionId":"ui-choices","type":"msg","mark":717,"msg":"请在应用内操作"}"""
                ui.runOnIdle {
                    model.managingSite = null
                    model.openSpiderAction(site,"播放设置",command)
                }
                fun button(text: String) = awaitNode(hasText(text) and hasClickAction())
                button("在本站继续").performScrollTo().performClick()
                button("取消").performClick()
                check(home() == "options-1-1" && model.spiderAction?.resume == null)
                report("nativeCard=cancel unchanged=true")
                button("在本站继续").performScrollTo().performClick()
                button("继续").performClick()
                button("改用三路").performScrollTo().performClick()
                awaitNode(hasText("default17") and hasSetTextAction()).performScrollTo().performTextReplacement("line2")
                button("保存").performScrollTo().performClick()
                awaitNode(hasText("线路已由组件写入")).assertExists()
                ui.onNodeWithText("刷新状态").assertDoesNotExist()
                check(home() == "options-3-2")
                report("nativeCard=confirmed submitted=17 finalRow=true saved=true")
                return
            }
            val services = if (script) listOf(LoginSite.BILI,LoginSite.UC,LoginSite.QUARK,LoginSite.BAIDU)
                else LoginSite.entries
            for (service in services) {
                var stage = "list"
                try {
                    fun entry(target: LoginSite) = hasText(target.label) and hasText("本机未登录",substring=true) and hasClickAction()
                    val row = awaitNode(entry(service))
                    if (script) ui.onNode(entry(LoginSite.ALI)).assertDoesNotExist()
                    row.performScrollTo().performClick()
                    stage = "open"
                    val signIn = hasText("使用内置${service.label}登录") and hasClickAction()
                    if (script) {
                        awaitNode(signIn).assertHasClickAction()
                        awaitNode(hasText("脚本不能提交或保存本机账号",substring=true))
                        ui.onNodeWithText("允许提交登录").assertDoesNotExist()
                        ui.onNodeWithText("组件直接复用").assertDoesNotExist()
                        ui.onNodeWithText("同意仅为本站代查").assertDoesNotExist()
                        ui.onNodeWithText("允许代查本站的公开搜索").assertDoesNotExist()
                        ui.onNodeWithText("允许用本机账号播放 B 站官方视频").assertDoesNotExist()
                        check(catalog.siteAccounts.bindings(site,jar).isEmpty() && catalog.siteAccounts.biliConsent(site) == null)
                        awaitNode(hasText("返回账号列表")).performScrollTo().performClick()
                        check(store.siteAccountRevision.value == revision && empty())
                        report("provider=${service.name} script=true hostEntry=true unauthenticated=true unchanged=true")
                        continue
                    }
                    awaitNode(signIn).performScrollTo().performClick()
                    stage = "login"
                    val back = hasContentDescription("返回") and hasAnyAncestor(isDialog()) and hasClickAction()
                    awaitNode(hasText("刷新二维码")).assertHasClickAction()
                    val browser = service.provider?.browser == true
                    val web = browser && args.getString("siteLoginWeb") == "1"
                    if (browser) {
                        val action = awaitNode(hasText("网页登录")).assertHasClickAction()
                        if (web) {
                            stage = "web"
                            action.performScrollTo().performClick()
                            awaitNode(hasText("连接此账号")).assertHasClickAction()
                            awaitNode(back).performClick()
                            awaitNode(hasText("刷新二维码")).assertHasClickAction()
                        }
                    }
                    stage = "cancel"
                    awaitNode(back).performClick()
                    awaitNode(signIn).assertHasClickAction()
                    check(model.managingSite === site && catalog.siteGrant(site) == jar)
                    check(catalog.siteAccounts.status(site,service) == SiteAccess.NATIVE)
                    awaitNode(hasText("返回账号列表")).performScrollTo().performClick()
                    check(store.siteAccountRevision.value == revision && empty())
                    report("provider=${service.name} opened=true web=$web cancelled=true unchanged=true")
                } catch (_: AssertionError) {
                    // Compose's default diagnostics dump the entire UI tree.
                    throw AssertionError("siteLogin provider=${service.name} stage=$stage")
                } catch (_: Exception) {
                    throw AssertionError("siteLogin provider=${service.name} stage=$stage")
                }
            }
        } finally {
            runner.runOnMainSync {
                if (model.spiderAction?.site === site) model.dismissSpiderAction()
                if (model.managingSite === site) model.managingSite = null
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
            check(store.string(site.componentId).isEmpty() && catalog.entries.value.isEmpty() &&
                store.array("repos").length() == 0 && empty() && store.siteAccountRevision.value == revision)
            report("cleaned=true")
        }
    }
}
