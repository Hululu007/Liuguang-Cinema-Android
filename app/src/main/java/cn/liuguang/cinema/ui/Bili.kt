package cn.liuguang.cinema.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeEncoder
import coil3.compose.AsyncImage
import kotlinx.coroutines.*
import org.json.JSONObject

internal object BiliSessionCheck {
    suspend fun verify(session: String): BiliClient.Profile {
        if (session.length !in 1..4096 || session.any { it.isISOControl() || it == ';' || it.isWhitespace() })
            throw UserProblem("SESSDATA 格式不正确")
        val response = BiliApi.read("https://api.bilibili.com/x/web-interface/nav",
            mapOf(
                "Referer" to "https://www.bilibili.com/",
                "Origin" to "https://www.bilibili.com",
                "User-Agent" to BiliClient.BROWSER_UA,
                "Cookie" to "SESSDATA=$session"
            ),
            timeoutSeconds = 12)
        val doc = JSONObject(response.text())
        val data = BiliClient.data(doc)
        if (!data.optBoolean("isLogin") || data.optLong("mid") <= 0) throw UserProblem("SESSDATA 无效或已过期")
        return BiliClient.parseNavProfile(data)
    }
}

internal object BiliPreferences {
    const val ORDER = "ui.bilibili.favoriteOrder"
    const val FOLLOW = "ui.bilibili.followStatus"
    fun order(store: Vault): Int = store.string(ORDER).toIntOrNull()?.takeIf { it in 0..2 } ?: 0
    fun follow(store: Vault): Int = store.string(FOLLOW).toIntOrNull()?.takeIf { it in 0..3 } ?: 0
    fun setOrder(store: Vault, value: Int) { if (value in 0..2) store.put(ORDER, value.toString()) }
    fun setFollow(store: Vault, value: Int) { if (value in 0..3) store.put(FOLLOW, value.toString()) }
}

@Composable fun QrImage(value: String, label: String, modifier: Modifier = Modifier) {
    val image = remember(value) { BarcodeEncoder().encodeBitmap(value, BarcodeFormat.QR_CODE, 608, 608).asImageBitmap() }
    Image(image,label,modifier.size(224.dp))
}

@Composable internal fun BiliAccount(model: CinemaModel, back: () -> Unit) {
    val store = model.store
    val context = LocalContext.current
    val layout = LocalLayout.current
    var profile by remember { mutableStateOf(BiliClient.profile(store)) }
    var loggingOut by remember { mutableStateOf(false) }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var favOrder by rememberSaveable { mutableIntStateOf(BiliPreferences.order(store)) }
    var followOrder by rememberSaveable { mutableIntStateOf(BiliPreferences.follow(store)) }
    val order = if (tab == 0) favOrder else followOrder
    var folder by remember { mutableLongStateOf(0L) }
    var folders by remember { mutableStateOf<List<BiliClient.Folder>>(emptyList()) }
    var term by remember { mutableStateOf("") }
    var input by remember { mutableStateOf("") }
    var page by remember { mutableIntStateOf(1) }
    var items by remember { mutableStateOf<List<Film>>(emptyList()) }
    var more by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var refresh by remember { mutableIntStateOf(0) }
    var folderRefresh by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(false) }
    var sort by remember { mutableStateOf(false) }
    val session = profile
    fun reset() { page = 1; refresh++; items = emptyList(); more = false; error = "" }
    if (session == null) {
        LaunchedEffect(Unit) { back() }
        return
    }
    LaunchedEffect(session.id) {
        val fresh = BiliClient.refreshProfile(store)
        if (profile?.id == session.id) {
            if (fresh == null) { model.catalog.accountChanged(LoginSite.BILI); reset() }
            profile = fresh
        }
    }
    LaunchedEffect(session.id, tab, folderRefresh) {
        if (tab != 0) return@LaunchedEffect
        try {
            val loaded = BiliClient.folders(store, session)
            folders = loaded
            if (loaded.isEmpty()) {
                folder = 0L
                items = emptyList()
                more = false
                loading = false
            } else if (loaded.none { it.id == folder }) {
                folder = loaded.first().id
            }
        } catch (ex: CancellationException) { throw ex }
        catch (ex: Exception) { if (profile?.id == session.id) error = ex.forUser() }
    }
    LaunchedEffect(session.id, tab, folders, folder, order, term, page, refresh) {
        if (tab == 0 && (folders.isEmpty() || folders.none { it.id == folder })) {
            loading = false
            return@LaunchedEffect
        }
        loading = true
        error = ""
        try {
            val result = BiliClient.library(store,session,tab,folder,term,order,page)
            ensureActive()
            items = (if (page == 1) result.items else items + result.items).distinctBy { it.id }
            more = result.more
        } catch (ex: Exception) { if (ex is CancellationException) throw ex else error = ex.forUser() }
        finally { loading = false }
    }
    val light = LocalDaylight.current
    val biliAccent = Color(0xfffb7299)
    val glassLight = LocalGlass.current.light
    val tvEntry = remember { FocusRequester() }
    if (layout.tv) TvInitialFocus(tvEntry,session.id)
    Column(Modifier.fillMaxSize()) {
        Head("收藏和追番", back) {
            Tool(Icons.Outlined.Tune, "播放偏好", Modifier.focusRequester(tvEntry)) { sort = true }
            Tool(Icons.Outlined.Refresh,"刷新") {
                BiliClient.clearCache()
                model.catalog.clearLookupCache(keepVerification=true)
                if (tab == 0) folderRefresh++
                reset()
            }
            Tool(Icons.AutoMirrored.Outlined.Logout,"退出账号") { loggingOut = true }
        }
        Column(
            Modifier.fillMaxSize().padding(horizontal = layout.edge),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Flagship account summary banner matching Cloud Drive redesign
            Box(
                Modifier.fillMaxWidth().clip(largeRadius)
                    .glass(largeRadius, Optic.Card)
                    .background(Brush.horizontalGradient(listOf(
                        biliAccent.copy(alpha = if (glassLight) 0.13f else 0.20f), Color.Transparent)))
                    .padding(horizontal = 14.dp, vertical = 12.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    var avatarFailed by remember(session.avatar) { mutableStateOf(false) }
                    val avatarModel = remember(session.avatar) {
                        session.avatar.takeIf { it.isNotBlank() }?.let {
                            CoverArt.request(context, CoverArt.optimizeBiliAvatar(it), false)
                        }
                    }
                    Box(
                        Modifier.size(44.dp).clip(CircleShape)
                            .background(Brush.linearGradient(listOf(biliAccent, Color(0xff23ade5)))),
                        contentAlignment = Alignment.Center
                    ) {
                        if (avatarModel != null && !avatarFailed) {
                            AsyncImage(
                                model = avatarModel,
                                contentDescription = null,
                                modifier = Modifier.fillMaxSize(),
                                contentScale = ContentScale.Crop,
                                onError = { avatarFailed = true }
                            )
                        } else {
                            Icon(Icons.Outlined.SmartDisplay, null, Modifier.size(24.dp), tint = Color.White)
                        }
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(session.name, style = typography.titleMedium, fontWeight = FontWeight.Bold,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Box(
                                Modifier.clip(glassPill).background(LocalPositive.current.copy(alpha = 0.14f))
                                    .padding(horizontal = 7.dp, vertical = 2.dp)
                            ) {
                                Text("已登录", style = typography.labelSmall, color = LocalPositive.current, fontWeight = FontWeight.SemiBold)
                            }
                            if (session.vip) {
                                Box(
                                    Modifier.clip(glassPill).background(Color(0xffffd54f).copy(alpha = 0.18f))
                                        .padding(horizontal = 7.dp, vertical = 2.dp)
                                ) {
                                    Text(session.vipLabel.ifBlank { "大会员" }, style = typography.labelSmall,
                                        color = Color(0xffffd54f), fontWeight = FontWeight.SemiBold,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                        Text(if (session.vip) "按账号权限播放高清内容" else "内置视频使用当前账号，仓库另行授权",
                            style = typography.bodySmall,
                            color = palette.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }

            // Segmented glass tab rail
            val tabLabels = listOf("收藏夹", "追番", "追剧")
            Row(Modifier.fillMaxWidth().clip(glassPill).glass(glassPill, Optic.Rail).padding(4.dp)) {
                tabLabels.forEachIndexed { idx, label ->
                    val chosen = idx == tab
                    Box(
                        Modifier.weight(1f).heightIn(min = 42.dp).focusRing(glassPill).clip(glassPill)
                            .then(if (chosen) Modifier.glass(glassPill, Optic.Control, light.choice) else Modifier)
                            .semantics { selected = chosen }
                            .pressFeedback().clickable(role = Role.Tab) {
                                if (tab != idx) { tab = idx; term = ""; input = ""; reset() }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(label, style = typography.titleSmall,
                            fontWeight = if (chosen) FontWeight.Bold else FontWeight.Medium,
                            color = if (chosen) light.onChoice else palette.onSurfaceVariant)
                    }
                }
            }

            if (tab == 0) {
                if (folders.isNotEmpty()) {
                    Tags(folders.map { it.name }, folders.indexOfFirst { it.id == folder }) {
                        folder = folders[it].id; reset()
                    }
                }
                Row(
                    Modifier.fillMaxWidth().focusRing(glassPill).clip(glassPill).glass(glassPill, Optic.Control)
                        .padding(start = 14.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(Icons.Outlined.Search, null, Modifier.size(19.dp), tint = palette.onSurfaceVariant)
                    BasicTextField(
                        value = input,
                        onValueChange = { input = it.take(128) },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        textStyle = typography.bodyLarge.copy(color = palette.onSurface),
                        singleLine = true,
                        cursorBrush = SolidColor(palette.secondary),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search, autoCorrectEnabled = false),
                        keyboardActions = KeyboardActions(onSearch = { term = input.trim(); reset() }),
                        decorationBox = { inner ->
                            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                                if (input.isEmpty()) Text("在收藏夹中搜索视频", style = typography.bodyMedium,
                                    color = palette.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                inner()
                            }
                        }
                    )
                    if (input.isNotEmpty() || term.isNotEmpty()) {
                        Tool(Icons.Outlined.Close, "清空搜索") { input = ""; term = ""; reset() }
                    }
                    Tool(Icons.AutoMirrored.Outlined.ArrowForward, "搜索收藏夹") { term = input.trim(); reset() }
                }
            }

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    Tags(if (tab == 0) listOf("最近收藏","最近发布","播放量") else listOf("全部","想看","在看","看过"), order) {
                        if (tab == 0) { favOrder = it; BiliPreferences.setOrder(store, it) }
                        else { followOrder = it; BiliPreferences.setFollow(store, it) }
                        reset()
                    }
                }
                if (items.isNotEmpty()) {
                    Text("${items.size} 项", style = typography.labelSmall, color = palette.onSurfaceVariant,
                        modifier = Modifier.padding(start = 8.dp))
                }
            }

            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp), color = biliAccent, trackColor = Color.Transparent)
            if (error.isNotBlank()) {
                val needsVerification = error == BiliDirectory.verification
                Hint(error,if (needsVerification) "前往验证" else "重试") {
                    fun retry() { refresh++; if (tab == 0) folderRefresh++ }
                    if (needsVerification) {
                        val original = tab
                        model.startBiliVerification("",valid={
                            tab == original && BiliClient.profile(store)?.id == session.id
                        }) { retry() }
                    } else retry()
                }
            }
            else if (items.isEmpty() && !loading && !more) Hint("当前分组还没有内容，可切换收藏夹或刷新。")
            val navPad = phoneBottom.asPaddingValues().calculateBottomPadding()
            JoinedPages(tab,tabLabels.indices.toList(),Modifier.weight(1f),
                onSwipe = { tab = it; term = ""; input = ""; reset() }) { activeTab ->
                val active = tab == activeTab
                val items = pageContent(active,items)
                val more = pageContent(active,more)
                val query = pageContent(active,Triple(folder,order,term))
                val grid = key(activeTab,query) { rememberLazyGridState() }
                val feed = rememberFeed(grid)
                Box(Modifier.fillMaxSize()) {
                    LazyVerticalGrid(
                        GridCells.Adaptive(if (activeTab == 0) layout.minPoster * 1.35f else layout.minPoster),
                        Modifier.fillMaxSize().then(feed.input),
                        state = grid,
                        verticalArrangement = Arrangement.spacedBy(layout.gap),
                        horizontalArrangement = Arrangement.spacedBy(layout.gap),
                        contentPadding = PaddingValues(top = 4.dp, bottom = feed.bottomInset(navPad+20.dp,navPad+12.dp))
                    ) {
                        if (more && items.isEmpty() && !loading && error.isEmpty()) item(span={ GridItemSpan(maxLineSpan) }) {
                            FeedContinuation("本页没有匹配的内容",feed)
                        }
                        items(items, key = { it.id }) { film -> Poster(film, wide = activeTab == 0) { model.open(film) } }
                    }
                    FeedNavigation(feed,next=if (active && more && error.isEmpty()) page + 1 else null,
                        loading=loading,enabled=active && model.showing(Screen.Bili) && !loggingOut && !sort,
                        bottom=navPad+12.dp) { page++ }
                }
            }
        }
    }
    if (sort) BiliPlaybackOptions(model) { sort = false }
    if (loggingOut) Confirm("退出哔哩哔哩？","将移除此设备的登录会话、云端列表和写入授权。已保存的播放历史与本地收藏单独管理。","退出",{ loggingOut = false }) {
        store.signOutBili(); profile = null
        model.catalog.accountChanged(LoginSite.BILI)
        folders = emptyList(); folder = 0; input = ""; term = ""; reset(); loggingOut = false
        back()
    }
}

@Composable internal fun BiliPlaybackOptions(model: CinemaModel,dismiss: () -> Unit) {
    Form("哔哩哔哩播放偏好", dismiss) {
        SavedChoice(model,"bili.quality","首选画质",
            listOf("自动最高","8K 超高清","杜比视界","HDR 真彩","4K 超高清","1080P 60帧","1080P 高码率","1080P 高清","720P 高清","480P 清晰","360P 流畅"),
            listOf("auto","127","126","125","120","116","112","80","64","32","16"),"auto")
        SavedChoice(model,"bili.audio","首选音质",
            listOf("自动最高","Hi-Res无损","杜比全景声","192K","132K","64K"),
            listOf("auto","hires","dolby","192","132","64"),"auto")
        Text("自动选择当前可用的最高画质与音质。大会员画质、Hi-Res 和杜比全景声取决于账号权限与视频提供的档位。")
        SavedToggle(model, "danmaku","载入弹幕","使用视频对应的公开弹幕",true)
    }
}
