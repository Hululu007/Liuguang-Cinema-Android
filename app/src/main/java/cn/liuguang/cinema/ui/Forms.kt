package cn.liuguang.cinema.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import cn.liuguang.cinema.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

@Composable fun Field(label: String, value: String, modifier: Modifier = Modifier, secret: Boolean = false,
                      lines: Int = 1, limit: Int = 4096, number: Boolean = false, decimal: Boolean = false,
                      paste: Boolean = false, edit: (String) -> Unit) {
    var show by remember { mutableStateOf(false) }
    OutlinedTextField(value, { raw ->
        val input = when {
            decimal -> raw.replace(',', '.').takeIf { it.matches(Regex("[0-9]{0,5}([.][0-9]{0,2})?")) } ?: value
            number -> raw.filter(Char::isDigit)
            else -> raw
        }
        edit(input.take(limit))
    }, modifier.fillMaxWidth().opticalTouch(controlRadius,Optic.Control,false),
        label = { Text(label) }, singleLine = lines == 1, minLines = lines,
        visualTransformation = if (secret && !show) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = when {
            secret -> KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false)
            decimal -> KeyboardOptions(keyboardType = KeyboardType.Decimal)
            number -> KeyboardOptions(keyboardType = KeyboardType.Number)
            else -> KeyboardOptions.Default
        },
        trailingIcon = if (!secret) null else ({ Tool(if (show) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
            if (show) "隐藏" else "显示") { show = !show } }), shape = controlRadius)
}

/** The dialog can be composed before Android routes remote keys to its window.
 * Focus once on entry, never again when returning from the input method. */
@Composable internal fun TvInitialFocus(initial: FocusRequester, vararg keys: Any?) {
    val window = androidx.compose.ui.platform.LocalWindowInfo.current
    LaunchedEffect(initial,window,*keys) {
        snapshotFlow { window.isWindowFocused }.first { it }
        runCatching { initial.requestFocus() }
    }
}

@Composable private fun SheetClose(dismiss: () -> Unit, requester: FocusRequester? = null) {
    if (LocalLayout.current.tv) {
        val own = remember { FocusRequester() }
        val target = requester ?: own
        Box(Modifier.focusRequester(target)) { Tool(Icons.Outlined.Close,"关闭",dismiss) }
        if (requester == null) TvInitialFocus(target)
    } else Tool(Icons.Outlined.Close,"关闭",dismiss)
}

// A choice commits once, then stays composed until the sheet has finished hiding.
internal val LocalSheetSubmit = staticCompositionLocalOf<((() -> Unit) -> Unit)?> { null }

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun CinemaSheet(title: String, dismiss: () -> Unit, focusClose: Boolean = false,
                                     content: @Composable ColumnScope.() -> Unit) {
    val layout = LocalLayout.current
    if(layout.rail) {
        val reduce = layout.reduce
        val scope = rememberCoroutineScope()
        val enter = remember { Animatable(if (reduce) 1f else 0f) }
        var closing by remember { mutableStateOf(false) }
        val initial = remember { FocusRequester() }
        LaunchedEffect(Unit) {
            if (!reduce) enter.animateTo(1f, tween(230, easing = pageEase))
        }
        val close: () -> Unit = {
            if (!closing) {
                closing = true
                if (reduce) dismiss() else scope.launch {
                    try { enter.animateTo(0f, tween(180, easing = returnEase)) } finally { dismiss() }
                }
            }
        }
        if (layout.tv) TvInitialFocus(initial)
        Dialog(onDismissRequest=close,properties=androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth=false,decorFitsSystemWindows=false)) {
            Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing).imePadding().padding(horizontal=26.dp,vertical=18.dp)
                .widthIn(max=if(layout.tv) 694.dp else 620.dp).fillMaxWidth()
                .graphicsLayer {
                    val v = enter.value
                    alpha = v
                    val s = .94f + .06f * v
                    scaleX = s; scaleY = s
                    translationY = (1f - v) * 14.dp.toPx()
                }
                .clip(largeRadius).glass(largeRadius,Optic.Standard,LocalDaylight.current.unifiedHeaderSurface.copy(.96f)).padding(18.dp),
                verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    Text(title,Modifier.weight(1f),style=typography.titleLarge,fontWeight=FontWeight.Bold)
                    if (focusClose) SheetClose(close, initial)
                    else if (layout.tv) Box(Modifier.focusRequester(initial)) { Tool(Icons.Outlined.Close,"关闭",close) }
                    else Tool(Icons.Outlined.Close,"关闭",close)
                }
                content()
            }
        }
        return
    }
    val reduce = layout.reduce
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val shape = RoundedCornerShape(topStart = 28.dp,topEnd = 28.dp)
    val scope = rememberCoroutineScope()
    var closing by remember { mutableStateOf(false) }
    val enter = remember { Animatable(if (reduce) 1f else 0f) }
    val initial = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        if (!reduce) enter.animateTo(1f, tween(230, easing = pageEase))
    }
    if (layout.tv) TvInitialFocus(initial)
    val submit: (() -> Unit) -> Unit = { commit ->
        if (!closing) {
            closing = true
            commit()
            if (reduce) dismiss()
            else scope.launch {
                try {
                    enter.animateTo(0f, tween(160, easing = returnEase))
                    sheet.hide()
                } finally {
                    if (!sheet.isVisible) dismiss() else {
                        closing = false
                        enter.snapTo(1f)
                    }
                }
            }
        }
    }
    ModalBottomSheet(onDismissRequest = {
        if (!closing) {
            closing = true
            if (reduce || !sheet.isVisible) dismiss()
            else scope.launch {
                try { enter.animateTo(0f, tween(160, easing = returnEase)) } finally { dismiss() }
            }
        }
    },sheetState = sheet, sheetMaxWidth = 640.dp,shape = shape,
        dragHandle = null, containerColor = Color.Transparent,contentColor = palette.onSurface,
        // Leave the clock over the scrim even when a long sheet fills the viewport.
        modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)),
        properties = ModalBottomSheetProperties(isAppearanceLightStatusBars = false,
            isAppearanceLightNavigationBars = LocalDaylight.current.light),
        contentWindowInsets = { WindowInsets(0) },
        scrimColor = Color(0x8206111b)) {
        Column(Modifier.fillMaxWidth().clip(shape).glass(shape,Optic.Standard,LocalDaylight.current.unifiedHeaderSurface.copy(.96f))
            .graphicsLayer {
                val v = enter.value
                alpha = v
                val s = .94f + .06f * v
                scaleX = s; scaleY = s
                translationY = (1f - v) * 10.dp.toPx()
            }
            .windowInsetsPadding(WindowInsets.safeDrawing.union(phoneBottom)
                .only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
            .imePadding().padding(horizontal = 18.dp).padding(bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.align(Alignment.CenterHorizontally).padding(top = 9.dp)
                .size(36.dp,4.dp).background(palette.outline.copy(.44f),glassPill))
            Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f),style = typography.titleLarge,fontWeight = FontWeight.Bold)
                if (layout.tv) Box(Modifier.focusRequester(initial)) { Tool(Icons.Outlined.Close,"关闭") { submit {} } }
                else Tool(Icons.Outlined.Close,"关闭") { submit {} }
            }
            CompositionLocalProvider(LocalSheetSubmit provides submit) { content() }
        }
    }
}

@Composable fun Form(title: String, dismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    if (!LocalLayout.current.rail && !LocalCinema.current) {
        CinemaSheet(title,dismiss) {
            FeedColumn(Modifier.fillMaxWidth().weight(1f,false),inside=Modifier.padding(bottom = 8.dp),tvBack=false,
                verticalArrangement = Arrangement.spacedBy(13.dp), content = content)
        }
        return
    }
    val formReduce = LocalLayout.current.reduce
    val formScope = rememberCoroutineScope()
    val formEnter = remember { Animatable(if (formReduce) 1f else 0f) }
    var formClosing by remember { mutableStateOf(false) }
    val formClose: () -> Unit = {
        if (!formClosing) {
            formClosing = true
            if (formReduce) dismiss() else formScope.launch {
                try { formEnter.animateTo(0f, tween(180, easing = returnEase)) } finally { dismiss() }
            }
        }
    }
    LaunchedEffect(Unit) { if (!formReduce) formEnter.animateTo(1f, tween(230, easing = pageEase)) }
    Dialog(onDismissRequest = formClose, properties = androidx.compose.ui.window.DialogProperties(decorFitsSystemWindows = false)) {
        Surface(
            modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing).imePadding().graphicsLayer {
                val v = formEnter.value
                alpha = v
                val s = .94f + .06f * v
                scaleX = s; scaleY = s
                translationY = (1f - v) * 12.dp.toPx()
            },
            shape = largeRadius, color = androidx.compose.ui.graphics.Color.Transparent, contentColor = palette.onSurface
        ) {
            FeedColumn(Modifier.fillMaxWidth().glass(largeRadius,tint = LocalDaylight.current.unifiedHeaderSurface.copy(.96f)),
                inside=Modifier.padding(18.dp),tvBack=false,
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(title, Modifier.weight(1f), style = typography.titleLarge)
                    SheetClose(formClose)
                }
                content()
            }
        }
    }
}
@Composable fun FormPage(model: CinemaModel, title: String, content: @Composable ColumnScope.() -> Unit) {
    val layout = LocalLayout.current
    Column(Modifier.fillMaxSize()) {
        Head(title, { model.back() })
        FeedColumn(Modifier.align(Alignment.CenterHorizontally).widthIn(max = 800.dp).fillMaxWidth().imePadding(),
            inside=Modifier.padding(horizontal = layout.edge, vertical = layout.gap),
            enabled=model.screen == remember(model) { model.screen },
            verticalArrangement = Arrangement.spacedBy(layout.gap)) {
            content()
            Spacer(Modifier.height(32.dp))
        }
    }
}
@Composable fun Buttons(content: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp), content = content)
}
