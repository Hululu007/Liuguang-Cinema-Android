package cn.liuguang.cinema.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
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
import cn.liuguang.cinema.player.PlaybackService
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeEncoder
import coil3.compose.AsyncImage
import kotlinx.coroutines.*
import org.json.JSONObject

internal object BiliSessionCheck {
    suspend fun verify(session: String): BiliClient.Profile {
        if (session.length !in 1..4096 || session.any { it.isISOControl() || it == ';' || it.isWhitespace() })
            throw UserProblem("SESSDATA 格式不正确")
        val response = Net.read("https://api.bilibili.com/x/web-interface/nav",
            mapOf(
                "Referer" to "https://www.bilibili.com/",
                "Origin" to "https://www.bilibili.com",
                "User-Agent" to BiliClient.BROWSER_UA,
                "Cookie" to "SESSDATA=$session"
            ),
            publicOnly = true, timeoutSeconds = 12)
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

@Composable fun Bili(model: CinemaModel) {
    val store = model.store
    val context = LocalContext.current
    val layout = LocalLayout.current
    var profile by remember { mutableStateOf(BiliClient.profile(store)) }
    var loggingOut by remember { mutableStateOf(false) }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var favOrder by rememberSaveable { mutableIntStateOf(BiliPreferences.order(store)) }
    var followOrder by rememberSaveable { mutableIntStateOf(BiliPreferences.follow(store)) }
    val order = if (tab == 0) favOrder else followOrder
    var folder by rememberSaveable { mutableLongStateOf(0L) }
    var folders by remember { mutableStateOf<List<BiliClient.Folder>>(emptyList()) }
    var term by rememberSaveable { mutableStateOf("") }
    var input by rememberSaveable { mutableStateOf("") }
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
        AuthorizationPage(model,LoginSite.BILI,{ model.back() }) { result ->
            if (result is LoginStep.Bili) {
                BiliClient.saveLogin(store,result)
                profile = result.profile
                reset()
                model.alert("已登录哔哩哔哩")
            }
        }
        return
    }
    LaunchedEffect(session.id) {
        val fresh = BiliClient.refreshProfile(store)
        if (fresh != null && profile?.id == session.id) profile = fresh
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
    Column(Modifier.fillMaxSize()) {
        Head("哔哩哔哩", { model.back() }) {
            Tool(Icons.Outlined.Tune, "播放偏好") { sort = true }
            Tool(Icons.Outlined.Refresh,"刷新") {
                BiliClient.clearCache()
                model.catalog.clearLookupCache()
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
                        Text("UID ${session.id}" + if (session.vip) " · 大会员高清与高音质已启用" else " · 站内 B 站源自动复用本机凭证",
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
                            .clickable(role = Role.Tab) {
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
                    Modifier.fillMaxWidth().clip(glassPill).glass(glassPill, Optic.Control)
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
            if (error.isNotBlank()) Hint(error,"重试") { refresh++; if (tab == 0) folderRefresh++ }
            else if (items.isEmpty() && !loading) Hint("当前分组还没有内容，可切换收藏夹或刷新。")
            val reduce = layout.reduce
            val navPad = phoneBottom.asPaddingValues().calculateBottomPadding()
            AnimatedContent(
                targetState = Triple(tab, folder, order),
                modifier = Modifier.weight(1f),
                transitionSpec = {
                    val ms = if (reduce) 0 else 160
                    fadeIn(tween(ms)) togetherWith fadeOut(tween(ms / 2))
                },
                label = "B站分组切换"
            ) { (activeTab, activeFolder, activeOrder) ->
                val grid = key(activeTab, activeFolder, activeOrder, term) { rememberLazyGridState() }
                LazyVerticalGrid(
                    GridCells.Adaptive(if (activeTab == 0) layout.minPoster * 1.35f else layout.minPoster),
                    Modifier.fillMaxSize(),
                    state = grid,
                    verticalArrangement = Arrangement.spacedBy(layout.gap),
                    horizontalArrangement = Arrangement.spacedBy(layout.gap),
                    contentPadding = PaddingValues(top = 4.dp, bottom = navPad + 20.dp)
                ) {
                    items(items, key = { it.id }) { film -> Poster(film, wide = activeTab == 0) { model.open(film) } }
                    if (more) item(span = { GridItemSpan(maxLineSpan) }) {
                        Action("加载下一页", Icons.Outlined.ExpandMore, enabled = !loading && error.isEmpty(), modifier = Modifier.fillMaxWidth()) { page++ }
                    }
                }
            }
        }
    }
    if (sort) Form("哔哩哔哩播放偏好", { sort = false }) {
        SavedChoice(model,"bili.quality","首选画质",
            listOf("自动最高","8K 超高清","杜比视界","HDR 真彩","4K 超高清","1080P 60帧","1080P 高码率","1080P 高清","720P 高清","480P 清晰","360P 流畅"),
            listOf("auto","127","126","125","120","116","112","80","64","32","16"),"auto")
        SavedChoice(model,"bili.audio","首选音质",
            listOf("自动最高","Hi-Res无损","杜比全景声","192K","132K","64K"),
            listOf("auto","hires","dolby","192","132","64"),"auto")
        Text("默认自动选择当前账号可用的最高画质与最高音质；大会员高画质与 Hi-Res/杜比全景声由服务器按账号权限返回。")
        SavedToggle(model, "danmaku","载入弹幕","使用视频对应的公开弹幕",true)
    }
    if (loggingOut) Confirm("退出哔哩哔哩？","将移除此设备的登录会话和个人列表。已保存的播放历史与本地收藏单独管理。","退出",{ loggingOut = false }) {
        if (PlaybackService.instance.value?.current?.film?.site == "bili") PlaybackService.instance.value?.end()
        BiliClient.clearCache()
        model.catalog.clearLookupCache()
        store.put("bili.session",null); store.put("bili.profile",null); profile = null
        folders = emptyList(); folder = 0; input = ""; term = ""; reset(); loggingOut = false
    }
}
