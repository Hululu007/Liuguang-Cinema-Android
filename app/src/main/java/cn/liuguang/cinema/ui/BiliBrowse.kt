package cn.liuguang.cinema.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.CinemaModel
import cn.liuguang.cinema.Screen
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*

@Composable fun Bili(model: CinemaModel) {
    val store = model.store
    val library = store.biliLibrary
    val generation by library.generation.collectAsState()
    val privateMode = remember(generation) { store.flag("private") }
    val profile = remember(generation) { if (privateMode) null else BiliClient.profile(store) }
    var section by rememberSaveable { mutableIntStateOf(0) }
    var sync by remember(generation) { mutableStateOf(false) }
    var preferences by remember { mutableStateOf(false) }
    val visible = model.showing(Screen.Bili)
    val scope = rememberCoroutineScope()
    val layout = LocalLayout.current
    BackHandler(visible && section != 0 && !sync && !preferences) { section = 0 }
    if (section == 2 && !privateMode) {
        // Saving an authorization changes the account generation before the
        // watcher completes. Keep its page alive through that final callback.
        var signingIn by remember { mutableStateOf(profile == null) }
        if (signingIn) {
            AuthorizationPage(model,LoginSite.BILI,{ section = 0 },active=visible) { result ->
                if (result is LoginStep.Bili) { signingIn = false; model.alert("已登录哔哩哔哩") }
            }
        } else if (profile != null) key(generation) { BiliAccount(model) { section = 0 } }
        else LaunchedEffect(Unit) { section = 0 }
        return
    }
    LaunchedEffect(privateMode) { if (privateMode && section == 2) section = 0 }
    val tvEntry = remember { FocusRequester() }
    if (layout.tv) TvInitialFocus(tvEntry,section)
    Column(Modifier.fillMaxSize()) {
        Head("哔哩哔哩",{ if (section == 0) model.back() else section = 0 }) {
            Tool(Icons.Outlined.Tune,"播放偏好",Modifier.focusRequester(tvEntry)) { preferences = true }
            if (!privateMode) Tool(Icons.Outlined.Sync,"媒体库同步") {
                if (profile == null) section = 2 else sync = true
            }
        }
        Column(Modifier.fillMaxSize().padding(horizontal=layout.edge),verticalArrangement=Arrangement.spacedBy(6.dp)) {
            val labels = if (privateMode) listOf("无痕浏览","本机记录")
                else listOf("发现","观看记录",if (profile == null) "扫码登录" else "收藏与追番")
            Tags(labels,section.coerceAtMost(labels.lastIndex)) { section = it }
            val active = visible && !sync && !preferences && model.biliVerification == null
            key(generation) {
                if (section == 1) BiliHistory(model,active)
                else BiliExplore(model,privateMode,active)
            }
        }
    }
    if (preferences) BiliPlaybackOptions(model) { preferences = false }
    val expected = generation
    if (sync && profile != null) BiliSyncPanel(store,profile,expected,{ sync = false }) { read,folder,history ->
        scope.launch {
            try {
                library.configure(expected,read,folder,history)
                sync = false
                store.flush("bili.sync")
                model.alert("已保存 B 站媒体库同步设置")
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { model.alert(error.forUser()) }
        }
    }
}

@Composable private fun BiliExplore(model: CinemaModel,privateMode: Boolean,active: Boolean) {
    val store = model.store
    val layout = LocalLayout.current
    val focus = LocalFocusManager.current
    val regions = BiliDirectory.discovery
    var region by remember { mutableIntStateOf(0) }
    var editing by remember { mutableStateOf("") }
    var keyword by remember { mutableStateOf("") }
    var order by remember { mutableIntStateOf(0) }
    var length by remember { mutableIntStateOf(0) }
    var videosOnly by remember { mutableStateOf(false) }
    var options by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    val searching = keyword.isNotBlank()
    fun search() {
        focus.clearFocus()
        val text = editing.trim()
        if (text.isBlank()) { keyword = ""; return }
        if (text.web()) {
            model.alert("请输入视频标题、BV、av、ss 或 ep 编号")
            return
        }
        keyword = text
        refresh++
    }
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
        OutlinedTextField(editing,{ editing = it.take(128) },Modifier.weight(1f).testTag("bili-search"),
            placeholder={ Text("片名或视频编号",maxLines=1) },singleLine=true,shape=controlRadius,
            keyboardOptions=KeyboardOptions(imeAction=ImeAction.Search,autoCorrectEnabled=false),
            keyboardActions=KeyboardActions(onSearch={ search() }),
            trailingIcon={ if (editing.isNotEmpty() || searching) Tool(Icons.Outlined.Close,"清空搜索") {
                editing = ""; keyword = ""; focus.clearFocus()
            } })
        Tool(Icons.Outlined.Search,"搜索哔哩哔哩") { search() }
        if (searching) Tool(Icons.Outlined.FilterList,"搜索筛选") { options = true }
        else Tool(Icons.Outlined.Refresh,"刷新视频") { refresh++ }
    }
    if (!searching) Tags(regions.map { it.name },region) { region = it }
    else Text(if (videosOnly) "仅视频 · $keyword" else "综合搜索 · $keyword",style=typography.labelLarge,maxLines=1)
    val request = remember(region,keyword,order,length,videosOnly) {
        BiliLibraryProtocol.discoveryRequest(regions[region],keyword,order,length,videosOnly)
    }
    var page by remember(request,refresh) { mutableIntStateOf(1) }
    var items by remember(request,refresh) { mutableStateOf(emptyList<Film>()) }
    var more by remember(request,refresh) { mutableStateOf(false) }
    var loading by remember(request,refresh) { mutableStateOf(true) }
    var error by remember(request,refresh) { mutableStateOf("") }
    var retry by remember(request,refresh) { mutableIntStateOf(0) }
    var loadedPage by remember(request,refresh) { mutableIntStateOf(0) }
    val visible = model.showing(Screen.Bili)
    LaunchedEffect(request,page,refresh,retry,visible) {
        if (!visible || page == loadedPage) return@LaunchedEffect
        loading = true
        error = ""
        try {
            val current = store.biliLibrary.generation.value
            val result = model.catalog.biliDirectory().discover(request.copy(page=page),privateMode,
                if (privateMode) "" else store.string("bili.session"),reload=refresh>0 || retry>0)
            ensureActive()
            if (store.biliLibrary.generation.value != current) return@LaunchedEffect
            val combined = (if (page == 1) result.films else items + result.films).distinctBy { it.identity }
            more = page < result.pages && page < 100000 && (page==1 || combined.size>items.size)
            items = combined
            loadedPage = page
        } catch (cancel: CancellationException) { throw cancel }
        catch (problem: Exception) { error = problem.forUser() }
        finally { if (isActive) loading = false }
    }
    BackHandler(active && searching && !options) { keyword = ""; editing = ""; focus.clearFocus() }
    val navPad = phoneBottom.asPaddingValues().calculateBottomPadding()
    val grid = key(request,refresh) { rememberLazyGridState() }
    val feed = rememberFeed(grid)
    Box(Modifier.fillMaxSize()) {
        LazyVerticalGrid(GridCells.Adaptive(layout.minPoster*1.35f),
            Modifier.fillMaxSize().then(feed.input).testTag("bili-discovery"),state=grid,
            contentPadding=PaddingValues(top=4.dp,bottom=feed.bottomInset(navPad+16.dp,navPad+12.dp)),
            verticalArrangement=Arrangement.spacedBy(layout.gap),horizontalArrangement=Arrangement.spacedBy(layout.gap)) {
            items(items,key={ it.identity }) { film ->
                CatalogPoster(model,film,modifier=Modifier.testTag("bili-video"),layout=CatalogLayout.Wide,wideRatio=16f/9f)
            }
            if (loading || error.isNotBlank() || items.isEmpty()) item(span={ GridItemSpan(maxLineSpan) }) {
                when {
                    loading -> LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
                    error == BiliDirectory.verification && !privateMode ->
                        Hint(error,"前往验证") { model.startBiliVerification(keyword) { retry++ } }
                    error.isNotBlank() -> Hint(error,"重试") { retry++ }
                    more -> FeedContinuation("本页没有符合条件的视频",feed)
                    else -> Hint("没有符合条件的视频。")
                }
            }
        }
        FeedNavigation(feed,next=if (more && error.isBlank()) page+1 else null,loading=loading,
            enabled=active && !options,bottom=navPad+12.dp) { page++ }
    }
    if (options) Form("搜索筛选",{ options = false }) {
        Toggle("仅视频","关闭后同时搜索番剧和影视",videosOnly) { videosOnly = it }
        Text("排序")
        Tags(listOf("综合","最多播放","最新发布","最多弹幕","最多收藏"),order) { order = it }
        Text("视频时长")
        Tags(listOf("不限","10 分钟内","10–30 分钟","30–60 分钟","60 分钟以上"),length) { length = it }
        Action("完成",Icons.Outlined.Check,true) { options = false }
    }
}

@Composable private fun BiliHistory(model: CinemaModel,active: Boolean) {
    val store = model.store
    val library = store.biliLibrary
    val revision by store.libraryRevision.collectAsState()
    val cloud = library.settings().read
    val items = remember(revision) { library.merged(true).filter { it.site == "bili" } }
    val shelf = remember(revision) { library.shelf(true) }
    var removing by remember { mutableStateOf<Film?>(null) }
    val grid = rememberLazyGridState()
    val feed = rememberFeed(grid)
    val pad = phoneBottom.asPaddingValues().calculateBottomPadding()
    LaunchedEffect(active,cloud) { if (active && cloud) library.load(true) }
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
        Text(if (cloud) "本机和 B 站 · 按最近观看排序" else "仅本机 · 在媒体库同步中开启云端记录",
            Modifier.weight(1f),style=typography.bodySmall)
        if (cloud && !shelf.loading) Tool(Icons.Outlined.Refresh,"刷新观看记录") { library.load(true,force=true) }
    }
    Box(Modifier.fillMaxSize()) {
        LazyVerticalGrid(GridCells.Fixed(1),Modifier.fillMaxSize().then(feed.input),state=grid,
            contentPadding=PaddingValues(bottom=feed.bottomInset(pad+16.dp,pad+12.dp)),
            verticalArrangement=Arrangement.spacedBy(8.dp)) {
            items(items,key={ it.identity }) { film ->
                val local = store.savedFilms("history").contains(film.identity)
                HistoryRow(model,film,store.resume(film),false,false,
                    {},{ removing = film },remoteOnly=!local,allowBatch=false)
            }
            if (shelf.loading || shelf.error.isNotBlank() || items.isEmpty()) item {
                when {
                    shelf.loading -> LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
                    shelf.error.isNotBlank() -> Hint(shelf.error,"重试") {
                        library.load(true,more=shelf.retryMore,force=true)
                    }
                    shelf.more -> FeedContinuation("本页没有可显示的 B 站观看记录",feed)
                    else -> Hint("还没有 B 站视频观看记录。")
                }
            }
        }
        FeedNavigation(feed,next=if (shelf.more && shelf.error.isEmpty()) shelf.page+1 else null,
            loading=shelf.loading,enabled=active && removing == null,bottom=pad+12.dp) { library.load(true,more=true) }
    }
    removing?.let { film ->
        Confirm("移除本机观看记录？","同时移除这部作品在本机的续播进度。B 站云端记录会保留。","移除",{ removing = null }) {
            store.removeBookmarks("history",setOf(film.identity))
            removing = null
        }
    }
}

@Composable private fun BiliSyncPanel(store: Vault,profile: BiliClient.Profile,revision: Long,dismiss: () -> Unit,
                                     save: (Boolean,Long,Boolean) -> Unit) {
    val library = store.biliLibrary
    val settings = remember(revision) { library.settings() }
    val status by library.status.collectAsState()
    var read by remember { mutableStateOf(settings.read) }
    var incoming by remember { mutableStateOf(settings.folder > 0) }
    var folder by remember { mutableLongStateOf(settings.folder) }
    var progress by remember { mutableStateOf(settings.history) }
    var folders by remember { mutableStateOf(emptyList<BiliClient.Folder>()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var retry by remember { mutableIntStateOf(0) }
    var confirm by remember { mutableStateOf(false) }
    LaunchedEffect(read,incoming,retry) {
        if (!read || !incoming) return@LaunchedEffect
        loading = true
        error = ""
        try {
            val loaded = BiliClient.folders(store,profile)
            ensureActive()
            if (library.generation.value == revision) {
                folders = loaded
                if (loaded.none { it.id == folder }) folder = 0
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (ex: Exception) { error = ex.forUser() }
        finally { loading = false }
    }
    val target = folders.singleOrNull { it.id == folder }
    val destination = if (read && incoming) folder else 0L
    val sendHistory = read && progress
    if (confirm) {
        val actions = listOfNotNull(
            if (destination > 0) "将新收藏添加到「${target?.name.orEmpty()}」" else null,
            if (sendHistory) "把此后播放的视频编号、分集编号和进度发送到 B 站，可能更新现有观看记录" else null)
        Confirm("允许写入当前 B 站账号？",actions.joinToString("。")+"。只处理内置 B 站普通视频，不补传旧记录，不同步删除。",
            "允许写入",{ confirm = false }) { save(read,destination,sendHistory) }
        return
    }
    Form("B 站媒体库同步",dismiss) {
        Text(profile.name,style=typography.titleMedium)
        Toggle("显示云端收藏和播放记录","按需读取当前账号的普通视频收藏与观看记录，退出登录或无痕观看时隐藏。",read) {
            read = it
            if (!it) { incoming = false; progress = false; folder = 0 }
        }
        if (read && settings.canWrite) {
            Toggle("写入新增收藏","将之后收藏的 B 站普通视频添加到你指定的收藏夹。",incoming) {
                incoming = it
                if (!it) folder = 0
            }
            if (incoming) {
                when {
                    loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    error.isNotBlank() -> Hint(error,"重试") { retry++ }
                    folders.isEmpty() -> Hint("没有可写入的收藏夹，请先在 B 站创建。")
                    else -> {
                        Text("选择目标收藏夹")
                        Tags(folders.map { it.name },folders.indexOfFirst { it.id == folder }) { folder = folders[it].id }
                    }
                }
            }
            Toggle("写入观看进度","仅同步在此设备实际播放的 B 站普通视频。",progress) { progress = it }
        } else if (read) Hint("当前会话仅支持读取。如需写入，请退出后在本机重新扫码。")
        if (status.isNotBlank()) Text(status,style=typography.bodySmall)
        Text("本机管理和删除不会改变 B 站收藏或历史。云端列表不打包到备份，也不发给联动设备。",style=typography.bodySmall)
        val unchangedFolder = destination > 0L && destination == settings.folder && (!sendHistory || settings.history)
        Action("保存",Icons.Outlined.Check,true,enabled=!incoming || unchangedFolder || target != null && !loading && error.isBlank()) {
            if (sendHistory && !settings.history || destination > 0 && destination != settings.folder) confirm = true
            else save(read,destination,sendHistory)
        }
    }
}
