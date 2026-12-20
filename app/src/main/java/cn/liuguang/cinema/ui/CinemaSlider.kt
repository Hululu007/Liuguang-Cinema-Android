package cn.liuguang.cinema.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/** The hit area and thumb slot never change size. Only paint grows on contact. */
internal val railThumbSlot = 30.dp
internal enum class RailUse(val track: Float,val thumb: Float) {
    Preference(5f,18f), Playback(4f,14f)
}

internal fun railFraction(value: Float,range: ClosedFloatingPointRange<Float>): Float {
    val width = range.endInclusive - range.start
    if (!value.isFinite() || !width.isFinite() || width <= 0f) return 0f
    return ((value-range.start)/width).coerceIn(0f,1f)
}

internal fun railNumber(value: Float, decimals: Int = 2): String {
    val count = decimals.coerceIn(0,3)
    val factor = when (count) { 0 -> 1; 1 -> 10; 2 -> 100; else -> 1000 }
    val scaled = (value*factor).roundToInt()
    val whole = kotlin.math.abs(scaled)/factor
    val part = kotlin.math.abs(scaled)%factor
    return (if (scaled < 0) "-" else "") + whole +
        if (part == 0) "" else "."+part.toString().padStart(count,'0').trimEnd('0')
}

internal fun DrawScope.railMark(at: Float,color: Color) {
    if (at !in 0f..1f) return
    val x = size.width*at
    val half = 4.dp.toPx()
    drawLine(color,Offset(x,center.y-half),Offset(x,center.y+half),1.6.dp.toPx(),StrokeCap.Round)
}

/** Material can finish its drag coroutine on ACTION_CANCEL as well as UP.
 * Observe the real pointer lifetime before the inner slider, without consuming
 * it. D-pad and accessibility actions have no pointer and finish immediately. */
private class RailContact {
    var down = false
    var changed = false
    fun release() { down = false; changed = false }
}

private data class RailEvents(val contact: RailContact,val cancel: State<()->Unit>) :
    ModifierNodeElement<RailEventNode>() {
    override fun create() = RailEventNode(contact,cancel)
    override fun update(node: RailEventNode) { node.contact = contact; node.cancel = cancel }
}

private class RailEventNode(var contact: RailContact,var cancel: State<()->Unit>) :
    Modifier.Node(), PointerInputModifierNode {
    override fun onPointerEvent(pointerEvent: PointerEvent,pass: PointerEventPass,bounds: IntSize) {
        if (pass != PointerEventPass.Initial) return
        if (pointerEvent.changes.any { it.changedToDownIgnoreConsumed() }) contact.down = true
        if (contact.down && pointerEvent.changes.none { it.pressed }) contact.release()
    }

    override fun onCancelPointerInput() {
        if (contact.down && contact.changed) cancel.value()
        contact.release()
    }
}

/** Material owns keyboard, pointer tracking and accessibility actions.
 * Value is continuous. Do not spring the playhead or quantize the drag to +/- steps. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun CinemaSlider(
    value: Float, range: ClosedFloatingPointRange<Float>, label: String, description: String,
    onChange: (Float)->Unit, onFinish: ()->Unit, modifier: Modifier = Modifier,
    use: RailUse = RailUse.Preference, enabled: Boolean = true, buffered: Float = 0f,
    highlighted: Boolean = false, onCancel: ()->Unit = {}, marks: (DrawScope.()->Unit)? = null
) {
    val contact = remember { RailContact() }
    val cancel = rememberUpdatedState(onCancel)
    val change by rememberUpdatedState(onChange)
    val finish by rememberUpdatedState(onFinish)
    val interaction = remember { MutableInteractionSource() }
    val dragged by interaction.collectIsDraggedAsState()
    val pressed by interaction.collectIsPressedAsState()
    val direct = enabled && (dragged || pressed || highlighted)
    val motion = animateFloatAsState(if (direct) 1f else 0f,
        tween(if (LocalLayout.current.reduce) 0 else if (direct) 80 else 105,easing=panelEase),
        label="滑块触感")
    val media = use == RailUse.Playback
    val sky = LocalDaylight.current
    val base = if (media) Color.White.copy(.27f) else palette.onSurface.copy(if (sky.light) .14f else .21f)
    val accent = if (media) sky.lightTrack else sky.mark
    val end = if (media) sky.brightTrack else lerp(accent,sky.link,.18f)
    val fill = remember(accent,end) { Brush.horizontalGradient(listOf(accent,end)) }
    val alpha = if (enabled) 1f else .45f
    val fraction = railFraction(value,range)
    val zero = if (range.start < 0f && range.endInclusive > 0f) railFraction(0f,range) else 0f
    val manager = LocalFocusManager.current
    val remote = if (media || !LocalLayout.current.tv) Modifier else Modifier.onPreviewKeyEvent {
        val direction = when (it.key) {
            Key.DirectionUp -> FocusDirection.Up
            Key.DirectionDown -> FocusDirection.Down
            else -> return@onPreviewKeyEvent false
        }
        // UP and DOWN navigate between settings. Material otherwise changes
        // the current slider, trapping remotes in subtitle and comment panels.
        if (it.type == KeyEventType.KeyDown) manager.moveFocus(direction)
        true
    }
    Slider(value = if (value.isFinite()) value.coerceIn(range) else range.start,
        onValueChange = { next ->
            if (next.isFinite()) {
                if (contact.down) contact.changed = true
                change(next.coerceIn(range))
            }
        },
        modifier = modifier.then(remote).heightIn(min=48.dp).focusRing(glassPill,stationary=true)
            .then(RailEvents(contact,cancel))
            .interactiveFrames(direct && LocalInteractiveFrames.current)
            .semantics {
            contentDescription = label
            stateDescription = description
        },
        enabled = enabled, valueRange = range, steps = 0, interactionSource = interaction,
        onValueChangeFinished = { if (!contact.down) finish() },
        thumb = {
            Canvas(Modifier.size(railThumbSlot)) {
                val amount = motion.value
                val r = (use.thumb*.5f + amount*2f).dp.toPx()
                val edge = (if (media) 1.55f else 1.85f).dp.toPx()
                drawCircle(accent.copy(alpha=(.08f+.14f*amount)*alpha),r+(2.3f+amount*1.7f).dp.toPx())
                drawCircle(ink.copy(.14f*alpha),r+1.dp.toPx(),center+Offset(0f,1.dp.toPx()))
                drawCircle(if (media) pearl else Color.White,r,alpha=alpha)
                drawCircle(accent,r-edge/2,alpha=alpha,style=Stroke(edge))
                if (!media) drawCircle(accent,(2.3f+.5f*amount).dp.toPx(),alpha=alpha)
            }
        },
        track = {
            Canvas(Modifier.fillMaxWidth().height(18.dp)) {
                val h = (use.track + motion.value*1.65f).dp.toPx()
                // The parent places the thumb relatively. Mirror all painted geometry
                // together, including buffered ranges and the signed offset's zero.
                scale(if (layoutDirection == LayoutDirection.Rtl) -1f else 1f,1f,center) {
                    fun at(v: Float) = Offset(size.width*v,center.y)
                    if (media) drawLine(ink.copy(.58f),at(0f),at(1f),h+2.dp.toPx(),StrokeCap.Round)
                    drawLine(base,at(0f),at(1f),h,StrokeCap.Round,alpha=alpha)
                    if (media && buffered > 0f) drawLine(Color.White.copy(.41f),
                        at(0f),at(buffered.coerceAtMost(1f)),h,StrokeCap.Round,alpha=alpha)
                    if (fraction != zero) drawLine(fill,at(zero),at(fraction),h,StrokeCap.Round,alpha=alpha)
                    if (zero > 0f) railMark(zero,accent.copy(.66f))
                    marks?.invoke(this)
                }
            }
        })
}

/** Dragging updates one small preview. A completed gesture writes exactly once.
 * The two buttons are fine adjustments, independent from the track resolution. */
@Composable internal fun SettingRail(
    label: String, value: Float, range: ClosedFloatingPointRange<Float>, nudge: Float, tag: String,
    display: (Float)->String, preview: (@Composable (Float)->Unit)? = null,
    onDraft: ((Float?)->Unit)? = null, commit: (Float)->Unit
) {
    var draft by remember(value) { mutableStateOf<Float?>(null) }
    val current = draft ?: value
    val description = display(current)
    fun apply(next: Float) {
        draft = null
        onDraft?.invoke(null)
        val bounded = next.coerceIn(range)
        if (bounded != value) commit(bounded)
    }
    Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,
            horizontalArrangement=Arrangement.spacedBy(10.dp)) {
            Text(label,Modifier.weight(1f),style=typography.titleMedium)
            Text(description,style=typography.labelLarge.copy(fontFeatureSettings="tnum"),
                color=palette.secondary,fontWeight=FontWeight.Bold)
        }
        preview?.invoke(current)
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
            IconButton({ apply(current-nudge) },Modifier.size(48.dp).focusRing(),enabled=current>range.start) {
                Icon(Icons.Outlined.Remove,"减小$label",Modifier.size(20.dp))
            }
            CinemaSlider(current,range,label,description,{ draft=it; onDraft?.invoke(it) },{ draft?.let(::apply) },
                Modifier.weight(1f).testTag(tag),onCancel={ draft=null; onDraft?.invoke(null) })
            IconButton({ apply(current+nudge) },Modifier.size(48.dp).focusRing(),enabled=current<range.endInclusive) {
                Icon(Icons.Outlined.Add,"增大$label",Modifier.size(20.dp))
            }
        }
    }
}
