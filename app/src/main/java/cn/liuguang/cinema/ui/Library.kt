package cn.liuguang.cinema.ui

import android.net.Uri
import androidx.core.net.toUri
import androidx.activity.compose.BackHandler
import androidx.activity.result.PickVisualMediaRequest
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalDensity
import kotlinx.coroutines.flow.drop
import java.time.*
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.link.LinkService
import cn.liuguang.cinema.platform.SystemIntegration
import cn.liuguang.cinema.player.*
import kotlinx.coroutines.*
import org.json.JSONArray

private fun LazyGridScope.row(key: String, content: @Composable () -> Unit) =
    item(key = key, span = { GridItemSpan(maxLineSpan) }) { content() }

@Composable fun Library(model: CinemaModel,screen: Screen = model.screen) {
    val context = LocalContext.current
    val store = model.store
    val resolver = context.contentResolver
    val layout = LocalLayout.current
    val revision by store.libraryRevision.collectAsState()
    val service by PlaybackService.instance.collectAsState()
    val scope = rememberCoroutineScope()
    val tab = when (screen) {
        Screen.History -> 0
        Screen.Favorites -> 1
        Screen.Local -> 2
        Screen.Music -> 3
        else -> model.libraryTab
    }
    // A retained phone tab can be composed behind a different screen. Only
    // request progress when entering history, not on edits in the reply.
    val visible = model.showing(screen)
    LaunchedEffect(screen,tab,visible) {
        if (visible && tab == 0 && !store.flag("private")) {
            if (LinkService.sendingProgress) service?.persist()
            LinkService.requestProgress()
        }
    }
    val tabs = listOf("历史", "收藏", "本地", "音乐", "在线服务")
    val phone = screen == Screen.Library && !layout.rail
    val phoneCards = !layout.rail && (screen == Screen.Library || screen == Screen.History || screen == Screen.Favorites)
    val key = if (tab == 0) "history" else "favorites"
    var term by rememberSaveable { mutableStateOf("") }
    var searching by rememberSaveable { mutableStateOf(false) }
    var removing by remember { mutableStateOf<Film?>(null) }
    var managing by remember(tab) { mutableStateOf(false) }
    var chosen by remember(tab) { mutableStateOf(emptySet<String>()) }
    var clear by remember(tab) { mutableStateOf(false) }
    fun exitBatch() { managing = false; chosen = emptySet() }
    fun choose(film: Film) {
        managing = true
        chosen = if (film.identity in chosen) chosen - film.identity else chosen + film.identity
    }
    // Only the removal dialog sets this value. Browsing a selected folder
    // still enables feed navigation, including the TV Back shortcut.
    var folder by remember { mutableStateOf("") }
    var selected by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf<Job?>(null) }
    var sort by rememberSaveable { mutableIntStateOf(0) }
    var filter by rememberSaveable { mutableIntStateOf(0) }
    var localRev by remember { mutableLongStateOf(0) }
    val folders = remember(localRev) { store.array("folders").strings() }
    val singleIds = remember(localRev,tab) { if (tab in 2..3) store.bookmarked("files").map { it.id }.toSet() else emptySet() }
    val progress = remember(revision) { store.progressIndex() }
    val savedHistory = remember(revision) { store.savedFilms("history") }
    val savedFavorites = remember(revision) { store.savedFilms("favorites") }
    val savedIds = if (tab == 0) savedHistory else if (tab == 1) savedFavorites else null
    val counts = savedHistory.size to savedFavorites.size
    val privateMode = remember(revision) { store.flag("private") }
    val generation by store.biliLibrary.generation.collectAsState()
    val includeBili = tab in 0..1 && !managing && !privateMode && store.biliLibrary.settings().read
    val cloud = remember(revision,tab,includeBili) { if (includeBili) store.biliLibrary.shelf(tab == 0) else null }
    LaunchedEffect(visible,tab,generation,includeBili) {
        if (visible && includeBili) store.biliLibrary.load(tab == 0)
    }
    val local = remember(localRev, selected, tab) {
        if (tab !in 2..3) return@remember emptyList()
        val files = store.bookmarked("files").takeIf { selected.isBlank() }.orEmpty()
        val others = folders.filter { selected.isEmpty() || selected == it }.flatMap { store.bookmarked("folder." + it.sha256()) }
        (files + others).distinctBy { it.identity }
    }
    val data = remember(revision, local, tab, filter, includeBili) { when (tab) {
        0, 1 -> if (includeBili) store.biliLibrary.merged(tab == 0) else store.bookmarked(key)
        2 -> local.filter { filter == 0 || if (filter == 1) it.remark in setOf("视频","光盘镜像") else it.remark=="音乐" }
        3 -> local.filter { it.remark == "音乐" }
        else -> emptyList()
    } }
    val items = remember(data, term, sort) {
        val matched = data.filter { it.name.contains(term, true) || it.actor.contains(term, true) }
        when (sort) { 1 -> matched.sortedBy { it.name.lowercase() }; 2 -> matched.reversed(); else -> matched }
    }
    fun action(block: suspend () -> Unit) {
        busy?.cancel()
        busy = scope.launch {
            try { block() } catch (ex: Exception) {
                if (ex is CancellationException) throw ex
                model.alert(ex.forUser())
            } finally { if (isActive) busy = null }
        }
    }
    fun scan(uri: Uri, add: Boolean) = action {
        if (add && !LocalFiles.remember(resolver, uri)) throw UserProblem("请从系统文件选择器授权文件夹")
        try {
            val files = LocalFiles.scan(resolver, uri)
            currentCoroutineContext().ensureActive()
            val id = uri.toString()
            LocalFiles.retain(store, "folder." + id.sha256(), files)
            store.put("folders", JSONArray((listOf(id) + store.array("folders").strings()).distinct()))
            localRev++
            selected = id
            model.alert("已索引 ${files.size} 个媒体文件")
        } catch (ex: Exception) {
            if (add && uri.toString() !in folders) LocalFiles.forget(resolver, uri.toString())
            throw ex
        }
    }
    fun addFiles(uris: List<Uri>) {
        if (uris.isNotEmpty()) action {
            val files = LocalFiles.selected(resolver, uris)
            if (files.isEmpty()) throw UserProblem("所选文件中没有可识别的媒体")
            val retained = withContext(Dispatchers.IO) {
                files.map { it.id.toUri() }.distinct().filter { LocalFiles.remember(resolver,it) }.map { it.toString() }.toSet()
            }
            val permanent = files.filter { it.id in retained }
            LocalFiles.retain(store, "files", permanent + store.bookmarked("files"))
            localRev++
            selected = ""
            if (files.size == 1) {
                if (permanent.isEmpty()) model.alert("本次授权只可临时播放")
                model.open(files.first())
            } else model.alert("已加入 ${permanent.size} 项" + if (permanent.size < files.size) "，另有 ${files.size-permanent.size} 项未获长期授权" else "")
        }
    }
    val picker = rememberLauncherForActivityResult(ReadMedia(),{ addFiles(it) })
    val album = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(24)) { selected ->
        addFiles(selected.mapNotNull { it.providerItem() }.distinct().take(24))
    }
    val guide = rememberPermissionGuide()
    val tree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri -> uri.providerItem()?.let { scan(it,true) } }
    var mediaPermTick by remember { mutableIntStateOf(0) }
    val hasMediaAccess = remember(mediaPermTick, context) {
        SystemIntegration.hasMediaVisual(context) && SystemIntegration.hasMediaAudio(context)
    }
    val mediaPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        mediaPermTick++
        if (result.values.any { it }) model.alert(if (SystemIntegration.hasFullMediaVisual(context) &&
            SystemIntegration.hasMediaAudio(context)) "已允许访问媒体" else "将只读取你允许的媒体")
        else model.alert("可以使用系统选择器打开文件")
    }
    fun pickVideos() {
        runCatching { album.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)) }
            .onFailure { runCatching { picker.launch(arrayOf("video/*")) }.onFailure { model.alert("设备没有可用的视频选择器") } }
    }
    fun pickFiles() {
        runCatching { picker.launch(arrayOf("video/*","audio/*","application/ogg","application/x-iso9660-image","application/x-iso-image","application/octet-stream")) }.onFailure { model.alert("设备没有文件选择器，可使用媒体服务器或从文件管理器打开视频") }
    }
    fun pickFolder() {
        guide.explain(PermissionUse.LibraryFolder) {
            runCatching { tree.launch(null) }.onFailure { model.alert("系统无法授权目录，可单独选择文件或使用媒体服务器") }
        }
    }
    fun switch(index: Int) {
        model.libraryTab = index
        term = ""; searching = false; sort = 0
        exitBatch()
    }
    val state = key(tab,term,selected,filter,sort) { rememberLazyGridState() }
    LaunchedEffect(state) {
        snapshotFlow { model.reselect }.drop(1).collect {
            if (screen == Screen.Library && model.screen == screen) {
                if (layout.reduce) state.scrollToItem(0) else state.animateScrollToItem(0)
            }
        }
    }
    BackHandler(model.showing(screen) && (searching || managing)) {
        if (managing) exitBatch() else { searching = false; term = "" }
    }
    val narrow = LocalDensity.current.fontScale >= 1.15f || layout.width < 345.dp
    var biliHistoryExpanded by rememberSaveable { mutableStateOf(false) }
    val regularHistory = remember(items, tab) { if (tab == 0) items.filter { it.site != "bili" } else items }
    val biliHistory = remember(items, tab) { if (tab == 0) items.filter { it.site == "bili" } else emptyList() }
    val dates = remember(regularHistory,sort,tab,progress,cloud) {
        if (tab != 0 || sort == 1) emptyList() else {
            val zone = ZoneId.systemDefault()
            val today = LocalDate.now(zone)
            regularHistory.map { dateGroup(maxOf(progress.updated(it.identity),cloud?.entry(it.identity)?.at ?: 0L),today,zone) }
        }
    }
    Column(Modifier.fillMaxSize()) {
        if (phone && (!searching || managing)) FollowHeader(model,Screen.Library,managing)
        if (phone && !searching && !managing) {
            RoomCover("archive","媒体库",if (privateMode) "无痕观看中" else if (counts.first == 0 && counts.second == 0) "观看记录和收藏会保存在这里" else
                "本机 ${counts.first} 条记录  ·  ${counts.second} 部收藏",compact = items.isNotEmpty() || tab != 0,tools = {
                LensButton(Icons.Outlined.Search,"查找媒体") { searching = true }
                LensButton(Icons.Outlined.Download,"下载管理") { model.go(Screen.Downloads) }
                LensButton(Icons.Outlined.AddLink,"打开链接或磁力") { model.promptStream = true }
            })
        } else if (managing) {
            Column(Modifier.fillMaxWidth().headerSurface(feather = 10.dp, divider = true)) {
                if (phone) Spacer(Modifier.fillMaxWidth().windowInsetsTopHeight(WindowInsets.safeDrawing))
                Row(Modifier.fillMaxWidth().padding(horizontal = layout.edge, vertical = 4.dp),verticalAlignment = Alignment.CenterVertically) {
                    Tool(Icons.Outlined.Close,"退出管理") { exitBatch() }
                    Text("已选 ${chosen.size}",Modifier.weight(1f),style = typography.titleMedium)
                    val all = items.isNotEmpty() && items.all { it.identity in chosen }
                    TextButton({ chosen = if (all) emptySet() else items.map { it.identity }.toSet() },
                        Modifier.focusRing(controlRadius)) { Text(if (all) "取消全选" else "全选") }
                    IconButton({ clear = true },Modifier.focusRing(),enabled = chosen.isNotEmpty()) { Icon(Icons.Outlined.DeleteOutline,"移除所选",tint = palette.error) }
                }
            }
        } else if (phone) {
            LensBar(model,Screen.Library,"查找媒体",{ searching = false; term = "" })
        } else Head(if (screen == Screen.Library) "媒体库" else screen.title,
            if (screen == Screen.Library) null else ({ model.back() })) {
            Tool(Icons.Outlined.Search, "查找媒体") { searching = !searching; term = "" }
            Tool(Icons.Outlined.Download, "下载管理") { model.go(Screen.Downloads) }
            Tool(Icons.Outlined.AddLink, "打开链接或磁力") { model.promptStream = true }
        }
        if (!managing && screen == Screen.Library) {
            if (phone) CategoryStrip(tabs,tab,onSelect = { switch(it) })
            else Box(Modifier.padding(horizontal = layout.edge)) { Tags(tabs,tab,{ switch(it) }) }
        }
        if (searching && !managing) Field("搜索标题或演员", term,
            Modifier.padding(horizontal = layout.edge, vertical = 6.dp), limit = 100) { term = it }
        JoinedPages(tab,tabs.indices.toList(),Modifier.weight(1f),enabled=screen == Screen.Library) { panel ->
            val current = panel == tab
            val items = pageContent(current,items)
            val regularHistory = pageContent(current,regularHistory)
            val biliHistory = pageContent(current,biliHistory)
            val dates = pageContent(current,dates)
            val state = pageContent(current,state)
            val tab = panel
            val feed = rememberFeed(state)
            val bottom = if (screen == Screen.Library) phoneDockClearance else 12.dp
            Box(Modifier.fillMaxSize()) {
                LazyVerticalGrid(if (phone && tab == 3) GridCells.Fixed(1) else if (phoneCards && tab == 1) GridCells.Fixed(if (narrow) 2 else 3) else
                    GridCells.Adaptive(if (tab in 2..3) layout.minPoster * 1.3f else layout.minPoster),
                    modifier = Modifier.fillMaxSize().then(feed.input), state = state,
                    contentPadding = PaddingValues(layout.edge,12.dp,layout.edge,
                        feed.bottomInset(if (screen == Screen.Library) phoneDockClearance else 16.dp,bottom)),
                    horizontalArrangement = Arrangement.spacedBy(layout.gap), verticalArrangement = Arrangement.spacedBy(layout.gap)) {
                    if (!managing) service?.current?.takeUnless { it.audio && !layout.tv && screen == Screen.Library }?.let { playing ->
                        row("playing") {
                            Panel { Entry(playing.title, if (service?.playing == true) "正在播放" else "继续播放", Icons.Outlined.GraphicEq) { model.play(playing) } }
                        }
                    }
                    if (tab == 4) {
                        row("services") { MediaServices(model) }
                    } else {
                        if (tab in 2..3) {
                            row("buttons") {
                                Buttons {
                                    if (tab == 2 && !layout.tv) Action("相册视频",Icons.Outlined.VideoLibrary,true) { pickVideos() }
                                    Action("选择文件", Icons.Outlined.FileOpen, tab == 3 || layout.tv) { pickFiles() }
                                    Action("添加文件夹", Icons.Outlined.CreateNewFolder) { pickFolder() }
                                    if (!hasMediaAccess && !layout.tv) Action("媒体权限", Icons.Outlined.PermMedia) {
                                        guide.explain(PermissionUse.Media) {
                                            val req = SystemIntegration.allMediaPermissions()
                                            if (req.isNotEmpty()) runCatching { mediaPermLauncher.launch(req) }
                                                .onFailure { model.alert("可在系统设置中检查媒体权限") }
                                        }
                                    }
                                    Action("媒体链接", Icons.Outlined.Link) { model.promptStream = true }
                                }
                            }
                            if (busy != null) row("progress") {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    LinearProgressIndicator(Modifier.weight(1f))
                                    TextButton({ busy?.cancel(); busy = null },Modifier.focusRing(controlRadius)) { Text("取消") }
                                }
                            }
                            if (folders.isNotEmpty()) row("folders") {
                                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                    Tags(listOf("所有文件") + folders.map { it.toUri().lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':') ?: "已授权" },
                                        folders.indexOf(selected) + 1) { selected = folders.getOrNull(it - 1).orEmpty() }
                                    if (selected.isNotEmpty()) Buttons {
                                        Action("重新扫描", Icons.Outlined.Refresh, enabled = busy == null) { scan(selected.toUri(), false) }
                                        Action("移除目录", Icons.Outlined.FolderOff, enabled = busy == null) { folder = selected }
                                    }
                                }
                            }
                            if (tab == 2) row("kind") { Tags(listOf("全部", "视频", "音乐"), filter) { filter = it } }
                        }
                        if (tab == 3 && items.isNotEmpty()) row("playMusic") {
                            Buttons {
                                Action("播放全部", Icons.Outlined.PlayArrow,true) { model.playMusic(items,items.first()) }
                                if (items.size > 1) Action("随机播放",Icons.Outlined.Shuffle) { model.playMusic(items,items.random(),true) }
                            }
                        }
                        if (current && cloud != null && tab in 0..1) row("bili") {
                            Column {
                                if (cloud.error.isNotEmpty()) {
                                    val verify = cloud.error == BiliDirectory.verification
                                    Hint("B 站 · "+cloud.error,if (verify) "前往验证" else "重试") {
                                        val original = tab
                                        fun retry() = store.biliLibrary.load(original == 0,more=cloud.retryMore,force=true)
                                        if (verify) model.startBiliVerification("",valid={
                                            tab == original && store.biliLibrary.settings().read &&
                                                store.biliLibrary.shelf(original == 0) === cloud
                                        }) { retry() } else retry()
                                    }
                                } else Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("含 B 站云端内容 · 仅管理本机",Modifier.weight(1f),style=typography.bodySmall,color=palette.onSurfaceVariant)
                                    if (!cloud.loading) Tool(Icons.Outlined.Refresh,"刷新 B 站") { store.biliLibrary.load(tab == 0,force=true) }
                                }
                                if (cloud.loading) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
                            }
                        }
                        if (items.isNotEmpty() && !managing) row("count") {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(if (screen == Screen.History || screen == Screen.Favorites) "${items.size} 部" else when(tab) {
                                    0 -> "观看记录"
                                    1 -> "我的收藏"
                                    else -> "${items.size} 项"
                                }, Modifier.weight(1f), style = typography.titleMedium,fontWeight = FontWeight.Bold,maxLines = 1,overflow = TextOverflow.Ellipsis)
                                TextButton({ sort = (sort + 1) % 3 },Modifier.focusRing(controlRadius)) { Text(listOf("默认顺序", "按名称", "倒序")[sort]) }
                                if (tab in 0..1 && (savedIds?.size ?: 0) > 0) TextButton({ managing = true },Modifier.focusRing(controlRadius)) { Text("管理") }
                            }
                        }
                        if (items.isEmpty() && busy == null && cloud?.loading != true) row("empty") {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                when {
                                    current && !managing && tab in 0..1 && cloud?.more == true && cloud.error.isBlank() -> {
                                        FeedContinuation("本页没有匹配的媒体",feed)
                                        if (term.isNotBlank()) TextButton({ term = "" },Modifier.focusRing(controlRadius)) { Text("清空搜索") }
                                    }
                                    term.isNotBlank() -> Hint("没有符合条件的媒体。", "清空搜索") { term = "" }
                                    screen == Screen.History -> Hint(if (privateMode) "无痕观看已开启，暂停记录观看进度。" else "还没有观看记录。播放后可以从这里继续观看。")
                                    tab == 0 -> MediaGateways(model,{ pickFiles() },{ pickFolder() })
                                    tab == 1 -> Hint("在详情页点收藏图标，影片就会出现在这里。", "去点播") { model.go(Screen.Home) }
                                    else -> Hint("选择视频、音乐或一个媒体文件夹。扫描只读取授权的目录，也会识别同名封面、字幕和歌词。")
                                }
                            }
                        }
                        if (tab == 0) {
                            regularHistory.forEachIndexed { index, film ->
                                val day = dates.getOrNull(index)
                                if (day != null && day != dates.getOrNull(index-1)) row("day.$index") {
                                    Text(day,style = typography.labelLarge,color = palette.onSurfaceVariant)
                                }
                                row(film.identity) {
                                    val resume = progress.read(film.identity)
                                    HistoryRow(model,film,resume,managing,film.identity in chosen,{ choose(film) },{ removing = film })
                                }
                            }
                            if (biliHistory.isNotEmpty()) {
                                val expanded = biliHistoryExpanded || term.isNotBlank()
                                val selectedBili = if (managing) biliHistory.count { it.identity in chosen } else 0
                                row("bili.history.header") {
                                    Row(
                                        Modifier.fillMaxWidth().padding(top = if (regularHistory.isNotEmpty()) 6.dp else 0.dp)
                                            .testTag("bili-history-toggle")
                                            .focusRing(radius, Optic.Control).clip(radius)
                                            .glass(radius, Optic.Control, palette.surface.copy(.72f))
                                            .clickable(role = Role.Button, onClickLabel = if (expanded) "收起 B 站播放记录" else "展开 B 站播放记录") {
                                                biliHistoryExpanded = !biliHistoryExpanded
                                            }.padding(horizontal = 14.dp, vertical = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        Icon(Icons.Outlined.SmartDisplay, null, Modifier.size(22.dp), tint = palette.tertiary)
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                Text("哔哩哔哩观看记录", style = typography.titleSmall, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                Text("${biliHistory.size} 条" + if (selectedBili > 0) " · 已选 $selectedBili" else "",
                                                    style = typography.labelMedium, color = palette.secondary)
                                            }
                                            if (!expanded) {
                                                Text("最近：${biliHistory.first().name}", style = typography.bodySmall,
                                                    color = palette.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            }
                                        }
                                        Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                                            if (expanded) "收起" else "展开", tint = palette.onSurfaceVariant)
                                    }
                                }
                                if (expanded) {
                                    biliHistory.forEach { film ->
                                        row(film.identity) {
                                            val resume = if (!managing) store.resume(film) else progress.read(film.identity)
                                            HistoryRow(model,film,resume,managing,film.identity in chosen,{ choose(film) },{ removing = film },
                                                remoteOnly = !savedHistory.contains(film.identity))
                                        }
                                    }
                                }
                            }
                        } else items(items, key = { it.identity }) { film ->
                            val resume = if (!managing && film.site == "bili") store.resume(film) else progress.read(film.identity)
                            if (tab == 3 && phone) {
                                RoomEntry(film.name,film.actor.ifBlank { "本地音乐" }, Icons.Outlined.MusicNote, palette.primary) {
                                    model.playMusic(items,film)
                                }
                            } else if (tab == 1 && !managing && phoneCards) {
                                Column {
                                    CatalogPoster(model,film)
                                    val site = if (film.site == "bili") "哔哩哔哩" else model.catalog.find(film.site)?.name.orEmpty()
                                    if (site.isNotBlank()) Text(site,style = typography.bodySmall,color = palette.onSurfaceVariant,maxLines = 1,overflow = TextOverflow.Ellipsis)
                                }
                            } else Column {
                                Poster(film, wide = tab == 2, progress = resume.progress,
                                    site = model.catalog.find(film.site)?.name.orEmpty()) { if (managing) choose(film) else if (tab == 3 || tab == 2 && film.remark == "音乐") model.playMusic(items,film) else model.open(film) }
                                if (managing) Checkbox(film.identity in chosen,{ choose(film) })
                                else Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(if (resume.finished) "已看完" else if (resume.position > 0) formatTime(resume.position) else film.subtitle,
                                        Modifier.weight(1f), style = typography.labelMedium, color = palette.onSurfaceVariant, maxLines = 1)
                                    if (tab in 0..1 && savedIds?.contains(film.identity) == true || selected.isEmpty() && film.id in singleIds)
                                        Tool(Icons.Outlined.RemoveCircleOutline, "从列表移除") { removing = film }
                                }
                            }
                        }
                    }
                }
                FeedNavigation(feed,next=if (current && cloud?.more == true && cloud.error.isBlank()) tab to cloud.page+1 else null,
                    loading=cloud?.loading == true,enabled=current && visible && !managing && removing==null && !clear && folder.isBlank(),
                    bottom=bottom,tvBack=!searching) {
                    if (tab in 0..1) store.biliLibrary.load(tab==0,more=true)
                }
            }
        }
    }
    if (clear) Confirm("移除 ${chosen.size} 条${tabs[tab]}？", if (tab == 0) "所选影片的各集续播进度也会清除。原文件保留。" else "原文件和观看进度会保留。", "移除", { clear = false }) {
        store.removeBookmarks(key,chosen)
        clear = false
        exitBatch()
    }
    removing?.let { film ->
        Confirm("从列表移除？", "${film.name} · 保留原文件" + if (tab == 0) "，同时清除各集进度" else "", "移除", { removing = null }) {
            if (tab in 0..1) {
                store.removeBookmarks(key,setOf(film.identity))
            } else {
                LocalFiles.retain(store, "files", store.bookmarked("files").filterNot { it.id == film.id })
                LocalFiles.forget(resolver, film.id)
                localRev++
            }
            removing = null
        }
    }
    if (folder.isNotBlank()) Confirm("移除文件夹？", "将清除这个目录的索引并撤销读取权限。原文件会保留。", "移除", { folder = "" }) {
        LocalFiles.forget(resolver, folder)
        store.put("folders", JSONArray(folders.filterNot { it == folder }))
        store.put("folder." + folder.sha256(), null)
        folder = ""; selected = ""; localRev++
    }
}

@Composable internal fun MediaServices(model: CinemaModel) {
    Panel {
        RoomEntry("哔哩哔哩","发现、搜索、收藏和观看记录",Icons.Outlined.SmartDisplay,palette.tertiary) { model.go(Screen.Bili) }
        RoomEntry("云盘","账号与个人文件",Icons.Outlined.Cloud,LocalPositive.current) { model.go(Screen.Cloud) }
        RoomEntry("媒体服务器","WebDAV、Jellyfin 和 Emby",Icons.Outlined.Dns,palette.secondary) { model.go(Screen.Server) }
        RoomEntry("下载管理","下载进度与离线内容",Icons.Outlined.Download,palette.secondary) { model.go(Screen.Downloads) }
        RoomEntry("投屏","在另一块屏幕上继续播放",Icons.Outlined.Cast,palette.tertiary,true) { model.go(Screen.Cast) }
    }
}

@Composable fun OpenStream(model: CinemaModel, initial: String = "") {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var address by remember { mutableStateOf(initial) }
    var title by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var job by remember { mutableStateOf<Job?>(null) }
    val raw = address.trim()
    val magnet = MagnetStream.isMagnet(raw)
    val share = remember(raw) { CloudShare.parse(raw) }
    val valid = raw.web() || raw.startsWith("rtsp://", true) || raw.startsWith("rtmp://", true) ||
        raw.startsWith("rtmps://", true) || magnet || share != null
    fun close() { job?.cancel(); model.promptStream = false; model.pendingShare = "" }
    Form(if (magnet) "连接磁力资源" else "打开媒体链接", { close() }) {
        val network = !LocalNetwork.address(raw) || localAccess("播放家庭网络中的媒体需要本地网络权限。")
        Field("媒体、网盘分享或 magnet / thunder 链接", address, limit = 16384) { address = it; error = "" }
        if (magnet) Text("自动识别磁力内全部音视频并支持选集播放，播放结束后自动清理本地临时缓存。", style = typography.bodyMedium)
        else if (share != null) Hint("已识别${share.provider.label}分享，确认后可选择文件")
        else Field("片名（选填）", title, limit = 100) { title = it }
        if (error.isNotBlank()) Text(error, color = palette.error)
        if (job != null) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text("正在连接节点并获取元数据，最长等待 80 秒。")
            Action("取消连接") { close() }
        } else Action(if (magnet) "开始播放" else if (share != null) "打开分享" else "开始播放", Icons.Outlined.PlayArrow, true, valid && network) {
            if (share != null) { close(); model.shareInput = raw }
            else if (magnet) job = scope.launch {
                try {
                    val result = MagnetStream.open(context, raw)
                    ensureActive()
                    model.play(result)
                    model.promptStream = false
                    model.pendingShare = ""
                } catch (ex: Exception) { if (ex !is CancellationException) error = ex.forUser() }
                finally { job = null }
            }
            else {
                val private = raw.contains('?') || raw.contains('#') || !raw.web()
                val film = singleFilm(title.ifBlank { raw.label() }, raw, if (private) "ephemeral:direct" else "direct")
                close()
                val audio = raw.substringBefore('?').substringAfterLast('.').lowercase() in
                    setOf("mp3", "m4a", "flac", "aac", "ogg", "opus", "wav", "ape", "wma", "alac", "dsf", "dff", "mka")
                model.play(Playback(film.copy(remark = if (audio) "音乐" else "视频"), audio = audio))
            }
        }
    }
}
