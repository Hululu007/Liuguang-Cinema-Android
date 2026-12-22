package cn.liuguang.cinema.ui

import androidx.core.graphics.toColorInt

import android.app.ActivityManager
import android.content.*
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.PowerManager
import androidx.compose.animation.core.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch
import org.json.JSONObject
import kotlin.math.*

internal enum class Optic(val ambient: Float, val gain: Float) {
    Standard(1f,1f), Cinema(.95f,1.04f), Rail(.74f,.86f), Card(.88f,.96f), Control(.92f,1.06f)
}

internal enum class OpticsFormFactor { Phone, Tablet, Foldable, Tv }

/** Form-factor calibrated optical lighting parameters for Phone, Tablet, Foldable and TV. */
internal data class OpticsDeviceSpec(
    val formFactor: OpticsFormFactor,
    val specularGain: Float,
    val ambientRadiusScale: Float,
    val rimGain: Float,
    val causticGain: Float,
    val tiltGain: Float,
    val tiltDamping: Float,
    val pressScaleFactor: Float,
    val focusSpotlight: Float,
    val hoverEnabled: Boolean,
    val creaseAttenuation: Float
) {
    companion object {
        fun forDevice(layout: Layout, fold: FoldOpticsState = FoldOpticsState()): OpticsDeviceSpec = when {
            layout.tv -> OpticsDeviceSpec(
                formFactor = OpticsFormFactor.Tv,
                specularGain = 1.08f,
                ambientRadiusScale = 1.38f,
                rimGain = 1.26f,
                causticGain = 1.22f,
                tiltGain = 0f,
                tiltDamping = 0f,
                pressScaleFactor = 0.65f,
                focusSpotlight = 1.28f,
                hoverEnabled = false,
                creaseAttenuation = 0f
            )
            fold.present -> OpticsDeviceSpec(
                formFactor = OpticsFormFactor.Foldable,
                specularGain = if (fold.halfOpened) 0.94f else 0.98f,
                ambientRadiusScale = if (fold.halfOpened) 1.15f else 1.24f,
                rimGain = if (fold.halfOpened) 1.12f else 1.02f,
                causticGain = if (fold.halfOpened) 0.92f else 1.0f,
                tiltGain = if (fold.halfOpened) 0.45f else 0.72f,
                tiltDamping = if (fold.halfOpened) 5.2f else 6.5f,
                pressScaleFactor = 0.86f,
                focusSpotlight = 0.96f,
                hoverEnabled = true,
                creaseAttenuation = if (fold.halfOpened) 0.48f else 0.28f
            )
            layout.tablet -> OpticsDeviceSpec(
                formFactor = OpticsFormFactor.Tablet,
                specularGain = 0.94f,
                ambientRadiusScale = 1.32f,
                rimGain = 0.96f,
                causticGain = 0.95f,
                tiltGain = 0.58f,
                tiltDamping = 5.5f,
                pressScaleFactor = 0.78f,
                focusSpotlight = 0.96f,
                hoverEnabled = true,
                creaseAttenuation = 0f
            )
            else -> OpticsDeviceSpec(
                formFactor = OpticsFormFactor.Phone,
                specularGain = if (layout.small) 0.98f else 1.04f,
                ambientRadiusScale = if (layout.small) 0.92f else 1.0f,
                rimGain = 1.05f,
                causticGain = 1.02f,
                tiltGain = if (layout.small) 0.85f else 1.0f,
                tiltDamping = 8.5f,
                pressScaleFactor = 1.0f,
                focusSpotlight = 0.85f,
                hoverEnabled = false,
                creaseAttenuation = 0f
            )
        }
    }
}

internal fun opticsCreaseFalloff(
    positionPx: Float,
    creaseStartPx: Float,
    creaseEndPx: Float,
    maxAttenuation: Float,
    falloffSpanPx: Float
): Float {
    if (maxAttenuation <= 0f || falloffSpanPx <= 0f) return 1f
    val distance = when {
        positionPx < creaseStartPx -> creaseStartPx - positionPx
        positionPx > creaseEndPx -> positionPx - creaseEndPx
        else -> 0f
    }
    if (distance >= falloffSpanPx) return 1f
    val t = (distance / falloffSpanPx).coerceIn(0f, 1f)
    val smooth = .5f - .5f * cos(t * PI.toFloat())
    return (1f - maxAttenuation * (1f - smooth)).coerceIn(0f, 1f)
}

internal val LocalOpticsSpec = staticCompositionLocalOf {
    OpticsDeviceSpec.forDevice(Layout(390.dp, 860.dp, cn.liuguang.cinema.data.LayoutMode.Phone, false, "中"))
}
internal data class Response(val hover: Float, val bend: Float, val ripple: Float, val enter: Int, val exit: Int)
internal val glide = CubicBezierEasing(.22f,1f,.36f,1f)
internal val releaseLight = CubicBezierEasing(.16f,1f,.30f,1f)

internal class Ramp(input: org.json.JSONArray) {
    val colors = IntArray(input.length()) { input.getString(it).substringAfter(' ').toColorInt() }
    val stops = FloatArray(input.length()) { input.getString(it).substringBefore(' ').toFloat() }
    fun linear(w: Float, h: Float) = LinearGradient(0f, 0f, w, h, colors, stops, Shader.TileMode.CLAMP)
    fun radial() = RadialGradient(0f, 0f, 1f, colors, stops, Shader.TileMode.CLAMP)
}

internal class GlassTokens(data: JSONObject) {
    val ramps = listOf("cinema","dark","light").associateWith { name ->
        val mode = data.getJSONObject(name)
        mode.keys().asSequence().associateWith { Ramp(mode.getJSONArray(it)) }
    }
    val profiles = Optic.entries.associateWith { profile ->
        with(data.getJSONObject("profiles").getJSONObject(profile.name)) {
            Response(getDouble("hover").toFloat(),getDouble("bend").toFloat(),getDouble("ripple").toFloat(),
                getInt("enterMs"),getInt("exitMs"))
        }
    }
}

internal data class GlassStyle(val tokens: GlassTokens, val light: Boolean, val glass: Color,
                               val enabled: Boolean, val dynamic: Boolean)
internal val LocalGlass = staticCompositionLocalOf<GlassStyle> { error("Glass theme missing") }
internal val LocalCinema = staticCompositionLocalOf { false }

@Composable internal fun rememberEconomyMode(): Boolean {
    val context = LocalContext.current
    val lowRam = remember { context.getSystemService(ActivityManager::class.java).isLowRamDevice }
    val power = remember { context.getSystemService(PowerManager::class.java) }
    var saving by remember { mutableStateOf(power.isPowerSaveMode) }
    DisposableEffect(context) {
        val observer = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { saving = power.isPowerSaveMode }
        }
        ContextCompat.registerReceiver(context, observer, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose { context.unregisterReceiver(observer) }
    }
    return lowRam || saving
}

// No backdrop capture or effects on a video surface. The fill and bevel share the desktop color stops.
@Composable internal fun Modifier.glass(shape: Shape = largeRadius, profile: Optic = Optic.Standard,
                                        tint: Color = Color.Unspecified): Modifier {
    val style = LocalGlass.current
    val sky = LocalDaylight.current
    val tilt = LocalTilt.current
    val spec = LocalOpticsSpec.current
    val chrome = profile == Optic.Rail || profile == Optic.Standard
    val glassControl = profile == Optic.Control && (!tint.isSpecified || tint.alpha < .80f)
    val baseAlpha = when (profile) {
        Optic.Rail -> if (style.light) .64f else .76f
        Optic.Standard -> if (style.light) .72f else .83f
        Optic.Card -> if (style.light) .77f else .87f
        Optic.Control -> if (style.light) .82f else .90f
        Optic.Cinema -> if (style.light) .72f else .84f
    }
    val base = if (tint.isSpecified) tint else if (profile == Optic.Cinema) Color(0xad080b12)
               else style.glass.copy(alpha = baseAlpha)
    val stroke = if (profile == Optic.Cinema) Color.White.copy(.10f) else palette.outlineVariant
    val mode = style.tokens.ramps.getValue(if (profile == Optic.Cinema) "cinema" else if (style.light) "light" else "dark")
    return drawWithCache {
        val outline = shape.createOutline(size, layoutDirection, this)
        val w = size.width.coerceAtLeast(1f)
        val h = size.height.coerceAtLeast(1f)
        val fill = ShaderBrush(mode.getValue("solarFill").linear(w,h))
        val edge = ShaderBrush(mode.getValue("solarBevel").linear(w,h))
        val line = Stroke(width = max(1f,.75.dp.toPx()))
        val bevel = Stroke(width = max(1f,1.05.dp.toPx()))
        val flare = Brush.radialGradient(listOf(Color.White,sky.tint.copy(.28f),Color.Transparent),
            center = Offset(w*.25f,0f),radius = w*.25f)
        onDrawBehind {
            drawOutline(outline, if (style.enabled) base else base.copy(alpha = 1f))
            if (style.enabled) {
                if (glassControl) drawOutline(outline,sky.chip,alpha = .43f)
                drawOutline(outline,fill,alpha = if (profile == Optic.Control && tint.isSpecified && tint.alpha > .98f) .22f else profile.ambient)
            }
            drawOutline(outline,stroke,style = line)
            if (style.enabled) {
                drawOutline(outline,if (profile == Optic.Cinema) edge else sky.edge,
                    alpha = (profile.ambient * spec.rimGain).coerceIn(0f, 1f),style = bevel)
                if (chrome) {
                    drawOutline(outline,sky.inner,(.48f * spec.rimGain).coerceIn(0f, .85f),style = line)
                    drawOutline(outline,sky.caustic,((if (profile == Optic.Rail) .46f else .22f) * spec.causticGain).coerceIn(0f, .85f),style = bevel)
                    if (profile == Optic.Rail && style.dynamic && spec.tiltGain > 0f) {
                        val angle = tilt.value
                        withTransform({
                            translate((.25f+angle.x*.23f*spec.tiltGain)*w,0f)
                            scale(1f,h/w * (1.6f + .75f*angle.y*spec.tiltGain),Offset.Zero)
                        }) {
                            drawRect(flare,alpha = ((if (style.light) .36f else .21f) * spec.tiltGain).coerceIn(0f, .55f),
                                size = androidx.compose.ui.geometry.Size(w*.5f,w*.25f))
                        }
                    }
                }
            }
        }
    }
}

// A touch changes only this control's draw phase. Reuse the shaders and transform their local matrices.
private class TouchLight {
    var point by mutableStateOf(Offset.Unspecified)
    var velocity by mutableStateOf(Offset.Zero)
    var hold by mutableStateOf(false)
    var drag by mutableStateOf(false)
    val opacity = Animatable(0f)
    val contact = Animatable(0f)
    val focusSweep = Animatable(0f)
}

internal fun opticsFresnel(cosine: Float): Float {
    val k = 1f - cosine.coerceIn(0f,1f)
    return .04258f + .95742f * k * k * k * k * k
}

@Composable internal fun Modifier.opticalTouch(shape: Shape, profile: Optic, focused: Boolean): Modifier {
    val style = LocalGlass.current
    if (!style.dynamic) return this
    val spec = LocalOpticsSpec.current
    val behavior = style.tokens.profiles.getValue(profile)
    val light = style.light && profile != Optic.Cinema
    val mode = style.tokens.ramps.getValue(if (profile == Optic.Cinema) "cinema" else if (light) "light" else "dark")
    val spot = remember(profile) { TouchLight() }
    val scope = rememberCoroutineScope()
    val hasFocus by rememberUpdatedState(focused)
    fun fade(inside: Boolean) {
        scope.launch {
            spot.opacity.animateTo(if (inside) behavior.hover else 0f,
                tween(if (inside) behavior.enter else behavior.exit, easing = if (inside) glide else releaseLight))
        }
    }
    LaunchedEffect(focused, spec.formFactor) {
        if (focused) {
            spot.point = Offset.Unspecified
            fade(true)
            if (spec.formFactor == OpticsFormFactor.Tv) {
                spot.focusSweep.snapTo(0f)
                spot.focusSweep.animateTo(1f, tween(280, easing = glide))
            }
        } else {
            if (spot.opacity.value > 0 && !spot.hold) fade(false)
            if (spec.formFactor == OpticsFormFactor.Tv) spot.focusSweep.snapTo(0f)
        }
    }
    return pointerInput(profile, spec.hoverEnabled) {
        awaitPointerEventScope {
            var origin = Offset.Zero
            var last = Offset.Zero
            var previous = 0L
            var active: PointerId? = null
            var hover = false
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val cursor = event.changes.firstOrNull { active == null || it.id == active } ?: continue
                val p = cursor.position
                val mouse = cursor.type == PointerType.Mouse || cursor.type == PointerType.Stylus
                val inside = p.x in 0f..size.width.toFloat() && p.y in 0f..size.height.toFloat()
                if (mouse && (event.type == PointerEventType.Enter || (spec.hoverEnabled && event.type == PointerEventType.Move && inside && !hover))) {
                    hover = true
                    fade(true)
                }
                if (cursor.changedToDownIgnoreConsumed()) {
                    active = cursor.id
                    spot.hold = true
                    origin = p
                    spot.drag = false
                    spot.velocity = Offset.Zero
                    fade(true)
                    scope.launch { spot.contact.animateTo(1f,tween(95,easing = glide)) }
                }
                if (cursor.changedToUpIgnoreConsumed() || event.type == PointerEventType.Exit || !inside && (hover || spot.hold)) {
                    if (!inside || event.type == PointerEventType.Exit || !mouse) hover = false
                    if (spot.hold) scope.launch { spot.contact.animateTo(0f,tween(190,easing = releaseLight)) }
                    spot.hold = false
                    spot.drag = false
                    active = null
                    fade(hover || hasFocus)
                } else if (spot.hold || hover) {
                    if (spot.hold && (p-origin).getDistance() > viewConfiguration.touchSlop) spot.drag = true
                    val dt = cursor.uptimeMillis - previous
                    if (dt in 1L..70L) spot.velocity = (p - last) * (12f / dt)
                    spot.point = p
                    last = p
                    previous = cursor.uptimeMillis
                }
                // Do not consume events. Scroll, seek, press and accessibility remain with the actual control.
            }
        }
    }.graphicsLayer {
        val scale = 1f - spot.contact.value * spec.pressScaleFactor * when (profile) {
            Optic.Control -> .032f
            Optic.Card -> .022f
            Optic.Rail -> .038f
            Optic.Cinema -> .024f
            Optic.Standard -> .012f
        }
        scaleX = scale
        scaleY = scale
    }.drawWithCache {
        val w = size.width.coerceAtLeast(1f)
        val h = size.height.coerceAtLeast(1f)
        val unit = density
        val radius = (max(w,h) * (if (light) .64f else .50f) * spec.ambientRadiusScale)
            .coerceIn(100f*unit, (if (light) 440f else 380f)*unit)
        val lens = (min(w,h) * if (light) .78f else .54f).coerceIn(30f*unit,(if (light) 148f else 100f)*unit)
        val rim = (min(w,h) * if (light) 1.04f else .90f).coerceIn(74f*unit,260f*unit)
        val span = (w * (if (light) .42f else .31f) * spec.ambientRadiusScale.coerceAtMost(1.25f)).coerceIn(40f*unit,210f*unit)
        val thickness = max(1f, (if (spec.formFactor == OpticsFormFactor.Tv) 1.75f else 1.4f) * unit)
        val outline = shape.createOutline(size,layoutDirection,this)
        val path = Path().apply { addOutline(outline) }.asAndroidPath()
        val ink = Paint(Paint.ANTI_ALIAS_FLAG)
        val matrix = Matrix()
        // Allocate the five gradients only for a control that is actually touched or focused.
        val shaders by lazy(LazyThreadSafetyMode.NONE) {
            listOf("transmission","lensCore","rim","caustic","bottomBounce").map { mode.getValue(it).radial() }
        }
        fun beam(canvas: android.graphics.Canvas, idx: Int, x: Float, y: Float, rx: Float, ry: Float, alpha: Float, edge: Boolean = false) {
            matrix.setScale(rx,ry)
            matrix.postTranslate(x,y)
            val shader = shaders[idx]
            shader.setLocalMatrix(matrix)
            ink.shader = shader
            ink.style = if (edge) Paint.Style.STROKE else Paint.Style.FILL
            ink.strokeWidth = thickness
            ink.alpha = (alpha * 255f).toInt().coerceIn(0,255)
            canvas.drawPath(path,ink)
        }
        onDrawWithContent {
            drawContent()
            val focusBoost = if (hasFocus && !spot.hold && spot.point == Offset.Unspecified) spec.focusSpotlight else 1f
            val foldSoften = 1f - spec.creaseAttenuation * 0.22f
            val power = (spot.opacity.value * profile.gain * spec.specularGain * focusBoost * foldSoften).coerceIn(0f, 1.35f)
            if (power <= .002f) return@onDrawWithContent
            val sweep = spot.focusSweep.value
            val defaultPoint = if (spec.formFactor == OpticsFormFactor.Tv)
                Offset(w * (.22f + .22f * sweep), h * (.22f + .08f * sweep))
            else Offset(w * .38f, h * .28f)
            val p = spot.point.takeIf { it.isSpecified } ?: defaultPoint
            val dx = p.x*2f/w - 1f
            val dy = p.y*2f/h - 1f
            val ci = .65f / sqrt(.4225f + dx*dx + dy*dy)
            val ct = sqrt(max(.01f,1f - (1f-ci*ci)/2.3104f))
            val bend = min(10f,(1f-ci/ct)*34f*behavior.bend * if (spot.drag) .72f else if (spot.hold) .86f else 1f) * unit
            val specular = opticsFresnel(ci)
            val press = spot.contact.value
            val r = radius * (if (spot.drag) 1.08f else 1f - .08f*press)
            val core = lens * (1f - .18f * press)
            val shift = (1f + 7f * specular)*unit
            val trail = spot.velocity.x.coerceIn(-unit*10,unit*10)
            val canvas = drawContext.canvas.nativeCanvas
            beam(canvas,0,p.x-dx*bend-trail,p.y-dy*bend,r,r*if (light) .94f else .86f,min(1f, power))
            beam(canvas,1,p.x,p.y,core*1.12f,core*.88f,min(1f, power*(.68f+behavior.ripple*press)))
            beam(canvas,2,p.x+dx*shift,p.y+dy*shift,rim,rim,min(1f, power*spec.rimGain*min(1f,.56f+2.95f*specular+.12f*press)),true)
            beam(canvas,3,p.x,.5f,span,unit*(if (light) 22 else 15),min(1f, power*spec.causticGain*(.28f+(1f-p.y/h)*.68f)),true)
            beam(canvas,4,w-(w-p.x)*.88f,h-1f,span*.8f,unit*(if (light) 18 else 13),min(1f, power*spec.causticGain*(.22f+p.y/h*.56f)),true)
        }
    }
}
