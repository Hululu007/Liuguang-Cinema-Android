package cn.liuguang.cinema.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.*
import java.util.Locale
import kotlin.math.roundToLong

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

@Composable internal fun TimingControls(state: Overlay, item: Playback) {
    val plan = state.engine.viewing
    val timing = plan.timing
    val model = state.model
    fun dismiss() { if (state.drawer != null) state.close() else state.touch() }
    var intro by remember(item.film.identity) { mutableStateOf(seconds(timing.intro)) }
    var tail by remember(item.film.identity) { mutableStateOf(seconds(if (timing.from > 0) timing.from else timing.tail)) }
    var percent by remember(item.film.identity) { mutableStateOf(if (timing.percentage > 0.0) timing.percentage.toString() else "95") }
    var mode by remember(item.film.identity) { mutableIntStateOf(when { timing.percentage > 0 -> 2; timing.from > 0 -> 1; else -> 0 }) }
    fun save(value: EpisodeTiming) {
        plan.apply(model.store,item,value)
        model.alert(if(value.own) "已应用到本片各集" else "已恢复全局设置")
        dismiss()
    }
    fun ms(value: String) = value.toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.0..86400.0 }?.let { (it*1000).roundToLong() }
    val a = ms(intro)
    val b = if (mode < 2) ms(tail) else 0L
    val p = if (mode == 2) percent.toDoubleOrNull()?.takeIf { it > 0 && it < 100 } else 0.0
    val desired = EpisodeTiming(a ?: 0L,if (mode == 0) b ?: 0 else 0,if (mode == 1) b ?: 0 else 0,p ?: 0.0,true)
    val valid = a != null && b != null && p != null && (state.duration <= 0 ||
        (a == desired.start(state.duration) && (b == 0L && mode != 2 || desired.credits(state.duration) > 0)))
    Column(Modifier.fillMaxWidth(),verticalArrangement = Arrangement.spacedBy(11.dp)) {
        Text(item.film.name,style = typography.titleMedium)
        Text("这部作品的各集共用设置。输入 0 关闭对应跳过。",style = typography.bodySmall,color = palette.onSurfaceVariant)
        Section("片头结束",action = "取当前时间") { intro = seconds(state.pos) }
        Field("秒",intro,decimal = true,limit = 8) { intro = it }
        Section("片尾开始",action = "取当前时间") { tail = seconds(state.pos); mode = 1 }
        Tags(listOf("距结束","指定时间","百分比"),mode) {
            if (mode != it && (mode == 1 || it == 1)) tail = "0"
            mode = it
        }
        if (mode == 2) Field("播放到百分之几",percent,decimal = true,limit = 5) { percent = it }
        else Field(if (mode == 1) "从第几秒开始" else "剩余秒数",tail,decimal = true,limit = 8) { tail = it }
        if (!valid) Text("请检查时间范围，片尾要晚于片头并且在总时长以内。",color = palette.error)
        if (!model.store.flag("next",true)) Text("未开启自动连播，片尾不会自动切集。",style = typography.bodySmall)
        Action("保存本片设置",Icons.Outlined.Check,true,valid,Modifier.fillMaxWidth()) { save(desired) }
        if (timing.own) Action("跟随全局",Icons.Outlined.Restore) { save(EpisodeTiming()) }
    }
}
