package cn.liuguang.cinema.ui

import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import androidx.core.graphics.toColorInt
import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import cn.liuguang.cinema.*
import cn.liuguang.cinema.R
import cn.liuguang.cinema.data.*
import coil3.compose.AsyncImage
import kotlinx.coroutines.launch
import org.json.JSONObject

data class Layout(val width: Dp, val height: Dp, val mode: LayoutMode, val reduce: Boolean, val size: String) {
    val tv get() = mode == LayoutMode.Tv
    val tablet get() = mode == LayoutMode.Tablet
    val small get() = mode == LayoutMode.Small
    val rail get() = (tv || tablet) && width >= 550.dp && height >= 360.dp
    val compactCatalog get() = !tv && (small || !rail && width >= 545.dp && height < 465.dp)
    val wide get() = rail && width >= 840.dp
    val twoPanes get() = tablet && width >= 840.dp && height >= 520.dp
    val safeTv get() = if (tv && rail) (width * .045f).coerceIn(24.dp,64.dp) else 0.dp
    val edge get() = when { small -> 12.dp; tv && rail -> 16.dp; wide -> 24.dp; rail -> 20.dp; else -> 16.dp }
    val gap get() = if (wide) 16.dp else if (small) 8.dp else 12.dp
    val minPoster get() = when (size) { "小" -> 104.dp; "大" -> 177.dp; else -> if (tv) 148.dp else 133.dp }
    fun columns(space: Dp, horizontal: Boolean = false) = ((space + gap) / ((if (horizontal) minPoster * 1.75f else minPoster) + gap)).toInt().coerceIn(1, 12)
}

val LocalLayout = staticCompositionLocalOf { Layout(390.dp, 860.dp, LayoutMode.Phone, false, "中") }
val LocalPositive = staticCompositionLocalOf { Color(0xff54e4b8) }
val LocalCanvas = staticCompositionLocalOf { Brush.verticalGradient(listOf(Color.Black, Color.Black)) as Brush }
val palette: ColorScheme @Composable get() = MaterialTheme.colorScheme
val typography: Typography @Composable get() = MaterialTheme.typography
val radius = RoundedCornerShape(14.dp)
val largeRadius = RoundedCornerShape(20.dp)
val controlRadius = RoundedCornerShape(12.dp)

@Composable internal fun Modifier.headerSurface(feather: Dp = 12.dp, divider: Boolean = false, alpha: Float = 1f): Modifier {
    val surface = LocalDaylight.current.unifiedHeaderSurface
    val line = palette.outlineVariant
    return drawBehind {
        drawRect(surface, alpha = alpha)
        if (feather > 0.dp) {
            val depth = feather.toPx()
            drawRect(
                Brush.verticalGradient(listOf(surface.copy(alpha = alpha * .80f), surface.copy(alpha = 0f))),
                topLeft = Offset(0f, size.height),
                size = Size(size.width, depth)
            )
        }
        if (divider) drawRect(
            line.copy(alpha = alpha * .55f),
            topLeft = Offset(0f, size.height - .5.dp.toPx()),
            size = Size(size.width, .5.dp.toPx())
        )
    }
}

@Composable internal fun Modifier.selectedPill(shape: Shape, selected: Boolean = true): Modifier {
    if (!selected) return this
    val sky = LocalDaylight.current
    val light = LocalGlass.current.light
    return glass(shape, Optic.Control, sky.choice.copy(alpha = if (light) .16f else .22f))
        .border(.75.dp, sky.choice.copy(alpha = if (light) .58f else .46f), shape)
}

@Composable internal fun systemTelevision(): Boolean {
    val context = LocalContext.current
    val config = LocalConfiguration.current
    val systemMode = config.uiMode and Configuration.UI_MODE_TYPE_MASK == Configuration.UI_MODE_TYPE_TELEVISION ||
        remember(context,config.uiMode) {
            (context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager)?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
        }
    val features = remember(context) { context.packageManager }
    val television = remember(features) {
        features.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
            features.hasSystemFeature(PackageManager.FEATURE_LEANBACK_ONLY) ||
            features.hasSystemFeature("android.hardware.type.television")
    }
    val noTouch = config.touchscreen == Configuration.TOUCHSCREEN_NOTOUCH &&
        !remember(features) { features.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN) }
    return LayoutMode.television(systemMode,television,noTouch,config.navigation == Configuration.NAVIGATION_DPAD)
}

@Composable
fun CinemaTheme(model: CinemaModel, content: @Composable () -> Unit) {
    val context = LocalContext.current
    val system = isSystemInDarkTheme()
    val theme = cn.liuguang.cinema.data.Appearance.resolve(
        model.appearance,model.systemLight,model.systemDark,system)
    val tokens = remember { context.assets.open("tokens.json").bufferedReader().use { JSONObject(it.readText()) } }
    val source = tokens.getJSONObject("themes").getJSONObject(theme)
    val sunlight = remember(theme) { Daylight(source,theme) }
    val optics = remember { GlassTokens(tokens.getJSONObject("optics")) }
    val economy = rememberEconomyMode()
    val color = source.getJSONObject("colors")
    fun c(key: String) = Color(color.getString(key).toColorInt())
    val dark = theme in setOf("classicDark", "summerNight")
    val highContrast = runCatching { Settings.Secure.getInt(context.contentResolver, "high_text_contrast_enabled", 0) == 1 }.getOrDefault(false)
    val colors = remember(theme,highContrast) {
        (if (dark) darkColorScheme() else lightColorScheme()).copy(
            primary = c("AccentFill"), onPrimary = c("AccentInk"), secondary = c("Link"), onSecondary = c("AppBackground"),
            primaryContainer = c("LinkSoft"), onPrimaryContainer = c("Link"), secondaryContainer = c("SurfaceHover"),
            onSecondaryContainer = c("PrimaryText"), background = c("AppBackground"), onBackground = c("PrimaryText"),
            surface = c("Surface"), surfaceVariant = c("SurfaceAlt"), onSurface = c("PrimaryText"),
            onSurfaceVariant = if (highContrast) c("PrimaryText") else c("SecondaryText"),
            surfaceContainer = c("Card"), surfaceContainerHigh = c("SurfaceElevated"), surfaceContainerHighest = c("SurfaceHover"),
            surfaceContainerLow = c("Surface"), surfaceContainerLowest = c("AppBackground"), surfaceTint = Color.Transparent,
            outline = c("TertiaryText"), outlineVariant = c("Divider"), error = c("Danger"), tertiary = c("ActionRed")
        )
    }
    val gradient = remember(theme) { Brush.verticalGradient(*source.objects("canvasGradient").map { it.getDouble("offset").toFloat() to Color(it.text("color").toColorInt()) }.toTypedArray()) }
    val television = systemTelevision()
    val tv = model.layoutMode == LayoutMode.Tv || model.layoutMode == LayoutMode.Auto && television
    val density = LocalDensity.current
    val font = remember(model.textScale, density) { Density(density.density, density.fontScale * model.textScale) }
    val systemReduce = runCatching { Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }.getOrDefault(false)
    val fonts = rememberSceneFonts(model)
    val isPlayer = model.showing(cn.liuguang.cinema.Screen.Player)
    val styles = remember(tv,fonts,isPlayer) {
        fun style(n: Int, h: Int, weight: FontWeight = FontWeight.Normal) = TextStyle(
            fontFamily = fonts.family(when { isPlayer -> "player"; n >= 20 -> "title"; else -> "body" }),
            fontSize = (n + if (tv) 2 else 0).sp,
            lineHeight = (h + if (tv) 2 else 0).sp, fontWeight = weight, letterSpacing = 0.sp)
        Typography(displayLarge = style(48,56), displayMedium = style(40,48),displaySmall = style(34,42),
            headlineLarge = style(30,40,FontWeight.Bold), headlineMedium = style(26,34,FontWeight.Bold),
            headlineSmall = style(22,30,FontWeight.Bold), titleSmall = style(15,22,FontWeight.Medium), labelSmall = style(12,18),
            titleLarge = style(20,28,FontWeight.Bold), titleMedium = style(16,24,FontWeight.SemiBold),
            bodyLarge = style(16,24), bodyMedium = style(15,22), bodySmall = style(14,20),
            labelLarge = style(16,24,FontWeight.SemiBold), labelMedium = style(14,20,FontWeight.Medium))
    }
    val interactive = rememberInteractiveFrames(!tv && !economy,isPlayer)
    MaterialTheme(colorScheme = colors, typography = styles) {
        BoxWithConstraints(Modifier.fillMaxSize().interactiveFrames(interactive && !isPlayer).background(gradient)) {
            val mode = model.layoutMode.resolve(maxWidth.value,maxHeight.value,television,font.fontScale)
            val layout = Layout(maxWidth, maxHeight, mode, model.reduced || systemReduce, model.zoom)
            val foldOptics = rememberFoldOptics(layout.tv)
            val opticsSpec = remember(layout.mode, foldOptics) { OpticsDeviceSpec.forDevice(layout, foldOptics) }
            val enabled = !highContrast && model.optics != "off"
            val glass = GlassStyle(optics, !dark, c("Glass"), enabled, enabled && !layout.reduce && !economy && model.optics == "auto")
            val movable = model.tilt && glass.dynamic && opticsSpec.tiltGain > 0f && !isPlayer && model.ready
            val tilt = rememberTilt(movable, opticsSpec.tiltDamping.coerceAtLeast(2f))
            CompositionLocalProvider(LocalLayout provides layout, LocalDensity provides font, LocalGlass provides glass,
                LocalFoldOptics provides foldOptics, LocalOpticsSpec provides opticsSpec,
                LocalInteractiveFrames provides interactive,
                LocalDaylight provides sunlight, LocalThemeTokens provides tokens.getJSONObject("themes"),
                LocalTilt provides tilt, LocalFonts provides fonts,
                LocalPositive provides c("Positive"), LocalCanvas provides gradient, LocalContentColor provides colors.onSurface) {
                if (!isPlayer) DaylightCanvas(highContrast,movable)
                content()
            }
        }
    }
}

@Composable
internal fun Modifier.focusRing(shape: androidx.compose.ui.graphics.Shape = radius, profile: Optic = Optic.Control,
                                stationary: Boolean = false): Modifier {
    var ownsFocus by remember { mutableStateOf(false) }
    val layout = LocalLayout.current
    val day = LocalDaylight.current
    // Read the input mode consistently. A conditional CompositionLocal read
    // here can detach and restore the focus modifier on every keyboard frame.
    val touch = LocalInputModeManager.current.inputMode == androidx.compose.ui.input.InputMode.Touch
    val focused = ownsFocus && (layout.tv || !touch)
    val kind = if (LocalCinema.current) Optic.Cinema else profile
    // Keyboard focus needs an outline everywhere. Allocate a zoom animation
    // only on TV, and never let it change the coordinates of a continuous control.
    val zoom = if (layout.tv && !layout.reduce && !stationary) {
        val scale = animateFloatAsState(
            if (!focused) 1f else if (profile == Optic.Card) 1.045f else 1.032f,
            androidx.compose.animation.core.spring(dampingRatio=.78f,stiffness=560f),label="焦点")
        Modifier.graphicsLayer { scaleX = scale.value; scaleY = scale.value }
    } else Modifier
    val outerColor = when {
        kind == Optic.Cinema -> pearl
        layout.tv -> if (day.light) palette.primary else day.brightTrack
        else -> palette.secondary
    }
    val tvGlow = if (layout.tv) {
        val halo by animateFloatAsState(
            if (focused) 1f else 0f,
            tween(if (layout.reduce) 0 else 160, easing = glide),
            label = "电视焦点光晕"
        )
        if (halo > 0.01f) {
            Modifier.zIndex(if (focused) 2f else 1f)
                .drawBehind {
                    val outline = shape.createOutline(size, layoutDirection, this)
                    drawOutline(outline, outerColor.copy(alpha = (if (day.light) 0.28f else 0.40f) * halo),
                        style = androidx.compose.ui.graphics.drawscope.Stroke(width = (7.dp * halo + 2.dp).toPx()))
                    drawOutline(outline, Color.Black.copy(alpha = 0.42f * halo),
                        style = androidx.compose.ui.graphics.drawscope.Stroke(width = 3.2.dp.toPx()))
                    drawOutline(outline, outerColor.copy(alpha = halo),
                        style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2.5.dp.toPx()))
                }
        } else Modifier
    } else if (focused) {
        Modifier.border(2.dp, outerColor, shape)
    } else Modifier
    val ring = this.onFocusChanged { ownsFocus = it.hasFocus }
        .then(if (focused && layout.tv) Modifier.zIndex(2f) else Modifier)
        .then(zoom)
        .then(tvGlow)
    return if (stationary || profile == Optic.Rail) ring else ring.opticalTouch(shape,kind,focused)
}

@Composable
fun Head(title: String, onBack: (() -> Unit)? = null, actions: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().headerSurface(feather = 10.dp, divider = true)
        .padding(horizontal = LocalLayout.current.edge, vertical = 8.dp).heightIn(min = 52.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (onBack != null) Tool(Icons.AutoMirrored.Outlined.ArrowBack, "返回", onBack)
        else if (title == "流光影院") Image(painterResource(R.drawable.app_icon), null, Modifier.size(38.dp))
        Text(title, Modifier.weight(1f), style = typography.headlineMedium, overflow = TextOverflow.Ellipsis, maxLines = 1)
        actions()
    }
}
@Composable fun Tool(icon: ImageVector, label: String, action: () -> Unit) =
    Tool(icon,label,null,Modifier,action)

@Composable internal fun Tool(icon: ImageVector, label: String, modifier: Modifier, action: () -> Unit) =
    Tool(icon,label,null,modifier,action)

@Composable internal fun Tool(icon: ImageVector, label: String, origin: ScanAnchor?, modifier: Modifier = Modifier, action: () -> Unit) {
    IconButton(action, modifier.size(48.dp).focusRing(CircleShape)) {
        ScanSourceIcon(origin,icon,label,Modifier.size(25.dp))
    }
}
@Composable fun Action(title: String, icon: ImageVector? = null, primary: Boolean = false, enabled: Boolean = true,
                       modifier: Modifier = Modifier, onClick: () -> Unit) =
    Action(title,icon,primary,enabled,modifier,null,onClick)

@Composable internal fun Action(title: String,icon: ImageVector?,primary: Boolean,enabled: Boolean,
                               modifier: Modifier,origin: ScanAnchor?,onClick: () -> Unit) {
    val colors = if (primary) ButtonDefaults.buttonColors() else ButtonDefaults.buttonColors(
        containerColor = Color.Transparent, contentColor = palette.onSurface)
    Button(onClick, modifier.heightIn(min = 48.dp).focusRing(controlRadius).then(if (primary || !enabled) Modifier else Modifier.glass(controlRadius,Optic.Control,palette.surfaceVariant.copy(.80f))), enabled, shape = controlRadius,
        colors = colors, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 9.dp)) {
        if (icon != null) { ScanSourceIcon(origin,icon,null,Modifier.size(20.dp)); Spacer(Modifier.width(7.dp)) }
        Text(title, style = typography.labelLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable fun Section(title: String, modifier: Modifier = Modifier, action: String = "", onClick: () -> Unit = {}) {
    Row(modifier.fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), style = typography.titleLarge)
        if (action.isNotBlank()) TextButton(onClick, Modifier.focusRing()) { Text(action, color = palette.secondary) }
    }
}

@Composable fun Entry(title: String, subtitle: String, icon: ImageVector, action: () -> Unit) =
    Entry(title,subtitle,icon,null,action)

@Composable internal fun Entry(title: String, subtitle: String, icon: ImageVector, origin: ScanAnchor?, action: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).focusRing(stationary=true).clip(radius).menuAction(action)
        .padding(vertical = 10.dp, horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(40.dp).clip(controlRadius).background(palette.primaryContainer), contentAlignment = Alignment.Center) {
            ScanSourceIcon(origin,icon,null,tint = palette.secondary)
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = typography.titleMedium)
            if (subtitle.isNotEmpty()) Text(subtitle, style = typography.bodySmall, color = palette.onSurfaceVariant,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, tint = palette.onSurfaceVariant)
    }
}
@Composable fun Panel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.fillMaxWidth().clip(largeRadius).glass(largeRadius,Optic.Standard).padding(6.dp), content = content)
}

@Composable fun Toggle(title: String, hint: String = "", checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 58.dp).focusRing().clip(radius)
        .toggleable(checked,role=Role.Switch,onValueChange=onChange).padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, style = typography.titleMedium)
            if (hint.isNotEmpty()) Text(hint, style = typography.bodySmall, color = palette.onSurfaceVariant)
        }
        Switch(checked, null)
    }
}
@Composable fun Hint(text: String, action: String = "", onClick: () -> Unit = {}) {
    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(text, color = palette.onSurfaceVariant, style = typography.bodyMedium)
        if (action.isNotEmpty()) Action(action, onClick = onClick)
    }
}
@Composable fun Tag(label: String, selected: Boolean, onClick: () -> Unit) {
    Box(Modifier.heightIn(min = 48.dp).focusRing(RoundedCornerShape(18.dp)).clip(RoundedCornerShape(18.dp))
        .semantics { this.selected = selected }.pressFeedback().clickable(role = Role.Tab, onClick = onClick).padding(vertical = 5.dp), contentAlignment = Alignment.Center) {
        Row(Modifier.glass(RoundedCornerShape(18.dp), Optic.Control, if (selected) LocalDaylight.current.choice else palette.surfaceContainerHigh.copy(.68f))
            .padding(horizontal = 15.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (selected) { Icon(Icons.Outlined.Check, null, Modifier.size(16.dp), tint = LocalDaylight.current.onChoice); Spacer(Modifier.width(5.dp)) }
            Text(label, style = typography.labelMedium, color = if (selected) LocalDaylight.current.onChoice else palette.onSurface, maxLines = 1)
        }
    }
}
@Composable fun Tags(labels: List<String>, index: Int, onClick: (Int) -> Unit) =
    Tags(labels,index,Modifier,onClick)

@Composable internal fun Tags(labels: List<String>, index: Int, modifier: Modifier, onClick: (Int) -> Unit) {
    val state = androidx.compose.foundation.lazy.rememberLazyListState()
    LaunchedEffect(index) { if (index >= 0 && index < labels.size && state.layoutInfo.visibleItemsInfo.none { it.index == index }) state.scrollToItem(index) }
    LazyRow(modifier.fillMaxWidth(), state = state, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(labels.size) { i -> Tag(labels[i], i == index) { onClick(i) } }
    }
}
@Composable fun Scene(name: String, modifier: Modifier = Modifier) {
    AsyncImage("file:///android_asset/scenes/$name.svg", null, modifier, contentScale = ContentScale.Crop)
}
/** Builds a cached Coil ImageRequest with domain Referer, 403 fallback, and public-web SSRF enforcement. */
@Composable internal fun artworkModel(url: String, publicOnly: Boolean): Any? {
    val context = androidx.compose.ui.platform.LocalContext.current
    return remember(url, publicOnly) { CoverArt.request(context, url, publicOnly) }
}

@Composable fun Artwork(film: Film, wide: Boolean, modifier: Modifier = Modifier, edge: Boolean = false, alignment: Alignment = Alignment.Center) {
    val icon = film.directoryIcon
    if (icon != null && (!wide || film.wide.isEmpty())) {
        val context = androidx.compose.ui.platform.LocalContext.current
        val graphic = remember(icon,context) {
            coil3.request.ImageRequest.Builder(context).data(icon.bytes)
                .memoryCachePolicy(coil3.request.CachePolicy.DISABLED).diskCachePolicy(coil3.request.CachePolicy.DISABLED)
                .size(512,512).build()
        }
        AsyncImage(graphic,null,modifier.then(if (edge) Modifier else Modifier.clip(radius))
            .background(palette.surfaceVariant).padding(8.dp),alignment=alignment,contentScale=ContentScale.Fit)
        return
    }
    val fallback = listOf("coast", "grove", "lagoon", "metro", "orbit", "ridge")[Math.floorMod(film.name.hashCode(), 6)]
    val primaryRaw = if (wide) film.wide.ifBlank { film.picture } else film.picture.ifBlank { film.wide }
    val restricted = film.publicOnly || film.site == "widget"
    val candidates = remember(film.picture,film.wide,film.site,film.artHints,restricted,wide) {
        CoverArt.candidates(film,wide).map { it to it.key(restricted) }
    }
    val tile = if (film.site == "widget" && primaryRaw.startsWith("cinema:"))
        primaryRaw.substringAfter(':').toIntOrNull()?.takeIf { it in 0..8 } else null
    var attempt by remember(film.identity,candidates) { mutableIntStateOf(0) }
    var retry by remember(film.identity,candidates) { mutableIntStateOf(-1) }
    var retried by remember(film.identity,candidates) { mutableStateOf(false) }
    var doubanUrl by remember(film.identity,film.name,film.year,candidates) { mutableStateOf("") }
    var doubanFailed by remember(film.identity,film.name,film.year,candidates) { mutableStateOf(false) }
    // Once a cover is visible, failures on a neighbouring cell must not replace it.
    val selected = remember(film.identity,candidates,attempt) {
        (attempt until candidates.size).firstOrNull { !CoverArt.blocked(candidates[it].second) }
    }
    val waiting = selected == null && retry >= 0 && !retried
    val needsBackfill = tile == null && selected == null && doubanUrl.isEmpty() && !doubanFailed
    if (needsBackfill) LaunchedEffect(waiting,film.identity,film.name,film.year,candidates) {
        if (waiting) {
            // One delayed retry for a visible item after a brief network failure.
            // Leaving composition, switching sources or obtaining another image cancels it.
            kotlinx.coroutines.delay(1950)
            retried = true
            attempt = retry
        } else if (CinemaData.ready) {
            val resolved = CoverArt.doubanCover(film,CinemaData.vault)
            if (resolved.isNotEmpty()) doubanUrl = resolved else doubanFailed = true
        }
    }

    val usingDouban = selected == null && doubanUrl.isNotEmpty() && !doubanFailed
    val source = if (selected != null) candidates[selected].first
        else if (usingDouban) remember(doubanUrl) { CoverArt.parse(doubanUrl) } else null
    val sky = LocalDaylight.current
    val light = remember(sky,fallback) { CoverLight(sky,fallback.hashCode()) }

    Box(modifier.then(if (edge) Modifier else Modifier.clip(radius)).background(palette.surfaceVariant)) {
        if (tile != null) {
            CinemaArtwork(tile, wide, Modifier.fillMaxSize(), alignment)
        } else if (source == null) {
            if (waiting || needsBackfill) androidx.compose.foundation.Image(light,null,Modifier.fillMaxSize(),contentScale=ContentScale.FillBounds)
            else Scene(fallback, Modifier.fillMaxSize())
        } else {
            val publicOnly = usingDouban || restricted
            val context = LocalContext.current
            val model = remember(context,source,publicOnly) { CoverArt.request(context,source,publicOnly) }
            if (model == null) {
                Scene(fallback, Modifier.fillMaxSize())
            } else {
                AsyncImage(
                    model = model,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                    alignment = alignment,
                    placeholder = light,
                    error = light,
                    fallback = light,
                    onError = {
                        val error = it.result.throwable
                        if (error !is kotlinx.coroutines.CancellationException) {
                            val transient = CoverArt.artworkFailed(source.key(publicOnly),error)
                            if (usingDouban) doubanFailed = true
                            else if (selected != null) {
                                if (transient && !retried && retry < 0) retry = selected
                                attempt = selected+1
                            }
                        }
                    }
                )
            }
        }
    }
}
@Composable fun Poster(film: Film, modifier: Modifier = Modifier, wide: Boolean = false, progress: Float = 0f,
                       site: String = "", onClick: () -> Unit) {
    Column(modifier.focusRing(radius,Optic.Card).clip(radius).menuAction(onClick)) {
        Box(Modifier.fillMaxWidth().aspectRatio(if (wide) 16f / 9f else 2f / 3f).clip(radius)
            .border(.8.dp, palette.onSurface.copy(alpha = .08f), radius)) {
            Artwork(film, wide, Modifier.fillMaxSize())
            if (film.remark.isNotEmpty()) Box(Modifier.align(Alignment.BottomEnd).padding(7.dp)
                .clip(glassPill).background(Color(0xff08151d).copy(alpha = .64f))
                .border(.75.dp, Color.White.copy(alpha = .16f), glassPill)
                .padding(horizontal = 8.dp, vertical = 3.dp)) {
                Text(film.remark, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis, style = typography.labelSmall)
            }
            if (progress > 0f) LinearProgressIndicator({ progress }, Modifier.fillMaxWidth().height(4.dp).align(Alignment.BottomCenter),
                color = palette.tertiary, trackColor = Color.Black.copy(alpha = .46f))
        }
        Text(film.name, Modifier.padding(top = 8.dp), style = typography.titleMedium, fontFamily = LocalFonts.current.family("poster"),
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (site.isNotEmpty()) Text(site, style = typography.bodySmall, color = palette.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
@Composable fun Hero(film: Film, modifier: Modifier = Modifier, action: String = "查看详情", onClick: () -> Unit) {
    Box(modifier.fillMaxWidth().height(206.dp).focusRing(largeRadius,Optic.Card).clip(largeRadius).menuAction(onClick)) {
        Artwork(film, true, Modifier.fillMaxSize())
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = .86f)))))
        Column(Modifier.align(Alignment.BottomStart).padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(film.name, color = Color.White, style = typography.headlineLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (film.subtitle.isNotEmpty()) Text(film.subtitle, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.PlayCircle, null, tint = Color.White)
                Text(action, Modifier.padding(start = 6.dp), color = Color.White, style = typography.titleMedium)
            }
        }
    }
}

@Composable fun Confirm(title: String, text: String, approve: String, dismiss: () -> Unit, yes: () -> Unit) {
    val layout = LocalLayout.current
    val reduce = layout.reduce
    val scope = rememberCoroutineScope()
    val enter = remember { Animatable(if (reduce) 1f else 0f) }
    var closing by remember { mutableStateOf(false) }
    val initial = remember { FocusRequester() }
    val finish: (() -> Unit) -> Unit = { action ->
        if (!closing) {
            closing = true
            if (reduce) action() else scope.launch {
                try { enter.animateTo(0f, tween(170, easing = returnEase)) } finally { action() }
            }
        }
    }
    LaunchedEffect(Unit) { if (!reduce) enter.animateTo(1f, tween(220, easing = pageEase)) }
    if (layout.tv) TvInitialFocus(initial)
    androidx.compose.ui.window.Dialog(
        onDismissRequest = { finish(dismiss) },
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        Column(
            Modifier.windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = 24.dp, vertical = 18.dp)
                .widthIn(max = 420.dp)
                .fillMaxWidth()
                .graphicsLayer {
                    val v = enter.value
                    alpha = v
                    val s = .94f + .06f * v
                    scaleX = s; scaleY = s
                    translationY = (1f - v) * 12.dp.toPx()
                }
                .clip(largeRadius)
                .glass(largeRadius, Optic.Standard)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(title, style = typography.titleLarge, fontWeight = FontWeight.Bold, color = palette.onSurface)
            Text(text, style = typography.bodyMedium, color = palette.onSurfaceVariant)
            Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                TextButton({ finish(dismiss) }, Modifier.focusRing()) { Text("取消") }
                Spacer(Modifier.width(6.dp))
                Action(approve, primary = true, modifier = Modifier.focusRequester(initial), onClick = { finish(yes) })
            }
        }
    }
}
