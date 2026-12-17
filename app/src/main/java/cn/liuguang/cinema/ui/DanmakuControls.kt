package cn.liuguang.cinema.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.CinemaModel
import cn.liuguang.cinema.player.*
import kotlin.math.roundToInt

/** Shared controls for the settings page, touch player and TV drawer. */
@Composable internal fun DanmakuControls(model: CinemaModel, playback: Boolean=false, rematch: (() -> Unit)? = null) {
    val store=model.store
    val revision by store.revision.collectAsState()
    val current = remember(revision) { DanmakuStyle.read(store) }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val reduce=LocalLayout.current.reduce
    val pages=listOf("样式","类型","匹配","屏蔽")
    Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(10.dp)) {
        FlowRow(horizontalArrangement=Arrangement.spacedBy(5.dp)) {
            pages.forEachIndexed { i,name -> Tag(name,i==tab) { tab=i } }
        }
        AnimatedContent(tab,transitionSpec={
            fadeIn(tween(if (reduce) 0 else 140)) togetherWith fadeOut(tween(if (reduce) 0 else 85)) using
                SizeTransform(clip=true) { _,_ -> tween(if (reduce) 0 else 180,easing=glide) }
        },label="弹幕选项") { selected ->
            Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                when(selected) {
                    0 -> DanmakuAppearance(current) { it.write(store) }
                    1 -> {
                        Panel {
                            Toggle("滚动弹幕","包括反向滚动",current.scroll) { current.copy(scroll=it).write(store) }
                            Toggle("顶部弹幕",checked=current.top) { current.copy(top=it).write(store) }
                            Toggle("底部弹幕","固定在所选区域下沿",current.bottom) { current.copy(bottom=it).write(store) }
                            Toggle("彩色弹幕","按来源颜色筛选，再应用统一配色",current.colorful) { current.copy(colorful=it).write(store) }
                        }
                        if (!current.scroll && !current.top && !current.bottom) Text("已隐藏所有弹幕类型",color=palette.error)
                    }
                    2 -> MatchingControls(model,playback,rematch)
                    3 -> BlockRulesEditor(model)
                }
                if (selected in 0..1) {
                    TextButton(onClick={ DanmakuStyle().write(store); model.alert("已恢复弹幕样式，来源与屏蔽规则不变") }) {
                        Icon(Icons.Outlined.Restore,null,Modifier.size(19.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("恢复默认样式")
                    }
                }
            }
        }
    }
}

@Composable private fun DanmakuAppearance(s: DanmakuStyle, set: (DanmakuStyle)->Unit) {
    Panel {
        Column(Modifier.padding(10.dp),verticalArrangement=Arrangement.spacedBy(5.dp)) {
            StepOption("不透明度",(s.alpha/2.55).roundToInt(),20,100,5,"${(s.alpha/2.55).roundToInt()}%") {
                set(s.copy(alpha=DanmakuStyle.opacity(it)))
            }
            StepOption("弹幕字号",s.size,14,36,2,"${s.size} sp") { set(s.copy(size=it)) }
            val seconds=(s.advanceMs/1000f).toString().removeSuffix(".0").removePrefix("-")
            val hint=when {
                s.advanceMs>0 -> "提前 $seconds 秒"
                s.advanceMs<0 -> "延后 $seconds 秒"
                else -> "同步"
            }
            StepOption("时间轴偏移",s.advanceMs,-15000,15000,500,hint) { set(s.copy(advanceMs=it)) }
            if (s.advanceMs!=0) TextButton({ set(s.copy(advanceMs=0)) }) { Text("恢复同步") }
        }
    }
    ChoiceRow("滚动速度",listOf("0.6×","0.8×","1×","1.25×","1.5×"),DanmakuStyle.speeds.indexOf(s.speed)) {
        set(s.copy(speed=DanmakuStyle.speeds[it]))
    }
    ChoiceRow("显示区域",listOf("1/4 屏","半屏","3/4 屏","全屏"),DanmakuStyle.areas.indexOf(s.area)) {
        set(s.copy(area=DanmakuStyle.areas[it]))
    }
    ChoiceRow("同屏密度",listOf("稀疏","标准","密集","不限"),s.density) { set(s.copy(density=it)) }
    ChoiceRow("颜色模式",listOf("跟随来源","统一白色","暖金色","冰蓝色"),s.color) { set(s.copy(color=it)) }
    Panel {
        Toggle("文字描边阴影",checked=s.outline) { set(s.copy(outline=it)) }
        Toggle("粗体显示",checked=s.bold) { set(s.copy(bold=it)) }
    }
}

@Composable internal fun ChoiceRow(label: String,labels: List<String>,selected: Int,action: (Int)->Unit) {
    Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(3.dp)) {
        Text(label,style=typography.titleMedium)
        FlowRow(horizontalArrangement=Arrangement.spacedBy(5.dp)) {
            labels.forEachIndexed { i,text -> Tag(text,i==selected) { if (i!=selected) action(i) } }
        }
    }
}

@Composable private fun StepOption(label: String, value: Int, low: Int, high: Int, step: Int, hint: String, change: (Int)->Unit) {
    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        Text(label,Modifier.weight(1f),style=typography.titleMedium)
        Text(hint,style=typography.labelLarge,fontWeight=FontWeight.Bold,color=palette.primary)
    }
    Row(verticalAlignment=Alignment.CenterVertically) {
        IconButton({ change(low+((value-low-1)/step)*step) },Modifier.focusRing(),enabled=value>low) {
            Icon(Icons.Outlined.Remove,"减小$label")
        }
        Slider(value.toFloat(),{ raw ->
            val next=(low+((raw-low)/step).roundToInt()*step).coerceIn(low,high)
            if (next!=value) change(next)
        },modifier=Modifier.weight(1f).focusRing().semantics { contentDescription=label; stateDescription=hint },
            valueRange=low.toFloat()..high.toFloat(),steps=(high-low)/step-1)
        IconButton({ change(low+((value-low)/step+1)*step) },Modifier.focusRing(),enabled=value<high) {
            Icon(Icons.Outlined.Add,"增大$label")
        }
    }
}
