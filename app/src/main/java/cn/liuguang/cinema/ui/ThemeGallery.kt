package cn.liuguang.cinema.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.graphics.toColorInt
import org.json.JSONObject

internal val LocalThemeTokens = staticCompositionLocalOf<JSONObject> { error("Missing theme tokens") }
private val themes = listOf("classicLight" to "经典浅色","classicDark" to "经典深色","summerLight" to "晴夏","summerNight" to "夏夜")

/** Render each option from its actual tokens, independently of the app's current theme. */
@Composable internal fun ThemeGallery(selected: String, change: (String) -> Unit) {
    val colors = LocalThemeTokens.current
    val text = androidx.compose.ui.text.rememberTextMeasurer()
    val label = typography.labelLarge.copy(fontWeight = FontWeight.Bold)
    val longest = with(LocalDensity.current) {
        themes.maxOf { text.measure(it.second,label,softWrap=false).size.width }.toDp()
    }
    Column(Modifier.fillMaxWidth().selectableGroup(),verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
            Text("外观",Modifier.weight(1f),style = typography.titleLarge)
            Tag("跟随系统",selected == "system") { change("system") }
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val cols = when {
                maxWidth >= maxOf(680.dp, (longest + 46.dp) * 4 + 30.dp) -> 4
                maxWidth >= (longest + 20.dp) * 2 + 10.dp -> 2
                else -> 1
            }
            val badgeOnPreview = (maxWidth - 10.dp * (cols-1)) / cols < longest + 46.dp
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                themes.chunked(cols).forEach { row ->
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
                                .selectable(active,role = Role.RadioButton) { change(key) }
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
}
