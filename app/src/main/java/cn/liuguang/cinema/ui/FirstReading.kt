package cn.liuguang.cinema.ui

import android.net.Uri
import android.os.SystemClock
import android.view.KeyEvent
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import cn.liuguang.cinema.platform.LegalAccess
import cn.liuguang.cinema.platform.LegalTexts
import cn.liuguang.cinema.platform.Reading
import kotlinx.coroutines.*

/** This surface deliberately has no CinemaModel, repository, image loader or network client. */
@Composable internal fun FirstReading(incoming: Uri?, close: () -> Unit, open: (directLaunch: Boolean) -> Unit) {
    val context = LocalContext.current
    val texts = remember { runCatching { LegalAccess.documents(context) }.getOrNull() }
    var stage by remember { mutableStateOf(runCatching { LegalAccess.stage(context) }.getOrDefault(Reading.Offline)) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var fromOffline by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun decide(page: Reading, accept: Boolean) {
        if (busy || page != stage) return
        busy = true
        scope.launch {
            try {
                val next = withContext(Dispatchers.IO) { LegalAccess.decide(context,page,accept) }
                failed = false
                if (next == Reading.Ready) open(!fromOffline) else stage = next
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true }
            finally { busy = false }
        }
    }
    val dark = isSystemInDarkTheme()
    val colors = if (dark) darkColorScheme(primary = Color(0xff85d8f6), onPrimary = Color(0xff003547),
        background = Color(0xff0c1721), surface = Color(0xff162431))
        else lightColorScheme(primary = Color(0xff005f83), background = Color(0xffeef5fa), surface = Color.White)
    MaterialTheme(colorScheme = colors) {
        Surface(Modifier.fillMaxSize(), color = colors.background) {
            when (stage) {
                Reading.Ready -> LaunchedEffect(Unit) { open(false) }
                Reading.Offline -> OfflineHome(incoming,texts != null,close) { page ->
                    fromOffline = true
                    failed = false
                    stage = page
                }
                else -> if (texts != null) key(stage) {
                    val page = stage
                    val notice = page == Reading.Notice
                    val back = {
                        if (!busy) {
                            if (fromOffline) stage = Reading.Offline else close()
                        }
                    }
                    ReadingDialog(notice,if (notice) texts.notice else texts.agreement,busy,failed,back,
                        { decide(page,false) },{ decide(page,true) })
                }
            }
        }
    }
}

/** Count only time when this particular dialog is drawn, resumed and focused. */
@Composable private fun remaining(): Int {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val visible = lifecycle.isAtLeast(Lifecycle.State.RESUMED) && LocalWindowInfo.current.isWindowFocused
    var elapsed by remember { mutableLongStateOf(0L) }
    LaunchedEffect(visible) {
        if (!visible) return@LaunchedEffect
        withFrameNanos { }
        val start = SystemClock.elapsedRealtime()
        val before = elapsed
        while (elapsed < LegalTexts.WAIT_MS) {
            delay(minOf(200,LegalTexts.WAIT_MS-elapsed))
            elapsed = before + SystemClock.elapsedRealtime() - start
        }
    }
    return LegalTexts.seconds(elapsed)
}

@Composable private fun ReadingDialog(notice: Boolean, text: String, busy: Boolean, failed: Boolean,
                                      back: () -> Unit, decline: () -> Unit, confirm: () -> Unit) {
    val tv = systemTelevision()
    val blocks = remember(text) { text.split("\n\n").filter { it.isNotBlank() && !it.startsWith("# ") } }
    Dialog(back,DialogProperties(dismissOnClickOutside=false,usePlatformDefaultWidth=false)) {
        val seconds = remaining()
        val list = rememberLazyListState()
        val focus = remember { FocusRequester() }
        val scope = rememberCoroutineScope()
        var focused by remember { mutableStateOf(false) }
        val remote = if (!tv) Modifier else Modifier.focusRequester(focus).onPreviewKeyEvent { event ->
            val down = when (event.nativeKeyEvent.keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN,KeyEvent.KEYCODE_PAGE_DOWN -> true
                KeyEvent.KEYCODE_DPAD_UP,KeyEvent.KEYCODE_PAGE_UP -> false
                else -> return@onPreviewKeyEvent false
            }
            if (down && !list.canScrollForward || !down && !list.canScrollBackward) return@onPreviewKeyEvent false
            if (event.type == KeyEventType.KeyDown) scope.launch {
                list.scrollBy(list.layoutInfo.viewportSize.height * (if (down) .66f else -.66f))
            }
            true
        }.onFocusChanged { focused = it.hasFocus }
            .border(2.dp,if (focused) palette.primary else Color.Transparent,controlRadius).focusable().padding(6.dp)
        LaunchedEffect(tv) { if (tv) { withFrameNanos { }; focus.requestFocus() } }
        Box(Modifier.fillMaxSize().safeDrawingPadding().padding(if (tv) 30.dp else 12.dp),contentAlignment=Alignment.Center) {
            Surface(Modifier.widthIn(max=700.dp).fillMaxWidth().heightIn(max=730.dp),
                shape=largeRadius,shadowElevation=6.dp) {
                Column(Modifier.padding(horizontal=18.dp,vertical=12.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment=Alignment.CenterVertically) {
                        Text(if (notice) "免责声明" else "用户协议",Modifier.weight(1f),style=typography.titleLarge,
                            fontWeight=FontWeight.SemiBold)
                        Text(if (notice) "1 / 2" else "2 / 2",color=palette.primary,style=typography.labelLarge)
                    }
                    HorizontalDivider()
                    FeedList(Modifier.fillMaxWidth().weight(1f,false),viewport=Modifier.testTag("reading-body").then(remote),
                        tvBack=false,television=tv,
                        state=list,contentPadding=PaddingValues(vertical=6.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                        items(blocks.size) { i ->
                            val section = blocks[i].trim()
                            if (section.startsWith("## ")) Text(section.drop(3),style=typography.titleMedium,
                                fontWeight=FontWeight.SemiBold,color=palette.primary)
                            else Text(section,style=if (tv) typography.bodyLarge else typography.bodyMedium)
                        }
                    }
                    HorizontalDivider()
                    if (failed) Text("选择未能保存，请检查可用存储空间后再试。",color=palette.error,style=typography.bodySmall)
                    if (!notice) Text("不同意时仍可离线播放本地文件和已下载媒体。",style=typography.bodySmall)
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp,Alignment.End)) {
                        if (!notice) OutlinedButton(decline,enabled=!busy,modifier=Modifier.testTag("reading-decline")) {
                            Text("不同意")
                        }
                        Button({ if (seconds == 0 && !busy) confirm() },enabled=seconds == 0 && !busy,
                            modifier=Modifier.testTag(if (notice) "reading-notice" else "reading-accept")) {
                            val label = if (notice) "已阅" else "同意"
                            Text(if (seconds > 0) "$label ($seconds)" else label)
                        }
                    }
                }
            }
        }
    }
}
