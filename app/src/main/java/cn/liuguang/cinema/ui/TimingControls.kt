package cn.liuguang.cinema.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.*
import java.util.Locale

@Composable internal fun ScheduleControls(state: Overlay,item: Playback) {
    val plan = state.engine.viewing
    val model = state.model
    fun dismiss() { if (state.drawer != null) state.close() else state.touch() }
    Column(Modifier.fillMaxWidth(),verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Section("定时暂停",action = if (plan.remaining > 0 || plan.minutesLeft > 0) "取消定时" else "") { plan.cancelTimer() }
        Text(if (item.audio) plan.sleepLabel.replace("集","首") else plan.sleepLabel,style = typography.bodyLarge,color = palette.secondary)
        val minutes = listOf(15,30,45,60,90,120)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            minutes.forEach { n -> Tag("$n 分钟",false) { plan.stopIn(n); model.alert("$n 分钟后暂停"); dismiss() } }
        }
        if (!item.live) {
            Section(if (item.audio) "按曲数暂停" else "按集数暂停")
            val queue = item.queue
            val unit = if (item.audio) "首" else "集"
            val max = if (queue != null) {
                if (queue.order == cn.liuguang.cinema.data.QueueOrder.Sequence) queue.songs.size-queue.indexOf(item.film) else 5
            } else item.currentLine.episodes.size - item.index
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (n in 1..minOf(5, if (queue != null || model.store.flag("next",true)) max else 1)) {
                    Tag(if (n == 1) "本${unit}结束" else "$n ${unit}后", plan.remaining == n) {
                        plan.stopAfter(n); model.alert("播完 $n ${unit}后暂停"); dismiss()
                    }
                }
            }
        }
        if (!item.live && state.duration > 0 && state.player.isCurrentMediaItemSeekable) {
            Section("A–B 循环",action = if (plan.loopStart >= 0) "取消循环" else "") { plan.resetLoop() }
            Text("当前 " + formatTime(state.pos) + "  ·  A " +
                (if (plan.loopStart < 0) "未设" else formatTime(plan.loopStart)) + "  ·  B " +
                if (plan.loopEnd < 0) "未设" else formatTime(plan.loopEnd),style = typography.bodyMedium)
            Buttons {
                Action("设起点 A",Icons.Outlined.Flag) { plan.markA(state.pos); dismiss() }
                Action("设终点 B",Icons.Outlined.Repeat,enabled = plan.loopStart >= 0) {
                    if (plan.markB(state.pos)) { state.seek(plan.loopStart); dismiss() }
                    else model.alert("终点至少要比起点晚 1 秒")
                }
            }
            Text("选择起点后可拖动到终点，再打开此页设置 B。切集会清除循环。",style = typography.bodySmall,color = palette.onSurfaceVariant)
        }
    }
}

private fun seconds(value: Long) = "%.2f".format(Locale.ROOT,value / 1000.0).trimEnd('0').trimEnd('.')

internal val EpisodeTiming.summary: String get() {
    if (!enabled) return "自动跳过已关闭"
    val start=if (introOn && intro>0) "片头至 " + formatTime(intro) else ""
    val end=when {
        !outroOn -> ""
        percentage>0 -> "片尾 $percentage%"
        from>0 -> "片尾从 " + formatTime(from)
        tail>0 -> "片尾 " + formatTime(tail)
        else -> ""
    }
    return listOf(start,end).filter(String::isNotEmpty).joinToString(" · ").ifEmpty { "尚未设置跳过时间" }
}

@Composable internal fun TimingControls(state: Overlay, item: Playback) {
    val plan=state.engine.viewing
    val model=state.model
    val timing=plan.timing
    fun save(value: EpisodeTiming) {
        if (state.engine.current !== item) return
        plan.apply(model.store,item,value)
        model.alert(if (value.own) "已应用到本片各集" else "已恢复全局设置")
        if (state.drawer != null) state.dismissDrawer() else state.touch()
    }
    key(item.film.identity) {
        Text(item.film.name,style=typography.titleMedium)
        val service=state.engine
        if (service.hlsEditable) {
            val timeline=service.hlsTimeline
            val caption=when {
                !service.options.cleanHls -> "按原始清单播放"
                timeline!=null && timeline.breaks>0 -> timeline.notice
                !timeline?.suggestions.isNullOrEmpty() -> "有未确认的重复片段，播到时可手动跳过"
                else -> "仅处理已标记或已核实的点播插播"
            }
            Toggle("M3U8 净化",caption,service.options.cleanHls) { enabled ->
                service.toggleHls(item,enabled)
            }
            timeline?.suggestions?.firstOrNull { state.pos in it }?.let { span ->
                Action("跳过本次重复片段 · 至 " + formatTime(span.endMs),Icons.Outlined.SkipNext,true) {
                    if (service.skipRepeat(item,span)) state.dismissDrawer()
                    else model.alert("当前已不在该片段内")
                }
            }
        }
        TimingEditor(timing,state.duration, { state.pos },::save)
        if (timing.own) Action("跟随全局",Icons.Outlined.Restore) {
            save(EpisodeTiming(enabled=timing.enabled))
        }
    }
}

@Composable internal fun GlobalTiming(model: cn.liuguang.cinema.CinemaModel) {
    var open by remember { mutableStateOf(false) }
    val revision by model.store.revision.collectAsState()
    val current=remember(revision) { EpisodeTiming.global(model.store) }
    Panel {
        Entry("跳过片头和片尾",current.summary,Icons.Outlined.Timelapse) { open=true }
    }
    if (open) CinemaSheet("全局片头片尾",{ open=false }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement=Arrangement.spacedBy(10.dp)) {
            TimingEditor(current,0,null) {
                it.saveGlobal(model.store)
                open=false
                model.alert("已保存全局片头片尾设置")
            }
        }
    }
}

@Composable private fun TimingEditor(timing: EpisodeTiming, duration: Long, now: (() -> Long)?,
                                     save: (EpisodeTiming) -> Unit) {
    val specific=now!=null
    var master by remember { mutableStateOf(timing.enabled) }
    var introOn by remember { mutableStateOf(timing.introOn) }
    var outroOn by remember { mutableStateOf(timing.outroOn) }
    var keepStart by remember { mutableStateOf(timing.keepOpening) }
    var keepEnd by remember { mutableStateOf(timing.keepEnding) }
    var intro by remember { mutableStateOf(seconds(timing.intro)) }
    var before by remember { mutableStateOf(seconds(timing.opening)) }
    var last by remember { mutableStateOf(seconds(timing.ending)) }
    var tail by remember { mutableStateOf(seconds(timing.tail)) }
    var from by remember { mutableStateOf(seconds(timing.from)) }
    var percent by remember { mutableStateOf(timing.percentage.takeIf { it>0 }?.toString() ?: "95") }
    var mode by remember { mutableIntStateOf(when { timing.percentage>0 -> 2; timing.from>0 -> 1; else -> 0 }) }
    val a=EpisodeTiming.parseTime(intro)
    val b=if (mode==2) 0L else EpisodeTiming.parseTime(if(mode==1) from else tail)
    val p=if (mode==2) percent.trim().removeSuffix("%").toDoubleOrNull()?.takeIf { it>0 && it<100 } else 0.0
    val first=EpisodeTiming.parseTime(before)
    val bonus=EpisodeTiming.parseTime(last)
    val desired=EpisodeTiming(a ?: timing.intro,if(mode==0) b ?: timing.tail else 0L,
        if (mode==1) b ?: timing.from else 0L,p ?: timing.percentage,specific,introOn,outroOn,
        first ?: timing.opening,bonus ?: timing.ending,keepStart,keepEnd,master)
    val problem=when {
        !master -> ""
        introOn && (a==null || a in 1..1000 || duration>0 && a>0 && desired.start(duration)==0L) ->
            "片头结束时间须超过 1 秒，并早于正片结束。填 0 可停用。"
        introOn && keepStart && (first==null || first>=desired.intro) -> "保留剧情的时长应短于整个片头。"
        outroOn && (b==null || p==null) -> "请检查片尾时间，百分比应在 0 和 100 之间。"
        outroOn && mode==1 && introOn && desired.from>0 && desired.from<=desired.intro -> "片尾要晚于片头。"
        outroOn && keepEnd && (bonus==null || mode==0 && bonus>=desired.tail) -> "保留彩蛋的时长应短于整个片尾。"
        outroOn && duration>0 && (mode==2 || desired.from>0 || desired.tail>0) && desired.credits(duration)==0L ->
            "请检查片尾起点，需晚于片头并为彩蛋留出时间。"
        else -> ""
    }
    Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(10.dp)) {
        Toggle("自动跳过片头片尾","总开关影响所有作品，关闭后保留时长。",master) { master=it }
        if (master) {
            Text((if (specific) "本作品各集共用。" else "仅应用到跟随全局的作品。") +
                "时间可填秒数或分秒，例如 90 或 01:30。",style=typography.bodySmall,color=palette.onSurfaceVariant)
            Toggle("跳过片头",checked=introOn) { introOn=it }
            if (introOn) {
                if (now!=null) Section("片头结束",action="用当前时间") { intro=seconds(now()) }
                Field("片头结束时间",intro,limit=14) { intro=it }
                Toggle("保留片头前的剧情",checked=keepStart) { keepStart=it }
                if (keepStart) Field("开头先播放多长时间",before,limit=14) { before=it }
            }
            HorizontalDivider(color=palette.outlineVariant)
            Toggle("跳过片尾",checked=outroOn) { outroOn=it }
            if (outroOn) {
                if (now!=null) Section("片尾开始",action="用当前时间") { mode=1; from=seconds(now()) }
                Tags(listOf("距结束","指定时间","百分比"),mode) { mode=it }
                when (mode) {
                    1 -> Field("片尾开始时间",from,limit=14) { from=it }
                    2 -> Field("播放到百分之几",percent,decimal=true,limit=5) { percent=it }
                    else -> Field("距结束还有多长时间",tail,limit=14) { tail=it }
                }
                Toggle("保留片尾彩蛋",checked=keepEnd) { keepEnd=it }
                if (keepEnd) Field("保留最后多长时间",last,limit=14) { last=it }
                if (duration>0 && desired.credits(duration)>0) Text("本集 " + formatTime(desired.credits(duration)) +
                    (desired.bonusStart(duration)?.let { " 跳至 " + formatTime(it) } ?: " 跳过片尾"),
                    style=typography.bodySmall,color=palette.primary)
            }
        }
        if (problem.isNotEmpty()) Text(problem,color=palette.error,style=typography.bodySmall)
        Action(if(specific) "保存本片设置" else "保存全局设置",Icons.Outlined.Check,true,problem.isEmpty(),
            Modifier.fillMaxWidth()) { save(desired) }
    }
}
