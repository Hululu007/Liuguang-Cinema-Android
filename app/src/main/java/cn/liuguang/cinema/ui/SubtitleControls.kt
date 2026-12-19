package cn.liuguang.cinema.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.media3.common.C
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.*
import kotlinx.coroutines.*
import kotlin.math.roundToInt
import kotlin.math.roundToLong

@Composable internal fun SubtitleStyleControls(model:CinemaModel,state:Overlay?=null) {
    val store=model.store
    val revision by store.revision.collectAsState()
    val base=remember(revision) { SubtitleLook.read(store) }
    var draft by remember(base) { mutableStateOf<SubtitleLook?>(null) }
    val look=draft ?: base
    fun preview(value:SubtitleLook?) {
        draft=value
        if (state!=null) state.draftStyle=value
    }
    DisposableEffect(state,base) { onDispose { state?.draftStyle=null } }
    Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(9.dp)) {
        Box(Modifier.fillMaxWidth().background(Color(0xff35445a),controlRadius).padding(10.dp)
            .heightIn(min=68.dp),contentAlignment=Alignment.Center) {
            StyledCaption("窗外，城市刚刚醒来。",look,look.size)
        }
        SettingRail("字幕字号",base.size,TextSizes.subtitles,1f,"subtitle-size",
            display={ railNumber(it)+" sp" },onDraft={ v -> preview(v?.let { base.copy(size=it) }) }) { store.put("subSize",it) }
        Tags(listOf("白色","浅黄","浅蓝","浅绿"),base.tone) { store.put("subTone",it) }
        fun percent(v:Float)="${(v*100).roundToInt()}%"
        SettingRail("文字不透明度",base.foreground,.25f..1f,.05f,"subtitle-alpha",
            display=::percent,onDraft={ v -> preview(v?.let { base.copy(foreground=it) }) }) { store.put("subAlpha",it) }
        SettingRail("底色不透明度",base.background,0f..1f,.05f,"subtitle-bg",
            display=::percent,onDraft={ v -> preview(v?.let { base.copy(background=it) }) }) { store.put("subBackground",it) }
        SettingRail("距画面底部",base.bottom,0f..0.4f,.01f,"subtitle-position",
            display=::percent,onDraft={ v -> preview(v?.let { base.copy(bottom=it) }) }) { store.put("subPosition",it) }
        Toggle("加粗字幕","",base.bold) { store.put("subBold",it) }
        Toggle("统一内嵌字幕样式","应用到文字轨道，图片字幕保持原样",base.unify) { store.put("subtitlePlain",it) }
        TextButton({
            listOf("subSize","subAlpha","subBackground","subPosition","subTone","subBold","subtitlePlain").forEach { store.put(it,null) }
        }) { Text("恢复默认样式") }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun SubtitleClock(state:Overlay) {
    val timing=state.timing
    DisposableEffect(state) { onDispose { state.draftTiming=null } }
    fun shift(v:Long) = when {
        v<0 -> "提前 ${-v} ms"
        v>0 -> "延后 $v ms"
        else -> "同步"
    }
    fun speed(v:Float)=railNumber(v,3)+"×"
    SettingRail("时间偏移",timing.delayMs.toFloat(),-60000f..60000f,100f,"subtitle-delay",
        display={ shift(it.roundToLong()) },
        onDraft={ v -> state.draftTiming=v?.let { timing.copy(delayMs=it.roundToLong()) } }) {
        state.timing=timing.copy(delayMs=it.roundToLong())
    }
    FlowRow(horizontalArrangement=Arrangement.spacedBy(4.dp)) {
        SubtitleTiming.steps.forEach { v ->
            TextButton({ state.timing=timing.copy(delayMs=(timing.delayMs+v).coerceIn(-60000L,60000L)) }) {
                Text((if (v>0) "+" else "")+railNumber(v/1000f,1)+" s")
            }
        }
    }
    SettingRail("字幕速度",timing.speed,.8f..1.25f,.01f,"subtitle-speed",display=::speed,
        onDraft={ v -> state.draftTiming=v?.let { timing.copy(speed=it) } }) { state.timing=timing.copy(speed=it) }
    Tags(SubtitleTiming.presets.map(::speed),SubtitleTiming.presets.indexOf(timing.speed)) {
        state.timing=timing.copy(speed=SubtitleTiming.presets[it])
    }
    Text("速度只影响字幕时间轴。持续落后可略微加快，保存 SRT 时将计入两项调整。",style=typography.bodySmall)
    Action("重置校时",Icons.Outlined.Restore) { state.timing=SubtitleTiming() }
}

@Composable private fun SaveSubtitle(state:Overlay,loaded:LoadedCaptions) {
    val activity=state.activity
    val model=state.model
    var pending by remember { mutableStateOf<Pair<LoadedCaptions,SubtitleTiming>?>(null) }
    DisposableEffect(activity) {
        onDispose { if (pending != null) activity.returningFromFiles=false }
    }
    val export=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/x-subrip")) { uri ->
        activity.returningFromFiles=false
        val snapshot=pending
        pending=null
        if (uri?.scheme=="content" && snapshot!=null) model.work {
            withContext(Dispatchers.IO) {
                val cues=snapshot.second.corrected(snapshot.first.cues)
                if (cues.isEmpty()) throw UserProblem("校时后没有可导出的字幕，请减小提前量")
                val text=SubtitleCloud.srt(cues)
                val output=activity.contentResolver.openOutputStream(uri,"wt") ?: throw UserProblem("无法写入所选位置")
                output.use { it.write(text.toByteArray()) }
            }
            model.alert("已保存 SRT 字幕")
        }
    }
    Action("保存 SRT",Icons.Outlined.SaveAlt,enabled=pending==null) {
        pending=loaded to state.timing
        activity.returningFromFiles=true
        runCatching { export.launch("流光字幕.srt") }.onFailure {
            pending=null
            activity.returningFromFiles=false
            model.alert("设备不支持另存文件，字幕仍可在本集使用")
        }
    }
}

@Composable private fun SubtitleTracks(state:Overlay,item:Playback) {
    val model=state.model
    val scope=rememberCoroutineScope()
    var term by remember(item.captionKey) { mutableStateOf("") }
    var status by remember(item.captionKey) { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var online by remember(item.captionKey) { mutableStateOf(emptyList<CaptionTrack>()) }
    var expanded by remember(item.captionKey) { mutableStateOf(false) }
    val embedded=state.engine.quality.groups.any { it.type==C.TRACK_TYPE_TEXT && it.length>0 }
    fun choose(track:CaptionTrack) {
        scope.launch {
            try { state.chooseTrack(item,track) }
            catch (e:Exception) { if (e !is CancellationException) model.alert(e.forUser()) }
        }
    }
    if (state.sourceTracks.isNotEmpty()) {
        Text("随片字幕",style=typography.titleSmall)
        Tags(state.sourceTracks.map { it.title },state.sourceTracks.indexOfFirst { it.title==state.subtitle?.title }) {
            choose(state.sourceTracks[it])
        }
    }
    if (embedded) Entry("内嵌字幕","在媒体轨道中选择语言",Icons.Outlined.Subtitles) { state.drawer=Drawer.Tracks }
    if (state.subtitle!=null) TextButton({ state.clearExternal() }) {
        Text(if (embedded) "移除外部字幕，使用内嵌轨道" else "移除当前外部字幕")
    }
    if (!item.live) {
        Entry("匹配在线字幕",if (expanded) "收起在线匹配" else "按本集或哔哩哔哩编号查找",Icons.Outlined.Search) { expanded=!expanded }
        if (expanded) {
            Field("片名或 BV、av、ss、ep 编号（可选）",term,limit=80) { term=it }
            Text("点击后向哔哩哔哩查询。留空时使用本集编号或片名，找到多种语言后可自行选择。",style=typography.bodySmall)
            Action(if (busy) "正在查找…" else "查找本集字幕",enabled=!busy) {
                busy=true
                online=emptyList()
                status=""
                val query=term
                scope.launch {
                    try {
                        val matches=CaptionSources.match(state.store,item,query)
                        ensureActive()
                        if (item.captionKey!=state.engine.current?.captionKey) return@launch
                        online=matches
                        status=if (matches.isEmpty()) "本集未提供可用字幕" else "选择字幕语言"
                    } catch (e:Exception) { if (e !is CancellationException) status=e.forUser() }
                    finally { busy=false }
                }
            }
            if (status.isNotEmpty()) Text(status,style=typography.bodySmall)
            if (online.isNotEmpty()) Tags(online.map { it.title },online.indexOfFirst { it.title==state.subtitle?.title }) { choose(online[it]) }
        }
    }
}

@Composable internal fun SubtitleTools(state:Overlay,item:Playback) {
    var tab by remember(item.captionKey) { mutableIntStateOf(0) }
    val loaded=state.subtitle
    Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(8.dp)) {
        Text(state.subtitleStatus.ifBlank { loaded?.let { "${it.title} · ${it.cues.size} 条" } ?: "尚未加载外部字幕" },
            style=typography.bodySmall,color=palette.secondary)
        Tags(listOf("轨道","校时","样式"),tab) { tab=it }
        when (tab) {
            0 -> SubtitleTracks(state,item)
            1 -> if (loaded!=null) SubtitleClock(state) else Hint("导入或选择外部字幕后，可单独调整偏移与速度。")
            2 -> SubtitleStyleControls(state.model,state)
        }
        if (loaded!=null) SaveSubtitle(state,loaded)
    }
}
