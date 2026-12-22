package cn.liuguang.cinema.ui

import androidx.compose.foundation.combinedClickable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.semantics.Role

/** The whole visible tile is the origin. A long press opens its menu without reserving
 * a future transition. There is no independently animated poster over a moving page. */
@Composable internal fun Modifier.filmAction(label: String = "打开详情", longClick: (() -> Unit)? = null,
                                           open: () -> Unit): Modifier {
    val navigation = LocalMenuNavigation.current
    val source = remember { arrayOfNulls<LayoutCoordinates>(1) }
    return onPlaced { source[0] = it }.pressFeedback().combinedClickable(role=Role.Button,onClickLabel=label,
        onLongClickLabel=if (longClick == null) null else "更多操作",onLongClick=longClick) {
        if (navigation == null) open() else navigation.open(source[0],open,cornerDp = 22f,style = TransitionStyle.Card)
    }
}
