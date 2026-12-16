package cn.liuguang.cinema.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.*

/** Film stays at least half the window. The real fold always wins over a stored divider. */
internal object TabletPanel {
    fun minSide(width: Dp) = maxOf(322.dp,width*.24f)
    fun maxSide(width: Dp) = minOf(640.dp,width*.49f)
    fun divide(width: Dp,fraction: Float): Fold {
        val boundary = width-(width*fraction).coerceIn(minSide(width),maxSide(width))
        return Fold(true,boundary,boundary)
    }
}

@Composable internal fun BoxScope.TabletGrip(boundary: Dp,width: Dp,swapped: Boolean,replace: (Float) -> Unit,persist: () -> Unit) {
    val density = LocalDensity.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val latest by rememberUpdatedState(boundary)
    var target by remember(width) { mutableStateOf(width-boundary) }
    var dragging by remember { mutableStateOf(false) }
    val start = rememberDraggableState { change ->
        val dp = with(density) { change.toDp() }
        target = (target-dp).coerceIn(TabletPanel.minSide(width),TabletPanel.maxSide(width))
        replace(target/width)
    }
    fun commit(fraction: Float): Boolean { replace(fraction); persist(); return true }
    Box(Modifier.align(Alignment.CenterStart).offset(x=(if(swapped) width-boundary else boundary)-24.dp).size(48.dp,96.dp)
        .testTag("tablet-divider").semantics {
            contentDescription = "调整分栏宽度"
            stateDescription = "影片占 ${(boundary/width*100).toInt()}%"
            customActions = listOf(CustomAccessibilityAction("放大影片") { commit(.24f) },
                CustomAccessibilityAction("放大片单") { commit(.49f) })
        }.draggable(start,Orientation.Horizontal,reverseDirection=rtl != swapped,
            onDragStarted={ target=width-latest;dragging=true },onDragStopped={ dragging=false;persist() })
        .clickable(role=Role.Button,onClickLabel="恢复默认分栏") { commit(.34f) },contentAlignment=Alignment.Center) {
        Box(Modifier.size(if(dragging) 11.dp else 7.dp,if(dragging) 77.dp else 56.dp)
            .background(if(dragging) palette.primary else Color(0xff8593a2),CircleShape).border(1.dp,Color.White.copy(.38f),CircleShape))
    }
}
