package cn.liuguang.cinema.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.CinemaModel
import cn.liuguang.cinema.data.LayoutMode

@Composable internal fun LayoutPicker(model: CinemaModel) {
    val layout = LocalLayout.current
    val preferred = model.layoutMode
    val auto = preferred == LayoutMode.Auto
    val scale = LocalDensity.current.fontScale
    val heading = if (auto) "自动 · ${layout.mode.title}" else layout.mode.title
    fun choose(mode: LayoutMode) {
        if (model.layoutMode == mode) return
        model.layoutMode = mode
        model.store.put("layoutMode",mode.name)
    }
    Column(Modifier.fillMaxWidth().testTag("layout-picker").padding(12.dp),verticalArrangement = Arrangement.spacedBy(9.dp)) {
        Text("屏幕布局",style = typography.titleMedium)
        Toggle("自动切换",heading,auto) { choose(if (it) LayoutMode.Auto else layout.mode) }
        BoxWithConstraints {
            val count = when {
                maxWidth >= 496.dp * scale -> 4
                maxWidth >= 206.dp * scale.coerceAtMost(1.6f) -> 2
                else -> 1
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(LayoutMode.Small,LayoutMode.Phone,LayoutMode.Tablet,LayoutMode.Tv).chunked(count).forEach { modes ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        modes.forEach { mode ->
                            val chosen = !auto && mode == preferred
                            val active = layout.mode == mode
                            val stroke = if (active) palette.secondary else palette.outlineVariant
                            Column(Modifier.weight(1f).testTag("layout-${mode.name}").focusRing()
                                .clip(radius).background(if (active) stroke.copy(.10f) else palette.surface.copy(.48f))
                                .border(if (chosen) 2.dp else 1.dp,stroke,radius)
                                .selectable(chosen, role = Role.RadioButton) { choose(mode) }
                                .padding(horizontal = 4.dp,vertical = 10.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Box(Modifier.fillMaxWidth(),contentAlignment = Alignment.Center) {
                                    LayoutSample(mode)
                                    if (chosen) Icon(Icons.Outlined.CheckCircle,null,Modifier.align(Alignment.TopEnd)
                                        .size(16.dp),tint = palette.secondary)
                                }
                                Text(mode.title, style = typography.labelMedium,color = if (active) palette.secondary else palette.onSurface)
                            }
                        }
                    }
                }
            }
        }
        Text(layout.mode.detail + "。只在这台设备上生效。",style = typography.bodySmall,color = palette.onSurfaceVariant)
    }
}

@Composable private fun LayoutSample(mode: LayoutMode) {
    val accent = palette.secondary
    val ink = palette.onSurface
    Canvas(Modifier.size(72.dp,44.dp)) {
        val tv = mode == LayoutMode.Tv
        val compact = mode == LayoutMode.Small
        val tablet = mode == LayoutMode.Tablet
        val wide = tv || tablet
        val w = (when (mode) { LayoutMode.Small -> 21; LayoutMode.Phone -> 22
            LayoutMode.Tablet -> 49; else -> 62 }).dp.toPx()
        val h = (if (compact) 33 else if (tv) 35 else 41).dp.toPx()
        val x = (size.width-w)*.5f
        val y = (size.height-h)*.5f
        fun panel(left: Float,top: Float,width: Float,height: Float,lit: Boolean = false) =
            drawRoundRect(if(lit) accent else ink.copy(.26f),Offset(x+left*w,y+top*h),
                Size(width*w,height*h),CornerRadius(1.3.dp.toPx()))
        drawRoundRect(ink.copy(.76f),Offset(x,y),Size(w,h),CornerRadius((if (wide) 3 else 5).dp.toPx()),style = Stroke(1.4.dp.toPx()))
        if (tv) {
            repeat(5) { panel(.05f+it*.10f,.085f,.07f,.055f,it==0) }
            panel(.05f,.2f,.9f,.38f,true)
            repeat(5) { panel(.05f+it*.184f,.65f,.16f,.26f) }
            panel(.39f,1.06f,.22f,.05f)
        } else if (tablet) {
            panel(.07f,.09f,.46f,.63f,true)
            repeat(3) { panel(.585f,.09f+it*.225f,.345f,.18f) }
            panel(.22f,.815f,.56f,.094f,true)
        } else {
            panel(.11f,.08f,.78f,if(compact) .23f else .41f,true)
            if (compact) repeat(3) { panel(.11f,.37f+it*.15f,.78f,.10f) }
            else repeat(3) { panel(.11f+it*.28f,.55f,.22f,.22f) }
            panel(.25f,.855f,.50f,.064f,true)
        }
    }
}
