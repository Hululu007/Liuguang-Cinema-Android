package cn.liuguang.cinema.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.Animatable
import cn.liuguang.cinema.data.Vault
import cn.liuguang.cinema.player.DanmakuStyle
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.ui.graphics.graphicsLayer
import cn.liuguang.cinema.player.PictureRoute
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
import cn.liuguang.cinema.player.BufferPlan
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.*
import cn.liuguang.cinema.player.PlaybackOptions
import cn.liuguang.cinema.player.HlsPlayback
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
    PlayerChoice("显示弹幕","danmaku",true,"开启后按集自动加载与匹配。播放时也可切换来源或导入弹幕文件。"),
    PlayerChoice("同时播放","mix",false,"允许与其他应用同时播放声音。开启后播放器不会主动请求音频焦点。"),
    PlayerChoice("应用内小窗","player.inline",true,"播放视频时返回上一页或打开其他页面，小窗继续播放。可拖动移位，点击放大按钮返回播放页。电视可按菜单键返回。"),
    PlayerChoice("后台播放","backgroundMode",listOf("关闭","画中画","保留声音"),listOf("pause","pip","audio"),"pip",
        "离开应用时生效。系统画中画需要设备支持并允许使用。保留声音时可从通知暂停。音乐支持后台播放。"),
    PlayerChoice("M3U8 净化",HlsPlayback.KEY,true,"EXO 点播自动跳过明确标记或已核实的插播。其他重复片段可在「片头片尾」手动跳过。直播、离线、加密、独立音轨和字幕保留原时间线。"),
    PlayerChoice("线路播放","routes",listOf("全自动","仅重连","手动"),listOf("auto","retry","manual"),"auto",
        "全自动优先重连，格式错误时尝试另一个内核。仍失败时只换同名分集的线路，不会跳到其他集。手动模式保留解码组件的基础传输重试。"),
    PlayerChoice("隧道模式","tunnel",false,"适用于支持隧道解码的 EXO 硬解设备。启用后使用 Surface，部分设备可能无法提供实时字幕音轨。"),
    PlayerChoice("AAC 优先","aac",false,"多条音轨可选时优先 AAC，仍可在播放器中手动选择其他轨道。"),
    PlayerChoice("缓冲时间","buffer",listOf("1 倍","2 倍","3 倍","4 倍"),listOf("1","2","3","4"),"2",
        "EXO 调节目标缓冲时长，IJK 调节卡顿后的重新起播门槛。WebDAV 并行预读时也会调整每块大小。倍数影响预读量，实际速度取决于服务器和网络。内存不足时自动限制用量。"),
    PlayerChoice("User-Agent","ua",emptyList(),emptyList(),"","仅用于媒体传输。来源指定的请求头优先，留空则恢复默认值。"),
    PlayerChoice("HDR 输出","color",listOf("跟随片源","HDR 优先"),listOf("auto","hdr"),"auto",
        "EXO 识别杜比视界、PQ 和 HLG 时使用 Surface。HDR 优先始终使用 Surface，直出能力取决于屏幕和解码器。"),
    PlayerChoice("清晰度增强","clarity",false,"EXO · 仅增强 1080P 及以下的 SDR 视频，高帧率直出。"),
    PlayerChoice("色彩还原","restoreColor",false,"屏幕不支持时，EXO 将兼容的 HDR 画面映射为 SDR。"),
    PlayerChoice("自适应码率","adaptive",true,"EXO 按网速和缓冲调整 HLS、DASH 及可比较的片源画质。手动选档会锁定本集，点「自动」可恢复。单档片源保持原画质。"),
    PlayerChoice("弱网优化","weak",true,"仅在供速持续不足时增加缓冲、暂停预取。自动画质优先保留分辨率，网络恢复后逐步提高清晰度。"),
    PlayerChoice("翻面暂停","faceDown",false,"播放视频时将手机屏幕朝下平放约一秒即可暂停。翻回时保持暂停。只在前台生效，画中画、锁定和音频模式下不启用。"),
    PlayerChoice("预存与回拖","preload",true,"使用有大小限制的播放缓存。在非计费网络上，点播接近片尾、缓冲充足时可预取下一集开头。直播、临时授权链接和带账号的请求不预取。")
)

// On first use a read can involve opening the encrypted file and Android
// KeyStore. Run this only on a worker while the local settings menu is idle.
internal fun cachePlayerChoices(store: Vault) {
    playbackRows.forEach { store.string(it.key) }
    PlaybackOptions.read(store)
    DanmakuStyle.read(store)
}

private val quickRows = playbackRows.filter { it.key in setOf("engine","decoder","render") }

@Composable internal fun PlaybackSwitches(model: CinemaModel, state: Overlay, item: Playback) {
    val service = state.engine
    val options = service.pendingVideo ?: service.options
    val layout = LocalLayout.current
    val scale = LocalDensity.current.fontScale
    val constrained = service.videoSurface && options.rendering == "texture"
    val engineEntry = remember { FocusRequester() }
    LaunchedEffect(layout.tv) {
        if (layout.tv && state.drawer == Drawer.Video) engineEntry.requestFocus()
    }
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
                                .then(if (layout.tv && row.key=="engine" && selected)
                                    Modifier.focusRequester(engineEntry) else Modifier)
                                .onFocusChanged { highlighted=it.isFocused }.focusRing(controlRadius)
                                .clip(controlRadius).background(fill).semantics { this.selected=selected }
                                .clickable(role=Role.RadioButton) {
                                    if (service.current === item && state.drawer == Drawer.Video) {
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
                Text(when {
                    options.color=="hdr" -> "HDR 优先已开启，当前使用 Surface"
                    options.tunnel -> "隧道模式已开启，当前使用 Surface"
                    else -> "检测到 HDR 片源，当前使用 Surface"
                },
                    color=palette.secondary,style=typography.bodyMedium)
        }
    }
}

private val pictureKeys = setOf("clarity","restoreColor")

@Composable internal fun PictureSwitches(model: CinemaModel, state: Overlay, item: Playback) {
    val service = state.engine
    val options = service.pendingVideo ?: service.options
    Column(Modifier.fillMaxWidth()) {
        playbackRows.filter { it.key in pictureKeys }.forEach { row ->
            val clarity = row.key == "clarity"
            val checked = if (clarity) options.clarity else options.restoreColor
            val caption = when {
                options.engine != "exo" -> "切换到 EXO 后生效"
                !checked -> if (clarity) "增强 SDR 画面的细节" else "不支持 HDR 时转为 SDR"
                clarity && service.pictureRoute == PictureRoute.CLARITY -> "双尺度增强已启用"
                !clarity && service.pictureRoute == PictureRoute.TONE_MAP -> service.conversion
                else -> "当前画面保持直出"
            }
            PictureSwitch(row,checked,caption) { value ->
                if (service.current === item && state.drawer == Drawer.Video) {
                    service.changeVideoOption(item,row.key,value.toString())
                    model.playback = service.current
                }
            }
        }
    }
}

@Composable private fun PictureSwitch(row: PlayerChoice, checked: Boolean, caption: String, change: (Boolean) -> Unit) {
    val layout = LocalLayout.current
    Row(Modifier.fillMaxWidth().testTag("picture-${row.key}").heightIn(min = 58.dp).focusRing(controlRadius)
        .clip(controlRadius).toggleable(value=checked,role=Role.Switch,onValueChange=change)
        .padding(horizontal=12.dp,vertical=10.dp),verticalAlignment=Alignment.CenterVertically,
        horizontalArrangement=Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text(row.title,style=typography.titleMedium)
            Text(caption,color=palette.onSurfaceVariant,style=typography.bodySmall)
        }
        Switch(checked,null,thumbContent=if(checked) ({
            Icon(Icons.Outlined.Check,null,Modifier.size(if (layout.tv) 18.dp else 16.dp))
        }) else null)
    }
}

@Composable fun PlayerSettings(model: CinemaModel) {
    val store = model.store
    val revision by store.revision.collectAsState()
    val layout = LocalLayout.current
    val values = remember(revision) { playbackRows.associateWith { store.string(it.key,it.initial) } }
    val options = remember(revision) { PlaybackOptions.read(store) }
    var edit by remember { mutableStateOf<PlayerChoice?>(null) }
    fun close() {
        val service = PlaybackService.instance.value
        if (service?.current != null && (service.pendingVideo ?: service.options) != PlaybackOptions.read(store)) {
            service.applyOptions()
            model.playback = service.current
        }
        model.back()
    }
    BackHandler(model.screen == Screen.PlayerSettings && edit == null) { close() }
    SettingsPage(model,Screen.PlayerSettings,back=::close,actions={
        Tool(Icons.Outlined.ClosedCaption,"字幕与弹幕") { model.go(Screen.Caption) }
    }) { groups,term ->
        if (term.isEmpty() && "common" in groups && !layout.small && !layout.tv) {
            section("summary") { PlayerSummary(options) }
        }
        SettingsDirectory.topics(Screen.PlayerSettings).forEach { topic ->
            if (topic.id in groups) section("player-" + topic.id) {
                val keys = playbackGroups.getValue(topic.id).filterNot { layout.tv && it == "faceDown" }
                if (!(layout.tv || layout.tablet) || term.isNotEmpty()) Section(topic.title)
                if (keys.isNotEmpty() && topic.id != "control") PlayerRows(model,options,keys,values) { edit = it }
                when (topic.id) {
                    "control" -> {
                        PlaybackBehaviour(model)
                        if (keys.isNotEmpty()) PlayerRows(model,options,keys,values) { edit = it }
                    }
                    "sound" -> Panel { Entry("字幕与弹幕","字号、屏蔽与智能字幕",Icons.Outlined.ClosedCaption) { model.go(Screen.Caption) } }
                    "network" -> Panel { Entry("网盘与网络","网盘加速、DNS 与局域网",Icons.Outlined.NetworkCheck) { model.openSetting(Screen.Settings,"network") } }
                }
            }
        }
        section("notice") { Hint("离开本页时应用更改。正在播放的影片会从原进度继续。") }
    }
    edit?.let { row ->
        Form(row.title, { edit = null }) {
            val submit = LocalSheetSubmit.current
            fun choose(value: String?) {
                if (submit != null) submit { store.put(row.key,value) }
                else { store.put(row.key,value); edit = null }
            }
            Text(row.description, color = palette.onSurfaceVariant)
            if (row.key == "ua") {
                var value by remember { mutableStateOf(values[row].orEmpty()) }
                Field("User-Agent",value,limit = 300) { value = it }
                val valid = value.all { it.code in 32..126 }
                if (!valid) Text("请使用可打印的英文字符。",color = palette.error)
                Buttons {
                    Action("保存",Icons.Outlined.Check,true,valid) { choose(value.trim()) }
                    Action("恢复默认") { choose(null) }
                }
            } else row.labels.forEachIndexed { index, caption ->
                val selected = values[row] == row.values[index]
                Row(Modifier.fillMaxWidth().focusRing().clip(radius).semantics { this.selected = selected }
                    .clickable(role = Role.RadioButton) { choose(row.values[index]) }
                    .padding(12.dp).heightIn(min = 32.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(caption,Modifier.weight(1f),style = typography.titleMedium)
                    RadioButton(selected,null)
                }
            }
        }
    }
}

internal val playbackGroups = linkedMapOf(
    "common" to listOf("engine","decoder","adaptive","weak","player.inline","backgroundMode"),
    "picture" to listOf("aspect","color","restoreColor","clarity","render","tunnel"),
    "sound" to listOf("mix","aac","subtitlePlain","danmaku"),
    "network" to listOf("routes",HlsPlayback.KEY,"buffer","preload","ua"),
    "control" to listOf("faceDown")
)
/** There is just one text node per row. Build a clock and a layer only if
 * the displayed value changes after the row has already been seen. */
@Composable private fun Modifier.choiceChange(value: String, duration: Int): Modifier {
    val last = remember { arrayOf(value) }
    val shift = remember(value,duration) {
        if (duration > 0 && last[0] != value) Animatable(1f) else null
    }
    SideEffect { last[0] = value }
    if (shift == null) return this
    var moving by remember(shift) { mutableStateOf(true) }
    LaunchedEffect(shift) {
        shift.animateTo(0f,tween(duration,easing=glide))
        moving = false
    }
    return if (moving) graphicsLayer { translationY = size.height*.24f*shift.value } else this
}

@Composable private fun PlayerSummary(options: PlaybackOptions) {
    val layout = LocalLayout.current
    val sky = LocalDaylight.current
    val context = LocalContext.current
    val plan = remember(options.multiplier,options.weakNetwork) { BufferPlan.choose(context,options,false) }
    val narrow = layout.width < 335.dp || LocalDensity.current.fontScale > 1.32f
    val duration = if (layout.reduce) 0 else 210
    // The scene is confined to the right of this piece of glass. All controls,
    // text and system bars draw on the current theme, including both light modes.
    val canvas = palette.surface
    Box(Modifier.fillMaxWidth().clip(largeRadius).background(canvas).testTag("player-summary")) {
        Box(Modifier.matchParentSize()) {
            Backdrop(if (sky.summer) sky.landing else if (sky.light) "projector" else "theatre",
                Modifier.align(Alignment.CenterEnd).fillMaxHeight().fillMaxWidth(.68f),Alignment.Center)
            Box(Modifier.matchParentSize().background(Brush.horizontalGradient(
                0f to canvas,.34f to canvas,.63f to canvas.copy(.86f),1f to canvas.copy(.12f)))
                .glass(largeRadius,Optic.Card,Color.Transparent))
        }
        Column(Modifier.fillMaxWidth(if(narrow) .86f else .77f).padding(16.dp),
            verticalArrangement=Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(9.dp)) {
                CinemaMark(Modifier.size(24.dp),palette.secondary)
                Text(options.engine.uppercase(),style=typography.titleLarge)
                Text(when(options.decoder) {
                    "soft" -> "软解优先"
                    "auto" -> "自动解码"
                    else -> "硬解优先"
                },color=palette.onSurface,style=typography.bodyMedium)
            }
            val caption = if (options.engine == "exo")
                (if(options.adaptive) "自动画质" else "优先高画质") +
                " · 缓冲 ${plan.min/1000}–${plan.max/1000} 秒"
            else (if (options.decoder == "soft") "FFmpeg" else "MediaCodec") + " · 缓冲 ${options.multiplier} 倍"
            Text(caption,Modifier.choiceChange(caption,duration),
                color=palette.onSurfaceVariant,style=typography.bodySmall)
        }
    }
}

@Composable private fun PlayerRows(model: CinemaModel, options: PlaybackOptions, keys: List<String>,
                                   values: Map<PlayerChoice,String>, edit: (PlayerChoice) -> Unit) {
    val layout = LocalLayout.current
    val narrow = layout.width < 335.dp || LocalDensity.current.fontScale > 1.32f
    val duration = if (layout.reduce) 0 else 210
    Column(Modifier.fillMaxWidth().clip(largeRadius).glass(largeRadius,Optic.Card)
        .padding(horizontal=4.dp,vertical=3.dp)) {
        keys.forEachIndexed { i,k ->
            val row = playbackRows.first { it.key == k }
            val raw = values.getValue(row)
            if (i > 0) HorizontalDivider(Modifier.padding(horizontal=12.dp),
                color=palette.outlineVariant,thickness=.6.dp)
            if (k in pictureKeys) {
                PictureSwitch(row,raw.toBoolean(),row.description) { model.store.put(k,it) }
            } else {
                val value = when {
                    k == "render" && options.surface && raw != "surface" -> "Surface · 自动"
                    k == "tunnel" && options.tunnel && (options.engine != "exo" || options.decoder == "soft") -> "等待 EXO 硬解"
                    k == "ua" -> if (raw.isBlank()) "系统默认" else "已自定义"
                    k == "adaptive" && options.engine == "ijk" -> if (options.adaptive) "EXO 开启" else "关闭"
                    else -> row.labels.getOrNull(row.values.indexOf(raw)) ?: "默认"
                }
                Row(Modifier.fillMaxWidth().testTag("choice-$k").heightIn(min=if(layout.tv) 62.dp else if(layout.small) 50.dp else 54.dp)
                    .focusRing(radius).clip(radius).clickable(role=Role.Button) { edit(row) }
                    .padding(horizontal=12.dp,vertical=9.dp),verticalAlignment=Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.spacedBy(7.dp)) {
                    Text(row.title,Modifier.weight(1f),style=typography.titleMedium)
                    Text(value,Modifier.widthIn(max=if(narrow) layout.width*.36f else 164.dp)
                        .choiceChange(value,duration),style=typography.bodyLarge,
                        color=if (raw=="true" || k=="engine") palette.secondary else palette.onSurfaceVariant,
                        maxLines=2,overflow=TextOverflow.Ellipsis)
                    Icon(Icons.Outlined.ChevronRight,null,Modifier.size(17.dp),tint=palette.onSurfaceVariant)
                }
            }
        }
    }
}
