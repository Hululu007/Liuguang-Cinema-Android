package cn.liuguang.cinema.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import cn.liuguang.cinema.*
import coil3.compose.AsyncImage
import cn.liuguang.cinema.player.PlaybackService

// Active page only. Exiting compositions must never override the new page's status icons.
internal val LocalHeaderSurface = compositionLocalOf<MutableState<Boolean>?> { null }
@Composable internal fun FollowHeader(model: CinemaModel, page: Screen, onCanvas: Boolean) {
    val target = LocalHeaderSurface.current ?: return
    SideEffect { if (model.screen == page) target.value = onCanvas }
}

internal val phoneBottom: WindowInsets
    @Composable get() = WindowInsets.navigationBars.union(WindowInsets.displayCutout)
        .union(WindowInsets.mandatorySystemGestures).only(WindowInsetsSides.Bottom)

internal val phoneDockClearance: Dp
    @Composable get() {
        val service by PlaybackService.instance.collectAsState()
        val layout=LocalLayout.current
        return if(layout.rail) { if(layout.tv) 22.dp else 7.dp }
            else phoneBottom.asPaddingValues().calculateBottomPadding() +
                if (service?.current?.audio == true) 164.dp else 100.dp
    }
internal val ink = Color(0xff08151d)
internal val pearl = Color(0xfffff9f2)
internal val signal = Color(0xffff6a53)
internal val glassPill = RoundedCornerShape(50)
internal fun Screen.underStatusBar(layout: Layout) = !layout.rail && when (this) {
    Screen.Home -> !layout.compactCatalog && !layout.tv && !layout.tablet
    Screen.Detail, Screen.Mine, Screen.Live, Screen.Library, Screen.Downloads -> true
    else -> false
}

@Composable internal fun Backdrop(asset: String, modifier: Modifier = Modifier, alignment: Alignment = Alignment.Center) {
    AsyncImage("file:///android_asset/scenes/$asset.webp",null,modifier,contentScale = ContentScale.Crop,alignment = alignment)
}

/** The two shapes and record light are the unframed mark used on the desktop icon. */
@Composable internal fun CinemaMark(modifier: Modifier = Modifier, color: Color = pearl) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val body = Path().apply {
            moveTo(w*.36f,h*.12f)
            quadraticTo(w*.28f,h*.08f,w*.28f,h*.19f)
            lineTo(w*.28f,h*.81f)
            quadraticTo(w*.28f,h*.92f,w*.37f,h*.865f)
            lineTo(w*.86f,h*.555f)
            quadraticTo(w*.957f,h*.50f,w*.86f,h*.445f)
            close()
        }
        drawPath(body,color)
        drawRoundRect(color,Offset(w*.045f,h*.102f),Size(w*.117f,h*.8f),CornerRadius(w*.06f))
        drawCircle(signal,w*.083f,Offset(w*.865f,h*.132f))
    }
}

@Composable internal fun LensButton(icon: ImageVector,label: String,selected: Boolean = false,
                                    onCanvas: Boolean = false, action: () -> Unit) {
    val sky = LocalDaylight.current
    val optic = if (onCanvas) Optic.Control else Optic.Cinema
    val fill = when {
        selected -> sky.choice
        onCanvas -> palette.surfaceContainerHigh.copy(.72f)
        else -> sky.cinemaFill.copy(if (LocalCinema.current) .64f else .48f)
    }
    Box(Modifier.size(48.dp).focusRing(CircleShape,optic).clip(CircleShape)
        .clickable(role = Role.Button,onClick = action),contentAlignment = Alignment.Center) {
        Box(Modifier.size(40.dp).glass(CircleShape,optic,fill),
            contentAlignment = Alignment.Center) {
            Icon(icon,label,Modifier.size(21.dp),tint = if (selected) sky.onChoice else if (onCanvas) palette.onSurface else pearl)
        }
    }
}

@Composable internal fun CinemaButton(label: String,icon: ImageVector,modifier: Modifier = Modifier,
                                     active: Boolean = true, action: () -> Unit) {
    val daylight = LocalDaylight.current
    val fill = if (active) daylight.action else Color(0x8110222d)
    Row(modifier.heightIn(min = 48.dp).focusRing(glassPill,Optic.Cinema).clip(glassPill)
        .glass(glassPill,Optic.Cinema,fill).clickable(role = Role.Button,onClick = action)
        .padding(horizontal = if (LocalLayout.current.small) 12.dp else 17.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp,Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(icon,null,Modifier.size(22.dp),tint = if (active) daylight.onAction else pearl)
        Text(label,style = typography.labelLarge, color = if (active) daylight.onAction else pearl,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

private class DockTab(val screen: Screen, val idle: ImageVector, val active: ImageVector)
private val destinations = listOf(
    DockTab(Screen.Home, Icons.Outlined.Movie, Icons.Filled.Movie),
    DockTab(Screen.Live, Icons.Outlined.LiveTv, Icons.Filled.LiveTv),
    DockTab(Screen.Channel, Icons.Outlined.Dashboard, Icons.Filled.Dashboard),
    DockTab(Screen.Library, Icons.Outlined.VideoLibrary, Icons.Filled.VideoLibrary),
    DockTab(Screen.Mine, Icons.Outlined.PersonOutline, Icons.Filled.Person)
)

@Composable internal fun PhoneDock(model: CinemaModel, page: PageLayer?) {
    val layout = LocalLayout.current
    val light = LocalGlass.current.light
    val selectedTab = destinations.indexOfFirst { it.screen == model.root }.coerceAtLeast(0)
    val progress by animateFloatAsState(
        selectedTab.toFloat(),
        if (layout.reduce) tween(0) else spring(dampingRatio = 0.82f, stiffness = 520f),
        label = "当前入口"
    )
    val inset = if (layout.small) 10.dp else if (layout.width < 360.dp) 12.dp else 18.dp
    val navigation = phoneBottom.asPaddingValues().calculateBottomPadding()
    val base = when {
        layout.rail -> 10.dp
        navigation > 0.dp && navigation <= 28.dp -> 6.dp
        navigation > 28.dp || layout.small -> 8.dp
        else -> 12.dp
    }
    val sunlight = LocalDaylight.current
    val bg = sunlight.canvasBottom
    val lens = if (light) Color.White else if (sunlight.summer) Color(0xff253f62) else Color(0xff3c454f)
    val active = sunlight.mark
    val service by PlaybackService.instance.collectAsState()
    val fill = sunlight.rail.copy(alpha = if (page != null) { if (light) .89f else .88f } else .985f)
    val bar = if (layout.tablet && layout.rail) Modifier.widthIn(max=if(layout.width>layout.height) 658.dp else 586.dp)
        .testTag("tablet-dock") else Modifier
    Column(bar.fillMaxWidth()) {
        service?.let { engine ->
            engine.current?.takeIf { it.audio }?.let { MiniMusic(model,engine,it,inset) }
        }
        TabGlass(model,page,light,selectedTab,progress,inset,base,bg,lens,active,fill)
    }
}

@Composable private fun TabGlass(model: CinemaModel, page: PageLayer?, light: Boolean, selectedTab: Int,
                                  progress: Float, inset: Dp, base: Dp, bg: Color, lens: Color, active: Color, fill: Color) {
    val layout = LocalLayout.current
    val compact = layout.small || layout.height < 465.dp
    val scale = androidx.compose.ui.platform.LocalDensity.current.fontScale
    val iconsOnly = layout.height < 355.dp || layout.width.value / scale < 193f
    val pad = layout.tablet && layout.rail
    val horizontal = pad && scale <= 1.28f && layout.width >= 490.dp * scale
    val edge = phoneBottom
    Box(Modifier.fillMaxWidth().then(if(pad) Modifier else Modifier
        .drawWithCache {
            val bottom = (size.height - edge.getBottom(this)).coerceAtLeast(1f)
            val fade = Brush.verticalGradient(0f to bg.copy(0f),.40f to bg.copy(.36f),
                .76f to bg.copy(.72f),1f to bg.copy(.90f),endY = bottom)
            onDrawBehind { drawRect(fade) }
        }.windowInsetsPadding(edge))
        .padding(start = inset,end = inset,bottom = base,top = 8.dp)) {
        Box(Modifier.fillMaxWidth().shadow(if (light) 9.dp else 4.dp,glassPill,clip = false,
                ambientColor = Color.Black.copy(.24f),spotColor = Color.Black.copy(.19f))
            .clip(glassPill)) {
            if (page != null) GlassSample(page)
            Row(Modifier.fillMaxWidth().glass(glassPill,Optic.Rail,fill).padding(if(compact) 3.dp else 5.dp)
                .drawBehind {
                    val w = size.width / destinations.size
                    val x = progress * w
                    val box = Size(w,size.height)
                    val corner = CornerRadius(size.height/2)
                    drawRoundRect(Brush.verticalGradient(listOf(lens.copy(.98f),lens.copy(if (light) .66f else .48f))),
                        Offset(x,0f),box,corner)
                    drawRoundRect(Brush.verticalGradient(listOf(Color.White.copy(if (light) 1f else .23f),active.copy(.09f))),
                        Offset(x,0f),box,corner,style = Stroke(1.dp.toPx()))
                },verticalAlignment = Alignment.CenterVertically) {
                destinations.forEachIndexed { index,tab ->
                    val activeTab = selectedTab == index
                    val label = if (tab.screen == Screen.Channel && (horizontal && (layout.width < 637.dp || scale > 1.10f) ||
                        !horizontal && layout.width < 365.dp * scale)) "频道" else tab.screen.title
                    val color = if (activeTab) active else palette.onSurface.copy(.87f)
                    val size by animateFloatAsState(
                        if (activeTab) 1.07f else 1f,
                        if (layout.reduce) tween(0) else spring(dampingRatio = 0.78f, stiffness = 620f),
                        label = "当前标记"
                    )
                    val cell = Modifier.weight(1f).heightIn(min = if(compact) 48.dp else 54.dp).focusRing(glassPill,Optic.Rail).clip(glassPill)
                        .testTag("nav-${tab.screen.name}").semantics {
                            selected = activeTab
                            if (iconsOnly || label != tab.screen.title) contentDescription = tab.screen.title
                        }.clickable(enabled = model.stack.size == 1, role = Role.Tab) {
                            if (model.root == tab.screen) model.reselect++ else model.go(tab.screen)
                        }.padding(vertical = if (compact) 2.dp else 4.dp)
                    val content = @Composable {
                        Icon(if (activeTab) tab.active else tab.idle,null,Modifier.size(22.dp).graphicsLayer { scaleX = size; scaleY = size },tint = color)
                        if (!iconsOnly) Text(label,Modifier.then(if(label != tab.screen.title) Modifier.clearAndSetSemantics {} else Modifier),
                            style = if(horizontal) typography.titleMedium else typography.labelSmall,color = color,
                            fontWeight = if (activeTab) FontWeight.Bold else FontWeight.Medium, maxLines = 1)
                    }
                    if (horizontal) Row(cell,verticalAlignment=Alignment.CenterVertically,
                        horizontalArrangement=Arrangement.spacedBy(10.dp,Alignment.CenterHorizontally)) { content() }
                    else Column(cell,verticalArrangement=Arrangement.spacedBy(if(compact) 0.dp else 2.dp,Alignment.CenterVertically),
                        horizontalAlignment=Alignment.CenterHorizontally) { content() }
                }
            }
        }
    }
}
