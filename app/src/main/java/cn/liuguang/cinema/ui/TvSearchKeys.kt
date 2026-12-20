package cn.liuguang.cinema.ui

import android.view.KeyEvent as NativeKey
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Backspace
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.first

private val keyLetters = listOf("", "0 · 1", "ABC", "DEF", "GHI", "JKL", "MNO", "PQRS", "TUV", "WXYZ")

/** Center selects the first letter. The others are a single direction away.
 * Positions are the same for remote buttons, touch and accessibility actions. */
internal fun tvKeyChoices(group: Int): Map<Int,String> {
    require(group in 1..9)
    if (group == 1) return mapOf(5 to "1",4 to "0",6 to " ",2 to "-",8 to "·")
    val letters = keyLetters[group]
    return mapOf(5 to letters[0].toString(),4 to letters[1].toString(),6 to letters[2].toString(),
        2 to group.toString(),8 to (letters.getOrNull(3)?.toString() ?: " "))
}

internal fun deleteTvLetter(value: String): String =
    if (value.isEmpty()) value else value.substring(0,value.offsetByCodePoints(value.length,-1))

@Stable internal class TvKeypad {
    val field = FocusRequester()
    val keys = List(10) { FocusRequester() }
    var typing by mutableStateOf(false)
    var restoreField = false
    fun dismissEditor() {
        restoreField = true
        typing = false
    }
    var group by mutableIntStateOf(0)
        private set
    var destination by mutableIntStateOf(0)
    fun open(number: Int) {
        if (number !in 1..9 || typing) return
        group = number
        destination = 5
    }
    fun close() {
        destination = group
        group = 0
    }

    fun handle(event: KeyEvent,append: (String)->Unit,erase: ()->Unit): Boolean {
        if (typing) return false
        val native = event.nativeKeyEvent
        val digit = when (native.keyCode) {
            in NativeKey.KEYCODE_0..NativeKey.KEYCODE_9 -> native.keyCode-NativeKey.KEYCODE_0
            in NativeKey.KEYCODE_NUMPAD_0..NativeKey.KEYCODE_NUMPAD_9 -> native.keyCode-NativeKey.KEYCODE_NUMPAD_0
            else -> -1
        }
        val down = event.type == KeyEventType.KeyDown
        when {
            event.key == Key.Search -> if (!down && !native.isCanceled) { close(); typing=true }
            digit > 0 -> if (down && native.repeatCount == 0) open(digit)
            digit == 0 -> if (down && native.repeatCount == 0) { close(); append("0") }
            native.keyCode == NativeKey.KEYCODE_DEL -> if (down) { close(); erase() }
            else -> return false
        }
        return true
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun TvSearchKeys(pad: TvKeypad,value: String,modifier: Modifier,
                                     focusChoices: () -> Unit,editable: Boolean,
                                     change: (String)->Unit,submit: ()->Unit) {
    val keyboard = LocalSoftwareKeyboardController.current
    val imeVisible = WindowInsets.isImeVisible
    val showing by rememberUpdatedState(imeVisible)
    val ime = WindowInsets.ime
    val density = LocalDensity.current
    val group = pad.group
    val expanded = group != 0
    val toRight = Modifier.onPreviewKeyEvent { event ->
        if (!editable || pad.typing || expanded || event.key != Key.DirectionRight || event.type != KeyEventType.KeyDown)
            false
        else { focusChoices(); true }
    }
    fun closeIme() {
        if (!editable || !pad.typing) return
        pad.dismissEditor()
        keyboard?.hide()
    }
    BackHandler(editable && (expanded || pad.typing)) {
        if (expanded) pad.close() else closeIme()
    }
    // Some remotes deliver Back before the first visible IME frame. Others
    // let the IME handle Back. Observe its whole transition while editing.
    LaunchedEffect(pad.typing,editable,ime,density) {
        if (!editable || !pad.typing) return@LaunchedEffect
        val visible = snapshotFlow { showing || ime.getBottom(density) > 0 }
        visible.first { it }
        visible.first { !it }
        closeIme()
    }
    LaunchedEffect(pad.typing,editable) {
        if (editable && pad.typing) {
            pad.field.requestFocus()
            keyboard?.show()
        }
    }
    LaunchedEffect(group,pad.destination,editable) {
        val target = pad.destination
        if (editable && !pad.typing && target in 1..9) {
            pad.keys[target].requestFocus()
            pad.destination = 0
        }
    }
    val choices = remember(group) { if (expanded) tvKeyChoices(group) else emptyMap() }
    val reduced = LocalLayout.current.reduce
    val reveal = remember(group) { Animatable(if (reduced || !expanded) 1f else 0f) }
    LaunchedEffect(reveal) { if (reveal.value < 1f) reveal.animateTo(1f,tween(125,easing=glide)) }
    val hint = "片名、演员或导演"
    BoxWithConstraints(modifier.testTag("tv-search-pad").glass(largeRadius,Optic.Standard)
        .padding(horizontal=12.dp,vertical=7.dp)) {
        val scale = LocalDensity.current.fontScale
        val narrow = maxWidth < 243.dp || scale > 1.2f
        val keyFill = palette.surfaceVariant.copy(alpha = .68f)
        val edge = palette.onSurface.copy(alpha = .105f)
        // Let the focus halo extend above the first row and below the last.
        // Vertical scrolling clips at its own bounds, so keep this inset inside it.
        val contentHeight = maxHeight-10.dp
        val compact = contentHeight < 370.dp
        val hideKeys = pad.typing && imeVisible && contentHeight < 297.dp
        val gap = if (compact) 7.dp else 10.dp
        val hintHeight = with(LocalDensity.current) { typography.bodySmall.lineHeight.toDp() }
        val helpWidth = maxWidth / scale
        val showHint = !compact || (contentHeight>=315.dp && helpWidth>=155.dp)
        val reserved = when {
            !compact -> 171.dp
            showHint -> 120.dp+gap+hintHeight
            else -> 138.dp
        }
        val keyHeight = ((contentHeight-reserved)/3).coerceIn(44.dp,86.dp)
        val digits = !expanded && maxWidth >= 212.dp && keyHeight / scale >= 44.dp
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical=5.dp),
            verticalArrangement=Arrangement.spacedBy(gap)) {
            if (pad.typing) QuickSearch(value,hint,Modifier.fillMaxWidth().focusRequester(pad.field)
                .tvRelease(pad,enabled=editable,beforeIme=true,accepts={ it == NativeKey.KEYCODE_BACK }) {
                    closeIme()
                },{
                pad.typing=false
                keyboard?.hide()
                submit()
            },confirmComposition=true,change=change)
            else Row(Modifier.fillMaxWidth().heightIn(min=if (compact) 46.dp else 52.dp)
                .testTag("tv-search-input").focusRequester(pad.field)
                .then(toRight).focusProperties { down=pad.keys[2]; canFocus=!expanded }
                .focusRing(radius).clip(radius).background(palette.surface.copy(.86f))
                .semantics { contentDescription=hint }
                .clickable(!expanded,onClickLabel="使用系统输入法",role=Role.Button) { pad.typing=true }
                .padding(horizontal=12.dp,vertical=8.dp),verticalAlignment=Alignment.CenterVertically,
                horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Outlined.Search,null,Modifier.size(21.dp),tint=palette.primary)
                Text(value.ifBlank { hint },Modifier.weight(1f),style=typography.bodyLarge,
                    color=if(value.isBlank()) palette.onSurfaceVariant else palette.onSurface,
                    maxLines=1,overflow=if (value.isBlank()) TextOverflow.Ellipsis else TextOverflow.StartEllipsis)
                if (!narrow) Icon(Icons.Outlined.Keyboard,"系统输入法",Modifier.size(21.dp),tint=palette.onSurfaceVariant)
            }
            if (hideKeys) {
                Text("用输入法确认，或返回使用九键",Modifier.padding(horizontal=9.dp,vertical=5.dp),
                    style=typography.bodySmall,color=palette.onSurfaceVariant)
                return@Column
            }
            Column(Modifier.fillMaxWidth().testTag(if (expanded) "tv-letters" else "tv-nine")
                .graphicsLayer {
                    val progress = reveal.value
                    scaleX = .91f+.09f*progress
                    scaleY = .91f+.09f*progress
                    if (expanded) {
                        translationX = (1f-progress)*((group-1)%3-1)*size.width*.08f
                        translationY = (1f-progress)*((group-1)/3-1)*size.height*.08f
                    }
                },verticalArrangement=Arrangement.spacedBy(gap)) {
                repeat(3) { row ->
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(gap)) {
                        for (number in row*3+1..row*3+3) {
                            val letter = choices[number]
                            val size = Modifier.weight(1f).height(keyHeight)
                            if (expanded && letter == null) {
                                Box(size,contentAlignment=Alignment.Center) {
                                    if (number==1) Text("返回",Modifier.clip(controlRadius).focusProperties { canFocus=false }
                                        .clickable(role=Role.Button) { pad.close() }.padding(8.dp),
                                        style=typography.labelMedium,color=palette.onSurfaceVariant)
                                }
                                continue
                            }
                            val label = if (letter==" ") "空格" else letter ?: keyLetters[number]
                            var focused by remember(number) { mutableStateOf(false) }
                            val center = expanded && number==5
                            val ink = when {
                                focused -> palette.onPrimary
                                center -> palette.onPrimaryContainer
                                else -> palette.onSurface
                            }
                            Box(size.testTag(if (expanded) "tv-letter-$label" else "tv-key-$number")
                                .focusRequester(pad.keys[number]).onFocusChanged { focused=it.isFocused }
                                .then(if (number%3==0) toRight else Modifier)
                                .focusProperties {
                                    if (expanded) {
                                        fun move(to: Int) = if (choices.containsKey(to)) pad.keys[to] else FocusRequester.Cancel
                                        left=move(number-1); right=move(number+1)
                                        up=move(number-3); down=move(number+3)
                                    } else {
                                        if (row==0) up=pad.field
                                    }
                                }
                                .focusRing(controlRadius).clip(controlRadius)
                                .background(when {
                                    focused -> palette.primary
                                    center -> palette.primaryContainer
                                    else -> keyFill
                                })
                                .border(1.dp,edge,controlRadius)
                                .clickable(role=Role.Button) {
                                    if (pad.typing) closeIme()
                                    if (letter == null) pad.open(number)
                                    else { pad.close(); change(value+letter) }
                                },contentAlignment=Alignment.Center) {
                                if (digits && number>1) Text(number.toString(),
                                    Modifier.align(Alignment.TopStart).padding(start=7.dp,top=3.dp),
                                    fontSize=11.sp,lineHeight=12.sp,color=if (focused) ink else palette.onSurfaceVariant)
                                Text(label,Modifier.padding(top=if (digits) 7.dp else 0.dp),
                                    fontSize=if (expanded) 20.sp else if (narrow || compact) 14.sp else 17.sp,
                                    fontWeight=FontWeight.SemiBold,maxLines=1,
                                    color=ink)
                            }
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(gap)) {
                for ((index,label) in listOf("删除","清空","搜索").withIndex()) {
                    val enabled = !expanded && (if (index==2) value.isNotBlank() else value.isNotEmpty())
                    val main = index == 2
                    var focused by remember { mutableStateOf(false) }
                    // Reserve the strongest fill for the current D-pad target.
                    val ink = when {
                        focused && enabled -> palette.onPrimary
                        main && enabled -> palette.onPrimaryContainer
                        enabled -> palette.onSurface
                        else -> palette.onSurface.copy(alpha=.48f)
                    }
                    Row(Modifier.weight(if (main) 1.25f else 1f).height(if (compact) 43.dp else 50.dp)
                        .testTag("tv-edit-$index").then(if (main) toRight else Modifier)
                        .onFocusChanged { focused=it.isFocused }.focusRing(controlRadius).clip(controlRadius)
                        .background(when {
                            focused && enabled -> palette.primary
                            main && enabled -> palette.primaryContainer
                            else -> keyFill
                        })
                        .border(1.dp,edge,controlRadius)
                        .clickable(enabled,role=Role.Button) {
                            when (index) {
                                0,1 -> {
                                    val next = if (index == 0) deleteTvLetter(value) else ""
                                    if (next.isEmpty() && !pad.typing) pad.field.requestFocus()
                                    change(next)
                                }
                                else -> { if (pad.typing) closeIme(); submit() }
                            }
                        },horizontalArrangement=Arrangement.Center,verticalAlignment=Alignment.CenterVertically) {
                        if (!narrow && (main || index==0)) {
                            Icon(if(main) Icons.Outlined.Search else Icons.AutoMirrored.Outlined.Backspace,
                                null,Modifier.size(16.dp),tint=ink)
                            Spacer(Modifier.width(4.dp))
                        }
                        Text(label,color=ink,style=typography.labelLarge,maxLines=1)
                    }
                }
            }
            if (showHint) {
                val help = when {
                    expanded -> "方向键选字，返回收起"
                    helpWidth >= 228.dp -> "输入框按确定打字 · 菜单键选站"
                    helpWidth >= 188.dp -> "输入框按确定 · 菜单选站"
                    else -> "输入框按确定打字"
                }
                Text(help,Modifier.align(Alignment.CenterHorizontally).testTag("tv-key-help"),
                    style=typography.bodySmall,color=palette.onSurfaceVariant,maxLines=1,overflow=TextOverflow.Ellipsis)
            }
        }
    }
}
