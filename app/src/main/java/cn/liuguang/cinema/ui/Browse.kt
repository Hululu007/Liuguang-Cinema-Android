package cn.liuguang.cinema.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first

fun LazyGridScope.full(name: String, content: @Composable () -> Unit) =
    item(key = name, span = { GridItemSpan(maxLineSpan) }) { content() }

@Composable internal fun NextPage(state: LazyGridState, enabled: Boolean, fillFirstScreen: Boolean = true,
                                  awaitScroll: Boolean = false, rows: Int = 0, next: () -> Unit) {
    val latest by rememberUpdatedState(next)
    LaunchedEffect(state, enabled, fillFirstScreen, awaitScroll, rows) {
        if (!enabled) return@LaunchedEffect
        // Reconnecting grants one request. A remeasure or restored scroll offset isn't a new gesture.
        if (awaitScroll) snapshotFlow { state.isScrollInProgress && state.canScrollBackward }.first { it }
        fun nearEnd(): Boolean {
            val info = state.layoutInfo
            // Fast cached responses can arrive before a layout pass. The previous
            // footer must never be mistaken for the end of newly appended content.
            if (info.totalItemsCount < rows) return false
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: return false
            val moved = state.firstVisibleItemIndex != 0 || state.firstVisibleItemScrollOffset != 0
            return info.totalItemsCount > 0 && (fillFirstScreen && !state.canScrollForward &&
                last == info.totalItemsCount-1 || moved && last >= info.totalItemsCount-4)
        }
        // The previous loading/error rows are still in layoutInfo when data arrives.
        // Wait for measurement and check again before requesting the next page.
        snapshotFlow { nearEnd() }.distinctUntilChanged().collectLatest { reached ->
            if (reached) {
                withFrameNanos { }
                if (nearEnd()) latest()
            }
        }
    }
}

@Composable fun Home(model: CinemaModel) {
    val layout = LocalLayout.current
    when {
        layout.tv -> TelevisionHome(model)
        layout.compactCatalog -> CompactHome(model)
        layout.tablet -> TabletHome(model)
        else -> PhoneHome(model)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable fun SourcePicker(model: CinemaModel) {
    if (LocalLayout.current.rail) LargeSourcePicker(model) else PhonePicker(model)
}
