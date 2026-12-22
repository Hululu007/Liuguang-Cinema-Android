package cn.liuguang.cinema

import android.content.ContextWrapper
import android.os.Build
import android.os.Bundle
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.catalog.DirectoryForeground
import cn.liuguang.cinema.catalog.componentId
import cn.liuguang.cinema.catalog.DirectoryGesture
import cn.liuguang.cinema.catalog.DirectoryPlayerProbe
import cn.liuguang.cinema.catalog.DirectoryGapProblem
import cn.liuguang.cinema.catalog.DirectoryReadProblem
import cn.liuguang.cinema.catalog.ScriptBundle
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.catalog.WebMediaObserver
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import cn.liuguang.cinema.catalog.requiresDirectory
import cn.liuguang.cinema.catalog.settingsDirectory
import cn.liuguang.cinema.ui.SpiderActionParser
import cn.liuguang.cinema.ui.SpiderActionRequest
import cn.liuguang.cinema.ui.requiresClient
import org.json.JSONObject
import org.json.JSONArray
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.junit.Assume.assumeTrue
import org.junit.Test

/** inspect is static. scenarios is opt-in and requires a disposable debug installation. */
class DirectoryInventoryDeviceTest {
    @Test fun journey() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("journey")=="1")
        val app=InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.DEBUG && inventoryGuest(app.packageName) && args.getString("physicalQa")=="1")
        val urls=if (args.getString("importSources")=="1") inputs(app) else null
        InventoryJourney().run(urls)
    }

    private fun inputs(app: android.content.Context): List<String> {
        val input = File(app.cacheDir,"qa-configs.txt")
        return try {
            requireFixturePackage()
            input.readLines().map(String::trim).filter(String::isNotEmpty).also { urls ->
                check(urls.size in 1..12 && urls.all { it.web() })
            }
        } finally {
            if (BuildConfig.DEBUG && (Build.HARDWARE == "ranchu" || inventoryGuest(app.packageName)))
                check(!input.exists() || input.delete()) { "Temporary input not removed" }
        }
    }

    private fun requireFixturePackage() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.DEBUG && app.packageName.endsWith(".debug"))
        if (Build.HARDWARE == "ranchu") return
        check(InstrumentationRegistry.getArguments().getString("physicalQa") == "1" &&
            inventoryGuest(app.packageName))
        val vault = Vault(app)
        check(vault.array("repos").length() == 0 && Account.read(vault).isEmpty() &&
            !vault.flag("link.enabled") && vault.string("bili.session").isBlank())
    }

    // Use the worker's closed fault code. Free text can contain e.g. advice
    // to check the device ABI even when the only evidence is an empty pipe.
    private fun reason(error: Exception): String {
        if (error is DirectoryReadProblem) return "DIRECTORY " + error.fault.name
        return (error as? UserProblem)?.message?.takeIf {
            it.matches(Regex("[\u4e00-\u9fff A-Za-z0-9，。·（）]{1,80}"))
        }.orEmpty()
    }

    // Read at most the ELF header, and only report ABI counts. No component
    // code is executed by this check. Never print a filename or an identifier.
    private fun librarySummary(file: File): String {
        val counts = sortedMapOf<String,Int>()
        val library = Regex("""[^\p{C}/\\]+\.so(?:\.\d+)*""",RegexOption.IGNORE_CASE)
        java.util.zip.ZipFile(file).use { zip ->
            for (entry in zip.entries().asSequence().take(12000)) {
                if (entry.isDirectory || !library.matches(entry.name.substringAfterLast('/'))) continue
                val bytes = ByteArray(20)
                val header = zip.getInputStream(entry).use {
                    runCatching { java.io.DataInputStream(it).readFully(bytes) }.isSuccess
                }
                val abi = if (!header || bytes[0] != 127.toByte() || bytes[1] != 69.toByte() ||
                    bytes[2] != 76.toByte() || bytes[3] != 70.toByte()) "data"
                else when (bytes[18].toInt() and 255) {
                    183 -> "arm64"
                    40 -> "arm32"
                    62 -> "x64"
                    3 -> "x86"
                    else -> "other"
                }
                counts[abi] = 1+(counts[abi] ?: 0)
            }
        }
        return counts.entries.joinToString(",") { it.key+"-"+it.value }.ifEmpty { "none" }
    }

    // A failed JNI lookup can mean either a missing class or a class in the
    // wrong loader. Count only exact public class definitions, without
    // installing, executing, exporting, or logging any component contents.
    private fun classAvailability(file: File, name: String): String {
        val descriptor = "L${name.replace('.','/')};".toByteArray()
        var budget = 96 * 1024 * 1024
        var parts = 0
        var hits = 0
        java.util.zip.ZipFile(file).use { zip ->
            for (entry in zip.entries().asSequence().take(12000)) {
                if (!Regex("""classes\d*\.dex""").matches(entry.name)) continue
                require(++parts <= 12 && entry.size in 112L..budget.toLong())
                val dex = zip.getInputStream(entry).use { it.bounded(budget) }
                budget -= dex.size
                val data = java.nio.ByteBuffer.wrap(dex).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                require(data.getInt(0) == 0x0a786564 && data.getInt(40) == 0x12345678)
                fun index(at: Int, size: Int, n: Int): Int {
                    val count = data.getInt(at)
                    val start = data.getInt(at + 4)
                    require(n in 0 until count && start in 0..dex.size && count <= (dex.size-start)/size)
                    return data.getInt(start + size*n)
                }
                val count = data.getInt(96)
                require(count in 0..65536)
                for (i in 0 until count) {
                    val type = index(96,32,i)
                    val string = index(64,4,type)
                    var start = index(56,4,string)
                    for (offset in 0..4) {
                        if (dex[start++].toInt() >= 0) break
                        require(offset < 4)
                    }
                    if (start + descriptor.size < dex.size && dex[start+descriptor.size].toInt() == 0 &&
                        descriptor.indices.all { dex[start+it] == descriptor[it] }) hits++
                }
            }
        }
        return "parts-$parts,definitions-$hits"
    }

    // Classify the wire format without copying a host, path, token or script
    // into the device log. A loopback route is never opened by this diagnostic.
    private fun mediaKind(value: Any?): String {
        if (value is JSONArray) return (0 until minOf(4,value.length())).joinToString(",") {
            mediaKind(value.opt(it).takeUnless { child -> child is JSONArray })
        }
        if (value is JSONObject) return "object"
        val raw = (value as? String)?.trim()?.take(16384).orEmpty()
        if (raw.isEmpty()) return "empty"
        val flags = listOf("https://","http://","proxy://","127.0.0.1","localhost",":0/",":-1/","/proxy","?do=",
            "/m3u8","?url=","http%3A","https%3A",".m3u8",".mp4",".flv","//","\\"," ","|","@","#","\n","%","$","{")
            .filter { raw.contains(it,true) }.joinToString("") { it.replace("\n","line") }
        val form = when {
            raw.web() -> if (Net.isPublicEndpoint(raw)) "public" else "private"
            raw.startsWith("http",true) -> "http"
            raw.startsWith("aHR0") -> "url64"
            raw.matches(Regex("[0-9a-fA-F]{64,}")) -> "hex"
            raw.matches(Regex("[a-zA-Z0-9/+=_-]{64,}")) -> "opaque"
            raw.any { it.isISOControl() } -> "control"
            else -> "other"
        }
        return "$form.$flags"
    }

    private fun shape(raw: String): String {
        val doc = runCatching { JSONObject(raw) }.getOrNull()
        val fields = listOf("url","urls","data","result","parse","jx","playUrl","header","msg","message","action","type","image","qr","code",
            "list","classes","class","videos","vod_id","vod_name","vod_list","actionId","vod_play_url")
            .filter { doc?.has(it) == true }.joinToString(",")
        val url = doc?.opt("url")
        val text = (url as? String)?.trim().orEmpty()
        val address = text.toHttpUrlOrNull()
        val path = address?.encodedPath.orEmpty().lowercase()
        val route = when {
            address == null -> "none"
            Net.publicEndpoint(address) -> "public"
            address.host !in setOf("127.0.0.1","localhost","::1") -> "private"
            address.port == 9997 && path == "/m3u8" && address.querySize == 1 &&
                address.queryParameterName(0) == "url" -> "playlist"
            path == "/proxy" && address.encodedQuery?.startsWith("do=")==true -> "proxy"
            path == "/proxy" -> "otherProxy"
            path.startsWith("/proxy/") -> "proxyPath"
            else -> "loopback"
        }
        val hostPort = when {
            text.startsWith("http://127.0.0.1:0/") || text.startsWith("http://localhost:0/") -> "virtual"
            address?.port in 9978..9999 -> "tv"
            else -> "other"
        }
        val suffix = path.substringAfterLast('.', "").takeIf { it in setOf(
            "html","htm","png","jpg","gif","jpeg","svg","webp","json","mp4","m3u8","mpd","flv","ts","php","js","css"
        ) }.orEmpty()
        val message = doc?.optString("msg").orEmpty().ifBlank { doc?.optString("message").orEmpty() }
        val hints = listOf("会员","登录","扫码","授权","验证","超时","错误","失败","限制","过期","解析","播放","更新","网盘",
            "配置","绑定","账户","账号","开启","cookie","token","Cookie","Token","权限","余额","不支持","未开通","禁用","无法","客户端","版本")
            .filter(message::contains).joinToString(",")
        val inspect = when (url) {
            is JSONArray -> (0 until minOf(12,url.length())).map { url.optString(it).toHttpUrlOrNull() }.filterNotNull()
            else -> listOfNotNull(address)
        }.firstOrNull()
        val page = if (inspect?.host?.let { it == "bilibili.com" || it.endsWith(".bilibili.com") } == true) {
            val parts = inspect.pathSegments
            val keys = listOf("p","cid","bvid","aid","ep_id","season_id").filter { it in inspect.queryParameterNames }
            val root = parts.firstOrNull()?.takeIf { it in listOf("video","bangumi","medialist","read","activity") } ?: "other"
            val id = parts.lastOrNull { it.isNotBlank() }?.take(2)?.takeIf { it in listOf("BV","av","ss","ep") } ?: "other"
            " official=$root/$id fields=" + keys.joinToString(",")
        } else if (inspect?.host == "127.0.0.1" || inspect?.host == "localhost") {
            val parts = inspect.pathSegments
            val location = parts.firstOrNull()?.takeIf { it in listOf("play","file","video","media","api","proxy","music","audio","hls","vod","live") } ?: "other"
            val form = when (inspect.port) { 9978 -> "sdk"; 9997 -> "playlist"; in 10000..65535 -> "dynamic"; else -> "lower" }
            val keys = listOf("do","url","id","type","path","key","file","quality","name","index","flag","action").filter { it in inspect.queryParameterNames }
            " local=$location parts=${parts.size} portType=$form args=${inspect.querySize} named=" + keys.joinToString(",")
        } else ""
        val kind = when {
            url is JSONArray -> "array"
            url is JSONObject -> "object"
            url !is String -> "none"
            url.isBlank() -> "blank"
            url.web() -> "http"
            url.startsWith("proxy://") -> "proxy"
            text.startsWith("{") -> "json"
            text.startsWith("[") -> "list"
            text.startsWith("toast:",true) -> "message"
            text.startsWith("push:",true) -> "push"
            text.startsWith("action:",true) -> "action"
            text.startsWith("magnet:",true) -> "magnet"
            text.startsWith("intent:",true) -> "intent"
            text.startsWith("http",true) -> "malformed"
            text.startsWith("/") -> "path"
            text.contains("https://",true) || text.contains("http://",true) -> "embedded"
            text.startsWith("aHR0c") -> "base64url"
            else -> "other"
        }
        val pairs = text.substringAfter("/proxy?do=","").split('&').take(24)
        val command = pairs.first().takeIf { it.matches(Regex("[a-zA-Z0-9._-]{1,64}")) }
        val mode = when {
            command == null -> "unknown"
            command in setOf("play","proxy","video","m3u8","hls","file","parse","vod","push","web","live","ts","url","media") -> command
            else -> "literal"
        }
        val args = listOf("url","type","site","token","ext","id","data","name","header","key","sign","do","action","path")
            .filter { name -> pairs.drop(1).any { it.startsWith("$name=") } }
        val marker = address?.port?.takeIf { it in 9978..9999 && route == "proxy" } ?: 0
        val argument = pairs.drop(1).firstOrNull { it.startsWith("url=") }?.substringAfter("url=")?.take(8192)
        val structure = argument?.let {
            val decoded = runCatching { java.net.URLDecoder.decode(it.replace("+","%2B"),"UTF-8") }.getOrNull()
            " payload=" + mediaKind(decoded) + " size=" + (decoded?.length ?: 0)
        }.orEmpty()
        val valid = pairs.first().isNotEmpty() && cn.liuguang.cinema.catalog.LocalProxyEndpoint.split().route(text) != text
        val form = if (pairs.first().isEmpty()) "" else " op=$mode argc=${pairs.size-1} args=${args.joinToString(",")} base=$marker$structure conforms=$valid"
        return "len=${raw.length} fields=$fields kind=$kind login=${SpiderActionParser.detectLoginSite(raw)?.name}$form$page" +
            " route=$route port=$hostPort suffix=$suffix urlChars=${text.length} headers=${doc?.optJSONObject("header")?.length()} rows=${doc?.optJSONArray("list")?.length()} hints=$hints format=${mediaKind(url)}"
    }

    // Explicitly selected, view-only groups in a guest profile. No site id,
    // remote command, field, caption or account text leaves this process.
    private val menuTypes = mapOf(
        "source" to Regex("播放源管理|线路管理|播放源设置|线路设置|资源管理|源管理"),
        "magnet" to Regex("磁力管理|磁力设置|磁力配置"),
        "download" to Regex("下载管理|下载设置|下载配置"),
        "parallel" to Regex("(?:(?:网盘|云盘)?(?:下载|播放|并发|加速)?)?线程(?:数|设置|配置)?|并发设置|缓冲设置"),
        "settings" to Regex("(?:网盘|云盘|播放|系统|应用|更多|其他|其它|高级|基本|个人|播放器|常规|基础|工具|功能|全局|本地|综合|通用)?(?:设置|配置)")
    )
    private fun menuKind(value: String): String {
        val caption = value.takeIf { it.length <= 64 }?.filter(Char::isLetterOrDigit) ?: return "other"
        return menuTypes.entries.firstOrNull { it.value.matches(caption) }?.key ?: "other"
    }

    // Never log or capture the code, text, links, titles, or data from other applications.
    private fun observation(): String? {
        val runner = InstrumentationRegistry.getInstrumentation()
        val node = runner.uiAutomation.rootInActiveWindow ?: return null
        if (node.packageName != runner.targetContext.packageName) return null
        var images = 0
        var prompts = 0
        val kinds = linkedSetOf<String>()
        var buttons = 0
        var owner = false
        val queue = ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>()
        queue.add(node)
        var budget = 256
        while (queue.isNotEmpty() && budget-- > 0) {
            val item = queue.removeFirst()
            val text = item.text?.toString().orEmpty()
            if ("等待站点响应" in text) owner = true
            if (listOf("扫码","二维码","扫描","扫一扫","登录","授权","打开夸克","打开百度").any { it in text }) prompts++
            for (tag in listOf("二维码","扫一扫","扫码","网页登录","App登录","手机登录","电视端","扫码登录","登录方式",
                "确认授权","打开夸克","打开UC","选择扫码应用","授权登录","极速版","手动登录","取消","云盘",
                "设置","选择","配置","保存","打开","媒体库","账号","壁纸","预览","版本","确认",
                "磁力","播放源","下载","线程","并发","缓冲","管理","应用内操作")) {
                if (tag in text) kinds += tag
            }
            if (item.className?.contains("Image") == true && item.isVisibleToUser) images++
            if (item.isClickable) buttons++
            repeat(item.childCount.coerceAtMost(64)) { i -> item.getChild(i)?.let(queue::addLast) }
        }
        return "host=$owner images=$images prompts=$prompts buttons=$buttons kinds=${kinds.joinToString(",")}"
    }

    // Only inspect the explicit native host control. Never tap a site button,
    // accept a permission, select an account, or confirm a client operation.
    private suspend fun checkScannerOffer(log: (String) -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val pkg = instrumentation.targetContext.packageName
        check(inventoryGuest(pkg))
        val automation = instrumentation.uiAutomation
        val oldFlags = automation.serviceInfo.flags
        fun flags(value: Int) { automation.serviceInfo = automation.serviceInfo.apply { flags=value } }
        var opened = false
        var pickedScan = false
        var previous = ""
        try {
            flags(oldFlags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS)
            repeat(50) {
                delay(280)
                val roots = automation.windows.mapNotNull { it.root }.filter { it.packageName == pkg }
                if (!opened && it % 5 == 2) {
                    val tags = listOf("扫码","二维码","登录","授权","验证码","会员","通知","同意","取消","升级","选择","夸克","网盘","UC","微信","阿里","关注","确定","失败","过期","出错","异常")
                        .filter { label -> roots.any { it.findAccessibilityNodeInfosByText(label).isNotEmpty() } }
                    val summary = "windows=${roots.size} words=${tags.joinToString(",")}"
                    if (previous != summary) { log(summary); previous = summary }
                }
                if (!opened && !pickedScan && InstrumentationRegistry.getArguments().getString("displayGuestCode") == "1") {
                    // Guest-only QR display. Never click an affirmative account,
                    // permission or confirmation button, or act outside our app.
                    val choice = roots.flatMap { it.findAccessibilityNodeInfosByText("扫码") }
                        .singleOrNull { node -> node.isClickable && node.isVisibleToUser && node.packageName == pkg &&
                            node.className == "android.widget.Button" && node.text?.toString()?.trim() in
                            setOf("扫码登录","扫码登陆","扫码","扫码授权","使用扫码登录","扫码方式") }
                    if (choice != null && roots.any { it.findAccessibilityNodeInfosByText("确定").isNotEmpty() }) {
                        pickedScan = true
                        log("scanner modeSelected="+choice.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK))
                        return@repeat
                    }
                }
                if (opened) {
                    val purpose = roots.any { root ->
                        root.findAccessibilityNodeInfosByText("暂不").isNotEmpty() &&
                            root.findAccessibilityNodeInfosByText("同意并继续").isNotEmpty()
                    }
                    if (purpose) { log("scanner purpose=true"); return }
                } else {
                    val control = roots.flatMap { it.findAccessibilityNodeInfosByViewId("$pkg:id/site_qr_client") }
                        .singleOrNull { it.isClickable && it.isVisibleToUser && it.packageName == pkg } ?: return@repeat
                    val label = control.text?.toString()?.removePrefix("再次扫码 · ")
                    val scanner = LoginSite.entries.any {
                        label == "用${it.clientName}扫码" || label == "打开${it.clientName}首页扫码"
                    }
                    log("scanner offer=true fallback=$scanner")
                    if (!scanner) return
                    opened = control.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
                }
            }
            log("scanner purpose=false opened=$opened")
        } finally { flags(oldFlags) }
    }

    private fun firstBytes(address: String): String {
        val connection = java.net.URL(address).openConnection(java.net.Proxy.NO_PROXY) as java.net.HttpURLConnection
        connection.instanceFollowRedirects = false
        connection.readTimeout = 15000
        connection.connectTimeout = 2500
        connection.setRequestProperty("Range","bytes=0-8191")
        try {
            val status = connection.responseCode
            if (status !in 200..299) return "status=$status"
            val bytes = ByteArray(512)
            val count = connection.inputStream.use { it.read(bytes) }.coerceAtLeast(0)
            val head = String(bytes,0,count,Charsets.ISO_8859_1)
            val kind = when {
                head.startsWith("#EXTM3U") -> "hls"
                head.startsWith("FLV") -> "flv"
                head.drop(4).startsWith("ftyp") -> "iso"
                head.trimStart().startsWith("<") -> "html"
                head.trimStart().startsWith("{") -> "json"
                count > 188 && bytes[0] == 71.toByte() && bytes[188] == 71.toByte() -> "ts"
                else -> "other"
            }
            return "status=$status bytes=$count kind=$kind"
        } finally { connection.disconnect() }
    }

    @Test fun scenarios() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("scenarios") == "1")
        val runner = InstrumentationRegistry.getInstrumentation()
        val app = runner.targetContext
        val urls = inputs(app)
        val scripts = DirectoryScriptReview.open(app,args)
        val scratch = File(app.cacheDir,"scenarios-" + System.nanoTime())
        val context = object : ContextWrapper(app) { override fun getNoBackupFilesDir() = scratch }
        fun log(message: String) = runner.sendStatus(0,Bundle().apply { putString("stream","\nQA $message\n") })
        runBlocking {
            val liveService = args.getString("liveService")
            val full = liveService != null
            if (full) {
                check(liveService in listOf("auto","manual","observe") && inventoryGuest(app.packageName))
                check(args.getString("maxSites")=="1" && args.getString("repo")?.toIntOrNull() in 1..urls.size)
                check(args.getString("window")==null && args.getString("diagnose")==null &&
                    args.getString("decode")=="1" && args.getString("parallel")=="1")
                CinemaData.initialize(app)
                CinemaData.catalog.load()
                check(CinemaData.catalog.entries.value.isEmpty() && Account.read(CinemaData.vault).isEmpty() &&
                    !CinemaData.vault.flag("link.enabled") && CinemaData.vault.string("bili.session").isBlank())
            }
            val vault = if (full) CinemaData.vault else Vault(context)
            val source = if (full) CinemaData.catalog else Catalog(context,vault)
            val saved = if (full) listOf("active","recentSites","repos","private").associateWith { vault.string(it) } else emptyMap()
            var temporary = emptyList<Repository>()
            var testedLive = false
            // Some OEMs suspend even an instrumented process when it has no visible Activity.
            val foreground = inventoryGuest(app.packageName)
            var testDecor: android.view.View? = null
            val previousDns = Net.lookup.provider
            val health = if (args.getString("diagnose") == "1") kotlin.concurrent.thread(isDaemon = true) {
                try {
                    repeat(4) {
                        Thread.sleep(10_000)
                        val status = Thread.getAllStackTraces().values.asSequence().filter { frames ->
                            frames.any { f -> f.className.startsWith("cn.liuguang.cinema.") }
                        }.map { frames ->
                            frames.take(36).filterIndexed { index,f ->
                                index == 0 || f.className.startsWith("cn.liuguang.cinema.")
                            }.take(5).joinToString("|") { f -> f.className.substringAfterLast('.').take(36)+"."+f.methodName.take(36)+":"+f.lineNumber }
                        }.distinct().take(5).toList()
                        log("liveness=" + status.joinToString(","))
                    }
                } catch (_: InterruptedException) { }
            } else null
            try {
                if (foreground) {
                    log("foreground-request")
                    app.startActivity(Intent(app,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    withTimeout(30_000) { while (!DirectoryForeground.available()) delay(100) }
                    runner.runOnMainSync {
                        val monitor = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                        val host = monitor.getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED)
                            .filterIsInstance<MainActivity>().firstOrNull()
                        // The host recomputes window flags when its own player is idle.
                        // This visible guest view keeps a separate lease for the probe.
                        testDecor = checkNotNull(host).window.decorView.takeUnless { it.keepScreenOn }
                        testDecor?.keepScreenOn = true
                    }
                    log("foreground-ready")
                }
                args.getString("dns")?.let { value ->
                    require(PublicLookup.providers.any { it.first == value })
                    Net.lookup.configure(value)
                    log("qa-dns=${Net.lookup.provider}")
                }
                val repoIndex = args.getString("repo")?.toIntOrNull()
                val capture = args.getString("captureComponent")?.toIntOrNull()
                val replay = args.getString("componentSha")
                val component = File(app.cacheDir,"qa-component.bin")
                if (capture != null || replay != null) {
                    check(foreground && repoIndex != null && repoIndex in 1..urls.size)
                    check((capture == null) != (replay == null))
                }
                val batch = if (replay != null) {
                    log("offline-component input=$repoIndex")
                    try { DirectoryReplay.restore(component,replay,urls[requireNotNull(repoIndex)-1],source,vault) }
                    finally { component.delete() }
                } else {
                    log("importing=${if (repoIndex == null) urls.size else 1}")
                    withTimeout(150_000L) { source.importAddresses(repoIndex?.let { listOf(urls[it-1]) } ?: urls) }
                }
                if (full) temporary = batch.entries
                if (capture != null) {
                    check(Build.HARDWARE=="ranchu")
                    val origin = urls[requireNotNull(repoIndex)-1]
                    val repo = batch.entries.single { it.origin == origin }
                    DirectoryReplay.capture(component,scratch,source,repo,vault,capture)
                    log("guest-component-ready input=$repoIndex")
                    return@runBlocking
                }
                log("repos=${batch.entries.size} failed=${batch.failed} sites=${batch.entries.sumOf { it.sites.size }}")
                fun group(origin: String): List<Repository> = if (repoIndex == null)
                    batch.entries.filter { it.origin == origin }
                else if (urls[repoIndex-1] == origin) batch.entries else emptyList()
                if (args.getString("profile") == "1") {
                    val pattern = Regex("云盘|设置|推送|媒体库|壁纸|片单|玩偶|仓库|网盘|配置|哔哩|哔站|b站|bili|blbl|个人|文件|本地|工具|媒体|影视库|相册",RegexOption.IGNORE_CASE)
                    urls.forEachIndexed { n,address ->
                        group(address).flatMap { it.sites }.forEachIndexed { i,site ->
                            if (pattern.containsMatchIn(site.name + " " + site.api) || site.bili || i < 3 || args.getString("allLabels") == "1") {
                                val api = site.api.takeIf { it.matches(Regex("csp_[A-Za-z0-9_]{1,120}")) } ?: "other"
                                val label = site.name.filter { it in '\u4e00'..'\u9fff' || it.isLetterOrDigit() || it in " -_" }.take(40)
                                log("input=${n+1} position=$i label=$label api=$api search=${site.searchable} type=${site.type} bili=${site.bili}")
                            }
                        }
                    }
                    return@runBlocking
                }
                val limit = args.getString("maxSites")?.toIntOrNull()?.coerceIn(1,4096) ?: 16
                val filter = args.getString("siteFilter").orEmpty()
                val trace = args.getString("diagnose") == "1"
                val playerShape = args.getString("playerShape") == "1" && inventoryGuest(app.packageName)
                val packages = java.util.concurrent.ConcurrentHashMap<String,Pair<Int,String>>()
                val packageIndex = java.util.concurrent.atomic.AtomicInteger()
                val inspectOnly = args.getString("componentsOnly") == "1"
                if (inspectOnly) check(trace)
                val homeOnly = args.getString("homeOnly") == "1"
                val classProbe = args.getString("inspectClass")?.also { name ->
                    check((inspectOnly || homeOnly && trace) && inventoryGuest(app.packageName) && repoIndex != null &&
                        name.matches(Regex("[A-Za-z][A-Za-z0-9_.$]{1,148}")))
                }
                val onePerPackage = args.getString("onePerPackage") == "1"
                if (onePerPackage) check(trace && (inspectOnly || homeOnly) && inventoryGuest(app.packageName) && repoIndex != null)
                val settingsOnly = args.getString("settingsOnly") == "1"
                if (homeOnly || settingsOnly) check(inventoryGuest(app.packageName) && repoIndex != null && foreground)
                val gate = Semaphore(args.getString("parallel")?.toIntOrNull()?.coerceIn(1,5) ?: 3)
                val start = args.getString("start")?.toIntOrNull()?.coerceAtLeast(0) ?: 0
                val window = args.getString("window") == "1"
                if (window) check(repoIndex != null && limit == 1 && inventoryGuest(app.packageName))
                val dismissMenu = args.getString("dismissMenu") == "1"
                if (dismissMenu) check(window && foreground)
                val review = args.getString("menuReview")
                val outline = args.getString("menuOutline") == "1"
                val groupIndex = args.getString("menuGroup")?.toInt()
                if (outline || review != null || groupIndex != null) {
                    check(inventoryGuest(app.packageName) && repoIndex != null && limit == 1 && foreground)
                    if (outline) check(!window && review == null && groupIndex == null)
                    if (review != null) check(dismissMenu && review in menuTypes)
                    if (groupIndex != null) check(review != null && groupIndex in 0..31)
                }
                val preview = args.getString("wallpaper") == "1"
                if (preview) check(window && foreground && !dismissMenu)
                var previewVerified = false
                val lineIndex = args.getString("line")?.toIntOrNull()
                val tools = args.getString("tools") == "1"
                val positions = args.getString("positions").orEmpty().split(',').mapNotNull { it.toIntOrNull() }.toSet()
                val inspectDetail = args.getString("compareIds") == "1"
                val peek = args.getString("probeProxy") == "1"
                val decode = args.getString("decode") == "1"
                val sampleMs = args.getString("sampleMs")?.toLongOrNull()?.coerceIn(1150L,120000L) ?: 1150L
                val recover = args.getString("recover") == "1" && !window && !trace
                val decoder = Semaphore(1)
                if (decode) check(foreground && !window && !trace)
                val toolPattern = Regex("云盘|设置|推送|媒体库|壁纸|片单|玩偶|网盘配置")
                supervisorScope {
                    for ((n,url) in urls.withIndex()) {
                        if (repoIndex != null && repoIndex != n+1) continue
                        val children = group(url)
                        if (children.isEmpty()) continue
                        val sites = children.flatMap { it.sites }
                        val manifest = sites.joinToString("|") { it.hash }.sha256().take(16)
                        log("input=${n+1} manifest=$manifest sites=${sites.size}")
                        val scheduled = mutableSetOf<String>()
                        for ((position,site) in sites.withIndex().drop(start).filter {
                            (positions.isEmpty() || it.index in positions) && (!settingsOnly || it.value.settingsDirectory) &&
                                (filter.isBlank() || it.value.name.contains(filter)) && (!tools || toolPattern.containsMatchIn(it.value.name)) &&
                                (!onePerPackage || it.value.isSpider && it.value.requiresDirectory && scheduled.add(it.value.componentId))
                        }.take(limit)) launch(DirectoryPlayerProbe(if (trace || playerShape) { reply ->
                            val repo = checkNotNull(source.repositoryFor(site))
                            log("input=${n+1} position=$position line=${reply.line} p=${reply.parse} jx=${reply.jx} " +
                                "targets=${reply.choices} kind=${reply.target.name.lowercase()} empty=${reply.empty} " +
                                "denied=${reply.denied} rules=${repo.rules.size}" +
                                if (trace) " parsers=${repo.parses.groupingBy { it.type }.eachCount()}" else "")
                        } else null) { gap ->
                            log("input=${n+1} position=$position gap=${gap.code} directId=true")
                        }) {
                            gate.withPermit {
                                var phase = "home"
                                val started = System.nanoTime()
                                val key = "input=${n+1} position=$position"
                                val runtime = when {
                                    site.scriptSource?.uz == true -> "uz"
                                    site.scriptSource != null -> "script"
                                    site.isSpider -> "component"
                                    else -> "protocol"
                                }
                                log("$key runtime=$runtime settings=${site.settingsDirectory}")
                                if (site.scriptSource?.uz == true) {
                                    // The independent guest must match each receipt even when
                                    // two declarations happen to share an underlying script.
                                    val allowed = scripts?.allow(source,site,scratch) { line -> log("$key $line") }
                                        ?: source.authorized(site)
                                    if (!allowed) {
                                        log("$key review=script")
                                        return@withPermit
                                    }
                                } else if (scripts?.inspectOnly == true) return@withPermit
                                if (site.hostTool() != SiteTool.None) {
                                    log("$key tool=${site.hostTool()}")
                                    return@withPermit
                                }
                                try {
                                    withTimeout(90_000L + sampleMs - 1150L) {
                                        if (trace) log("$key beforeHome trusted=${source.authorized(site)}")
                                        if (trace && site.requiresDirectory) {
                                            phase = "component"
                                            source.ensureLocal(site)
                                            phase = "home"
                                            log("$key trusted=${source.authorized(site)}")
                                            val digest = vault.string(site.componentId)
                                            if (digest.matches(Regex("[0-9a-f]{64}")) && site.isSpider) {
                                                val summary = packages.computeIfAbsent(digest) {
                                                    val file = File(scratch,"directories/$digest")
                                                    val summary = runCatching { librarySummary(file) }.getOrDefault("unknown")
                                                    val probe = classProbe?.let { name ->
                                                        "," + runCatching { classAvailability(file,name) }.getOrDefault("unread")
                                                    }.orEmpty()
                                                    packageIndex.incrementAndGet() to summary + probe
                                                }
                                                log("$key component=${summary.first} native=${summary.second}")
                                            }
                                            val spec = site.scriptSource
                                            if (spec != null && digest.matches(Regex("[0-9a-f]{64}"))) {
                                                val file = File(scratch,"directories/$digest")
                                                if (file.length() in 1..ScriptBundle.LIMIT.toLong()) {
                                                    val bundle = ScriptBundle.restore(spec,file.readBytes())
                                                    val code = bundle.rules ?: bundle.entry
                                                    val wildcard = Regex("""二级["']?\s*:\s*["']\*["']""").containsMatchIn(code)
                                                    val lazy = Regex("""(?m)\blazy["']?\s*:\s*""").find(code)?.let { code.substring(it.range.last+1) }.orEmpty()
                                                    val form = when {
                                                        lazy.startsWith("function") -> "function"
                                                        lazy.startsWith("$") -> "wrapper"
                                                        lazy.dropWhile { it in "'\"` \t\n\r" }.startsWith("js:") -> "script"
                                                        lazy.isEmpty() -> "none"
                                                        else -> "other"
                                                    }
                                                    val helpers = listOf("request","fetch","post","req","pdfh","jsp","pd","jsonpath","pj","pjfh",
                                                        "pdfa","jq","JSProxy","encodeUrl","base64Decode","unescape","getCryptoJS","CryptoJS","md5",
                                                        "md5X","MOBILE_UA","PC_UA","UC_UA","IOS_UA","UA","getProxyUrl","getHtml","getHome",
                                                        "getItem","getParam","urljoin","buildUrl","urlencode","urlparse","params","batchFetch","getTime",
                                                        "VODS","VOD","input","RESULT","MY_URL","MY_FL","setResult","setResult2","KEY","HOST","RULE",
                                                        "log","print","fetch_params","rule_fetch_params","rule","eval","require","getVar","setVar")
                                                        .filter { Regex("""\b$it\b""").containsMatchIn(code) }
                                                    val patterns = listOf("input=","input =","js:","lazy:","rule.","$"+"js.",".toString(", ".match(", ".matchAll(", ".split(", ".forEach(",
                                                        "JSON.parse(",".data.",".data[","html.","HOST","params.","request(",".result.",".list.",".replace(",".map(",
                                                        "res.","html[","req(","new Function","eval(",".filter(",".concat(",".includes(",".find(",".headers","=>","function(")
                                                    val tail = lazy.trimStart { it in "'\"` \t\n\r" }
                                                    val lazyKind = when {
                                                        tail.startsWith("js:") -> "js"
                                                        tail.startsWith("input") -> "input"
                                                        tail.startsWith("var ") || tail.startsWith("let ") || tail.startsWith("const ") -> "declaration"
                                                        tail.startsWith(",") -> "empty"
                                                        else -> form
                                                    }
                                                    log("$key rule wildcard=$wildcard lazy=$lazyKind helpers=${helpers.joinToString(",")}")
                                                    log("$key script patterns=${patterns.filter(code::contains).joinToString(",")} delegate=${patterns.filter(lazy::contains).joinToString(",")}")
                                                    fun signs(value: String) = value.take(175)
                                                        .replace("\\d","[0]").replace("\\w","[x]")
                                                        .replace(Regex("[^/()&?#.|*+-]+"),"_").take(90)
                                                    fun templateKind(key: String): String {
                                                        val sample = Regex("""\b$key["']?\s*:\s*["'\x60]([^"'\x60]{1,500})""")
                                                            .find(code)?.groupValues?.get(1) ?: return "-"
                                                        val parts = listOf("fyclass","fyid","fypage","fyfilter","{{","**",";post",
                                                            "/fyid","fyid/","=fyid","?","#","offset","*","-1","(",";","[","}","|")
                                                        val kind = when {
                                                            sample.startsWith("http") -> "web"
                                                            sample.startsWith("//") -> "host"
                                                            sample.startsWith("/") -> "path"
                                                            else -> "relative"
                                                        }
                                                        return kind + ":" + parts.filter(sample::contains).joinToString(",") + ":" + signs(sample)
                                                    }
                                                    val marks = listOf("/(","\\d","\\w","[0-9]","\\/",".com","www.","m.","http","https",
                                                        "/i","/g","[1]","?","=",":","$","^","\\.","+","*","|","\\?","[^","-","[2]")
                                                    val matchInput = lazy.substringAfter("input.match(","").substringBefore(")[").take(96)
                                                    log("$key syntax url=${templateKind("url")} filter=${templateKind("filter_url")} detail=${templateKind("detailUrl")} " +
                                                        "search=${templateKind("searchUrl")} match=${marks.filter(matchInput::contains).joinToString(",")}")
                                                    log("$key match-form=" + signs(matchInput.substringBefore(')')) +
                                                        " numeric=" + ("\\d" in matchInput) + " split-post=" + ("input.split" in code && "#" in code))
                                                    val tokens = listOf("fyclass","fyid","fypage","fyfilter","filter_url","**",
                                                        "detailUrl","searchUrl","play_parse","class_parse","hostJs","homeUrl","filter_def",
                                                        "params.","params[","params=","params =","rule_fetch_params",";post",";POST","urljoin","?","offset",
                                                        "input.split","input.match","input.replace","input.substring","input.slice","input.indexOf","getItem(")
                                                    log("$key rule syntax=${tokens.filter(code::contains).joinToString(",")} " +
                                                        "parse=${Regex("""play_parse["']?\s*:\s*(?:true|1)\b""").containsMatchIn(code)}")
                                                }
                                            }
                                        }
                                        if (args.getString("driveMenu") == "1") {
                                            check(!window && foreground && site.protocol == DirectoryProtocol.RemoteDrive)
                                            val repo = checkNotNull(source.repositoryFor(site))
                                            check(!repo.fromPeer)
                                            val config = checkNotNull(site.driveSettings(repo.sites))
                                            check(source.find(config.hash) === config)
                                            val root = DirectoryFolder(config,Film(config.hash,"",config.name),0,returnDrive=site)
                                            phase = "home"
                                            val home = source.query(config,CatalogRequest("home"))
                                            val cards = root.settingsRows(home).films
                                            val nested = cards.firstOrNull { it.isCatalogFolder }
                                            phase = "category"
                                            val options = if (nested == null) cards else
                                                source.query(config,CatalogRequest("category",nested.id)).films
                                            check(options.isNotEmpty() && options.all { it.site == config.hash })
                                            log("$key drive-config=true entries=${cards.size} options=${options.size} buttons=${options.count { it.isCatalogAction }}")
                                            return@withTimeout
                                        }
                                        if (args.getString("cardShapes") == "1") {
                                            CatalogCardAudit.inspect(source,site) { line -> log("$key $line") }
                                            return@withTimeout
                                        }
                                        if (inspectOnly) return@withTimeout
                                        // A failed homepage is not evidence about the search or detail endpoints.
                                        suspend fun stage(label: String, request: CatalogRequest, reload: Boolean = false): CatalogPage? {
                                            phase = label
                                            return try {
                                                source.query(site,request,reload = reload)
                                            } catch (e: CancellationException) {
                                                currentCoroutineContext().ensureActive()
                                                log("$key phase=$label timeout")
                                                null
                                            } catch (e: SitePlaybackInteractionException) {
                                                log("$key phase=$label interaction=${e.dispatchAction}")
                                                null
                                            } catch (_: SiteCatalogInteractionException) {
                                                log("$key phase=$label interaction=false")
                                                null
                                            } catch (e: DirectoryGapProblem) {
                                                log("$key phase=$label gap=${e.gap.code}")
                                                null
                                            } catch (e: Exception) {
                                                val reason = reason(e)
                                                log("$key phase=$label error=${e.javaClass.simpleName} reason=$reason")
                                                null
                                            }
                                        }
                                        val initial = stage("home",CatalogRequest("home"))
                                        if (trace && initial != null && initial.categories.isEmpty()) {
                                            initial.films.singleOrNull()?.let { card ->
                                                // Emit a closed vocabulary only. Never include addresses, IDs, or raw messages.
                                                fun hints(value: String) = listOf("更新失败","加载失败","初始化失败","请更新","数据源","资源","接口","配置",
                                                    "初始化","项目","插件","组件","版本","重试","访问","网络","刷新","检查","授权","请稍后","失败",
                                                    "验证中","验证失败","正在验证","校验","验证","识别","登录","绑定","扫码","失效","等待","错误","稍后再试",
                                                    "jar","JAR","Jar","loading","点击","重启","仓库","本地","下载","解析","不支持","异常","超时")
                                                    .filter { it in value }.joinToString(",")
                                                val idKind = when {
                                                    card.id in setOf("0","-1","1","null","error","loading","update","fail") -> card.id
                                                    card.id == card.name -> "same"
                                                    card.id.matches(Regex("[0-9]{1,14}")) -> "number"
                                                    else -> "other"
                                                }
                                                log("$key notice name=${hints(card.name)} remark=${hints(card.remark)} id=$idKind type=${card.vodTag.isNotBlank()} art=${card.picture.isNotBlank() || card.wide.isNotBlank()} lines=${card.lines.size}")
                                            }
                                        }
                                        if (initial != null) log("$key home=${initial.films.size} classes=${initial.categories.size} enabled=${source.authorized(site)} homeMs=${(System.nanoTime()-started)/1_000_000}")
                                        if (homeOnly) return@withTimeout
                                        val refreshed = stage("refresh",CatalogRequest("home"),true)
                                        if (refreshed != null) log("$key refreshed=${refreshed.films.size} classes=${refreshed.categories.size}")
                                        val home = refreshed ?: initial
                                        if (outline || review != null) check(site.settingsDirectory && !site.fromPeer)
                                        if (outline) {
                                            val groups = home?.categories.orEmpty()
                                            val safe = groups.take(32).withIndex().filter { (_,group) ->
                                                group.id.length in 1..MAX_DIRECTORY_ID && menuKind(group.name) != "other"
                                            }
                                            log("$key menu-groups total=${groups.size} allowed=${safe.size} home=${home?.films?.size ?: 0}")
                                            for ((index,entry) in safe) {
                                                val items = stage("category",CatalogRequest("category",entry.id))?.films
                                                val tags = items.orEmpty().map { menuKind(it.name) }.distinct().filterNot { it == "other" }
                                                val hints = items.orEmpty().count { row ->
                                                    if (!row.isCatalogAction) false else {
                                                        val body = row.catalogAction?.payload ?: row.id
                                                        sitePresentation(body) && runCatching {
                                                            SpiderActionParser.parse(body).requiresClient
                                                        }.getOrDefault(false)
                                                    }
                                                }
                                                log("$key menu-group position=$index kind=${menuKind(entry.name)} total=${items?.size ?: -1} actions=${items.orEmpty().count { it.isCatalogAction }} placeholders=$hints types=${tags.joinToString(",")}")
                                            }
                                            return@withTimeout
                                        }
                                        val group = if (groupIndex == null) home?.categories?.firstOrNull { it.id.isNotBlank() && it.id.length <= MAX_DIRECTORY_ID }
                                            else checkNotNull(home?.categories?.getOrNull(groupIndex)).also {
                                                check(it.id.length in 1..MAX_DIRECTORY_ID && menuKind(it.name) != "other")
                                            }
                                        val primary = group?.let { stage("category",CatalogRequest("category",it.id)) }
                                        val category = primary?.films
                                        if (args.getString("filterProbe") == "1" && group != null && home != null) {
                                            val filters = home.filtersFor(group.id).ifEmpty { primary?.filtersFor(group.id).orEmpty() }
                                            val selected = filters.asSequence().filter { it.key.length in 1..128 }
                                                .mapNotNull { field -> field.options.firstOrNull {
                                                    it.value.isNotBlank() && it.value.length <= 2048 && it.value.none(Char::isISOControl)
                                                }?.let { field.key to it.value } }.firstOrNull()
                                            if (selected != null) {
                                                val filtered = stage("filter",CatalogRequest("category",group.id,1,mapOf(selected)))
                                                log("$key filter=${filtered?.films?.size ?: -1} changed=${filtered != null && category != null && filtered.films.map { it.identity } != category.map { it.identity }}")
                                            } else log("$key filter=none")
                                        }
                                        val first = if (review == null && group != null && home != null && primary != null && home.films.isEmpty() && category.isNullOrEmpty()) {
                                            phase = "opening"
                                            val shelf = site.openingShelf(home) { request ->
                                                if (request.value == group.id) primary else source.query(site,request)
                                            }
                                            log("$key opening=${shelf.page.films.size} changed=${shelf.category!=group.id}")
                                            shelf.page.films
                                        } else category.orEmpty()
                                        val films = (if (groupIndex != null) first else (home?.films.orEmpty() + first)).distinctBy { it.identity }
                                        if (group == null || category != null)
                                            log("$key category=${category?.size ?: -1} actions=${films.count { it.vodTag == "action" }} folders=${films.count { it.vodTag == "folder" }}")
                                        val hits = if (review == null && site.offersSearch) stage("search",CatalogRequest("search","三体"))?.films else null
                                        if (!site.offersSearch || hits != null) log("$key search=${hits?.size ?: -1}")
                                        val menu = site.settingsDirectory && foreground
                                        fun entries(rows: List<Film>) = rows.filter {
                                            (it.vodTag.isBlank() || it.vodTag.equals("file",true) || it.vodTag.equals("video",true)) &&
                                                !it.id.trimStart().startsWith("{")
                                        }
                                        val ancestors = mutableListOf<Film>()
                                        var listings = hits.orEmpty() + films
                                        var cards = if (menu) listings.filterNot { it.isCatalogFolder } else entries(listings)
                                        if (!menu && !window && args.getString("drill") == "1" && cards.isEmpty()) {
                                            val visited = mutableSetOf<String>()
                                            for (depth in 1..3) {
                                                val dir = listings.firstOrNull {
                                                    it.vodTag.equals("folder",true) && it.id.length in 1..MAX_DIRECTORY_ID &&
                                                        !it.id.trimStart().startsWith("{") && it.id !in visited &&
                                                        !Regex("清除|退出|解绑|删除|导入|登录|授权|重置|设置|切换").containsMatchIn(it.name)
                                                } ?: break
                                                visited += dir.id
                                                ancestors += dir
                                                listings = stage("folder",CatalogRequest("category",dir.id))?.films ?: break
                                                cards = entries(listings)
                                                val shapes = listings.groupingBy { item ->
                                                    when {
                                                        item.vodTag.equals("folder",true) -> "folder"
                                                        item.vodTag.equals("action",true) -> "action"
                                                        item.vodTag.equals("file",true) -> "file"
                                                        item.vodTag.equals("video",true) -> "video"
                                                        item.id.trimStart().startsWith("{") -> "object"
                                                        item.vodTag.isBlank() -> "plain"
                                                        else -> "other"
                                                    }
                                                }.eachCount()
                                                log("$key depth=$depth entries=${listings.size} cards=${cards.size} kinds=$shapes")
                                                if (cards.isNotEmpty()) break
                                            }
                                        }
                                        // Only inspect published media rows. No menu entries, URLs, IDs,
                                        // credentials, or remote titles leave the isolated test package.
                                        val officialOnly = args.getString("official") == "1" && !menu && !window
                                        fun officialLine(line: Line): Boolean =
                                            line.episodes.firstOrNull()?.url?.let { BiliWebPage.parse(it) } != null
                                        val sample = if (officialOnly) {
                                            val startAt = args.getString("item")?.toIntOrNull()?.coerceIn(0,63) ?: 0
                                            var found: Film? = null
                                            for ((offset,entry) in cards.drop(startAt).take(10).withIndex()) {
                                                val probe = try { source.detail(site,entry) }
                                                catch (e: CancellationException) { throw e }
                                                catch (_: UserProblem) { continue }
                                                val available = probe.lines.any { officialLine(it) }
                                                log("$key inspected=${offset+startAt} officialPage=$available")
                                                if (available) { found = entry; break }
                                                delay(220)
                                            }
                                            found
                                        } else if (!menu) cards.getOrNull(args.getString("item")?.toIntOrNull()?.coerceIn(0,63) ?: 0) else {
                                            val names = listOf("磁力","播放源","线程","并发","缓冲","下载","登录","配置","账号","壁纸","云盘","个人","帮助","关于","说明","会员","媒体库","收藏","设置","绑定")
                                            val kinds = cards.take(32).map { card ->
                                                names.firstOrNull { it in card.name } ?: "other"
                                            }
                                            log("$key menu=" + kinds.joinToString(","))
                                            if (review != null) {
                                                // Preview only a labelled top-level menu in the empty guest.
                                                // No freeform payload, submission, account or destructive controls.
                                                val item = cards.singleOrNull { card ->
                                                    !card.isCatalogFolder && menuKind(card.name) == review
                                                }
                                                log("$key menu-review kind=$review unique=${item != null} action=${item?.isCatalogAction == true}")
                                                item
                                            } else if (site.wallpaperDirectory) {
                                                if (trace && cards.none { RoomWallpaper.candidates(it).isNotEmpty() }) {
                                                    for (category in home?.categories.orEmpty().drop(1).take(4)) {
                                                        if (category.id.length !in 1..MAX_DIRECTORY_ID) continue
                                                        val rows = stage("wallpaper-shelf",CatalogRequest("category",category.id))?.films.orEmpty()
                                                        log("$key alternate-shelf entries=${rows.size} previewable=${rows.count { RoomWallpaper.candidates(it).isNotEmpty() }}")
                                                        if (rows.isNotEmpty()) cards = (cards+rows.filterNot { it.isCatalogFolder }).distinctBy { it.identity }
                                                        if (cards.any { RoomWallpaper.candidates(it).isNotEmpty() }) break
                                                    }
                                                }
                                                val available = cards.filter { RoomWallpaper.candidates(it).isNotEmpty() }
                                                log("$key wallpaper=${available.size} of=${cards.size}")
                                                if (trace && available.isEmpty()) {
                                                    // A notice or an empty source is not a usable image. Classify
                                                    // only by fixed flags, never log external text or addresses.
                                                    fun kind(value: String) = when {
                                                        value.isBlank() -> "empty"
                                                        value.web() && Net.isPublicWeb(value) -> "web"
                                                        value.web() && Net.isPublicEndpoint(value) -> "customPort"
                                                        value.web() -> "private"
                                                        value.startsWith("//") -> "relative"
                                                        value.startsWith("proxy:") -> "proxy"
                                                        value.startsWith("{") -> "object"
                                                        value.startsWith("data:") -> "embedded"
                                                        value.startsWith("aHR0") -> "encoded"
                                                        else -> "other"
                                                    }
                                                    for (card in cards.take(2)) {
                                                        val hints = listOf("错误","限制","扫码","会员","支持","更新","失败","配置","加载","重试",
                                                            "访问","刷新","授权","跳转","网络","版本","已停","无效","过期","验证","登录")
                                                            .filter { it in card.name || it in card.remark }.joinToString(",")
                                                        log("$key wallpaperShape id=${kind(card.id)} size=${card.id.length} tagged=${card.vodTag.isNotBlank()} text=${card.description.length} poster=${kind(card.picture)} wide=${kind(card.wide)} playable=${card.lines.isNotEmpty()} hints=$hints formats=${mediaKind(card.id)},${mediaKind(card.picture)}")
                                                    }
                                                }
                                                if (preview) {
                                                    phase = "wallpaper"
                                                    val card = checkNotNull(available.firstOrNull())
                                                    val image = RoomWallpaper.preview(card)
                                                    try {
                                                        val saved = RoomWallpaper.save(scratch,image)
                                                        val local = checkNotNull(RoomWallpaper.file(scratch,saved))
                                                        try {
                                                            val copy = RoomWallpaper.decode(local.readBytes())
                                                            check(copy.width==image.width && copy.height==image.height)
                                                            log("$key preview=${image.width}x${image.height} local=true")
                                                            copy.recycle()
                                                        } finally { check(local.delete()) }
                                                    } finally { image.recycle() }
                                                    previewVerified = true
                                                }
                                                return@withTimeout
                                            }
                                            // Never dispatch a menu action during automatic catalog/decode runs.
                                            else if (!window) return@withTimeout
                                            else cards.firstOrNull { card ->
                                                if (args.getString("menuForm") == "1")
                                                    return@firstOrNull !card.isCatalogAction && !card.isCatalogFolder &&
                                                        listOf("配置","设置","说明","帮助","关于").any { it in card.name } &&
                                                        listOf("清除","清理","重置","删除","更新","恢复","退出","导入","重启","切换","一键","立即","取消","注销","更换","保存","解绑","清空").none { it in card.name }
                                                listOf("登录","账号","帮助","关于","说明","媒体库","预览","收藏").any { it in card.name } &&
                                                    listOf("清除","取消","退出","注销","删除","解绑","更换","重置","切换","导入","清空").none { it in card.name }
                                            }
                                        }
                                        if (sample == null) { log("input=${n+1} position=$position catalog-only"); return@withTimeout }
                                        if (trace && site.script) log("$key inputForm=${mediaKind(sample.id)} number=${sample.id.all(Char::isDigit)} relative=${sample.id.startsWith('/')}")
                                        phase = "detail"
                                        val film = try {
                                            if (!menu || !window) source.detail(site,
                                                DetailIdentity.selectFile(site,ancestors.lastOrNull(),sample)) else {
                                                val pressed = java.util.concurrent.atomic.AtomicBoolean()
                                                val watch = launch(Dispatchers.IO) {
                                                    var prior = ""
                                                    while (isActive) {
                                                        delay(350)
                                                        val seen = runCatching { observation() }.getOrNull() ?: continue
                                                        if (seen != prior) { prior = seen; log("$key menu-window $seen") }
                                                        if (dismissMenu && !pressed.get() && seen.startsWith("host=false") &&
                                                            (review != null || !seen.contains("prompts=0 ")) && !seen.contains("buttons=0 ")) {
                                                            delay(450)
                                                            if (observation() == seen) {
                                                                pressed.set(true)
                                                                check(runner.uiAutomation.performGlobalAction(
                                                                    android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK))
                                                                log("$key menu-back=true")
                                                            }
                                                        }
                                                    }
                                                }
                                                try {
                                                    if (sample.isCatalogAction) {
                                                        // Menu tests never press arbitrary actions or confirm logins.
                                                        check(!site.fromPeer && dismissMenu)
                                                        val value = sample.catalogAction?.payload ?: sample.id
                                                        fun inspect(body: String, stage: String): Boolean {
                                                            val view = SpiderActionParser.parse(body)
                                                            val entry = SpiderActionRequest(site,sample.name,body).nativeEntry(view)
                                                            log("$key menu-card stage=$stage client=${view.requiresClient} entry=$entry fields=${view.fields.size} choices=${view.fields.sumOf { it.choices.size }} options=${view.options.size} qr=${view.hasQr} terminal=${view.terminal}")
                                                            return entry
                                                        }
                                                        if (sitePresentation(value) && (!inspect(value,"initial") || review == null))
                                                            return@withTimeout
                                                        if (review != null && Regex("(?i)delete|logout|reset|unbind|purge|remove|clear|清理|清空|导入|删除|重置|保存|注销|解除|取消|解绑").containsMatchIn(value)) {
                                                            log("$key menu-card stage=blocked")
                                                            return@withTimeout
                                                        }
                                                        val answer = withTimeout(12_000) {
                                                            withContext(DirectoryGesture()) { source.spiderAction(site,value) }
                                                        }
                                                        log("$key action-result presented=${sitePresentation(answer)} native=${pressed.get()}")
                                                        inspect(answer,"reply")
                                                        return@withTimeout
                                                    }
                                                    withTimeout(12_000) { withContext(DirectoryGesture()) { source.detail(site,sample) } }
                                                } catch (e: CancellationException) {
                                                    if (e is TimeoutCancellationException || !isActive) throw e
                                                    if (!pressed.get()) {
                                                        log("$key menu-dismissed-by-test=false native-close=${e is cn.liuguang.cinema.catalog.DirectoryHost.DirectoryDismissed}")
                                                        return@withTimeout
                                                    }
                                                    withTimeout(4500) { while (!DirectoryForeground.available()) delay(120) }
                                                    log("$key menu-dismissed=true resumed=true")
                                                    return@withTimeout
                                                } finally { watch.cancel() }
                                            }
                                        } catch (e: UserProblem) {
                                            if (inspectDetail && site.requiresDirectory && !site.fromPeer) {
                                                // Describe mismatches without printing identifiers, titles or URLs.
                                                val raw = source.spiderCall(site,"detail",sample.id)
                                                log("$key detailShape ${shape(raw)} presentation=${sitePresentation(raw)}")
                                                val list = CatalogCodec.parse(raw,site.hash,fallbackId=sample.id).films
                                                val returned = list.singleOrNull()
                                                val id = returned?.id.orEmpty()
                                                fun kind(value: String) = when {
                                                    value.isBlank() -> "empty"
                                                    value.web() -> "web"
                                                    value.all(Char::isDigit) -> "number"
                                                    value.startsWith("{") -> "json"
                                                    else -> "other"
                                                }
                                                val wrapped = id.isNotBlank() && (sample.id.contains(id) || id.contains(sample.id))
                                                if (returned != null) {
                                                    val cover = sample.picture.isNotBlank() && sample.picture == returned.picture
                                                    val year = sample.work.year.isNotBlank() && sample.work.year == returned.work.year
                                                    val director = sample.work.directors.any { it in returned.work.directors }
                                                    val page = sample.webPage.web() && sample.webPage == returned.webPage
                                                    val title = sample.name.trim() == returned.name.trim()
                                                    val share = CloudShare.parse(id) != null
                                                    val image = Net.isPublicEndpoint(sample.picture)
                                                    val simple = sample.id.matches(Regex("""[A-Za-z0-9+_@.=|:/%-]{16,160}"""))
                                                    val proof = runCatching { DetailIdentity.bind(CatalogPage(films=listOf(returned)),sample.id,sample,site) }.isSuccess
                                                    val kinds = listOf(sample,returned).joinToString(",") {
                                                        it.vodTag.takeIf { v -> v in setOf("file","video","folder","action","") } ?: "other"
                                                    }
                                                    val img = sample.picture.toHttpUrlOrNull()
                                                    val uri = id.toHttpUrlOrNull()
                                                    log("$key identity cover=$cover year=$year director=$director page=$page title=$title share=$share image=$image simple=$simple " +
                                                        "proof=$proof tags=$kinds subpath=${sample.id.startsWith('/')} artLen=${img?.encodedPath?.length} " +
                                                        "fragments=${img?.fragment!=null},${uri?.fragment!=null} protocol=${site.protocol}")
                                                    if (ancestors.isNotEmpty()) {
                                                        val parent = ancestors.last()
                                                        val mediaName = listOf("全部","合集","播放","正片","线路","资源","选择","网盘","文件","搜索")
                                                            .firstOrNull { it in sample.name } ?: "other"
                                                        val linked = ancestors.any { it.id == returned.id }
                                                        val child = ancestors.any { it.name.isNotBlank() && it.sameWorkAs(returned) }
                                                        val hint = parent.name.length >= 2 && returned.name.contains(parent.name)
                                                        val tags = setOf("file","action","folder","video","")
                                                        log("$key parent kind=${kind(parent.id)} size=${parent.id.length} token=$linked " +
                                                            "name=$child contains=$hint command=$mediaName file=${sample.vodTag == "file"} " +
                                                            "tag=${returned.vodTag.takeIf { it in tags } ?: "other"}")
                                                    }
                                                }
                                                log("$key compare rows=${list.size} id=${kind(sample.id)}:${sample.id.length} next=${kind(id)}:${id.length} wrapped=$wrapped equal=${id==sample.id} same=${returned?.sameWorkAs(sample)} lines=${returned?.lines?.size}")
                                            }
                                            throw e
                                        }
                                        log("input=${n+1} position=$position detail=1 lines=${film.lines.size} episodes=${film.lines.sumOf { it.episodes.size }}")
                                        if (site.recommendationShelf && film.lines.isEmpty()) log("$key shelf-only=true")
                                        if (args.getString("driveShapes") == "1") {
                                            check(!window && !full && foreground && !site.fromPeer)
                                            if (args.getString("checkShare") == "1") {
                                                val sampleFile = if (args.getString("sampleBaidu") == "1") {
                                                    check(BuildConfig.DEBUG && app.packageName == "cn.liuguang.cinema.inventoryqa.debug")
                                                    check(args.getString("maxSites")=="1" && args.getString("parallel")=="1")
                                                    File(app.cacheDir,"drive-qa-public-baidu").also { if (it.exists()) check(it.delete()) }
                                                } else null
                                                CloudShapeAudit.verify(film,source,args.getString("verifyRoute")=="1",sampleFile) { result -> log("$key $result") }
                                            }
                                            else CloudShapeAudit.episode(film) { line -> log("$key $line") }
                                            return@withTimeout
                                        }
                                        if (inspectDetail && !menu && !site.fromPeer && site.requiresDirectory && film.lines.isEmpty() && !site.recommendationShelf) {
                                            val raw = source.spiderCall(site,"detail",sample.id)
                                            val doc = runCatching { JSONObject(raw) }.getOrNull()
                                            val data = doc?.optJSONArray("list")?.optJSONObject(0) ?: doc
                                            val fields = listOf("vod_id","vod_name","vod_pic","vod_play_url","vod_play_from",
                                                "vod_play_list","vod_play","vod_down_url","play_list","vod_content","vod_tag",
                                                "vod_remarks","urls","episodes","sources","vod_director","playlist","playUrl","vod_url","action")
                                                .mapNotNull { key -> data?.opt(key)?.let { v ->
                                                    key + when (v) {
                                                        is JSONArray -> "List" + v.length()
                                                        is String -> "Str" + v.length
                                                        else -> "Other"
                                                    }
                                                } }
                                            log("$key noLines fields=" + fields.joinToString(",") + " " + shape(raw))
                                        }
                                        if (menu || film.lines.none { it.episodes.isNotEmpty() }) return@withTimeout
                                        phase = "play"
                                        for ((line, row) in film.lines.withIndex().filter {
                                            it.value.episodes.isNotEmpty() && (lineIndex == null || lineIndex == it.index) &&
                                                (!officialOnly || officialLine(it.value))
                                        }.take(if (trace && !window) 12 else 1)) {
                                            val requestedEpisode = args.getString("sampleEpisode")?.toIntOrNull() ?: 0
                                            if (requestedEpisode !in row.episodes.indices) {
                                                log("$key line=$line episode-missing=$requestedEpisode")
                                                continue
                                            }
                                            val play = Playback(film,line,requestedEpisode)
                                            if (trace) {
                                                val id = play.episode.url
                                                val official = runCatching { BiliWebPage.parse(id)?.id?.take(2) }.getOrNull()
                                                val tag = play.episode.name.replace(Regex("[^0-9.()\\[\\]_ -]"),"x")
                                                    .replace(Regex("[0-9]"),"d").take(60)
                                                log("$key line=$line provider=${SpiderActionParser.detectLoginSite(row.name)} episodes=${row.episodes.size} epKey=${episodeKey(play.episode.name).substringBefore(":")} tag=$tag idLen=${id.length} web=${id.web()} official=$official at=${id.count { it == '@' }} dollar=${id.count { it == '$' }}")
                                            }
                                            try {
                                                val request = if (!window && args.getString("pageState")=="1") {
                                                    val counts = java.util.concurrent.ConcurrentHashMap<String,Int>()
                                                    val probe = WebMediaObserver { event, code ->
                                                        val name = if (code==1) event.name else "${event.name}-$code"
                                                        counts.merge(name,1,Int::plus)
                                                    }
                                                    try { withContext(probe) { source.preparePlayback(play,recoverEmpty=recover) } }
                                                    finally { log("$key line=$line page=" + counts.toSortedMap()) }
                                                } else if (!window) source.preparePlayback(play,recoverEmpty=recover) else {
                                                    run {
                                                        check(foreground)
                                                        withTimeout(7_000) { while (!DirectoryForeground.available()) delay(100) }
                                                        val watch = launch(Dispatchers.IO) inspect@ {
                                                            if (args.getString("scannerOffer") == "1") {
                                                                checkScannerOffer(::log)
                                                                return@inspect
                                                            }
                                                            var last: String? = null
                                                            while (isActive) {
                                                                delay(500)
                                                                val seen = runCatching { observation() }.getOrNull() ?: continue
                                                                if (seen != last) { log("$key observation $seen"); last = seen }
                                                            }
                                                        }
                                                        try {
                                                            withTimeout(16_000) {
                                                                withContext(DirectoryGesture()) { source.preparePlayback(play) }
                                                            }
                                                        } finally {
                                                            watch.cancel()
                                                        }
                                                    }
                                                }
                                                if (peek && source.isOwnProxy(request.episode.url)) {
                                                    val reply = withContext(Dispatchers.IO) {
                                                        try { firstBytes(request.episode.url) }
                                                        catch (fault: java.io.IOException) { fault.javaClass.simpleName }
                                                    }
                                                    log("$key line=$line loopback $reply")
                                                }
                                                val url = request.episode.url
                                                val route = when {
                                                    source.isOwnProxy(url) -> "local"
                                                    url == play.episode.url -> "direct"
                                                    url.startsWith("https://",true) -> "secure"
                                                    url.startsWith("http://",true) -> "http"
                                                    else -> "other"
                                                }
                                                log("$key line=${request.line} resolved=${url.web()} cloud=${CloudShare.parse(url)!=null} qualities=${maxOf(request.streams.size,request.liveTiers.size)} totalMs=${(System.nanoTime()-started)/1_000_000} route=$route scoped=${request.publicOnly} media=${url.mediaUrl()}")
                                                if (decode && request.episode.url.web() && CloudShare.parse(request.episode.url)==null) {
                                                    if (full) {
                                                        phase = "service"
                                                        vault.put("private",true)
                                                        LiveTierPlayerProbe.run(request,sampleMs,liveService=="manual",observe=liveService=="observe") { log("$key service $it") }
                                                        testedLive = true
                                                        return@withTimeout
                                                    }
                                                    phase="decode"
                                                    var active = request
                                                    val targetTier = args.getString("liveTier")?.toIntOrNull()
                                                    if (targetTier != null) {
                                                        check(request.live && targetTier in request.liveTiers.indices)
                                                        val tier = request.liveTiers[targetTier]
                                                        val startTier = request.liveTiers.indexOfFirst { it.selected(active) }
                                                        check(startTier >= 0 && startTier != targetTier)
                                                        val first = decoder.withPermit { CatalogDecoder.probe(source,active,1600) }
                                                        log("$key liveStart=$startTier ${first.summary}")
                                                        check(first.summary.startsWith("decode=ok "))
                                                        active = checkNotNull(withTimeout(12_000) { source.prepareLiveTier(request,tier) })
                                                        check(tier.selected(active) && active.live && active.start==0L)
                                                        log("$key liveTier=$targetTier row=${active.line} column=${active.index}")
                                                    }
                                                    var result = decoder.withPermit { CatalogDecoder.probe(source,active,sampleMs) }
                                                    while (recover && result.anotherLine) {
                                                        val next = active.nextRecovery(site,emptySet(),0) ?: break
                                                        log("$key retryFrom=${active.line} to=${next.line}")
                                                        phase = "play"
                                                        active = source.preparePlayback(next,recoverEmpty=true)
                                                        if (!active.episode.url.web() || CloudShare.parse(active.episode.url)!=null)
                                                            return@withTimeout
                                                        phase = "decode"
                                                        result = decoder.withPermit { CatalogDecoder.probe(source,active,sampleMs) }
                                                    }
                                                    log("$key line=${active.line} ${result.summary}")
                                                }
                                            } catch (e: SitePlaybackInteractionException) {
                                                log("$key line=$line interaction=${e.dispatchAction} ${shape(e.payload)}")
                                            } catch (e: CancellationException) { throw e }
                                            catch (e: Exception) {
                                                if (e is DirectoryGapProblem || window || !trace || !site.requiresDirectory) throw e
                                                if (e is UserProblem && e.message?.contains("超时") == true) {
                                                    log("$key line=$line phase=play timeout")
                                                    continue
                                                }
                                                // Inspect only the original call. A retry could trigger a login or other action.
                                                val failure = (e as? UserProblem)?.message.orEmpty()
                                                val markers = listOf("哔哩哔哩","分集","会员","登录","账号","授权","无效","变化","付费","限制","清晰度","线路","错误","无法","暂时","失效","返回")
                                                    .filter { it in failure }.joinToString(",")
                                                log("$key line=$line phase=play error=${e.javaClass.simpleName} reasonKeys=$markers")
                                            }
                                        }
                                    }
                                } catch (e: TimeoutCancellationException) { log("input=${n+1} position=$position phase=$phase timeout") }
                                catch (e: SitePlaybackInteractionException) { log("input=${n+1} position=$position phase=$phase interaction=${e.dispatchAction}") }
                                catch (_: SiteCatalogInteractionException) { log("$key phase=$phase interaction=false") }
                                catch (e: DirectoryGapProblem) { log("$key phase=$phase gap=${e.gap.code}") }
                                catch (e: CancellationException) { throw e }
                                catch (e: Exception) {
                                    val reason = reason(e)
                                    log("input=${n+1} position=$position phase=$phase error=${e.javaClass.simpleName} reason=$reason")
                                }
                            }
                        }
                    }
                }
                if (full) check(testedLive) { "Live player pass did not complete" }
                if (preview) check(previewVerified) { "The wallpaper scenario did not verify the saved image" }
                if (args.getString("inspectApi") == "1" && inventoryGuest(app.packageName)) {
                    log("public-api-ready")
                    delay(22000)
                }
            } finally {
                Net.lookup.configure(previousDns)
                health?.interrupt()
                testDecor?.let { decor -> runner.runOnMainSync { decor.keepScreenOn = false } }
                withContext(NonCancellable) {
                    if (full) {
                        temporary.forEach { test ->
                            if (source.entries.value.any { it === test }) source.remove(test)
                        }
                        check(source.entries.value.isEmpty())
                        saved.forEach { (key,value) -> vault.put(key,value) }
                    } else source.dispose()
                    vault.flush()
                    scratch.deleteRecursively()
                }
            }
        }
    }
    @Test fun inspect() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("inspectSources") == "1")
        val runner = InstrumentationRegistry.getInstrumentation()
        val app = runner.targetContext
        args.getString("compareManifest")?.let { nonce ->
            val previousDns = Net.lookup.provider
            try {
                args.getString("dns")?.let { dns ->
                    require(PublicLookup.providers.any { it.first == dns })
                    Net.lookup.configure(dns)
                }
                ManifestComparison.inspect(app,nonce) { summary ->
                    runner.sendStatus(0,Bundle().apply { putString("stream","\nQA LGM1 $summary\n") })
                }
            } catch (failure: Exception) {
                val where = failure.stackTrace.firstOrNull { it.fileName == "ManifestComparison.kt" }?.lineNumber ?: 0
                val kind = when(failure) {
                    is java.io.FileNotFoundException -> "missing"
                    is java.io.EOFException -> "short"
                    is java.io.IOException -> "io"
                    is TimeoutCancellationException -> "timeout"
                    is IllegalArgumentException -> "argument"
                    is IllegalStateException -> "state"
                    is UserProblem -> "source"
                    else -> "failed"
                }
                throw AssertionError("Manifest comparison failed $kind ${where.coerceIn(0,9999)}")
            } finally {
                Net.lookup.configure(previousDns)
            }
            return
        }
        val urls = inputs(app)
        val scratch = File(app.cacheDir,"inventory-" + System.nanoTime())
        val context = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir() = scratch
        }
        fun log(message: String) = runner.sendStatus(0,Bundle().apply { putString("stream","\nQA $message\n") })
        val dns = Net.lookup.provider
        try {
            args.getString("dns")?.let { Net.lookup.configure(it) }
            runBlocking {
                val vault = Vault(context)
                val source = Catalog(context,vault)
                // One independent read per supplied input. A nested subscription may
                // also reference a different input, so grouping by its URL drops sites.
                val gate = Semaphore(3)
                val batches = urls.map { root -> async {
                    gate.withPermit {
                        try { withTimeout(150_000L) { SubscriptionBranches.read(listOf(root),null,"",emptyMap()) } }
                        catch (_: TimeoutCancellationException) { null }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { null }
                    }
                } }.awaitAll()
                val loaded = batches.filterNotNull()
                log("repos=${loaded.size} failed=${batches.size-loaded.size} raw=${loaded.sumOf { b -> b.entries.sumOf { it.sites.size } }}")
                val unique = mutableSetOf<String>()
                var authorized = 0
                for ((i,result) in batches.withIndex()) {
                    val index = i+1
                    if (result == null) { log("input=$index groups=0 unread=1 live=0 uz=0"); continue }
                    val rows = result.entries
                    val sites = rows.flatMap { it.sites }
                    authorized += sites.count(source::authorized)
                    log("input=$index groups=${rows.size} unread=${result.failed} live=${rows.sumOf { it.lives.size }} uz=${rows.sumOf { it.uzModules.size }}")
                    val direct = sites.count { it.directApi.isNotEmpty() }
                    val dynamic = sites.filter { it.isSpider && it.directApi.isEmpty() }
                    val scripts = sites.count { it.scriptSource?.uz == true || it.api.endsWith(".js") || it.api.endsWith(".py") }
                    val groups = dynamic.groupBy { it.jar }
                    val proto = groups.keys.groupingBy { when {
                        it.startsWith("https://") -> "https"
                        it.startsWith("http://") -> "http"
                        it.isBlank() -> "missing"
                        else -> "other"
                    }}.eachCount()
                    unique.addAll(groups.keys)
                    val hash = groups.keys.count { it.contains(";md5;",true) || it.contains(";sha256;",true) }
                    val native = dynamic.count { it.api.matches(Regex("csp_[A-Za-z0-9_]{1,120}")) }
                    log("input=$index manifest=${sites.joinToString("|") { it.hash }.sha256().take(16)} sites=${sites.size}")
                    log("input=$index all=${sites.size} direct=$direct csp=$native/${dynamic.size} scripts=$scripts groups=$proto pinned=$hash")
                    if (args.getString("tools") == "1") for ((position,site) in sites.withIndex()) {
                        if (Regex("云盘|设置|推送|媒体库|壁纸|片单|玩偶").containsMatchIn(site.name)) {
                            val api = site.api.takeIf { it.matches(Regex("csp_[A-Za-z0-9_]{1,120}")) } ?: "other"
                            val label = site.name.filter { it in '\u4e00'..'\u9fff' || it.isLetterOrDigit() || it in " -_" }.take(40)
                            log("input=$index position=$position label=$label api=$api")
                        }
                    }
                }
                log("unique=${unique.size}, authorized=$authorized")
                source.dispose()
                vault.flush()
            }
        } finally {
            Net.lookup.configure(dns)
            scratch.deleteRecursively()
        }
    }
}
