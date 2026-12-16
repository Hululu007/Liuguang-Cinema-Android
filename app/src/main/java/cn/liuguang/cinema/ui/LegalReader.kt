package cn.liuguang.cinema.ui

import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

/** Text-only sheets need a remote scroll target even when they contain no links or fields. */
@Composable internal fun LegalReader(document: String, dismiss: () -> Unit) {
    val context = LocalContext.current
    // Resolve the state in the parent. The TV dialog should open with its final
    // scroll target already present, not race a second window's first draw.
    val body = produceState<List<String>?>(null,document) {
        value = withContext(Dispatchers.IO) {
            try {
                context.assets.open("legal/$document.md").bufferedReader().use { reader ->
                    reader.readText().replace("\r\n","\n").split("\n\n")
                        .filter { !it.startsWith("# ") && it.isNotBlank() }
                }
            } catch (_: java.io.IOException) { emptyList() }
        }
    }.value
    if (body == null) {
        BackHandler(onBack=dismiss)
        LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    CinemaSheet(document,dismiss) {
        if (body.isEmpty()) Text("文档无法读取，请核对安装包。") else {
            val list = rememberLazyListState()
            val focus = remember { FocusRequester() }
            val scope = rememberCoroutineScope()
            val tv = LocalLayout.current.tv
            val remote = if (!tv) Modifier else Modifier.focusRequester(focus).onPreviewKeyEvent {
                val down = when (it.nativeKeyEvent.keyCode) {
                    KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> true
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_PAGE_UP -> false
                    else -> return@onPreviewKeyEvent false
                }
                if (!down && !list.canScrollBackward) return@onPreviewKeyEvent false
                if (it.type==KeyEventType.KeyDown) {
                    val distance = list.layoutInfo.viewportSize.height * (if (down) .70f else -.70f)
                    scope.launch { list.scrollBy(distance) }
                }
                true
            }.focusRing(controlRadius).focusable()
            LaunchedEffect(tv,focus) {
                if (tv) { withFrameNanos { }; focus.requestFocus() }
            }
            LazyColumn(Modifier.fillMaxWidth().weight(1f,false).testTag("legal-text").then(remote),
                state=list,contentPadding=PaddingValues(8.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                items(body.size) { i ->
                    val p = body[i]
                    if (p.trimStart().startsWith("## ")) Text(p.trim().removePrefix("## "),style=typography.titleMedium)
                    else Text(p.trim(),style=typography.bodyMedium)
                }
            }
        }
    }
}
