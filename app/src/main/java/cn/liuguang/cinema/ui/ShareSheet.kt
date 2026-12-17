package cn.liuguang.cinema.ui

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

private class Browsing(val api: ShareBrowser, val path: List<SharedItem>, val page: SharedPage, val previous: Browsing? = null)

@Composable internal fun ShareSheet(model: CinemaModel, initial: String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var raw by remember { mutableStateOf(initial) }
    var editing by remember { mutableStateOf(initial.isBlank()) }
    val link = remember(raw) { CloudShare.parse(raw) }
    var code by remember(raw) { mutableStateOf(link?.code.orEmpty()) }
    val accounts = remember(link) { Account.read(model.store).filter { it.type == link?.provider } }
    var index by remember(link) { mutableIntStateOf(0) }
    val account = accounts.getOrNull(index)
    var reading by remember { mutableStateOf<Browsing?>(null) }
    var choice by remember { mutableStateOf<SharedItem?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    var message by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    fun close() {
        job?.cancel()
        model.shareInput = null
        if (saving) model.alert("已停止等待，已提交的转存可在个人网盘查看")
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
    fun login() {
        model.pendingDrive = link?.provider
        model.returnShare = raw
        close()
        model.go(Screen.Cloud)
    }
    LaunchedEffect(link, account, initial) {
        if (initial.isBlank() || link == null || reading != null || job != null) return@LaunchedEffect
        if (link.provider == Provider.BAIDU && account == null) return@LaunchedEffect
        val api = ShareBrowser(link, account)
        val password = code
        operation {
            api.connect(password)
            val folder = api.list()
            withContext(Dispatchers.Main.immediate) { reading = Browsing(api, emptyList(), folder) }
        }
    }
    val current = reading
    val selected = choice
    Form(link?.let { "${it.provider.label}分享" } ?: "打开网盘分享",{ close() }) {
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
                if (accounts.size > 1) Tags(accounts.map { it.name },index) { if (job == null) index = it }
                val needs = account == null && link.provider == Provider.BAIDU
                Hint(if (needs) "百度网盘需要先登录才能读取目录。"
                    else if (link.provider == Provider.BAIDU) "使用「${account?.name}」读取分享。此步骤不会转存文件。"
                    else "只向${link.provider.label}请求目录。提取码不会保存到片库。")
                if (!needs) Action("查看分享文件",Icons.Outlined.FolderOpen,true,job == null,Modifier.fillMaxWidth()) {
                    val api = ShareBrowser(link,account)
                    val password = code
                    operation {
                        api.connect(password)
                        val folder = api.list()
                        withContext(Dispatchers.Main.immediate) { reading = Browsing(api,emptyList(),folder) }
                    }
                } else Action("连接百度网盘",Icons.Outlined.Cloud,true,job == null) { login() }
            }
        } else if (selected == null) {
            Section(current.path.lastOrNull()?.file?.name ?: "分享文件", action = if (current.previous == null) "更换链接" else "上一级") {
                if (job == null) { reading = current.previous; message = "" }
            }
            val files = current.page.items.filter { it.file.directory || it.file.playable() }
            if (files.isEmpty()) Hint("这一页没有可播放的媒体或文件夹")
            else key(current.path) {
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 324.dp)) {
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
            }
            if (current.page.next.isNotBlank()) Action("加载更多文件",enabled = job == null) {
                operation {
                    val more = current.api.list(current.path.lastOrNull(),current.page.next)
                    val all = (current.page.items + more.items).distinctBy { it.file.id }
                    val fresh = SharedPage(all,if (all.size == current.page.items.size) "" else more.next)
                    withContext(Dispatchers.Main.immediate) { reading = Browsing(current.api,current.path,fresh,current.previous) }
                }
            }
        } else {
            Section("选中的文件",action = "返回目录") { if (job == null) { choice = null; message = "" } }
            Text(selected.file.name,style = typography.titleMedium)
            val cached = current.api.cached(selected)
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
                    Hint(if (cached == null) "将此文件保存在「${account.name} / 流光影院」，如有需要会新建目录。文件会占用网盘空间，播放结束后保留。"
                        else "文件已保存到所选个人网盘，可以重试播放。")
                    Action(if (cached == null) "确认转存并播放" else "播放已转存文件",Icons.Outlined.PlayArrow,true,job == null,Modifier.fillMaxWidth()) {
                        saving = cached == null
                        operation {
                            fun connected() = Account.read(model.store).any { it == account }
                            if (!connected()) throw UserProblem("账号已变更，请重新选择")
                            val item = current.api.save(selected)
                            ensureActive()
                            val playback = Servers.play(account,item,model.store)
                            withContext(Dispatchers.Main.immediate) {
                                if (!connected()) throw UserProblem("账号已变更，请重新选择")
                                model.shareInput = null
                                model.play(playback)
                            }
                        }
                    }
                }
            }
        }
        if (message.isNotBlank()) Text(message,color = palette.error)
        if (job != null) LinearProgressIndicator(Modifier.fillMaxWidth())
        else if (link != null) Action("在官网打开",Icons.AutoMirrored.Outlined.OpenInNew,modifier = Modifier.fillMaxWidth()) {
            launchBrowser(context,model,link.official)
        }
    }
}
