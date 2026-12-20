package cn.liuguang.cinema

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.liuguang.cinema.catalog.DirectoryForeground
import cn.liuguang.cinema.catalog.controlledComponentArchive
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.ui.*
import kotlinx.coroutines.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Gallery tests use inert local tickets only. The separate live check polls a
 * newly issued official challenge in memory and never opens a client or exports it. */
class SiteScanDeviceTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val app = runner.targetContext
    private val clients = listOf(LoginSite.UC,LoginSite.BAIDU)
    private fun report(message: String) =
        runner.sendStatus(0,Bundle().apply { putString("stream","\nQA scan $message\n") })

    private suspend fun prepare(flag: String) {
        assumeTrue(InstrumentationRegistry.getArguments().getString(flag) == "1")
        assumeTrue(Build.VERSION.SDK_INT >= 29)
        check(BuildConfig.DEBUG && app.packageName in setOf(
            "cn.liuguang.cinema.sitelinkqa.debug","cn.liuguang.cinema.loginqa.debug"))
        if (!DirectoryForeground.available()) {
            runner.sendStatus(0,Bundle().apply { putString("stream","\nQA foreground-request\n") })
            app.startActivity(Intent(app,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        withTimeout(30_000) { while (!DirectoryForeground.available()) delay(100) }
        report("foreground-ready")
    }

    private fun inert(site: LoginSite,step: Int): LoginCode {
        val key = "local_inert_scan_$step"
        val url = when (site) {
            LoginSite.UC -> "https://su.uc.cn/1_n0ZCv?client_id=381&token=$key"
            LoginSite.BAIDU -> "https://wappass.baidu.com/wp/?qrlogin=1&sign=$key"
            else -> error("Unexpected client")
        }
        return LoginCode.create(site,url,key)
    }

    private suspend fun awaitCleanup(uri: Uri) = withTimeout(6000) {
        while (app.contentResolver.query(uri,arrayOf("_id"),null,null,null)?.use { it.moveToFirst() } == true)
            delay(80)
    }

    @Test fun sameTicketAndNewImage() {
        runBlocking {
            prepare("verifySiteScans")
            for (site in clients) {
                val first = inert(site,1)
                val second = inert(site,2)
                check(!first.directAvailable(app) && !second.directAvailable(app))
                val temporary = QrAlbum.Temporary(app)
                val seen = mutableSetOf<Uri>()
                try {
                    val initial = temporary.prepare(first,"qa-scan",reuse=true).also { seen.add(it) }
                    check(QrReader.readImage(app,initial) == first.content)
                    val same = temporary.prepare(first,"qa-scan",reuse=true).also { seen.add(it) }
                    check(same == initial)
                    check(app.contentResolver.delete(initial,null,null) == 1)
                    val restored = temporary.prepare(first,"qa-scan",reuse=true).also { seen.add(it) }
                    check(QrReader.readImage(app,restored) == first.content)
                    val image = checkNotNull(QrAlbum.bitmap(second))
                    try {
                        val qr = checkNotNull(SiteQr.read(image,site))
                        check(qr.app == site && qr.button == "打开${site.clientName}首页扫码")
                        val next = temporary.prepare(image,"qa-scan",qr.fingerprint).also { seen.add(it) }
                        check(next != restored && QrReader.readImage(app,next) == second.content)
                        awaitCleanup(restored)
                        val again = temporary.prepare(image,"qa-scan",qr.fingerprint).also { seen.add(it) }
                        check(again == next)
                        val stale = runCatching { temporary.prepare(image,"qa-scan","wrong") }
                        check(stale.exceptionOrNull() is UserProblem)
                        check(QrReader.readImage(app,next) == second.content)
                        temporary.clear()
                        awaitCleanup(next)
                        temporary.prepare(first,"qa-scan",reuse=true).also { seen.add(it) }
                    } finally { image.recycle() }
                } finally {
                    temporary.close()
                    seen.forEach { awaitCleanup(it) }
                }
                check(runCatching { temporary.prepare(first,"qa-scan",reuse=true) }.exceptionOrNull() is CancellationException)
                report("service=$site inert=true repeat=true deletedRetry=true next=true cleanup=true")
            }
        }
    }

    @Test fun officialTicketDryRun() {
        runBlocking {
            prepare("verifyOfficialScanTickets")
            for (site in clients) {
                val session = LoginSession(site)
                val code = withTimeout(40_000) { session.start() }
                check(code.site == site && !code.directAvailable(app))
                val bitmap = checkNotNull(QrAlbum.bitmap(code))
                try {
                    val read = checkNotNull(SiteQr.read(bitmap,site))
                    check(read.app == site)
                    check(code.content.isBlank() || read.fingerprint == code.content.sha256())
                } finally { bitmap.recycle() }
                val installed = site.installedClient(app) != null
                val step = withTimeout(40_000) { session.poll() }
                check(step == LoginStep.Waiting || step == LoginStep.Scanned)
                report("service=$site official=true verifiedClient=$installed direct=false readable=true pending=true")
            }
        }
    }

    /** Only inspect the active test sheet's accessibility labels. Never click
     * a client, a permission prompt or a third-party account operation. */
    private fun visible(label: String): Boolean {
        val root = runner.uiAutomation.rootInActiveWindow ?: return false
        if (root.packageName != app.packageName) return false
        val nodes = ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>()
        nodes.add(root)
        var remaining = 240
        while (nodes.isNotEmpty() && remaining-- > 0) {
            val node = nodes.removeFirst()
            if (node.packageName != app.packageName) continue
            if (node.isVisibleToUser &&
                (node.text?.contains(label) == true || node.contentDescription?.contains(label) == true)) return true
            repeat(minOf(node.childCount,48)) { index -> node.getChild(index)?.let(nodes::addLast) }
        }
        return false
    }

    @Test fun controlledScanSheet() {
        runBlocking {
            prepare("verifyScanSheet")
            val host = withContext(Dispatchers.Main) {
                withTimeout(20_000) {
                    var current: MainActivity? = null
                    while (current == null) {
                        current = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                            .filterIsInstance<MainActivity>().singleOrNull { it.model.ready && it.hasWindowFocus() }
                        if (current == null) delay(100)
                    }
                    checkNotNull(current)
                }
            }
            val model = host.model
            val catalog = model.catalog
            check(Account.read(model.store).isEmpty() && model.store.string("bili.session").isBlank())
            check(!model.store.flag("link.enabled") && model.spiderAction == null)
            val unique = java.util.UUID.randomUUID().toString()
            val origin = "https://example.org/qa-$unique.json"
            val source = """{"spider":"https://example.org/qa-$unique.jar","sites":[
                {"key":"qa-$unique","name":"扫码步骤验收","type":3,"api":"csp_ScanStages"}]}"""
            val repo = catalog.import(origin,source,"扫码步骤验收").entries.single()
            try {
                val site = repo.sites.single()
                check(!catalog.authorized(site))
                catalog.trust(site,catalog.review(site,controlledComponentArchive()))
                withContext(Dispatchers.Main) {
                    model.openSpiderAction(site,"UC 测试图","""{"type":"qrcode","qrcode":"local_inert_first",
                        "title":"UC 测试图","step":1,"poll":{"action":"first-status","interval":3500}}""",
                        initialResponse=true)
                }
                suspend fun expect(label: String) {
                    withTimeout(16_000) {
                        while (!visible(label)) delay(120)
                    }
                }
                expect("打开UC 浏览器首页扫码")
                expect("站点二维码")
                report("sheet=first shown=true")
                expect("已识别第一张测试图")
                check(visible("打开UC 浏览器首页扫码"))
                report("sheet=waiting retained=true")
                expect("第 2 次扫码")
                expect("打开百度网盘首页扫码")
                check(!visible("打开UC 浏览器首页扫码"))
                report("sheet=next changed=true")
                expect("第二张测试图已过期")
                check(!visible("站点二维码") && !visible("打开百度网盘首页扫码"))
                report("sheet=expired removed=true")
            } finally {
                withContext(Dispatchers.Main) {
                    if (model.spiderAction?.site === repo.sites.singleOrNull()) model.dismissSpiderAction()
                }
                catalog.remove(repo)
                model.store.flush()
                check(catalog.entries.value.none { it.origin == repo.origin })
                check(!catalog.authorized(repo.sites.single()))
            }
        }
    }
}
