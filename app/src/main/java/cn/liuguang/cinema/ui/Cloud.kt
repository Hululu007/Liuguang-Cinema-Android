package cn.liuguang.cinema.ui

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.ui.layout.onPlaced
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.Login
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.automirrored.outlined.Sort
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.PlaybackService
import kotlinx.coroutines.*

private fun Provider.icon(): ImageVector = when (this) {
    Provider.DAV -> Icons.Outlined.FolderOpen
    Provider.JELLY -> Icons.Outlined.LiveTv
    Provider.EMBY -> Icons.Outlined.VideoLibrary
    Provider.ALI -> Icons.Outlined.Cloud
    Provider.QUARK -> Icons.Outlined.CloudQueue
    Provider.BAIDU -> Icons.Outlined.CloudDone
    Provider.UC -> Icons.Outlined.CloudCircle
}

private fun Provider.accent(light: Boolean): Color = when (this) {
    Provider.ALI -> if (light) Color(0xff4a5cf6) else Color(0xff8e9bff)
    Provider.QUARK -> if (light) Color(0xff1476e8) else Color(0xff67b3ff)
    Provider.UC -> if (light) Color(0xffd96b14) else Color(0xffffa857)
    Provider.BAIDU -> if (light) Color(0xff0b7dda) else Color(0xff5cbdff)
    Provider.JELLY -> if (light) Color(0xff7b42d6) else Color(0xffbd93ff)
    Provider.EMBY -> if (light) Color(0xff2d8b4e) else Color(0xff6ad892)
    Provider.DAV -> if (light) Color(0xff4d647a) else Color(0xff9bb4cb)
}

@Composable
private fun CloudPill(
    label: String,
    icon: ImageVector,
    selected: Boolean = false,
    accent: Color = palette.secondary,
    onClick: () -> Unit
) {
    val bg = if (selected) accent.copy(.18f) else palette.surfaceContainerHigh.copy(.72f)
    val fg = if (selected) accent else palette.onSurface
    Row(
        Modifier.heightIn(min = 38.dp).focusRing(glassPill, Optic.Control).clip(glassPill)
            .glass(glassPill, Optic.Control, bg)
            .then(if (selected) Modifier.border(1.dp, accent.copy(.5f), glassPill) else Modifier)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 13.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Icon(icon, null, Modifier.size(16.dp), tint = fg)
        Text(label, style = typography.labelMedium, color = fg, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium, maxLines = 1)
    }
}

@Composable
private fun CloudFileCard(
    file: RemoteFile,
    loading: Boolean,
    onClick: () -> Unit
) {
    val light = LocalGlass.current.light
    val ext = if (file.directory) "" else file.name.substringAfterLast('.', "").uppercase().take(6)
    val isVideo = !file.directory && !file.audio && file.playable()
    val icon = when {
        file.directory -> Icons.Outlined.Folder
        file.audio -> Icons.Outlined.MusicNote
        isVideo -> Icons.Outlined.PlayCircle
        else -> Icons.Outlined.Description
    }
    val tint = when {
        file.directory -> if (light) Color(0xffd07a16) else Color(0xffffb95c)
        file.audio -> LocalPositive.current
        isVideo -> palette.primary
        else -> palette.onSurfaceVariant
    }
    val subtitle = buildList {
        if (file.directory) add("文件夹")
        else {
            if (ext.isNotBlank() && ext.length <= 5) add(ext)
            if (file.size > 0L) add(formatBytes(file.size))
            if (file.description.isNotBlank()) add(file.description)
        }
    }.joinToString(" · ")
    Row(
        Modifier.fillMaxWidth().focusRing(largeRadius, Optic.Card).clip(largeRadius)
            .glass(largeRadius, Optic.Standard)
            .clickable(role = Role.Button, enabled = !loading, onClick = onClick)
            .padding(horizontal = 13.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(
            Modifier.size(44.dp).clip(controlRadius).background(tint.copy(.14f)),
            contentAlignment = Alignment.Center
        ) {
            if (loading) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = tint)
            else Icon(icon, null, Modifier.size(23.dp), tint = tint)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                file.name,
                style = typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = palette.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (subtitle.isNotBlank()) {
                Text(
                    subtitle,
                    style = typography.bodySmall,
                    color = palette.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Icon(
            if (file.directory) Icons.AutoMirrored.Outlined.KeyboardArrowRight else Icons.Outlined.PlayArrow,
            null,
            Modifier.size(20.dp),
            tint = if (file.directory) palette.onSurfaceVariant else tint.copy(.85f)
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable fun Cloud(model: CinemaModel, screen: Screen) {
    val layout = LocalLayout.current
    val light = LocalGlass.current.light
    val server = screen == Screen.Server
    val choices = Provider.entries.filter { it.server == server }
    val scope = rememberCoroutineScope()
    val revision by model.store.revision.collectAsState()
    var accounts by remember { mutableStateOf(Account.read(model.store).filter { it.type.server == server }) }
    val tool = model.toolProvider?.takeIf { it.server == server }
    var selected by rememberSaveable {
        mutableStateOf(accounts.firstOrNull { tool == null || it.type == tool }?.id.orEmpty())
    }
    val account = accounts.find { it.id == selected && (tool == null || it.type == tool) }
    var adding by remember { mutableStateOf<Provider?>(null) }
    val anchor = remember(screen) { MenuNavigation { screen } }
    var origin by remember { mutableStateOf<MenuOrigin?>(null) }
    var choose by remember { mutableStateOf(false) }
    var returnShare by remember { mutableStateOf<ShareRequest?>(null) }
    var web by remember { mutableStateOf<Account?>(null) }
    var removing by remember { mutableStateOf<Account?>(null) }
    var checking by remember { mutableStateOf<Job?>(null) }
    var error by remember { mutableStateOf("") }
    var formError by remember { mutableStateOf("") }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var keyword by rememberSaveable { mutableStateOf("") }
    var term by rememberSaveable { mutableStateOf("") }
    var filterKind by rememberSaveable { mutableIntStateOf(0) } // 0=全部 1=视频 2=音频 3=文件夹
    var sortKind by rememberSaveable { mutableIntStateOf(0) } // 0=默认 1=名称 2=大小
    var marker by remember { mutableStateOf("") }
    var result by remember { mutableStateOf(Folder(emptyList())) }
    var busy by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var manual by remember { mutableStateOf(false) }
    var accel by remember { mutableStateOf(false) }
    var playback by remember { mutableStateOf<Job?>(null) }
    var playingId by remember { mutableStateOf("") }
    var pathIds by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    var pathNames by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    val accelConfig = remember(revision) { CloudSettings.read(model.store) }

    fun navigate(ids: List<String>, names: List<String>, query: String = "") {
        playback?.cancel(); playingId = ""
        pathIds = ArrayList(ids); pathNames = ArrayList(names)
        marker = ""; term = query; keyword = query
        if (query.isEmpty()) searchOpen = false
        result = Folder(emptyList())
        refresh++
    }
    fun update(items: List<Account>) {
        var current = emptyList<Account>()
        synchronized(model.store) {
            val saved = Account.read(model.store)
            var merged = saved
            for (item in items) merged = Account.upsert(merged, item)
            current = merged.filter { row ->
                row.type.server == server && items.any { item -> item.id == row.id || item.sameIdentityAs(row) }
            }
            val others = merged.filter { it.type.server != server }
            accounts = current
            Account.save(model.store, others + current)
        }
        model.catalog.accountChanged()
        val first = items.firstOrNull()
        selected = first?.let { item ->
            current.firstOrNull { it.id == item.id || it.sameIdentityAs(item) }?.id
        } ?: current.firstOrNull()?.id.orEmpty()
        navigate(emptyList(),emptyList())
    }
    fun reloadAccounts() {
        val saved = Account.read(model.store).filter { it.type.server == server }
        accounts = saved
        if (saved.none { it.id == selected }) selected = saved.firstOrNull()?.id.orEmpty()
        navigate(emptyList(), emptyList())
    }
    LaunchedEffect(tool,model.screen) {
        if (tool == null || model.screen != screen) return@LaunchedEffect
        model.toolProvider = null
        // A repository shortcut must not silently load a different account on
        // the way to an unconfigured service or reuse another provider's path.
        val known = accounts.firstOrNull { it.type == tool }
        selected = known?.id.orEmpty()
        navigate(emptyList(),emptyList())
        if (known == null) {
            origin = null
            adding = tool
        }
    }
    LaunchedEffect(model.pendingDrive,model.driveLookup) {
        if (server) return@LaunchedEffect
        model.pendingDrive?.let {
            origin = null
            adding = it
            returnShare = model.returnShare
            model.returnShare = null
            model.pendingDrive = null
        }
        model.driveLookup?.let { (id,name) ->
            model.driveLookup = null
            accounts.firstOrNull { it.id == id }?.let {
                selected = it.id
                searchOpen = true
                navigate(emptyList(),emptyList(),name)
            }
        }
    }
    fun close() {
        returnShare = null
        checking?.cancel(); checking = null; adding = null; web = null; formError = ""
    }
    fun connected(checked: Account, committed: Boolean = false) {
        var updated = checked
        var existed = false
        synchronized(model.store) {
            val saved = Account.read(model.store)
            existed = if (committed) accounts.any { it.sameIdentityAs(checked) } else saved.any { it.sameIdentityAs(checked) }
            val targetId = saved.firstOrNull { it.sameIdentityAs(checked) }?.id ?: checked.id
            val merged = if (committed) saved else Account.upsert(saved, checked)
            updated = merged.firstOrNull { it.id == targetId } ?: checked
            accounts = merged.filter { it.type.server == server }
            if (!committed) {
                Account.save(model.store,merged)
                CloudCredentials.select(model.store,updated)
            }
        }
        if (!committed && !server) model.catalog.accountChanged()
        selected = updated.id
        navigate(emptyList(), emptyList())
        adding = null; web = null
        returnShare?.let { model.viewingShare = it }
        returnShare = null
        model.alert(if (existed) "已更新 ${updated.name} 登录状态" else "已连接 ${updated.name}")
    }
    fun verify(value: Account) {
        if (checking != null) return
        formError = ""
        checking = scope.launch {
            try {
                val checked = Servers.verify(value)
                ensureActive()
                connected(checked)
            } catch (ex: Exception) { if (ex !is CancellationException) formError = ex.forUser() }
            finally { if (isActive) checking = null }
        }
    }
    fun up() {
        when {
            web != null -> close()
            term.isNotBlank() -> navigate(pathIds,pathNames)
            searchOpen -> { searchOpen = false; keyword = "" }
            pathIds.isNotEmpty() -> navigate(pathIds.dropLast(1),pathNames.dropLast(1))
            else -> model.back()
        }
    }
    BackHandler(model.screen == screen && (web != null || term.isNotBlank() || searchOpen || pathIds.isNotEmpty())) { up() }
    LaunchedEffect(account, refresh, marker) {
        error = ""
        if (account == null) { busy = false; return@LaunchedEffect }
        busy = true
        try {
            val folder = Servers.folder(account,pathIds.lastOrNull().orEmpty(),term,marker,model.store)
            ensureActive()
            result = if (marker.isEmpty()) folder else folder.copy(items = (result.items + folder.items).distinctBy { it.id })
        } catch (ex: Exception) { if (ex is CancellationException) throw ex else error = ex.forUser() }
        finally { busy = false }
    }
    val auth = adding?.takeUnless { it.server }
    val loginPage = auth ?: web?.type
    val displayed = remember(result.items, filterKind, sortKind) {
        val filtered = when (filterKind) {
            1 -> result.items.filter { !it.directory && !it.audio && it.playable() }
            2 -> result.items.filter { !it.directory && it.audio }
            3 -> result.items.filter { it.directory }
            else -> result.items
        }
        when (sortKind) {
            1 -> filtered.sortedWith(compareByDescending<RemoteFile> { it.directory }.thenBy { it.name.lowercase() })
            2 -> filtered.sortedWith(compareByDescending<RemoteFile> { it.directory }.thenByDescending { it.size })
            else -> filtered
        }
    }
    val counts = remember(result.items) {
        val dirs = result.items.count { it.directory }
        val videos = result.items.count { !it.directory && !it.audio && it.playable() }
        val audios = result.items.count { !it.directory && it.audio }
        Triple(videos, audios, dirs)
    }

    Column(Modifier.fillMaxSize().onPlaced { anchor.container = it }.pageInput(loginPage == null)) {
        Head(screen.title, { up() }) {
            if (account != null) {
                Tool(if (searchOpen) Icons.Outlined.SearchOff else Icons.Outlined.Search,
                    if (searchOpen) "收起搜索" else "搜索") {
                    if (searchOpen && term.isNotBlank()) navigate(pathIds, pathNames)
                    else searchOpen = !searchOpen
                }
                Tool(Icons.Outlined.Refresh, "刷新") { marker = ""; refresh++ }
            }
            if (!server) {
                Tool(Icons.Outlined.Add, "添加账号") { choose = true }
            } else if (account != null) {
                Tool(Icons.Outlined.Add, "添加服务器") { choose = true }
            }
        }
        if (account == null) {
            Box(Modifier.weight(1f).padding(horizontal = layout.edge)) {
                CloudLanding(
                    model = model,
                    server = server,
                    choices = choices,
                    origin = { item -> origin = anchor.bounds(item)?.let { MenuOrigin(screen,screen,it) } },
                    footer = if (server) null else ({
                        Panel {
                            Entry("手动输入凭据","阿里 Token、夸克/UC/百度 Cookie 与九七盘搜 API Key",
                                Icons.Outlined.Key) { formError = ""; manual = true }
                            HorizontalDivider(Modifier.padding(start = 62.dp, end = 14.dp), color = palette.outlineVariant.copy(.55f))
                            Entry("九七盘搜 API Key",
                                if (CloudSettings.panSooConfigured(model.store)) "已加密保存 · 仅保存在此设备" else "可选 · 仅保存在此设备",
                                Icons.Outlined.Search) { formError = ""; manual = true }
                            HorizontalDivider(Modifier.padding(start = 62.dp, end = 14.dp), color = palette.outlineVariant.copy(.55f))
                            Entry("网盘安全播放加速",
                                if (accelConfig.enabled) "已启用 · 并发 ${accelConfig.threads} · 分块 ${accelConfig.chunkMb} MB" else "已关闭",
                                Icons.Outlined.Speed) { accel = true }
                        }
                    })
                ) { formError = ""; adding = it }
            }
        } else {
            Column(Modifier.weight(1f)) {
                if (server && LocalNetwork.address(account.url)) {
                    Box(Modifier.padding(horizontal = layout.edge, vertical = 4.dp)) {
                        localAccess("浏览本地服务器的目录和媒体需要本地网络权限。") { refresh++ }
                    }
                }
                // Account Switcher Row
                LazyRow(
                    Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = layout.edge, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(9.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    items(accounts, key = { it.id }) { item ->
                        val active = item.id == account.id
                        val accent = item.type.accent(light)
                        Row(
                            Modifier.focusRing(largeRadius, Optic.Control).clip(largeRadius)
                                .glass(largeRadius, Optic.Control, if (active) accent.copy(.16f) else palette.surfaceContainerHigh.copy(.65f))
                                .then(if (active) Modifier.border(1.2.dp, accent.copy(.55f), largeRadius) else Modifier)
                                .clickable(role = Role.Tab) {
                                    if (!active) {
                                        selected = item.id
                                        if (!server) {
                                            CloudCredentials.select(model.store,item)
                                            model.catalog.accountChanged()
                                        }
                                        filterKind = 0
                                        navigate(emptyList(), emptyList())
                                    }
                                }
                                .padding(horizontal = 13.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(9.dp)
                        ) {
                            Box(
                                Modifier.size(30.dp).clip(CircleShape).background(accent.copy(.18f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(item.type.icon(), null, Modifier.size(17.dp), tint = accent)
                            }
                            Column {
                                Text(item.name, style = typography.labelLarge, color = palette.onSurface, maxLines = 1)
                                Text(
                                    if (active && !server) "${item.type.label} · 站点可复用" else item.type.label,
                                    style = typography.labelSmall,
                                    color = if (active) accent else palette.onSurfaceVariant,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                    item("add-account") {
                        CloudPill(if (server) "添加服务器" else "添加网盘", Icons.Outlined.Add, false, palette.primary) { choose = true }
                    }
                }

                // Quick Actions Strip
                LazyRow(
                    Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = layout.edge, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (!server) {
                        item("share") { CloudPill("打开分享", Icons.Outlined.Link, false, palette.secondary) { model.shareInput = "" } }
                        item("accel") {
                            CloudPill(
                                if (accelConfig.enabled) "加速 ${accelConfig.threads}×${accelConfig.chunkMb}MB" else "加速已关",
                                Icons.Outlined.Speed,
                                accelConfig.enabled,
                                LocalPositive.current
                            ) { accel = true }
                        }
                        item("creds") { CloudPill("凭据与盘搜", Icons.Outlined.Key, false, palette.secondary) { formError = ""; manual = true } }
                    }
                    item("logout") { CloudPill("移除账号", Icons.AutoMirrored.Outlined.Logout, false, palette.error) { removing = account } }
                }

                // Expandable Search Bar
                AnimatedVisibility(
                    visible = searchOpen || term.isNotBlank(),
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically()
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = layout.edge, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(Modifier.weight(1f)) {
                            Field(if (account.type.basic) "筛选当前目录" else "在 ${account.name} 中搜索媒体", keyword, limit = 100) { keyword = it }
                        }
                        Action("搜索", Icons.Outlined.Search, primary = true) { navigate(pathIds, pathNames, keyword.trim()) }
                    }
                }

                // Interactive Breadcrumb Bar
                val crumbState = rememberLazyListState()
                LaunchedEffect(pathIds.size) {
                    if (pathNames.isNotEmpty()) crumbState.animateScrollToItem(pathNames.size)
                }
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = layout.edge, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    LazyRow(
                        Modifier.weight(1f),
                        state = crumbState,
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        item("root") {
                            val atRoot = pathIds.isEmpty() && term.isBlank()
                            Row(
                                Modifier.clip(glassPill)
                                    .background(if (atRoot) palette.primaryContainer else Color.Transparent)
                                    .clickable { if (!atRoot) navigate(emptyList(), emptyList()) }
                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(Icons.Outlined.Home, null, Modifier.size(15.dp), tint = if (atRoot) palette.secondary else palette.onSurfaceVariant)
                                Text(account.name, style = typography.labelMedium, color = if (atRoot) palette.secondary else palette.onSurfaceVariant, maxLines = 1)
                            }
                        }
                        itemsIndexed(pathNames) { idx, seg ->
                            val isLast = idx == pathNames.lastIndex && term.isBlank()
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, Modifier.size(15.dp), tint = palette.onSurfaceVariant.copy(.65f))
                                Box(
                                    Modifier.clip(glassPill)
                                        .background(if (isLast) palette.primaryContainer else Color.Transparent)
                                        .clickable { if (!isLast) navigate(pathIds.take(idx + 1), pathNames.take(idx + 1)) }
                                        .padding(horizontal = 10.dp, vertical = 5.dp)
                                ) {
                                    Text(seg, style = typography.labelMedium, color = if (isLast) palette.secondary else palette.onSurfaceVariant, maxLines = 1)
                                }
                            }
                        }
                        if (term.isNotBlank()) {
                            item("search-crumb") {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, Modifier.size(15.dp), tint = palette.onSurfaceVariant.copy(.65f))
                                    Box(Modifier.clip(glassPill).background(palette.primaryContainer).padding(horizontal = 10.dp, vertical = 5.dp)) {
                                        Text("搜索：$term", style = typography.labelMedium, color = palette.secondary, maxLines = 1)
                                    }
                                }
                            }
                        }
                    }
                    if (pathIds.isNotEmpty() || term.isNotBlank()) {
                        TextButton({ up() }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                            Text("上一级", style = typography.labelMedium)
                        }
                    }
                }

                // Filter & Sort Bar
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = layout.edge, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val filterLabels = listOf(
                        "全部 ${result.items.size}",
                        "视频 ${counts.first}",
                        "音频 ${counts.second}",
                        "文件夹 ${counts.third}"
                    )
                    Box(Modifier.weight(1f)) {
                        Tags(filterLabels, filterKind) { filterKind = it }
                    }
                    TextButton(
                        { sortKind = (sortKind + 1) % 3 },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                    ) {
                        Icon(Icons.AutoMirrored.Outlined.Sort, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(listOf("默认", "名称", "大小")[sortKind], style = typography.labelMedium)
                    }
                }

                // Main Content List with Pull-To-Refresh
                val position = key(account.id, pathIds, term, filterKind, sortKind) { rememberLazyListState() }
                PullToRefreshBox(
                    isRefreshing = busy && result.items.isNotEmpty(),
                    onRefresh = { marker = ""; refresh++ },
                    modifier = Modifier.weight(1f).fillMaxWidth()
                ) {
                    LazyColumn(
                        Modifier.fillMaxSize(),
                        state = position,
                        contentPadding = PaddingValues(start = layout.edge, end = layout.edge, top = 6.dp, bottom = 28.dp),
                        verticalArrangement = Arrangement.spacedBy(9.dp)
                    ) {
                        if (busy && result.items.isEmpty()) {
                            item("loading") {
                                Column(Modifier.fillMaxWidth().padding(vertical = 36.dp), horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.5.dp)
                                    Text("正在读取目录…", style = typography.bodySmall, color = palette.onSurfaceVariant)
                                }
                            }
                        }
                        if (error.isNotBlank()) {
                            item("error") { Hint(error, "重试") { refresh++ } }
                        }
                        if (displayed.isEmpty() && !busy && error.isEmpty()) {
                            item("empty") {
                                Panel {
                                    Column(Modifier.fillMaxWidth().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Icon(Icons.Outlined.FolderOpen, null, Modifier.size(34.dp), tint = palette.onSurfaceVariant.copy(.65f))
                                        Text(
                                            if (filterKind != 0 && result.items.isNotEmpty()) "当前筛选条件下没有匹配文件"
                                            else if (term.isNotBlank()) "没有找到与「$term」相关的文件"
                                            else "当前目录为空",
                                            style = typography.titleSmall, color = palette.onSurface
                                        )
                                        if (filterKind != 0 && result.items.isNotEmpty()) {
                                            TextButton({ filterKind = 0 }) { Text("显示全部文件") }
                                        } else if (term.isNotBlank()) {
                                            TextButton({ navigate(pathIds, pathNames) }) { Text("清除搜索") }
                                        }
                                    }
                                }
                            }
                        }
                        items(displayed, key = { it.id + ":" + it.name }) { file ->
                            CloudFileCard(file, loading = playingId == file.id) {
                                if (file.directory) {
                                    filterKind = 0
                                    navigate(pathIds + file.id, pathNames + file.name)
                                } else {
                                    playback?.cancel()
                                    playingId = file.id
                                    playback = scope.launch {
                                        try {
                                            val sameFolder=if (term.isBlank() && !file.audio && account.type !in setOf(Provider.JELLY,Provider.EMBY))
                                                result.items.filter { !it.directory && it.size<=cn.liuguang.cinema.player.CaptionFiles.LIMIT }
                                            else emptyList()
                                            val subtitles=withContext(Dispatchers.Default) {
                                                cn.liuguang.cinema.player.CaptionFiles.siblings(file.name,sameFolder,RemoteFile::name,RemoteFile::id)
                                            }
                                            val value = Servers.play(account, file, model.store).copy(driveSubtitles=subtitles)
                                            ensureActive()
                                            model.play(value)
                                        } catch (ex: Exception) {
                                            if (ex !is CancellationException) model.alert(ex.forUser())
                                        } finally {
                                            if (isActive) { playback = null; playingId = "" }
                                        }
                                    }
                                }
                            }
                        }
                        if (result.next.isNotBlank()) {
                            item("more") {
                                Action(if (busy) "正在加载…" else "加载下一页", Icons.Outlined.ExpandMore,
                                    enabled = !busy, modifier = Modifier.fillMaxWidth()) { marker = result.next }
                            }
                        }
                    }
                }
            }
        }
    }
    // Leave the parent mounted underneath the moving login surface. The outgoing
    // layer holds a provider name only, never a credential or WebView snapshot.
    val reduced = LocalLayout.current.reduce
    AnimatedVisibility(visible=loginPage != null,enter=EnterTransition.None,exit=ExitTransition.None,
        label="网盘授权") {
        val provider = pageContent(loginPage != null,loginPage) ?: return@AnimatedVisibility
        val motion = if (reduced) Modifier else Modifier.pageTravel(this,ShellMotion.Forward,1,origin,screen,screen)
        Box(Modifier.fillMaxSize().then(motion).background(LocalCanvas.current).pageInput(loginPage != null)) {
            val website = web
            if (website != null) {
                CloudLogin(website,formError,checking != null,{
                    checking?.cancel(); checking=null; web=null; adding=website.type; formError=""
                },{ verify(it) })
            } else AuthorizationPage(model,LoginSite.of(provider),{ close() },{ web=it; adding=null },
                active=auth != null && model.screen == screen) { result ->
                if (result is LoginStep.Drive) connected(result.account,committed = true)
            }
        }
    }
    if (choose) Form(if (server) "添加媒体服务器" else "添加网盘账号",{ choose = false }) {
        DriveTypes(choices) { formError = ""; origin = null; choose = false; adding = it }
    }
    if (manual && !server) {
        var ali by remember { mutableStateOf("") }
        var quark by remember { mutableStateOf("") }
        var uc by remember { mutableStateOf("") }
        var baidu by remember { mutableStateOf("") }
        var panSoo by remember { mutableStateOf("") }
        var status by remember { mutableStateOf("") }
        var savingCreds by remember { mutableStateOf(false) }
        val credsScope = rememberCoroutineScope()
        val savedSummary = listOfNotNull(
            Provider.ALI.takeIf { CloudCredentials.saved(model.store,it) }?.label,
            Provider.QUARK.takeIf { CloudCredentials.saved(model.store,it) }?.label,
            Provider.UC.takeIf { CloudCredentials.saved(model.store,it) }?.label,
            Provider.BAIDU.takeIf { CloudCredentials.saved(model.store,it) }?.label,
            "九七盘搜".takeIf { CloudSettings.panSooConfigured(model.store) }).joinToString("、").ifBlank { "暂无" }
        Form("手动输入凭据",{ if (!savingCreds) manual = false }) {
            Text("凭据只在本机加密保存，不参与双端同步或备份，并可被本机网盘站点自动复用。已保存：$savedSummary",
                style=typography.bodySmall,color=palette.onSurfaceVariant)
            Field("阿里 Token", ali, secret = true, paste = true, limit = 4096) { ali = it.trim() }
            Field("夸克 Cookie", quark, secret = true, paste = true, limit = 4096) { quark = it.trim() }
            Field("UC Cookie", uc, secret = true, paste = true, limit = 4096) { uc = it.trim() }
            Field("百度 Cookie", baidu, secret = true, paste = true, limit = 4096) { baidu = it.trim() }
            Field("九七盘搜 API Key", panSoo, secret = true, paste = true, limit = 512) { panSoo = it.trim() }
            if (status.isNotBlank()) Text(status,style=typography.bodySmall,color=palette.onSurfaceVariant)
            if (savingCreds) LinearProgressIndicator(Modifier.fillMaxWidth())
            val hasInput = listOf(ali,quark,uc,baidu,panSoo).any { it.isNotBlank() }
            Buttons {
                Action("加密保存",Icons.Outlined.Lock,true,hasInput && !savingCreds,Modifier.fillMaxWidth()) {
                    if (savingCreds) return@Action
                    savingCreds = true; status = "正在验证并保存凭据"
                    credsScope.launch {
                        try {
                            val entries = listOf(
                                Provider.ALI to CredentialsInput.normalize(LoginSite.ALI, ali),
                                Provider.QUARK to CredentialsInput.normalize(LoginSite.QUARK, quark),
                                Provider.UC to CredentialsInput.normalize(LoginSite.UC, uc),
                                Provider.BAIDU to CredentialsInput.normalize(LoginSite.BAIDU, baidu))
                            for ((type, credential) in entries) {
                                if (credential.isBlank()) continue
                                if (credential.length > 4096 || credential.any(Char::isISOControl))
                                    throw UserProblem("${type.label}凭据格式不正确")
                                val verified = Servers.verify(Account(type, type.label, secret = credential))
                                CloudCredentials.replace(model.store, verified)
                            }
                            if (panSoo.isNotBlank() && !CloudSettings.savePanSooKey(model.store, panSoo))
                                throw UserProblem("请检查九七盘搜 API Key 格式")
                            ali = ""; quark = ""; uc = ""; baidu = ""; panSoo = ""
                            status = "网盘与盘搜凭据已加密保存"
                            reloadAccounts()
                        } catch (ex: Exception) {
                            if (ex is CancellationException) throw ex
                            status = ex.forUser()
                        } finally { if (isActive) savingCreds = false }
                    }
                }
                if (CloudSettings.panSooConfigured(model.store)) TextButton({
                    CloudSettings.removePanSooKey(model.store); status = "已移除九七盘搜密钥"; reloadAccounts()
                }) { Text("移除九七盘搜密钥") }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((type, label) in listOf(Provider.ALI to "阿里",Provider.QUARK to "夸克",
                    Provider.UC to "UC",Provider.BAIDU to "百度")) {
                    if (CloudCredentials.saved(model.store, type)) TextButton({
                        CloudCredentials.remove(model.store, type); status = "已移除${label}凭据"; reloadAccounts()
                    }) { Text("移除${label}") }
                }
            }
        }
    }
    if (accel && !server) Form("网盘安全播放加速",{ accel = false }) {
        CloudAccelerationSettings(model, heading = false)
    }
    adding?.takeIf { it.server }?.let { kind ->
        var label by remember(kind) { mutableStateOf("") }
        var url by remember(kind) { mutableStateOf("") }
        var login by remember(kind) { mutableStateOf("") }
        var secret by remember(kind) { mutableStateOf("") }
        var insecure by remember { mutableStateOf(false) }
        val unencrypted = kind.server && url.trim().startsWith("http://",true)
        Form("连接${kind.label}", { close() }) {
            Field("显示名称（选填）", label,limit = 80) { label = it }
            Field("服务器地址",url,paste = true) { url = it; insecure = false }
            Field("用户名",login,limit = 160) { login = it }
            Field("密码",secret,secret = true) { secret = it }
            if (unencrypted) Toggle("允许在可信网络使用 HTTP","登录信息和媒体内容可能被同网设备读取",insecure) { insecure = it }
            if (formError.isNotBlank()) Text(formError,color = palette.error)
            if (checking != null) LinearProgressIndicator(Modifier.fillMaxWidth())
            val network = !LocalNetwork.address(url) || localAccess("连接此服务器需要本地网络权限。")
            val enabled = network && url.trim().web() && (!unencrypted || insecure)
            Action("验证并保存",Icons.AutoMirrored.Outlined.Login,true,enabled && checking == null) {
                verify(Account(kind,label.trim().ifBlank { kind.label },url.trim(),login.trim(),secret))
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
        BackHandler { close() }
        Head("网页登录", close)
        Text(origin.ifBlank { "正在打开官网" },Modifier.padding(horizontal = 16.dp), style = typography.bodySmall)
        if (ready) AndroidView(factory = { ctx ->
            WebView(ctx).apply {
                settings.userAgentString = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"
                settings.useWideViewPort = true
                settings.loadWithOverviewMode = true
                settings.builtInZoomControls = true
                settings.displayZoomControls = false
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
                manager.setAcceptThirdPartyCookies(this,false)
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                        return !provider.loginHost(request.url)
                    }
                    override fun onPageFinished(view: WebView,url: String) { origin = url.label() }
                }
                loadUrl(provider.web)
            }
        }, modifier = Modifier.weight(1f).fillMaxWidth(), onRelease = { it.stopLoading(); it.clearCache(true); it.destroy() })
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (error.isNotBlank() || status.isNotBlank()) Text(error.ifBlank { status },color = palette.error)
        Action("连接此账号",Icons.Outlined.CheckCircle,true,!busy && ready,Modifier.fillMaxWidth().padding(14.dp)) {
            val target = when (provider) {
                Provider.QUARK -> "https://drive-pc.quark.cn/1/clouddrive/file/sort"
                Provider.UC -> "https://pc-api.uc.cn/1/clouddrive/file/sort"
                else -> provider.web
            }
            val session = manager.getCookie(target).orEmpty()
            if (session.isBlank()) status = "请先在官网完成登录"
            else { status = ""; connect(account.copy(secret = session)) }
        }
    }
}
