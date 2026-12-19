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
import cn.liuguang.cinema.data.TextSizes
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
        JoinedPages(tab,pages.indices.toList(),Modifier.fillMaxWidth()
            .animateContentSize(tween(if (reduce) 0 else 165,easing=panelEase)),
            onSwipe={ tab=it },wrap=true) { selected ->
            Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                when(selected) {
                    0 -> DanmakuAppearance(current) { it.write(store,current) }
                    1 -> {
                        Panel {
                            Toggle("滚动弹幕",checked=current.scroll) { current.copy(scroll=it).write(store,current) }
                            if (current.scroll) Toggle("反向滚动","允许从左向右滚动",current.reverse) { current.copy(reverse=it).write(store,current) }
                            Toggle("特殊弹幕","按视频时间显示移动、旋转与透明度变化",current.special) { current.copy(special=it).write(store,current) }
                            Toggle("顶部弹幕",checked=current.top) { current.copy(top=it).write(store,current) }
                            Toggle("底部弹幕","固定在所选区域下沿",current.bottom) { current.copy(bottom=it).write(store,current) }
                            Toggle("彩色弹幕","按来源颜色筛选，再应用统一配色",current.colorful) { current.copy(colorful=it).write(store,current) }
                        }
                        if (!current.scroll && !current.top && !current.bottom && !current.special) Text("已隐藏所有弹幕类型",color=palette.error)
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
            var opacity by remember(s.opacity) { mutableStateOf<Float?>(null) }
            SettingRail("弹幕字号",s.size,TextSizes.comments,1f,"dm-size",
                display={ railNumber(it)+" sp" },
                preview={ CaptionSample(it,s,opacity ?: s.opacity) }) {
                set(s.copy(size=it))
            }
            SettingRail("不透明度",s.opacity*100f,15f..100f,1f,"dm-opacity",
                display={ railNumber(it,1)+"%" },onDraft={ opacity=it?.div(100f) }) {
                set(s.copy(opacity=(it/100f).coerceIn(.15f,1f)))
            }
            SettingRail("时间轴偏移",s.advanceMs.toFloat(),-15000f..15000f,100f,"dm-time",
                display={ ms ->
                    val delta = ms.roundToInt()
                    if (delta == 0) "同步" else (if (delta > 0) "提前 " else "延后 ") +
                        railNumber(kotlin.math.abs(delta)/1000f,3)+" 秒"
                }) { set(s.copy(advanceMs=it.roundToInt())) }
            if (s.advanceMs!=0) TextButton({ set(s.copy(advanceMs=0)) }) { Text("恢复同步") }
        }
    }
    Panel {
        Column(Modifier.padding(10.dp),verticalArrangement=Arrangement.spacedBy(5.dp)) {
            SettingRail("滚动速度",s.speed,DanmakuStyle.speeds,.05f,"dm-speed",
                display={ railNumber(it,2)+"×" }) { set(s.copy(speed=it)) }
            SettingRail("显示区域",s.coverage*100f,10f..100f,5f,"dm-area",
                display={ it.roundToInt().toString()+"%" }) { set(s.copy(coverage=it/100f)) }
            val areas = listOf(25,50,75,100)
            FlowRow(horizontalArrangement=Arrangement.spacedBy(5.dp)) {
                listOf("1/4 屏","半屏","3/4 屏","全屏").forEachIndexed { i,label ->
                    Tag(label,areas[i]==s.area) { set(s.copy(coverage=areas[i]/100f)) }
                }
            }
        }
    }
    ChoiceRow("同屏密度",listOf("稀疏","标准","密集","高密度"),s.density) { set(s.copy(density=it)) }
    ChoiceRow("颜色模式",listOf("跟随来源","统一白色","暖金色","冰蓝色","自定义"),s.color) { set(s.copy(color=it)) }
    if (s.color==4) {
        var rgb by remember(s.custom) { mutableIntStateOf(s.custom) }
        Panel {
            Column(Modifier.padding(10.dp)) {
                CaptionSample(s.size,s.copy(custom=rgb),s.opacity)
                Text("#"+rgb.toString(16).padStart(6,'0').uppercase(),style=typography.labelLarge)
                listOf("红","绿","蓝").forEachIndexed { i,channel ->
                    val shift=(2-i)*8
                    fun color(n:Float)=(s.custom and (255 shl shift).inv()) or (n.roundToInt() shl shift)
                    SettingRail(channel,((s.custom shr shift) and 255).toFloat(),0f..255f,1f,"dm-rgb-$i",
                        display={ it.roundToInt().toString() },onDraft={ rgb=if (it==null) s.custom else color(it) }) {
                        set(s.copy(custom=color(it)))
                    }
                }
            }
        }
    }
    Panel {
        Toggle("粗体显示",checked=s.bold) { set(s.copy(bold=it)) }
        Toggle("文字描边",checked=s.outline) { set(s.copy(outline=it)) }
        Toggle("文字阴影",checked=s.shadow) { set(s.copy(shadow=it)) }
        Column(Modifier.padding(horizontal=10.dp)) {
            if (s.outline) SettingRail("描边粗细",s.stroke,DanmakuStyle.strokes,.05f,"dm-stroke",
                display={ railNumber(it,2)+"×" }) { set(s.copy(stroke=it)) }
            SettingRail("行距",s.spacing,DanmakuStyle.spacings,.05f,"dm-spacing",
                display={ railNumber(it,2)+"×" }) { set(s.copy(spacing=it)) }
        }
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
