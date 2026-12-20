package cn.liuguang.cinema.ui

import android.view.KeyEvent as NativeKey
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Popup
import cn.liuguang.cinema.CinemaModel
import cn.liuguang.cinema.Screen
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.catalog.requiresDirectory

internal fun CinemaModel.refreshFromRemote(repo: Repository) {
    when {
        busy -> alert("仓库正在更新")
        !repo.origin.web() -> alert("本地仓库请重新选择文件导入")
        catalog.entries.value.none { it === repo } -> alert("仓库已更新，请重新选择")
        else -> refreshSource(repo)
    }
}

@Composable internal fun TvSourceButton(model: CinemaModel, site: Site, text: Boolean) {
    val entries by model.catalog.entries.collectAsState()
    val repo = remember(entries,site) { entries.firstOrNull { r -> r.sites.any { it.hash == site.hash } } }
    var over by remember { mutableStateOf(false) }
    val day = LocalDaylight.current
    val lit = over && !model.picker
    val choose = { model.picker=true }
    val refresh = { if (repo != null && model.selected === site && model.screen==Screen.Home) model.refreshFromRemote(repo) }
    val width = if(text) Modifier.widthIn(max=LocalLayout.current.width*.18f) else Modifier
    val grow by animateFloatAsState(
        if (lit) 1.05f else 1f,
        if (LocalLayout.current.reduce) snap() else spring(dampingRatio = 0.78f, stiffness = 460f),
        label = "片源按钮焦点"
    )
    Box {
        Row(width.heightIn(min=48.dp).widthIn(min=48.dp).zIndex(if (lit) 2f else 0f).testTag("tv-source").onFocusChanged { over=it.isFocused }
            .tvConfirm(true,site,choose,refresh)
            .tvRelease(site,enabled=!model.picker,accepts={ it==NativeKey.KEYCODE_DPAD_DOWN },action=choose)
            .graphicsLayer { scaleX = grow; scaleY = grow }
            .then(if (lit) Modifier.border(3.dp, day.lightTrack.copy(.78f), glassPill) else Modifier)
            .clip(glassPill).background(if(lit) pearl else ink.copy(.28f))
            .border(1.dp, if (lit) pearl else pearl.copy(.18f), glassPill)
            .combinedClickable(role=Role.Button,onClickLabel="切换仓库或站点",onLongClickLabel="刷新当前仓库",
                onLongClick=refresh,onClick=choose).padding(horizontal=12.dp),
            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(5.dp,Alignment.CenterHorizontally)) {
            val color=if(lit) ink else pearl
            if (text) Text(site.name,Modifier.weight(1f,false),style=typography.titleMedium,color=color,maxLines=1,overflow=TextOverflow.Ellipsis)
            if(model.busy) CircularProgressIndicator(Modifier.size(21.dp),color=if(lit) ink else day.lightTrack,strokeWidth=2.dp)
            else Icon(if(text) Icons.Outlined.ExpandMore else Icons.Outlined.Layers,"切换仓库或站点",Modifier.size(22.dp),tint=color)
        }
        if (lit && repo!=null) Popup(alignment=Alignment.TopEnd,offset=IntOffset(0,with(LocalDensity.current){54.dp.roundToPx()})) {
            Column(Modifier.widthIn(max=324.dp).clip(controlRadius).background(ink.copy(.94f)).padding(13.dp),
                verticalArrangement=Arrangement.spacedBy(4.dp)) {
                Text(repo.name,color=pearl,style=typography.titleMedium,maxLines=1,overflow=TextOverflow.Ellipsis)
                Text(when {
                    model.busy -> "正在更新仓库…"
                    repo.origin.web() -> "↓ 切换站点    长按确定刷新仓库"
                    else -> "↓ 切换站点    本地仓库"
                },color=day.lightTrack,style=typography.bodyMedium)
            }
        }
    }
}

/** Moving through the left column only previews the right column. Never start
 * fetching a site until a row in the right column is explicitly confirmed. */
@Composable internal fun LargeSourcePicker(model: CinemaModel) {
    val items by model.catalog.entries.collectAsState()
    val tv = LocalLayout.current.tv
    val active = model.selected?.hash
    val start = remember(items,active) { items.indexOfFirst { r -> r.sites.any { it.hash==active } }.coerceAtLeast(0) }
    var id by remember { mutableStateOf(items.getOrNull(start)?.id) }
    val repo = items.firstOrNull { it.id==id } ?: items.getOrNull(start)
    var filter by remember(repo?.id) { mutableStateOf("") }
    var editing by remember(repo?.id) { mutableStateOf(!tv) }
    val repos = rememberLazyListState(start)
    val group = remember { FocusRequester() }
    val row = remember { FocusRequester() }
    val field = remember { FocusRequester() }
    val headings = remember { FocusRequester() }
    val sites = remember(repo,filter) { repo?.sites.orEmpty().filter { it.name.contains(filter,true) } }
    val initial = remember(sites,active) { sites.indexOfFirst { it.hash==active }.coerceAtLeast(0) }
    // Returning from the repository column must target a mounted row. The
    // originally selected site may have left the lazy viewport many rows ago.
    var preview by remember(repo?.id,filter,sites,active) { mutableIntStateOf(initial) }
    val target = if (sites.isNotEmpty()) row else headings
    fun refresh(r: Repository) {
        if (!model.busy && r.origin.web()) model.picker=false
        model.refreshFromRemote(r)
    }
    CinemaSheet("切换片源",{ model.picker=false }) {
        val siteState = key(repo?.id,filter) { rememberLazyListState(initial) }
        LaunchedEffect(Unit) {
            if (tv) {
                withFrameNanos {}
                if (model.picker && !runCatching { target.requestFocus() }.getOrDefault(false))
                    runCatching { if (repo == null) headings.requestFocus() else group.requestFocus() }
            }
        }
        LaunchedEffect(editing) { if (editing && tv) field.requestFocus() }
        Row(Modifier.fillMaxWidth().heightIn(max=520.dp).weight(1f,false)
            .testTag("large-source").tvRelease(repo?.id,enabled=tv && repo!=null && model.picker) {
                model.picker=false
                model.go(Screen.Sources)
            },horizontalArrangement=Arrangement.spacedBy(14.dp)) {
            Column(Modifier.weight(.38f)) {
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    Text("仓库",Modifier.weight(1f),fontWeight=FontWeight.SemiBold,style=typography.titleMedium)
                    if (tv && repo != null && repo.origin.web()) Tool(Icons.Outlined.Refresh,"刷新当前仓库") { refresh(repo) }
                    if (tv) Tool(Icons.Outlined.QrCode2,"扫码推送") { model.picker=false; model.promptTvPush = true }
                    Tool(Icons.Outlined.Tune,"管理仓库") { model.picker=false; model.go(Screen.Sources) }
                }
                FeedList(Modifier.fillMaxWidth().weight(1f),state=repos,tvBack=false,
                    contentPadding = PaddingValues(6.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    items(items,key={ it.id }) { r ->
                        fun enter() {
                            if(repo?.id!=r.id) id=r.id
                            else if (tv && !runCatching { target.requestFocus() }.getOrDefault(false))
                                headings.requestFocus()
                        }
                        val selected = repo?.id==r.id
                        Column(Modifier.fillMaxWidth().heightIn(min=58.dp)
                            .then(if (selected) Modifier.focusRequester(group) else Modifier)
                            .focusProperties { right=target }
                            .onFocusChanged { if(tv && it.isFocused) id=r.id }
                            .tvConfirm(tv,r,::enter) { refresh(r) }
                            .focusRing(controlRadius).clip(controlRadius)
                            .background(if(selected) palette.primaryContainer else palette.surfaceVariant.copy(.38f))
                            .combinedClickable(role=Role.Button,onLongClickLabel="刷新仓库",onLongClick={ refresh(r) },onClick=::enter)
                            .padding(11.dp),verticalArrangement=Arrangement.spacedBy(3.dp)) {
                            Text(r.name,style=typography.titleMedium,maxLines=2,overflow=TextOverflow.Ellipsis)
                            Text("${r.sites.size} 个站点",style=typography.labelMedium,color=palette.onSurfaceVariant)
                        }
                    }
                }
                if(tv) Text("菜单键管理仓库",Modifier.padding(top=10.dp),style=typography.labelMedium,color=palette.onSurfaceVariant)
            }
            Column(Modifier.weight(.62f)) {
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    if(editing) OutlinedTextField(filter,{ filter=it.take(80) },Modifier.weight(1f).focusRequester(field),
                        singleLine=true,label={ Text("按站名筛选") })
                    else Text("站点",Modifier.weight(1f),style=typography.titleMedium,fontWeight=FontWeight.SemiBold)
                    if(tv) IconButton({ editing=!editing; filter="" },Modifier.focusRequester(headings).focusRing()) {
                        Icon(if(editing) Icons.Outlined.Close else Icons.Outlined.Search,if(editing) "取消筛选" else "按站名筛选")
                    }
                }
                FeedList(Modifier.fillMaxWidth().weight(1f),state=siteState,tvBack=false,
                    contentPadding = PaddingValues(6.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                    itemsIndexed(sites) { i, site ->
                        val used=site.hash==active
                        Box(Modifier.then(if (i==preview) Modifier.focusRequester(row) else Modifier)
                            .onFocusChanged { if (tv && it.hasFocus) preview = i }
                            .focusProperties { left=group }) {
                            Entry(site.name,when {
                                used -> "使用中"
                                !model.catalog.authorized(site) -> if (site.requiresDirectory) "确认启用" else "没有可读目录"
                                site.offersSearch -> "可搜索"
                                else -> "仅浏览"
                            },if(used) Icons.Outlined.CheckCircle else Icons.Outlined.Movie) {
                                if (model.catalog.find(site.hash) === site) model.chooseSite(site,explicit=true)
                            }
                        }
                    }
                    if(sites.isEmpty()) item { Hint(if (filter.isBlank()) "当前仓库没有点播站点" else "没有符合条件的站点") }
                }
            }
        }
    }
}
