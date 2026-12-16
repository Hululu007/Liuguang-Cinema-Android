package cn.liuguang.cinema.ui

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.automirrored.outlined.Login
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.PlaybackService
import kotlinx.coroutines.*

@Composable fun Cloud(model: CinemaModel, screen: Screen) {
    val context = LocalContext.current
    val layout = LocalLayout.current
    val server = screen == Screen.Server
    val choices = Provider.entries.filter { it.server == server }
    val scope = rememberCoroutineScope()
    var accounts by remember { mutableStateOf(Account.read(model.store).filter { it.type.server == server }) }
    var selected by rememberSaveable { mutableStateOf(accounts.firstOrNull()?.id.orEmpty()) }
    val account = accounts.find { it.id == selected }
    var adding by remember { mutableStateOf<Provider?>(null) }
    var choose by remember { mutableStateOf(false) }
    var returnShare by remember { mutableStateOf<String?>(null) }
    var web by remember { mutableStateOf<Account?>(null) }
    var removing by remember { mutableStateOf<Account?>(null) }
    var checking by remember { mutableStateOf<Job?>(null) }
    var error by remember { mutableStateOf("") }
    var formError by remember { mutableStateOf("") }
    var keyword by rememberSaveable { mutableStateOf("") }
    var term by rememberSaveable { mutableStateOf("") }
    var marker by remember { mutableStateOf("") }
    var result by remember { mutableStateOf(Folder(emptyList())) }
    var busy by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var playback by remember { mutableStateOf<Job?>(null) }
    var pathIds by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    var pathNames by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    fun navigate(ids: List<String>, names: List<String>, query: String = "") {
        playback?.cancel()
        pathIds = ArrayList(ids); pathNames = ArrayList(names)
        marker = ""; term = query; keyword = query
        result = Folder(emptyList())
        refresh++
    }
    fun update(items: List<Account>) {
        val others = Account.read(model.store).filter { it.type.server != server }
        accounts = items
        Account.save(model.store, others + items)
        selected = items.firstOrNull()?.id.orEmpty()
        navigate(emptyList(),emptyList())
    }
    LaunchedEffect(model.pendingDrive,model.driveLookup) {
        if (server) return@LaunchedEffect
        model.pendingDrive?.let {
            adding = it
            returnShare = model.returnShare
            model.returnShare = null
            model.pendingDrive = null
        }
        model.driveLookup?.let { (id,name) ->
            model.driveLookup = null
            accounts.firstOrNull { it.id == id }?.let {
                selected = it.id
                navigate(emptyList(),emptyList(),name)
            }
        }
    }
    fun close() {
        returnShare = null
        checking?.cancel(); checking = null; adding = null; web = null; formError = ""
    }
    fun verify(value: Account) {
        if (checking != null) return
        formError = ""
        checking = scope.launch {
            try {
                val checked = Servers.verify(value)
                ensureActive()
                update(listOf(checked) + accounts.filter { it.id != checked.id })
                adding = null; web = null
                returnShare?.let { model.shareInput = it }
                returnShare = null
                model.alert("已连接 ${checked.name}")
            } catch (ex: Exception) { if (ex !is CancellationException) formError = ex.forUser() }
            finally { if (isActive) checking = null }
        }
    }
    fun up() {
        when {
            web != null -> close()
            term.isNotBlank() -> navigate(pathIds,pathNames)
            pathIds.isNotEmpty() -> navigate(pathIds.dropLast(1),pathNames.dropLast(1))
            else -> model.back()
        }
    }
    BackHandler { up() }
    LaunchedEffect(account, refresh, marker) {
        error = ""
        if (account == null) { busy = false; return@LaunchedEffect }
        busy = true
        try {
            val folder = Servers.folder(account,pathIds.lastOrNull().orEmpty(),term,marker)
            ensureActive()
            result = if (marker.isEmpty()) folder else folder.copy(items = (result.items + folder.items).distinctBy { it.id })
        } catch (ex: Exception) { if (ex is CancellationException) throw ex else error = ex.forUser() }
        finally { busy = false }
    }
    if (web != null) {
        CloudLogin(web!!, formError, checking != null, { close() }, { verify(it) })
        return
    }
    Column(Modifier.fillMaxSize()) {
        Head(screen.title, { up() }) {
            if (account != null) {
                if (!server) Tool(Icons.Outlined.Link,"打开网盘分享") { model.shareInput = "" }
                Tool(Icons.Outlined.Add,"添加账号") { choose = true }
                Tool(Icons.Outlined.Refresh,"刷新") { marker = ""; refresh++ }
                Tool(Icons.AutoMirrored.Outlined.Logout,"移除账号") { removing = account }
            }
        }
        Column(Modifier.padding(horizontal = layout.edge), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (server && account != null && LocalNetwork.address(account.url))
                localAccess("浏览本地服务器的目录和媒体需要本地网络权限。") { refresh++ }
            if (accounts.isNotEmpty()) Tags(accounts.map { it.name },accounts.indexOf(account)) {
                selected = accounts[it].id; navigate(emptyList(), emptyList())
            }
            if (account == null) {
                CloudLanding(model,server,choices) { formError = ""; adding = it }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (pathIds.isNotEmpty() || term.isNotEmpty()) Tool(Icons.Outlined.ArrowUpward,"上一级",{ up() })
                    Text((listOf(account.name) + pathNames).joinToString(" / "), Modifier.weight(1f), maxLines = 1,
                        overflow = TextOverflow.Ellipsis, style = typography.titleMedium)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { Field(if (account.type.basic) "筛选此目录" else "搜索媒体",keyword,limit = 100) { keyword = it } }
                    Tool(Icons.Outlined.Search,"执行搜索") { navigate(pathIds,pathNames,keyword.trim()) }
                }
                if (busy || playback != null) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (error.isNotBlank()) Hint(error,"重试") { refresh++ }
                if (result.items.isEmpty() && !busy && error.isEmpty()) Hint("当前目录没有匹配的文件。")
                val position = key(account.id,pathIds,term) { rememberLazyListState() }
                LazyColumn(Modifier.weight(1f), state = position, contentPadding = PaddingValues(bottom = 24.dp)) {
                    items(result.items) { file ->
                        val label = when { file.directory -> "文件夹"; file.size > 0 -> formatBytes(file.size); else -> file.description }
                        Entry(file.name,label, if (file.directory) Icons.Outlined.Folder else if (file.audio) Icons.Outlined.MusicNote else Icons.Outlined.PlayCircle) {
                            if (file.directory) navigate(pathIds + file.id, pathNames + file.name)
                            else {
                                playback?.cancel()
                                playback = scope.launch {
                                    try {
                                        val value = Servers.play(account,file,model.store)
                                        ensureActive()
                                        model.play(value)
                                    } catch (ex: Exception) { if (ex !is CancellationException) model.alert(ex.forUser()) }
                                    finally { if (isActive) playback = null }
                                }
                            }
                        }
                    }
                    if (result.next.isNotBlank()) item { Action("下一页",enabled = !busy) { marker = result.next } }
                }
            }
        }
    }
    if (choose) Form(if (server) "添加媒体服务器" else "添加网盘账号",{ choose = false }) {
        DriveTypes(choices) { formError = ""; choose = false; adding = it }
    }
    adding?.let { kind ->
        var label by remember(kind) { mutableStateOf("") }
        var url by remember(kind) { mutableStateOf("") }
        var login by remember(kind) { mutableStateOf("") }
        var secret by remember(kind) { mutableStateOf("") }
        var insecure by remember { mutableStateOf(false) }
        val unencrypted = kind.server && url.trim().startsWith("http://",true)
        Form("连接${kind.label}", { close() }) {
            if (!kind.server) DriveAppAction(kind,checking == null)
            Field("显示名称（选填）", label,limit = 80) { label = it }
            if (kind.server) {
                Field("服务器地址",url,paste = true) { url = it; insecure = false }
                Field("用户名",login,limit = 160) { login = it }
                Field("密码",secret,secret = true) { secret = it }
                if (unencrypted) Toggle("允许在可信网络使用 HTTP","登录信息和媒体内容可能被同网设备读取",insecure) { insecure = it }
            } else if (kind == Provider.ALI) {
                Text("使用自己在阿里云盘开放平台获得的访问令牌。到期后需要重新授权。")
                Field("Open API Access Token",secret,secret = true,paste = true) { secret = it.trim() }
                TextButton({ launchBrowser(context,model,"https://www.alipan.com/developer") }) { Text("前往开放平台") }
            } else {
                Text("可先在客户端登录，再到官网完成授权。确认账号后点「连接此账号」。",style = typography.bodyMedium)
            }
            if (formError.isNotBlank()) Text(formError,color = palette.error)
            if (checking != null) LinearProgressIndicator(Modifier.fillMaxWidth())
            val network = !kind.server || !LocalNetwork.address(url) || localAccess("连接此服务器需要本地网络权限。")
            val enabled = when {
                kind.server -> network && url.trim().web() && (!unencrypted || insecure)
                kind.browser -> true
                else -> secret.isNotBlank()
            }
            Action(if (kind.browser) "打开官方登录页" else "验证并保存",Icons.AutoMirrored.Outlined.Login,true,enabled && checking == null) {
                val a = Account(kind,label.trim().ifBlank { kind.label },url.trim(),login.trim(),secret)
                if (kind.browser) { web = a; adding = null } else verify(a)
            }
        }
    }
    removing?.let { a ->
        Confirm("从本机移除账号？","将停止来自 ${a.name} 的媒体播放并删除已保存的会话。历史和收藏单独管理。","移除",{ removing = null }) {
            if (PlaybackService.instance.value?.current?.film?.site == a.source) PlaybackService.instance.value?.end()
            update(accounts.filterNot { it.id == a.id })
            removing = null
        }
    }
}

/** The WebView is only a first-party sign-in surface. No JS bridge, file access or third-party navigation. */
@SuppressLint("SetJavaScriptEnabled")
@Composable private fun CloudLogin(account: Account, error: String, busy: Boolean, close: () -> Unit, connect: (Account) -> Unit) {
    val provider = account.type
    var origin by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    val manager = remember { CookieManager.getInstance() }
    var ready by remember { mutableStateOf(false) }
    DisposableEffect(Unit) {
        manager.removeAllCookies { ready = true }
        onDispose { manager.removeAllCookies(null); manager.flush(); android.webkit.WebStorage.getInstance().deleteAllData() }
    }
    Column(Modifier.fillMaxSize()) {
        Head(provider.label, close)
        Text(origin.ifBlank { "正在打开官网" },Modifier.padding(horizontal = 16.dp), style = typography.bodySmall)
        Column(Modifier.padding(horizontal = 14.dp)) {
            DriveAppAction(provider,!busy) { status = "" }
        }
        if (ready) AndroidView(factory = { ctx ->
            WebView(ctx).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
                manager.setAcceptThirdPartyCookies(this,false)
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                        val url = request.url
                        if (!provider.loginHost(url)) return true
                        if (!request.isForMainFrame || !request.hasGesture() || request.isRedirect) return false
                        val page = view.url?.let(android.net.Uri::parse) ?: return false
                        return provider.tryVerifiedLogin(view.context,page,url)
                    }
                    override fun onPageFinished(view: WebView,url: String) { origin = url.label() }
                }
                loadUrl(provider.web)
            }
        }, modifier = Modifier.weight(1f).fillMaxWidth(), onRelease = { it.stopLoading(); it.clearCache(true); it.destroy() })
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (error.isNotBlank() || status.isNotBlank()) Text(error.ifBlank { status },color = palette.error)
        Action("连接此账号",Icons.Outlined.CheckCircle,true,!busy && ready,Modifier.fillMaxWidth().padding(14.dp)) {
            val session = manager.getCookie(provider.web).orEmpty()
            if (session.isBlank()) status = "请先在官网完成登录"
            else { status = ""; connect(account.copy(secret = session)) }
        }
    }
}
