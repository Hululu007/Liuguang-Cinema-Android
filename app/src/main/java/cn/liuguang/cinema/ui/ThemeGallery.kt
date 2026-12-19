package cn.liuguang.cinema.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.graphics.toColorInt
import org.json.JSONObject

internal val LocalThemeTokens = staticCompositionLocalOf<JSONObject> { error("Missing theme tokens") }
private val daytime = listOf("classicLight" to "经典浅色","summerLight" to "晴夏")
private val nighttime = listOf("classicDark" to "经典深色","summerNight" to "夏夜")
private val themes = daytime + nighttime

/** Keep the two system choices intact when switching to a fixed theme. */
@Composable internal fun ThemeGallery(
    selected: String, light: String, dark: String, chooseAutomatic: (String)->Unit, change: (String)->Unit
) {
    val follows = selected == "system"
    val night = isSystemInDarkTheme()
    val current = if (night) dark else light
    val reduce = LocalLayout.current.reduce
    val text = androidx.compose.ui.text.rememberTextMeasurer()
    val label = typography.labelLarge.copy(fontWeight = FontWeight.Bold)
    val density = LocalDensity.current
    val longest = remember(text,label,density) {
        with(density) { themes.maxOf { text.measure(it.second,label,softWrap=false).size.width }.toDp() }
    }
    Column(Modifier.fillMaxWidth().animateContentSize(tween(if (reduce) 0 else 185,easing=panelEase)),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min=48.dp).focusRing(radius).clip(radius)
            .testTag("theme-system").toggleable(follows,role=Role.Switch) { change(if (it) "system" else current) },
            verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("跟随系统",Modifier.weight(1f),style = typography.titleLarge)
            Switch(checked=follows,onCheckedChange=null)
        }
        if (follows) {
            ThemePeriod("系统浅色",false,!night)
            ThemeChoices(daytime,light,longest,chooseAutomatic)
            ThemePeriod("系统深色",true,night)
            ThemeChoices(nighttime,dark,longest,chooseAutomatic)
        } else {
            ThemeChoices(themes,selected,longest,change)
        }
    }
}

@Composable private fun ThemePeriod(name: String,night: Boolean,current: Boolean) {
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,
        horizontalArrangement=Arrangement.spacedBy(7.dp)) {
        val tint = if (current) palette.secondary else palette.onSurfaceVariant
        Icon(if (night) Icons.Outlined.DarkMode else Icons.Outlined.LightMode,null,Modifier.size(18.dp),tint=tint)
        Text(name,Modifier.weight(1f),style=typography.titleMedium)
        if (current) Text("使用中",style=typography.labelSmall,color=tint,fontWeight=FontWeight.Bold)
    }
}

@Composable private fun ThemeChoices(choices: List<Pair<String,String>>,selected: String,
                                    longest: androidx.compose.ui.unit.Dp,change: (String)->Unit) {
    val colors = LocalThemeTokens.current
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val cols = when {
            choices.size >= 4 && maxWidth >= maxOf(680.dp, (longest + 46.dp) * 4 + 30.dp) -> 4
            maxWidth >= (longest + 20.dp) * 2 + 10.dp -> 2
            else -> 1
        }
        val badgeOnPreview = (maxWidth - 10.dp * (cols-1)) / cols < longest + 46.dp
        Column(Modifier.selectableGroup(),verticalArrangement = Arrangement.spacedBy(10.dp)) {
            choices.chunked(cols).forEach { row ->
                Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    row.forEach { (key,name) ->
                        val day = remember(colors,key) { Daylight(colors.getJSONObject(key),key) }
                        val ink = remember(colors,key) {
                            Color(colors.getJSONObject(key).getJSONObject("colors").getString("PrimaryText").toColorInt())
                        }
                        val active = selected == key
                        val travel by animateFloatAsState(if (active) 1f else 0f,
                            tween(if (LocalLayout.current.reduce) 0 else 250, easing = glide),label = "主题预览")
                        Column(Modifier.weight(1f).focusRing(radius).clip(radius)
                            .testTag("theme-$key").selectable(active,role = Role.RadioButton) { change(key) }
                            .border(if (active) 2.dp else 1.dp, if (active) palette.secondary else palette.outlineVariant, radius)
                            .drawWithCache {
                                val layers = day.brushes(size)
                                onDrawBehind { layers.forEach { drawRect(it) } }
                            }) {
                            Box(Modifier.fillMaxWidth().height(if (cols == 4) 74.dp else 66.dp)
                                .padding(start = 5.dp,end = 5.dp,top = 5.dp).clip(controlRadius).background(day.skyTop)) {
                                Backdrop(day.landing, Modifier.matchParentSize().graphicsLayer {
                                    scaleX = 1f + .065f*travel; scaleY = scaleX
                                }, Alignment.CenterEnd)
                                Box(Modifier.matchParentSize().background(Brush.horizontalGradient(listOf(Color.Black.copy(.46f), Color.Transparent))))
                                if (badgeOnPreview && active) Icon(Icons.Outlined.CheckCircle,null,
                                    Modifier.align(Alignment.TopEnd).padding(5.dp).background(Color.Black.copy(.68f),glassPill)
                                        .padding(2.dp).size(19.dp),tint = Color.White)
                                CinemaMark(Modifier.align(Alignment.TopStart).padding(8.dp).size(19.dp,14.dp))
                                Row(Modifier.align(Alignment.BottomStart).padding(start = 8.dp,bottom = 7.dp)
                                    .clip(glassPill).background(day.action).padding(horizontal = 7.dp,vertical = 3.dp),
                                    verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Icon(Icons.Outlined.PlayArrow,null,Modifier.size(11.dp),tint = day.onAction)
                                    Box(Modifier.size(17.dp,2.dp).background(day.onAction.copy(.85f),glassPill))
                                }
                            }
                            Row(Modifier.fillMaxWidth().heightIn(min = 39.dp).padding(horizontal = 10.dp,vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(name,Modifier.weight(1f),color = ink,style = typography.labelLarge,
                                    fontWeight = if (active) FontWeight.Bold else FontWeight.Medium)
                                if (!badgeOnPreview) {
                                    if (active) Icon(Icons.Outlined.CheckCircle,null,Modifier.size(19.dp),tint = day.link)
                                    else Box(Modifier.size(12.dp).border(1.dp,ink.copy(.42f),glassPill))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
