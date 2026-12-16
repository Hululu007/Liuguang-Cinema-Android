package cn.liuguang.cinema.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import cn.liuguang.cinema.data.Playback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import cn.liuguang.cinema.player.BufferPlan
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.*
import cn.liuguang.cinema.player.PlaybackOptions
import cn.liuguang.cinema.player.PlaybackService

private class PlayerChoice(val title: String, val key: String, val labels: List<String>, val values: List<String>,
                           val initial: String, val description: String) {
    constructor(title: String, key: String, enabled: Boolean, description: String) :
        this(title,key,listOf("关闭","开启"),listOf("false","true"),enabled.toString(),description)
}

private val playbackRows = listOf(
    PlayerChoice("播放核心","engine",listOf("EXO","IJK"),listOf("exo","ijk"),"exo",
        "EXO 使用 Media3 进行自适应播放。IJK 提供 FFmpeg 软解和 MediaCodec 解码。离线分片、DASH 和带账号信息的 HLS 由 EXO 处理。"),
    PlayerChoice("解码方式","decoder",listOf("硬解","软解","自动"),listOf("hardware","soft","auto"),"hardware",
        "硬解优先使用设备解码器。软解优先使用系统软件解码器或 IJK 的 FFmpeg。实际组件可在媒体信息中查看。"),
    PlayerChoice("渲染方式","render",listOf("Surface","Texture"),listOf("surface","texture"),"surface",
        "Surface 优先保证色彩和功耗。Texture 适合部分存在画面叠层问题的设备。HDR 优先或隧道模式会使用 Surface。"),
    PlayerChoice("缩放比例","aspect",listOf("原始","裁切填充","拉伸","按宽度"),listOf("0","1","2","3"),"0",
        "原始保留画面比例。裁切填充会剪掉屏幕外侧的部分画面。"),
    PlayerChoice("字幕样式","subtitlePlain",listOf("预设","统一样式"),listOf("false","true"),"false",
        "预设保留媒体内嵌样式。统一样式会忽略内嵌的字体与字号。外部字幕字号可在字幕与弹幕页面设置。"),
    PlayerChoice("弹幕加载","danmaku",true,"支持在播放时手动加载弹幕文件。哔哩哔哩播放时可自动读取该集弹幕。"),
    PlayerChoice("同时播放","mix",false,"允许与其他应用同时播放声音。开启后播放器不会主动请求音频焦点。"),
    PlayerChoice("后台播放","backgroundMode",listOf("关闭","画中画","保留声音"),listOf("pause","pip","audio"),"pip",
        "画中画需系统授权。选择保留声音后离开页面继续播放，可在系统通知中暂停。音乐支持后台播放。"),
    PlayerChoice("线路播放","routes",listOf("全自动","仅重连","手动"),listOf("auto","retry","manual"),"auto",
        "全自动优先重连，格式错误时尝试另一个内核。仍失败时只换同名分集的线路，不会跳到其他集。手动模式保留解码组件的基础传输重试。"),
    PlayerChoice("隧道模式","tunnel",false,"适用于支持隧道解码的 EXO 硬解设备。启用后使用 Surface，部分设备可能无法提供实时字幕音轨。"),
    PlayerChoice("AAC 优先","aac",false,"多条音轨可选时优先 AAC，仍可在播放器中手动选择其他轨道。"),
    PlayerChoice("缓冲时间","buffer",listOf("1 倍","2 倍","3 倍","4 倍"),listOf("1","2","3","4"),"2",
        "调节目标缓冲时长。直播保持较低延迟，点播允许缓冲更多。低内存设备按可用内存限制上限。"),
    PlayerChoice("User-Agent","ua",emptyList(),emptyList(),"","仅用于媒体传输。来源指定的请求头优先，留空则恢复默认值。"),
    PlayerChoice("色彩还原","color",listOf("跟随片源","HDR 优先"),listOf("auto","hdr"),"auto",
        "保留视频色彩空间和传递特性。HDR 优先使用 Surface，实际输出取决于片源、解码器和显示屏。"),
    PlayerChoice("自适应码率","adaptive",true,"EXO 根据下载速度和缓冲余量自动调整多档 HLS、DASH 的码率。关闭后优先最高支持档。单档媒体无法生成新码率。"),
    PlayerChoice("弱网优化","weak",false,"增加重新起播前的缓冲，降低自适应带宽预算，延长临时故障的重试时间。低速网络会自动保守缓冲。"),
    PlayerChoice("翻面暂停","faceDown",false,"播放视频时将手机屏幕朝下平放约一秒即可暂停。翻回时保持暂停。只在前台生效，画中画、锁定和音频模式下不启用。"),
    PlayerChoice("预存与回拖","preload",true,"使用有大小限制的播放缓存。在非计费网络上，点播接近片尾、缓冲充足时可预取下一集开头。直播、临时授权链接和带账号的请求不预取。")
)

private val quickRows = playbackRows.filter { it.key in setOf("engine","decoder","render") }

@Composable internal fun PlaybackSwitches(model: CinemaModel, state: Overlay, item: Playback) {
    val service = state.engine
    val options = service.pendingVideo ?: service.options
    val layout = LocalLayout.current
    val scale = LocalDensity.current.fontScale
    val constrained = options.surface && options.rendering == "texture"
    BoxWithConstraints(Modifier.fillMaxWidth().testTag("playback-switches")) {
        val stacked = maxWidth < 283.dp * scale
        Column(verticalArrangement = Arrangement.spacedBy(if (stacked) 10.dp else 5.dp)) {
            for (row in quickRows) {
                if (item.audio && row.key != "engine") continue
                val active = when (row.key) {
                    "engine" -> options.engine
                    "decoder" -> options.decoder
                    else -> options.rendering
                }
                if (stacked) Text(row.title,style=typography.titleMedium)
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    if (!stacked) Text(row.title,Modifier.width(84.dp * scale),style=typography.titleMedium)
                    Row(Modifier.weight(1f).clip(controlRadius).background(palette.surfaceVariant.copy(.45f)).padding(3.dp),
                        horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                        row.values.forEachIndexed { i, value ->
                            val selected = active == value
                            var highlighted by remember(value) { mutableStateOf(false) }
                            // A TV has two independent states. The remote moves the focus,
                            // while an option stays checked until the user confirms.
                            val focused = layout.tv && highlighted
                            val accent = if (layout.tv) focused else selected
                            val fill = when {
                                accent -> palette.primary
                                selected -> palette.secondaryContainer
                                else -> Color.Transparent
                            }
                            val color = when {
                                accent -> palette.onPrimary
                                selected -> palette.onSecondaryContainer
                                else -> palette.onSurface
                            }
                            Box(Modifier.weight(1f).heightIn(min=if(layout.tv) 46.dp else 48.dp)
                                .testTag("play-${row.key}-$value")
                                .onFocusChanged { highlighted=it.isFocused }.focusRing(controlRadius)
                                .clip(controlRadius).background(fill).semantics { this.selected=selected }
                                .clickable(role=Role.RadioButton) {
                                    if (service.current === item && state.drawer == Drawer.More) {
                                        if (row.key=="engine") {
                                            if (!selected) service.changeEngine(value)
                                            state.dismissDrawer()
                                        } else service.changeVideoOption(item,row.key,value)
                                        model.playback = service.current
                                    }
                                }, contentAlignment=Alignment.Center) {
                                Text(row.labels[i],style=typography.labelLarge,color=color,
                                    fontWeight=if(selected || focused) FontWeight.Bold else FontWeight.Medium,maxLines=1)
                                if (layout.tv && selected) Box(Modifier.align(Alignment.BottomCenter)
                                    .padding(bottom=4.dp).size(14.dp,2.dp).background(color,glassPill))
                            }
                        }
                    }
                }
            }
            if (service.pendingVideo != null)
                Text("已保留暂停画面，继续播放时切换",color=palette.secondary,style=typography.bodyMedium)
            if (!item.audio && constrained)
                Text(if(options.color=="hdr") "HDR 优先已开启，当前使用 Surface" else "隧道模式已开启，当前使用 Surface",
                    color=palette.secondary,style=typography.bodyMedium)
        }
    }
}

@Composable fun PlayerSettings(model: CinemaModel) {
    val store = model.store
    val revision by store.revision.collectAsState()
    val layout = LocalLayout.current
    val values = remember(revision) { playbackRows.associateWith { store.string(it.key,it.initial) } }
    val options = remember(revision) { PlaybackOptions.read(store) }
    var edit by remember { mutableStateOf<PlayerChoice?>(null) }
    val tint = Brush.linearGradient(listOf(LocalPositive.current.copy(.21f), palette.secondary.copy(.11f), LocalPositive.current.copy(.34f)))
    fun close() {
        val service = PlaybackService.instance.value
        if (service?.current != null && (service.pendingVideo ?: service.options) != PlaybackOptions.read(store)) {
            service.applyOptions()
            model.playback = service.current
        }
        model.back()
    }
    BackHandler { close() }
    if (!layout.rail) {
        PhonePlayerSettings(model,options,values,{ close() }) { edit = it }
    } else Column(Modifier.fillMaxSize().background(tint)) {
        Head("播放设置", { close() }) {
            Tool(Icons.Outlined.ClosedCaption,"字幕与弹幕") { model.go(Screen.Caption) }
        }
        LazyVerticalGrid(GridCells.Adaptive(350.dp), contentPadding = PaddingValues(layout.edge, 8.dp, layout.edge, 28.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp), horizontalArrangement = Arrangement.spacedBy(layout.gap)) {
            items(playbackRows, key = { it.key }) { row ->
                val raw = values[row].orEmpty()
                val value = row.labels.getOrNull(row.values.indexOf(raw)) ?: raw.ifBlank { "系统默认" }
                val display = if (row.key == "render" && options.surface && raw != "surface") "Surface · 自动" else value
                Row(Modifier.fillMaxWidth().heightIn(min = if (layout.tv) 60.dp else 54.dp).focusRing(controlRadius)
                    .clip(controlRadius).glass(controlRadius,Optic.Control,LocalGlass.current.glass.copy(.54f))
                    .clickable(role = Role.Button) { edit = row }.padding(horizontal = 16.dp, vertical = 13.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(row.title, Modifier.weight(1f),style = typography.titleMedium)
                    Text(display, Modifier.widthIn(max = 156.dp), style = typography.bodyLarge, color = palette.secondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            item(span = { GridItemSpan(maxLineSpan) }) {
                Hint("设置保存在本机。退出此页后，正在播放的媒体会按新设置恢复进度。")
            }
        }
    }
    edit?.let { row ->
        Form(row.title, { edit = null }) {
            Text(row.description, color = palette.onSurfaceVariant)
            if (row.key == "ua") {
                var value by remember { mutableStateOf(values[row].orEmpty()) }
                Field("User-Agent",value,limit = 300) { value = it }
                val valid = value.all { it.code in 32..126 }
                if (!valid) Text("请使用可打印的英文字符。",color = palette.error)
                Buttons {
                    Action("保存",Icons.Outlined.Check,true,valid) { store.put(row.key,value.trim()); edit = null }
                    Action("恢复默认") { store.put(row.key,null); edit = null }
                }
            } else row.labels.forEachIndexed { index, caption ->
                val selected = values[row] == row.values[index]
                Row(Modifier.fillMaxWidth().focusRing().clip(radius).semantics { this.selected = selected }
                    .clickable(role = Role.RadioButton) { store.put(row.key,row.values[index]); edit = null }
                    .padding(12.dp).heightIn(min = 32.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(caption,Modifier.weight(1f),style = typography.titleMedium)
                    RadioButton(selected,null)
                }
            }
        }
    }
}

private data class PlaybackGroup(val title: String,val icon: ImageVector,val keys: List<String>)
private val playerGroups = listOf(
    PlaybackGroup("画面与解码",Icons.Outlined.Tune,listOf("engine","decoder","render","aspect","color")),
    PlaybackGroup("字幕与声音",Icons.Outlined.ClosedCaption,listOf("subtitlePlain","danmaku","mix","backgroundMode","aac","tunnel")),
    PlaybackGroup("线路与缓冲",Icons.Outlined.NetworkCheck,listOf("routes","adaptive","buffer","weak","preload","ua")),
    PlaybackGroup("手势与感应",Icons.Outlined.ScreenRotation,listOf("faceDown"))
)

@Composable private fun PhonePlayerSettings(model: CinemaModel, options: PlaybackOptions,
                                           values: Map<PlayerChoice,String>, back: () -> Unit, edit: (PlayerChoice) -> Unit) {
    val layout = LocalLayout.current
    val list = rememberLazyListState()
    val themed = model.appearance.startsWith("summer")
    val context = LocalContext.current
    val plan = remember(options.multiplier,options.weakNetwork) { BufferPlan.choose(context,options,false) }
    val accent = if (themed) Color(0xffa1e7ff) else Color(0xff99f7d9)
    val base = if (themed) Color(0xff0d1f37) else Color(0xff09262c)
    val glow = if (themed) Color(0xff225ba0) else Color(0xff047266)
    val narrow = layout.width < 335.dp || LocalDensity.current.fontScale > 1.32f
    val raised by remember { derivedStateOf { list.firstVisibleItemIndex > 0 || list.firstVisibleItemScrollOffset > 35 } }
    Box(Modifier.fillMaxSize().background(base)) {
        Backdrop("projector",Modifier.fillMaxWidth().height(300.dp),Alignment.CenterEnd)
        Box(Modifier.fillMaxWidth().height(300.dp).background(Brush.verticalGradient(
            0f to ink.copy(.55f),.5f to base.copy(.72f),.96f to base,1f to base)))
        Box(Modifier.matchParentSize().drawBehind {
            drawRect(Brush.radialGradient(listOf(glow.copy(.93f),Color.Transparent),Offset(size.width*.07f,size.height*.9f),size.width*1.48f))
            drawRect(Brush.radialGradient(listOf(Color(0x442d8ab7),Color.Transparent),Offset(size.width*.97f,size.height*.16f),size.width))
        })
        LazyColumn(Modifier.fillMaxSize(),list,contentPadding = PaddingValues(
            start = 16.dp,end = 16.dp,top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()+68.dp,bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(19.dp)) {
            item {
                Text("播放设置",style = typography.headlineLarge,color = pearl,fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(7.dp))
                val intro = if (options.engine == "exo")
                    "EXO  ·  点播缓冲目标 ${plan.min/1000}–${plan.max/1000} 秒" else "IJK  ·  " +
                    if (options.decoder == "soft") "FFmpeg 软解" else "优先使用 MediaCodec"
                Text(intro,color = pearl,style = typography.bodyMedium)
            }
            playerGroups.forEach { section ->
                item(section.title) {
                    Row(verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        Icon(section.icon,null,Modifier.size(18.dp),tint = accent)
                        Text(section.title,style = typography.titleSmall,color = accent)
                    }
                    Spacer(Modifier.height(9.dp))
                    Column(Modifier.fillMaxWidth().clip(largeRadius).glass(largeRadius,Optic.Cinema,Color(0x9e06151f))
                        .padding(horizontal = 5.dp,vertical = 3.dp)) {
                        section.keys.forEachIndexed { i,k ->
                            val row = playbackRows.first { it.key == k }
                            val raw = values.getValue(row)
                            val display = when {
                                k == "render" && options.surface && raw != "surface" -> "Surface · 自动"
                                k == "tunnel" && options.tunnel && (options.engine != "exo" || options.decoder == "soft") -> "等待 EXO 硬解"
                                k == "ua" -> if (raw.isBlank()) "系统默认" else "已自定义"
                                k == "adaptive" && options.engine == "ijk" -> if (options.adaptive) "EXO 开启" else "关闭"
                                else -> row.labels.getOrNull(row.values.indexOf(raw)) ?: "默认"
                            }
                            if (i > 0) HorizontalDivider(Modifier.padding(horizontal = 12.dp),
                                color = Color.White.copy(.12f),thickness = .6.dp)
                            Row(Modifier.fillMaxWidth().heightIn(min = 54.dp).focusRing(radius,Optic.Cinema).clip(radius)
                                .clickable(role = Role.Button) { edit(row) }.padding(horizontal = 12.dp,vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                                Text(row.title,Modifier.weight(1f),style = typography.titleMedium,color = pearl)
                                Text(display,Modifier.widthIn(max = if(narrow) layout.width*.36f else 164.dp), style = typography.bodyLarge,
                                    color = if (raw == "true" || k == "engine") accent else pearl.copy(.88f),
                                    maxLines = 2,overflow = TextOverflow.Ellipsis)
                                Icon(Icons.Outlined.ChevronRight,null,Modifier.size(17.dp),tint = pearl.copy(.62f))
                            }
                        }
                    }
                }
            }
            item { Text("更改会在离开本页时应用。正在播放的影片会从原进度继续。",color = pearl.copy(.85f),style = typography.bodySmall) }
        }
        LensBar(if (raised) "播放设置" else "",back,raised) {
            LensButton(Icons.Outlined.ClosedCaption,"字幕与弹幕") { model.go(Screen.Caption) }
        }
    }
}
