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
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import cn.liuguang.cinema.*
import kotlinx.coroutines.flow.drop

@Composable private fun Shortcut(label: String, icon: ImageVector, modifier: Modifier, action: () -> Unit) {
    Column(modifier.focusRing(radius,Optic.Cinema).clip(radius).clickable(role = Role.Button,onClick = action)
        .padding(vertical = 10.dp),horizontalAlignment = Alignment.CenterHorizontally,verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(icon,null,Modifier.size(23.dp),tint = pearl)
        Text(label,style = typography.labelMedium,color = pearl,maxLines = 1,overflow = TextOverflow.Ellipsis)
    }
}

@Composable internal fun ScreeningRoom(model: CinemaModel, insetCard: Boolean = false, openSearch: () -> Unit) {
    val revision by model.store.revision.collectAsState()
    val counts = remember(revision) { model.store.array("history").length() to model.store.array("favorites").length() }
    val narrow = LocalDensity.current.fontScale > 1.21f || LocalLayout.current.width < 332.dp
    val privacy = remember(revision) { model.store.flag("private") }
    Box(Modifier.fillMaxWidth().background(ink)) {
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
            Spacer(Modifier.height(30.dp))
            Text("我的放映室",style = typography.headlineLarge,color = pearl,fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(6.dp))
            Text(if(privacy) "无痕观看中" else "看过 ${counts.first} 部   ·   收藏 ${counts.second} 部",
                color = pearl.copy(.88f),style = typography.bodyMedium)
            Spacer(Modifier.height(24.dp))
            Row(Modifier.fillMaxWidth().clip(largeRadius).glass(largeRadius,Optic.Cinema,Color(0x970d151f))
                .padding(vertical = 5.dp),verticalAlignment = Alignment.CenterVertically) {
                Shortcut(if (narrow) "历史" else "观看记录",Icons.Outlined.History,Modifier.weight(1f)) { model.libraryTab = 0; model.go(Screen.Library) }
                Shortcut(if (narrow) "收藏" else "我的收藏",Icons.Outlined.BookmarkBorder,Modifier.weight(1f)) { model.libraryTab = 1; model.go(Screen.Library) }
                Shortcut(if (narrow) "下载" else "离线下载",Icons.Outlined.Download,Modifier.weight(1f)) { model.go(Screen.Downloads) }
                Shortcut(if (narrow) "组件" else "组件库",Icons.Outlined.Widgets,Modifier.weight(1f)) { model.go(Screen.Widgets) }
            }
        }
        if (!insetCard) StageEdge(Modifier.align(Alignment.BottomCenter))
    }
}

@Composable internal fun SettingRow(model: CinemaModel,item: Preference,index: Int) {
    val link = item.page == Screen.Link
    val caption = when(item.page) {
        Screen.Caption -> "字幕与弹幕"
        Screen.Sources -> "片源管理"
        else -> item.page.title
    }
    val value = when(item.page) {
        Screen.PlayerSettings -> model.store.string("engine","exo").uppercase() + " · " +
            when (model.store.string("decoder","hardware")) { "soft" -> "软解"; "hardware" -> "硬解"; else -> "自动" }
        Screen.Settings -> when(model.appearance) {
            "classicLight" -> "经典浅色"; "classicDark" -> "经典深色"
            "summerLight" -> "晴夏"; "summerNight" -> "夏夜"; else -> "跟随系统"
        }
        Screen.Sources,Screen.About -> item.note
        Screen.Data -> "备份与诊断"
        Screen.Ai -> "转写与翻译"
        Screen.Cast -> "发送与接收"
        else -> ""
    }
    val tint = when(index % 4) { 0 -> palette.tertiary; 1 -> palette.secondary; 2 -> LocalPositive.current
        else -> if (LocalGlass.current.light) Color(0xff644baf) else Color(0xffc7b5ff) }
    val large = LocalDensity.current.fontScale > 1.2f || LocalLayout.current.width < 360.dp || link
    Row(Modifier.fillMaxWidth().heightIn(min = 58.dp).focusRing().clip(radius).clickable(role = Role.Button) { model.go(item.page) }
        .padding(horizontal = 12.dp,vertical = 9.dp),verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(11.dp)) {
        Box(Modifier.size(36.dp).glass(controlRadius,Optic.Control,tint.copy(.11f)),contentAlignment = Alignment.Center) {
            Icon(item.icon,null,Modifier.size(21.dp),tint = tint)
        }
        Column(Modifier.weight(1f),verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(caption,style = typography.titleMedium)
            if (large && (value.isNotBlank() || link)) Text(if (link) item.note else value,style = typography.bodySmall,
                color = palette.onSurfaceVariant,maxLines = 2,overflow = TextOverflow.Ellipsis)
        }
        if (!large && value.isNotBlank()) Text(value,Modifier.widthIn(max = 132.dp),style = typography.labelMedium,
            color = palette.onSurfaceVariant,maxLines = 1,overflow = TextOverflow.Ellipsis)
        if (link && item.note.startsWith("已连接")) Box(Modifier.size(8.dp).background(LocalPositive.current,CircleShape))
        Icon(Icons.Outlined.ChevronRight,null,Modifier.size(19.dp),tint = palette.onSurfaceVariant)
    }
}

@Composable internal fun PhoneMine(model: CinemaModel,preferences: List<Preference>) {
    val groups = remember { listOf(
        "观影设置" to listOf(Screen.PlayerSettings,Screen.Settings,Screen.Caption,Screen.Ai),
        "片源与设备" to listOf(Screen.Sources,Screen.Link,Screen.Cast),
        "我的服务" to listOf(Screen.Server,Screen.Cloud,Screen.Bili,Screen.Data,Screen.About)
    ) }
    val list = rememberLazyListState()
    val reduce = LocalLayout.current.reduce
    val scrolled by remember { derivedStateOf { list.firstVisibleItemIndex > 0 || list.firstVisibleItemScrollOffset > 70 } }
    var search by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(list) {
        snapshotFlow { model.reselect }.drop(1).collect { if (reduce) list.scrollToItem(0) else list.animateScrollToItem(0) }
    }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize(), list,contentPadding = PaddingValues(bottom = phoneDockClearance)) {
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
        FollowHeader(model,Screen.Mine,header > .62f)
        if (header > 0f) Row(Modifier.fillMaxWidth().graphicsLayer { alpha = header }
            .background(palette.background).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
            .padding(start = 18.dp,end = 8.dp).heightIn(min = 56.dp),verticalAlignment = Alignment.CenterVertically) {
            Text("我的放映室",Modifier.weight(1f),style = typography.titleLarge,color = palette.onSurface)
            LensButton(Icons.Outlined.Search,"查找设置",onCanvas=true) { search = true }
        }
    }
    if (search) CinemaSheet("查找设置",{ search = false; query = "" }) {
        Field("输入功能或设置名称",query,limit = 64) { query = it }
        val filtered = preferences.filter { it.page.title.contains(query,true) || it.note.contains(query,true) }
        LazyColumn(Modifier.fillMaxWidth().weight(1f,false)) {
            items(filtered,key = { it.page.name }) { p ->
                Entry(p.page.title,p.note,p.icon) { search = false; query = ""; model.go(p.page) }
            }
            if (filtered.isEmpty()) item { Hint("没有符合条件的设置") }
        }
    }
}
