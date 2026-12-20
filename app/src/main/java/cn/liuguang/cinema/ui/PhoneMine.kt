package cn.liuguang.cinema.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.link.LinkService
import kotlinx.coroutines.flow.drop

@Composable private fun Shortcut(label: String, icon: ImageVector, modifier: Modifier, action: () -> Unit) {
    Column(modifier.focusRing(radius,Optic.Cinema,stationary=true).clip(radius).menuAction(action)
        .padding(vertical = if (LocalLayout.current.small) 6.dp else 10.dp),horizontalAlignment = Alignment.CenterHorizontally,verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(icon,null,Modifier.size(23.dp),tint = pearl)
        Text(label,style = typography.labelMedium,color = pearl,maxLines = 1,overflow = TextOverflow.Ellipsis)
    }
}

@Composable private fun StatusPill(
    label: String,
    icon: ImageVector,
    active: Boolean,
    dot: Color? = null,
    onClick: () -> Unit
) {
    Row(
        Modifier.heightIn(min = 34.dp).focusRing(glassPill,Optic.Cinema,stationary=true).clip(glassPill)
            .glass(glassPill, Optic.Cinema, if (active) Color(0xb0122a38) else Color(0x780c1722))
            .menuAction(onClick)
            .padding(horizontal = 11.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (dot != null) Box(Modifier.size(7.dp).background(dot, CircleShape))
        else Icon(icon, null, Modifier.size(15.dp), tint = if (active) Color(0xff72e4ff) else pearl.copy(.78f))
        Text(label, style = typography.labelMedium, color = pearl.copy(if (active) .96f else .84f),
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

private data class RoomSummary(val watched: Int, val favorites: Int, val drives: Int, val bili: Boolean, val downloads: Int)

@Composable internal fun ScreeningRoom(model: CinemaModel, insetCard: Boolean = false, openSearch: () -> Unit) {
    val store = model.store
    val revision by store.roomRevision.collectAsState()
    val linkStatus by LinkService.status.collectAsState()
    // Lists can contain thousands of rows after pairing. Parse off the first
    // frame and keep only counts. A sign-out invalidates the previous summary.
    val summary by key(store,revision) {
        produceState<RoomSummary?>(null) {
            val next = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                RoomSummary(store.savedFilms("history").size,store.savedFilms("favorites").size,
                    Account.read(store).count { !it.type.server },BiliClient.profile(store) != null,
                    store.json("downloads").length())
            }
            if (store.roomRevision.value == revision) value = next
        }
    }
    val cloudCount = summary?.drives ?: 0
    val biliSigned = summary?.bili == true
    val downloadCount = summary?.downloads ?: 0
    val linkConnected = linkStatus.startsWith("已连接")
    val layout = LocalLayout.current
    val compact = !insetCard && (layout.small || layout.height < 560.dp)
    val narrow = compact || LocalDensity.current.fontScale > 1.21f || layout.width < 332.dp
    val privacy = remember(store,revision) { store.flag("private") }
    val metrics = if (privacy) "无痕观看中 · 暂停记录进度与历史"
        else summary?.let { "看过 ${it.watched} 部   ·   收藏 ${it.favorites} 部" } ?: "看过 — 部   ·   收藏 — 部"
    Box(Modifier.fillMaxWidth().stageEdge(!insetCard).background(ink)) {
        Backdrop("screening",Modifier.matchParentSize(),Alignment.CenterEnd)
        RoomPhoto(model,Modifier.matchParentSize())
        Box(Modifier.matchParentSize().background(Brush.verticalGradient(0f to ink.copy(.63f),.45f to Color.Transparent,.95f to ink.copy(.38f))))
        Box(Modifier.matchParentSize().background(Brush.horizontalGradient(0f to ink.copy(.94f),.45f to ink.copy(.54f),1f to Color.Transparent)))
        Column(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
            .padding(start = 16.dp,end = 16.dp,top = 4.dp,bottom = if(insetCard) 17.dp else 38.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                RoomBrand()
                PhotoChoice(model)
                LensButton(if (privacy) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                    if (privacy) "关闭无痕观看" else "无痕观看",privacy) {
                    model.privacy(!privacy)
                    model.alert(if (privacy) "已恢复观看记录" else "无痕观看已开启，本机将暂停记录进度")
                }
                LensButton(Icons.Outlined.Search,"查找设置",action = openSearch)
            }
            if (compact) {
                // On a short display the full hero would leave all settings
                // underneath the dock. The same account entries are below.
                Spacer(Modifier.height(8.dp))
                if (layout.height >= 540.dp) {
                    Text(metrics,
                        color = pearl.copy(.88f),style = typography.bodyMedium)
                    Spacer(Modifier.height(8.dp))
                }
            } else {
                Spacer(Modifier.height(24.dp))
                Text("我的放映室",style = typography.headlineLarge,color = pearl,fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(6.dp))
                Text(metrics,
                    color = pearl.copy(.88f),style = typography.bodyMedium)
                Spacer(Modifier.height(14.dp))
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    StatusPill(
                        label = if (linkConnected) "电脑已联动" else "电脑联动",
                        icon = Icons.Outlined.Devices,
                        active = linkConnected,
                        dot = if (linkConnected) Color(0xff71eaba) else null
                    ) { model.go(Screen.Link) }
                    StatusPill(
                        label = if (cloudCount > 0) "云盘 $cloudCount 个" else "连接云盘",
                        icon = Icons.Outlined.CloudDone,
                        active = cloudCount > 0
                    ) { model.go(Screen.Cloud) }
                    StatusPill(
                        label = if (biliSigned) "B 站已登录" else "B 站",
                        icon = Icons.Outlined.SmartDisplay,
                        active = biliSigned
                    ) { model.go(Screen.Bili) }
                    if (downloadCount > 0) {
                        StatusPill(
                            label = "离线 $downloadCount 项",
                            icon = Icons.Outlined.DownloadDone,
                            active = true
                        ) { model.go(Screen.Downloads) }
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
            Row(Modifier.fillMaxWidth().clip(largeRadius).glass(largeRadius,Optic.Cinema,Color(0x970d151f))
                .padding(vertical = if (compact) 0.dp else 5.dp),verticalAlignment = Alignment.CenterVertically) {
                Shortcut(if (narrow) "历史" else "观看记录",Icons.Outlined.History,Modifier.weight(1f)) { model.go(Screen.History) }
                Shortcut(if (narrow) "收藏" else "我的收藏",Icons.Outlined.BookmarkBorder,Modifier.weight(1f)) { model.go(Screen.Favorites) }
                Shortcut(if (narrow) "下载" else "离线下载",Icons.Outlined.Download,Modifier.weight(1f)) { model.go(Screen.Downloads) }
                Shortcut(if (narrow) "组件" else "组件库",Icons.Outlined.Widgets,Modifier.weight(1f)) { model.go(Screen.Widgets) }
            }
        }
    }
}

/** The panel can be much narrower than the window on tablets or in a split pane. */
@Composable internal fun SettingSummary(
    caption: String, value: String, stacked: Boolean, modifier: Modifier = Modifier
) {
    FlowRow(
        modifier,
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(3.dp),
        maxItemsInEachRow = if (stacked) 1 else 2
    ) {
        Text(caption, Modifier.align(Alignment.CenterVertically)
            .padding(end = if (stacked || value.isBlank()) 0.dp else 11.dp),
            style = typography.titleMedium.copy(lineBreak = LineBreak.Heading))
        if (value.isNotBlank()) Text(value, Modifier.align(Alignment.CenterVertically),
            style = (if (stacked) typography.bodySmall else typography.labelMedium).copy(lineBreak = LineBreak.Heading),
            color = palette.onSurfaceVariant)
    }
}

@Composable internal fun SettingRow(model: CinemaModel,item: Preference,index: Int) {
    val link = item.page == Screen.Link
    val caption = when(item.page) {
        Screen.Caption -> "字幕与弹幕"
        Screen.Sources -> "片源管理"
        else -> item.page.title
    }
    val value = if (item.topic != null) item.note else when(item.page) {
        Screen.PlayerSettings -> model.store.string("engine","exo").uppercase() + " · " +
            when (model.store.string("decoder","hardware")) { "soft" -> "软解"; "hardware" -> "硬解"; else -> "自动" }
        Screen.Settings -> when(model.appearance) {
            "classicLight" -> "经典浅色"; "classicDark" -> "经典深色"
            "summerLight" -> "晴夏"; "summerNight" -> "夏夜"; else -> "跟随系统"
        }
        Screen.Sources,Screen.About,Screen.Link -> item.note
        Screen.Data -> "备份与诊断"
        Screen.Ai -> "转写与翻译"
        Screen.Cast -> "发送与接收"
        Screen.SystemAdapt -> "权限、超级岛与小部件"
        else -> ""
    }
    val tint = when(index % 4) { 0 -> palette.tertiary; 1 -> palette.secondary; 2 -> LocalPositive.current
        else -> if (LocalGlass.current.light) Color(0xff644baf) else Color(0xffc7b5ff) }
    val large = LocalDensity.current.fontScale > 1.2f || LocalLayout.current.width < 360.dp || link
    Row(Modifier.fillMaxWidth().heightIn(min = 58.dp).focusRing(stationary=true).clip(radius).menuAction { item.open(model) }
        .padding(horizontal = 12.dp,vertical = 9.dp),verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(11.dp)) {
        Box(Modifier.size(36.dp).glass(controlRadius,Optic.Control,tint.copy(.11f)),contentAlignment = Alignment.Center) {
            Icon(item.icon,null,Modifier.size(21.dp),tint = tint)
        }
        SettingSummary(caption, value, large, Modifier.weight(1f))
        if (link && item.note.startsWith("已连接")) Box(Modifier.size(8.dp).background(LocalPositive.current,CircleShape))
        Icon(Icons.Outlined.ChevronRight,null,Modifier.size(19.dp),tint = palette.onSurfaceVariant)
    }
}

@Composable internal fun PhoneMine(model: CinemaModel,preferences: List<Preference>) {
    val groups = remember { SettingsDirectory.groups.filterNot { it.second == SettingsDirectory.shortcuts } }
    val list = rememberLazyListState()
    val reduce = LocalLayout.current.reduce
    val scrolled by remember { derivedStateOf { list.firstVisibleItemIndex > 0 || list.firstVisibleItemScrollOffset > 70 } }
    var search by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(list) {
        snapshotFlow { model.reselect }.drop(1).collect {
            if (model.screen == Screen.Mine) {
                if (reduce) list.scrollToItem(0) else list.animateScrollToItem(0)
            }
        }
    }
    Box(Modifier.fillMaxSize()) {
        FeedList(Modifier.fillMaxSize(),list,enabled=model.screen == Screen.Mine && !search,
            bottom=phoneDockClearance,contentPadding=PaddingValues(bottom=phoneDockClearance)) {
            item { ScreeningRoom(model) { search = true } }
            groups.forEachIndexed { group, (name, pages) ->
                item(name) {
                    if (group > 0) Spacer(Modifier.height(14.dp))
                    HomeSection(name)
                    Panel(Modifier.padding(horizontal = 16.dp,vertical = 6.dp)) {
                        pages.forEachIndexed { i, page ->
                            preferences.firstOrNull { it.page == page }?.let {
                                if (i > 0) HorizontalDivider(Modifier.padding(start = 59.dp,end = 12.dp),
                                    color = palette.outlineVariant.copy(.48f),thickness = .6.dp)
                                SettingRow(model,it,i+group)
                            }
                        }
                    }
                }
            }
        }
        val header by animateFloatAsState(if (scrolled) 1f else 0f,
            tween(if (reduce) 0 else 150,easing=glide),label="我的标题栏")
        val sky = LocalDaylight.current
        val surface = sky.unifiedHeaderSurface
        val divider = palette.outlineVariant
        val solid = header >= .45f
        FollowHeader(model,Screen.Mine,solid)
        if (header > 0f) {
            Box(Modifier.fillMaxWidth().drawBehind {
                if (solid) {
                    drawRect(surface)
                    val depth = 10.dp.toPx()
                    drawRect(Brush.verticalGradient(listOf(surface.copy(alpha = .78f), surface.copy(alpha = 0f))),
                        topLeft = Offset(0f, size.height), size = Size(size.width, depth))
                    drawRect(divider.copy(alpha = .48f),
                        topLeft = Offset(0f, size.height - .5.dp.toPx()), size = Size(size.width, .5.dp.toPx()))
                } else {
                    drawRect(Brush.verticalGradient(listOf(ink.copy(alpha = .55f * header), Color.Transparent)))
                }
            }) {
                Row(Modifier.fillMaxWidth().graphicsLayer { alpha = if (solid) 1f else header }
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
                    .padding(start = 18.dp,end = 8.dp).heightIn(min = 56.dp),verticalAlignment = Alignment.CenterVertically) {
                    Text("我的放映室",Modifier.weight(1f),style = typography.titleLarge,
                        color = if (solid) palette.onSurface else pearl)
                    LensButton(Icons.Outlined.Search,"查找设置",onCanvas = solid) { search = true }
                }
            }
        }
    }
    if (search) CinemaSheet("查找设置",{ search = false; query = "" }) {
        Field("输入功能或设置名称",query,limit = 64) { query = it }
        val filtered = preferences.mapNotNull { SettingsDirectory.result(it,query) }
        FeedList(Modifier.fillMaxWidth().weight(1f,false),tvBack=false) {
            items(filtered,key = { it.page.name }) { p ->
                Entry(p.page.title,p.note,p.icon) { search = false; query = ""; p.open(model) }
            }
            if (filtered.isEmpty()) item { Hint("没有符合条件的设置") }
        }
    }
}
