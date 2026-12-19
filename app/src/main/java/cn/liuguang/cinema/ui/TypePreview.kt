package cn.liuguang.cinema.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.liuguang.cinema.CinemaModel
import cn.liuguang.cinema.data.TextSizes
import cn.liuguang.cinema.player.DanmakuStyle

/** Use the actual theme fonts and system font scaling. Reserve the maximum
 * height outside the changing density so the finger stays on the track. */
@Composable private fun InterfaceSample(applied: Float, percent: Float) {
    val app = LocalDensity.current
    val system = app.fontScale / applied
    val largest = Density(app.density,system*TextSizes.scale.endInclusive)
    val height = with(largest) {
        typography.titleLarge.lineHeight.toDp() + typography.bodyMedium.lineHeight.toDp()
    } + 36.dp
    val density = Density(app.density,system*percent/100f)
    Box(Modifier.fillMaxWidth().height(height).clip(controlRadius)
        .background(palette.surfaceVariant.copy(.60f)).padding(horizontal=14.dp)
        .testTag("font-sample"),contentAlignment = Alignment.CenterStart) {
        CompositionLocalProvider(LocalDensity provides density) {
            Column(verticalArrangement=Arrangement.spacedBy(5.dp)) {
                Text("流光影院",style=typography.titleLarge,fontWeight=FontWeight.Bold,
                    maxLines=1,overflow=TextOverflow.Ellipsis)
                Text("继续观看，回到上次暂停的位置",style=typography.bodyMedium,
                    color=palette.onSurfaceVariant,maxLines=1,overflow=TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable internal fun InterfaceSize(model: CinemaModel) {
    val applied = model.textScale
    val range = TextSizes.scale.start*100f..TextSizes.scale.endInclusive*100f
    var edit by remember { mutableStateOf<String?>(null) }
    fun save(percent: Float) {
        if (percent !in range) return
        val scale = percent / 100f
        if (scale == model.textScale) return
        model.textScale = scale
        model.store.put("scale",scale)
    }
    Panel {
        Column(Modifier.padding(horizontal=12.dp,vertical=6.dp)) {
            SettingRail("界面字号",applied*100f,range,1f,"font-scale",
                display={ railNumber(it)+"%" },
                preview={ InterfaceSample(applied,it) },commit=::save)
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,
                horizontalArrangement=Arrangement.SpaceBetween) {
                TextButton({ save(100f) },enabled=applied != 1f) { Text("恢复默认") }
                TextButton({ edit = railNumber(applied*100f) }) {
                    Icon(Icons.Outlined.Edit,null,Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("输入百分比")
                }
            }
        }
    }
    edit?.let { raw ->
        val value = raw.toFloatOrNull()?.takeIf { it in range }
        CinemaSheet("界面字号",{ edit = null },focusClose=true) {
            val submit = LocalSheetSubmit.current
            // Leave the actions reachable when the keyboard and the enlarged
            // preview cannot fit together. Only the preview and editor scroll.
            Column(Modifier.fillMaxWidth().weight(1f,false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                InterfaceSample(applied,value ?: applied*100f)
                Field("字号 %",raw,Modifier.testTag("font-percent"),decimal=true,limit=6) { edit = it }
                Text("范围 90% 到 125%",color=if (value == null) palette.error else palette.onSurfaceVariant)
            }
            Buttons {
                Action("取消") { if (submit != null) submit {} else edit = null }
                Action("应用",Icons.Outlined.Check,true,enabled=value != null,modifier=Modifier.testTag("apply-font-percent")) {
                    if (value != null) {
                        if (submit != null) submit { save(value) } else { save(value); edit = null }
                    }
                }
            }
        }
    }
}

@Composable internal fun CaptionSample(points: Float, style: DanmakuStyle? = null,opacity: Float = 1f) {
    val density = LocalDensity.current
    val height = with(density) { (if (style != null) 46.sp else 40.sp).toDp() } + 18.dp
    val font = LocalFonts.current.family(if (style == null) "player" else "danmaku")
    val backdrop = remember { Brush.horizontalGradient(listOf(ink,Color(0xff203340),ink)) }
    Box(Modifier.fillMaxWidth().height(height).clip(controlRadius).background(backdrop).padding(horizontal=8.dp),
        contentAlignment=Alignment.Center) {
        Text(if (style == null) "字幕预览" else "弹幕预览",
            style=typography.bodyLarge.copy(fontFamily=font,fontSize=points.sp,lineHeight=(points*1.24f).sp),
            fontWeight=if (style?.bold == true) FontWeight.Bold else FontWeight.Normal,
            color=(style?.let { Color(it.tint(0xffffff)) } ?: Color.White).copy(alpha=opacity.coerceIn(0f,1f)),
            maxLines=1,overflow=TextOverflow.Ellipsis)
    }
}
