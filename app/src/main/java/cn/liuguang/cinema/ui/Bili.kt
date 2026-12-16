package cn.liuguang.cinema.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.PlaybackService
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeEncoder
import kotlinx.coroutines.*

@Composable fun QrImage(value: String, label: String, modifier: Modifier = Modifier) {
    val image = remember(value) { BarcodeEncoder().encodeBitmap(value, BarcodeFormat.QR_CODE, 608, 608).asImageBitmap() }
    Image(image,label,modifier.size(224.dp))
}

@Composable fun Bili(model: CinemaModel) {
    val store = model.store
    val layout = LocalLayout.current
    var profile by remember { mutableStateOf(BiliClient.profile(store)) }
    var loggingOut by remember { mutableStateOf(false) }
    var login by remember { mutableIntStateOf(0) }
    var qr by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var order by rememberSaveable { mutableIntStateOf(0) }
    var folder by rememberSaveable { mutableLongStateOf(0L) }
    var folders by remember { mutableStateOf<List<BiliClient.Folder>>(emptyList()) }
    var term by rememberSaveable { mutableStateOf("") }
    var input by rememberSaveable { mutableStateOf("") }
    var page by remember { mutableIntStateOf(1) }
    var items by remember { mutableStateOf<List<Film>>(emptyList()) }
    var more by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var refresh by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(false) }
    var sort by remember { mutableStateOf(false) }
    val session = profile
    fun reset() { page = 1; refresh++; items = emptyList(); more = false; error = "" }
    LaunchedEffect(login) {
        if (login <= 0 || session != null) return@LaunchedEffect
        qr = ""; note = "正在生成登录码"
        try {
            val challenge = BiliClient.challenge()
            qr = challenge.address
            note = "请用已登录的哔哩哔哩客户端扫码"
            profile = BiliClient.login(store,challenge) { note = it }
            qr = ""; login = 0; note = ""; reset()
        } catch (ex: Exception) {
            if (ex is CancellationException) throw ex
            note = ex.forUser(); qr = ""
        }
    }
    LaunchedEffect(session, tab, folder, order, term, page, refresh) {
        if (session == null) return@LaunchedEffect
        loading = true
        error = ""
        try {
            if (tab == 0 && (folders.isEmpty() || page == 1)) {
                folders = BiliClient.folders(store, session)
                if (folders.isEmpty()) return@LaunchedEffect
                if (folders.none { it.id == folder }) { folder = folders.first().id; return@LaunchedEffect }
            }
            val result = BiliClient.library(store,session,tab,folder,term,order,page)
            ensureActive()
            items = (if (page == 1) result.items else items + result.items).distinctBy { it.id }
            more = result.more
        } catch (ex: Exception) { if (ex is CancellationException) throw ex else error = ex.forUser() }
        finally { loading = false }
    }
    Column(Modifier.fillMaxSize()) {
        Head("哔哩哔哩", { model.back() }) {
            if (session != null) {
                Tool(Icons.Outlined.Tune, "播放偏好") { sort = true }
                Tool(Icons.Outlined.Refresh,"刷新") { reset() }
                Tool(Icons.Outlined.Logout,"退出账号") { loggingOut = true }
            }
        }
        if (session == null) Column(Modifier.align(Alignment.CenterHorizontally).widthIn(max = 560.dp).verticalScroll(rememberScrollState())
            .padding(layout.edge), verticalArrangement = Arrangement.spacedBy(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            if (qr.isEmpty()) Hero(Film("bili","login","你的收藏与追番",remark = "扫码后在这台设备访问"),action = if (login == 0) "扫码登录" else "刷新二维码") { login++ }
            else QrImage(qr,"哔哩哔哩登录二维码")
            if (note.isNotBlank()) Text(note, style = typography.titleMedium)
            if (qr.isNotBlank()) Buttons {
                Action("刷新二维码",Icons.Outlined.Refresh) { login++ }
                Action("取消") { login = 0; qr = ""; note = "" }
            }
            Text("只向哔哩哔哩的官方服务读取个人内容。观看权限以当前账号为准。登录会话在本机加密保存。", color = palette.onSurfaceVariant)
        } else Column(Modifier.fillMaxSize().padding(horizontal = layout.edge)) {
            Text(session.name, style = typography.labelLarge,color = palette.secondary)
            Tags(listOf("收藏夹","追番","追剧"),tab) { tab = it; term = ""; input = ""; order = 0; reset() }
            if (tab == 0) {
                if (folders.isNotEmpty()) Tags(folders.map { it.name },folders.indexOfFirst { it.id == folder }) {
                    folder = folders[it].id; reset()
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { Field("在收藏夹中搜索",input,limit = 128) { input = it } }
                    Tool(Icons.Outlined.Search,"搜索收藏夹") { term = input.trim(); reset() }
                }
            }
            Tags(if (tab == 0) listOf("最近收藏","最近发布","播放量") else listOf("全部","想看","在看","看过"),order) {
                order = it; reset()
            }
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (error.isNotBlank()) Hint(error,"重试") { refresh++ }
            else if (items.isEmpty() && !loading) Hint("当前分组还没有内容。")
            val grid = key(tab,folder,order,term) { rememberLazyGridState() }
            LazyVerticalGrid(GridCells.Adaptive(if (tab == 0) layout.minPoster * 1.35f else layout.minPoster), Modifier.weight(1f),
                state = grid, verticalArrangement = Arrangement.spacedBy(layout.gap),
                horizontalArrangement = Arrangement.spacedBy(layout.gap), contentPadding = PaddingValues(vertical = 10.dp)) {
                items(items,key = { it.id }) { film -> Poster(film,wide = tab == 0) { model.open(film) } }
                if (more) item(span = { GridItemSpan(maxLineSpan) }) { Action("下一页",enabled = !loading && error.isEmpty()) { page++ } }
            }
        }
    }
    if (sort) Form("哔哩哔哩播放偏好", { sort = false }) {
        SavedChoice(model,"bili.quality","首选清晰度", listOf("360P","480P","720P","1080P"),listOf("16","32","64","80"),"80")
        Text("优先使用账号获准播放的单文件线路，受限或分段内容可在官方页面打开。")
        SavedToggle(model, "danmaku","载入弹幕","使用视频对应的公开弹幕",true)
    }
    if (loggingOut) Confirm("退出哔哩哔哩？","将移除此设备的登录会话和个人列表。已保存的播放历史与本地收藏单独管理。","退出",{ loggingOut = false }) {
        if (PlaybackService.instance.value?.current?.film?.site == "bili") PlaybackService.instance.value?.end()
        store.put("bili.session",null); store.put("bili.profile",null); profile = null; login = 0
        folders = emptyList(); folder = 0; input = ""; term = ""; qr = ""; note = ""; reset(); loggingOut = false
    }
}
