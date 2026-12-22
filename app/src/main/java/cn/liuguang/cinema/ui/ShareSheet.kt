package cn.liuguang.cinema.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*

private class Browsing(val api: ShareBrowser, val path: List<SharedItem>, val page: SharedPage,
                       val previous: Browsing? = null, val cursors: FeedCursor = FeedCursor())

@Composable internal fun ShareSheet(model: CinemaModel, request: ShareRequest) {
    val initial = request.address
    val context = LocalContext.current
    var raw by remember { mutableStateOf(initial) }
    var editing by remember { mutableStateOf(initial.isBlank()) }
    val target = request.episode?.takeIf { !editing && raw == initial }
    val link = remember(raw,target) { target?.link ?: CloudShare.parse(raw) }
    var code by remember(raw) { mutableStateOf(link?.code.orEmpty()) }
    val revision by model.store.revision.collectAsState()
    val accounts = remember(link,revision) { if (model.store.flag("private")) emptyList() else Account.read(model.store).filter { it.type == link?.provider } }
    var authorizing by remember { mutableStateOf(model.shareNeedsLogin && accounts.isEmpty()) }
    val account = remember(link,accounts,revision) {
        link?.let { CloudCredentials.preferred(model.store,it.provider,accounts) }
    }
    val index = accounts.indexOfFirst { it.id == account?.id }.coerceAtLeast(0)
    // Cancel the old reader when login, the default account or incognito mode
    // changes. Never show or submit a selection with another account's session.
    val incognito = model.store.flag("private")
    val scope = key(link,account,incognito) { rememberCoroutineScope() }
    var reading by remember(link,account,incognito) { mutableStateOf<Browsing?>(null) }
    var choice by remember(link,account,incognito) { mutableStateOf<SharedItem?>(null) }
    var job by remember(link,account,incognito) { mutableStateOf<Job?>(null) }
    var message by remember(link,account,incognito) { mutableStateOf("") }
    var saving by remember(link,account,incognito) { mutableStateOf(false) }
    fun currentSession(): Boolean = model.viewingShare === request && model.store.flag("private") == incognito &&
        (link == null || incognito || CloudCredentials.preferred(model.store,link.provider) == account)
    fun close() {
        job?.cancel()
        model.shareInput = null
        model.shareNeedsLogin = false
        if (saving && choice?.let { reading?.api?.pending(it) } == true)
            model.alert("已停止等待，已提交的转存可在个人网盘查看")
    }
    fun operation(block: suspend CoroutineScope.() -> Unit) {
        if (job != null) return
        message = ""
        job = scope.launch {
            try { withContext(Dispatchers.IO) { block() } }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { message = e.forUser() }
            finally { if (isActive) { job = null; saving = false } }
        }
    }
    fun login() { if (link != null) authorizing = true }
    if (authorizing && link != null) {
        androidx.compose.ui.window.Dialog(onDismissRequest = { authorizing = false },
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
            Box(Modifier.fillMaxSize().background(palette.surface)) {
                AuthorizationPage(model,LoginSite.of(link.provider),{ authorizing = false },{ web ->
                    model.pendingDrive = web.type
                    model.returnShare = if (target != null) request else ShareRequest(raw)
                    close()
                    model.go(Screen.Cloud)
                }) { result ->
                    if (result is LoginStep.Drive) {
                        authorizing = false
                        model.shareNeedsLogin = false
                        reading = null
                        choice = null
                    }
                }
            }
        }
    }
    fun readShare(share: CloudShare) {
        val api = ShareBrowser(share,account,current=::currentSession)
        val password = code
        operation {
            api.connect(password)
            val result = api.open(target)
            withContext(Dispatchers.Main.immediate) {
                if (!currentSession()) return@withContext
                reading = Browsing(api,emptyList(),result.root)
                choice = result.selection
                if (target != null && result.selection == null)
                    message = "未能在分享中确认所选分集，请核对目录后选择文件。"
            }
        }
    }
    LaunchedEffect(link, account, incognito, initial, authorizing) {
        if (authorizing || editing || initial.isBlank() || link == null || reading != null || job != null) return@LaunchedEffect
        if (link.provider == Provider.BAIDU && account == null) return@LaunchedEffect
        readShare(link)
    }
    val current = reading
    val selected = choice
    if (!authorizing) Form(link?.let { "${it.provider.label}分享" } ?: "打开网盘分享",{ close() }) {
        if (current == null) {
            if (editing || link == null) {
                Field("分享链接或分享文本",raw,lines = 2,limit = 8192,paste = true) {
                    if (job == null) { raw = it; message = "" }
                }
            }
            if (link == null) {
                Hint(if (raw.isBlank()) "支持阿里云盘、夸克、UC 和百度网盘。可以一起粘贴提取码。"
                    else "没有识别到唯一的分享，请仅保留一条官方分享链接。")
            } else {
                if (!editing) Panel { Entry(link.official.label() + " · " + link.id.take(12),"重新输入",Icons.Outlined.Link) {
                    if (job == null) { raw = ""; editing = true; message = "" }
                } }
                Field("提取码（若有）",code,secret = true,limit = 64,paste = true) { if (job == null) code = it.trim() }
                if (accounts.size > 1) Tags(accounts.map { it.name },index) { picked ->
                    if (job == null && index != picked) {
                        CloudCredentials.select(model.store,accounts[picked])
                        model.catalog.accountChanged()
                        reading = null
                        choice = null
                    }
                }
                val needs = account == null && link.provider == Provider.BAIDU
                Hint(if (needs) "百度网盘需要先登录才能读取目录。"
                    else if (link.provider == Provider.BAIDU) "使用「${account?.name}」读取分享。此步骤不会转存文件。"
                    else "只向${link.provider.label}请求目录。提取码不会保存到片库。")
                if (!needs) Action("查看分享文件",Icons.Outlined.FolderOpen,true,job == null,Modifier.fillMaxWidth()) {
                    readShare(link)
                } else Action("连接百度网盘",Icons.Outlined.Cloud,true,job == null) { login() }
            }
        } else if (selected == null) {
            Section(current.path.lastOrNull()?.file?.name ?: "分享文件", action = if (current.previous == null) "更换链接" else "上一级") {
                if (job == null) { reading = current.previous; message = "" }
            }
            val files = current.page.items.filter { it.file.directory || it.file.playable() }
            key(current.api,current.path) {
                val list = rememberLazyListState()
                val feed = rememberFeed(list)
                Box(Modifier.fillMaxWidth().heightIn(max = 324.dp)) {
                    LazyColumn(Modifier.fillMaxWidth().then(feed.input),list,
                        contentPadding = PaddingValues(bottom=feed.bottomInset(0.dp))) {
                        if (files.isEmpty()) item {
                            if (current.page.next.isNotBlank()) FeedContinuation("本页没有可播放的媒体或文件夹",feed)
                            else Text("没有可播放的媒体或文件夹",Modifier.padding(12.dp))
                        }
                        items(files,key = { it.file.id }) { entry ->
                            val file = entry.file
                            Entry(file.name, if (file.directory) "文件夹" else formatBytes(file.size),
                                if (file.directory) Icons.Outlined.Folder else if (file.audio) Icons.Outlined.MusicNote else Icons.Outlined.PlayCircle) {
                                if (job == null) {
                                    if (file.directory) operation {
                                        val folder = current.api.list(entry)
                                        withContext(Dispatchers.Main.immediate) { reading = Browsing(current.api,current.path + entry,folder,current) }
                                    } else { choice = entry; message = "" }
                                }
                            }
                        }
                    }
                    FeedNavigation(feed,current.page.next.takeIf { it.isNotBlank() },job != null,
                        !authorizing && model.viewingShare === request,tvBack=false) {
                        if (reading === current && job == null && currentSession()) operation {
                            val more = current.api.list(current.path.lastOrNull(),current.page.next)
                            val all = (current.page.items + more.items).distinctBy { it.file.id }
                            withContext(Dispatchers.Main.immediate) {
                                if (reading === current && currentSession()) {
                                    val next = current.cursors.advance(current.page.next,more.next)
                                    reading = Browsing(current.api,current.path,SharedPage(all,next),current.previous,current.cursors)
                                }
                            }
                        }
                    }
                }
            }
        } else {
            Section(if (target?.matches(selected) == true) "已核对本集" else "选中的文件",action = "返回目录") { if (job == null) { choice = null; message = "" } }
            Text(selected.file.name,style = typography.titleMedium)
            val receipt = remember(account,link,selected) {
                if (link != null && account != null) DriveCopies.index(account,link,selected.file) else null
            }
            val savedHere = current.api.cached(selected)
            val earlier = remember(receipt,revision) { DriveCopies.find(model.store,receipt,selected.file) }
            val cached = savedHere ?: earlier
            when {
                link?.provider == Provider.ALI || current.api.pending(selected) -> {
                    Hint(if (link?.provider == Provider.ALI) "先在阿里云盘中保存文件，再到个人网盘按片名查找。"
                        else "请到个人网盘检查转存结果，避免重复提交。")
                    if (account != null) Action("在个人网盘查找",Icons.Outlined.Search,true) {
                        model.driveLookup = account.id to selected.file.name.take(100)
                        close()
                        model.go(Screen.Cloud)
                    } else Action("连接个人网盘",Icons.Outlined.Cloud,true) { login() }
                }
                account == null -> Action("连接${link?.provider?.label.orEmpty()}",Icons.Outlined.Cloud,true) { login() }
                else -> {
                    if (savedHere == null && earlier != null && receipt != null && message.isNotBlank()) {
                        Action("文件已移除？忘记这条转存记录",enabled = job == null) {
                            DriveCopies.forget(model.store,receipt,earlier.id)
                            message = ""
                        }
                    }
                    Hint(if (cached == null) "将此文件保存在「${account.name} / 流光影院」，如有需要会新建目录。文件会占用网盘空间，播放结束后保留。"
                        else "文件已保存到所选个人网盘，可以重试播放。")
                    Action(if (cached == null) "确认转存并播放" else "播放已转存文件",Icons.Outlined.PlayArrow,true,job == null,Modifier.fillMaxWidth()) {
                        saving = cached == null
                        operation {
                            if (!currentSession()) throw UserProblem("账号已变更，请重新选择")
                            val item = cached ?: current.api.save(selected).also {
                                if (currentSession()) DriveCopies.remember(model.store,receipt,it.id)
                            }
                            ensureActive()
                            if (!currentSession()) throw UserProblem("账号已变更，请重新选择")
                            val playback = Servers.play(account,item,model.store)
                            withContext(Dispatchers.Main.immediate) {
                                if (!currentSession()) throw UserProblem("账号已变更，请重新选择")
                                model.shareInput = null
                                val open = request.playVerified?.takeIf { target?.matches(selected) == true }
                                if (open != null) open(playback) else model.play(playback)
                            }
                        }
                    }
                }
            }
        }
        if (message.isNotBlank()) Text(message,color = palette.error)
        if (target != null && request.site != null &&
            model.catalog.siteGrant(request.site) != null && !saving && job == null && !incognito)
            TextButton({ model.openUnifiedAuth(request.site) },Modifier.focusRing(controlRadius)) { Text("仓库账号授权") }
        if (target != null && request.useSite != null && !saving) {
            Action("使用站点原线路",Icons.Outlined.PlayCircle,modifier=Modifier.fillMaxWidth()) {
                close()
                request.useSite.invoke()
            }
        }
        if (job != null) LinearProgressIndicator(Modifier.fillMaxWidth())
        else if (link != null) Action("在官网打开",Icons.AutoMirrored.Outlined.OpenInNew,modifier = Modifier.fillMaxWidth()) {
            launchBrowser(context,model,link.official)
        }
    }
}
