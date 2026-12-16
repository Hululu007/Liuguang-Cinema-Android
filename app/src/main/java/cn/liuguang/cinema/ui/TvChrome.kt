package cn.liuguang.cinema.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.*
import android.view.KeyEvent as NativeKey
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import cn.liuguang.cinema.*
import kotlinx.coroutines.delay
import java.time.LocalTime
import java.time.format.DateTimeFormatter

internal val Layout.tvBarHeight get() = if (height >= 600.dp) 78.dp else 64.dp

@Stable internal class TvFocus {
    val tab = FocusRequester()
    val primary = FocusRequester()
    val categories = FocusRequester()
    val roomFirst = FocusRequester()
    val channelTools = FocusRequester()
    var roomTarget: Screen? = null
    var shelfMenu by mutableStateOf(false)
    var channelMenu by mutableStateOf(false)
    var inHeader by mutableStateOf(false)
    var restoreShelf by mutableStateOf(false)
    fun top() = runCatching { tab.requestFocus() }.getOrDefault(false)
}
internal val LocalTvFocus = staticCompositionLocalOf<TvFocus?> { null }

@Composable internal fun TvClock(modifier: Modifier = Modifier, tint: Color = pearl) {
    val pattern = remember { DateTimeFormatter.ofPattern("HH:mm") }
    val now by produceState(LocalTime.now().format(pattern)) {
        while (true) {
            val time = LocalTime.now()
            value = time.format(pattern)
            delay((60L - time.second)*1000)
        }
    }
    Text(now,modifier,color=tint,style = typography.titleLarge,fontFamily=LocalFonts.current.family("time"),maxLines=1)
}

/** TV focus is expressed by a solid focal plane. The short line identifies the current tab even off focus. */
@Composable internal fun TvNavigation(model: CinemaModel, focus: TvFocus) {
    val layout = LocalLayout.current
    val home = model.screen == Screen.Home
    val day = LocalDaylight.current
    val fg = if(home) pearl else palette.onSurface
    val accent = if(home) day.lightTrack else palette.primary
    val wide = layout.width >= 945.dp && LocalDensity.current.fontScale <= 1.22f
    val spacious = layout.width >= 1070.dp && LocalDensity.current.fontScale <= 1.12f
    val input = LocalInputModeManager.current
    val scale = LocalDensity.current.fontScale
    val insets = if (home) Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top+WindowInsetsSides.Horizontal))
        .padding(start=layout.safeTv,end=layout.safeTv,top=(layout.safeTv*.38f).coerceAtMost(19.dp)) else Modifier
    LaunchedEffect(model.root, focus) {
        input.requestInputMode(InputMode.Keyboard)
        if (model.root!=Screen.Mine) focus.roomTarget=null
        if (model.root!=Screen.Channel) focus.channelMenu=false
        if (focus.roomTarget==null && (!focus.restoreShelf || !home)) {
            withFrameNanos { }
            focus.top()
        }
    }
    Row(Modifier.fillMaxWidth().then(insets).heightIn(min=layout.tvBarHeight)
        .onFocusChanged { focus.inHeader = it.hasFocus }.onPreviewKeyEvent {
            if ((!home && model.screen!=Screen.Channel) || it.nativeKeyEvent.keyCode!=NativeKey.KEYCODE_MENU || model.picker) false
            else {
                if (it.type==KeyEventType.KeyUp && !it.nativeKeyEvent.isCanceled) {
                    if (!home) focus.channelMenu=true
                    else if(model.selected!=null) focus.shelfMenu=true else model.go(Screen.Sources)
                }
                true
            }
        }.focusGroup().testTag("tv-navigation"),
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(if(spacious) 14.dp else 6.dp)) {
        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(9.dp)) {
            CinemaMark(Modifier.size(if(wide) 35.dp else 28.dp),if(day.summer) Color(0xffff586e) else accent)
            if(wide) Text("流光影院",color=fg,style=typography.titleLarge,fontWeight=FontWeight.Bold)
        }
        if(spacious) Spacer(Modifier.width(6.dp))
        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()).focusGroup(),
            horizontalArrangement=Arrangement.spacedBy(if(spacious) 10.dp else 1.dp),verticalAlignment=Alignment.CenterVertically) {
            for (screen in Screen.primary) {
                val label = if (screen == Screen.Channel && layout.width < 890.dp * scale) "频道" else screen.title
                val selected = model.root == screen
                var over by remember { mutableStateOf(false) }
                val fill = if(over) fg else Color.Transparent
                val scaleTab by animateFloatAsState(if(over) 1f else .97f,tween(if(layout.reduce) 0 else 145,easing=glide),label="主导航焦点")
                Box(Modifier.then(if(selected) Modifier.focusRequester(focus.tab) else Modifier)
                    .tvConfirm(screen == Screen.Channel && selected,screen,{ focus.channelTools.requestFocus() },{ focus.channelMenu=true })
                    .onFocusChanged { over=it.isFocused }.focusProperties {
                        if (home && model.page.current.films.isNotEmpty() && layout.height >= 480.dp && scale <= 1.4f) down=focus.primary
                        if (model.root==Screen.Mine) down=focus.roomFirst
                        if (model.root==Screen.Channel) down=focus.channelTools
                    }.heightIn(min=48.dp).testTag("nav-${screen.name}").semantics {
                        this.selected = selected
                        if (label != screen.title) contentDescription = screen.title
                    }
                    .graphicsLayer { scaleX=scaleTab; scaleY=scaleTab }.clip(glassPill).background(fill).clickable(role=Role.Tab) { model.go(screen) }
                    .padding(horizontal=if(spacious) 18.dp else if (wide) 12.dp else 9.dp),contentAlignment=Alignment.Center) {
                    Text(label,Modifier.then(if(label != screen.title) Modifier.clearAndSetSemantics {} else Modifier),color=if(over) { if(home) ink else palette.surface } else if(selected) fg else fg.copy(.75f),
                        style=if(wide) typography.titleLarge else typography.titleMedium,maxLines=1)
                    if(selected && !over) Box(Modifier.align(Alignment.BottomCenter).width(25.dp).height(3.dp).background(accent,glassPill))
                }
            }
        }
        if (home) {
            val site = model.selected
            if (site!=null) TvSourceButton(model,site,layout.width >= 755.dp && scale <= 1.35f)
            TvIcon(Icons.Outlined.Search,"搜索") { model.go(Screen.Search) }
            TvIcon(Icons.Outlined.Tune,"片源管理") { model.go(Screen.Sources) }
        }
        if(spacious || wide && (!home || model.selected == null) || !home && layout.width >= 720.dp) TvClock(Modifier.padding(start=8.dp),fg)
    }
}

@Composable internal fun TvIcon(icon: ImageVector, title:String, modifier: Modifier = Modifier, action:()->Unit) {
    var over by remember { mutableStateOf(false) }
    Box(modifier.size(48.dp).onFocusChanged { over=it.isFocused }.clip(CircleShape)
        .background(if(over) pearl else Color.Transparent).clickable(role=Role.Button,onClick=action),
        contentAlignment=Alignment.Center) {
        Icon(icon,title,Modifier.size(26.dp),tint=if(over) ink else pearl)
    }
}

@Composable internal fun TvCommand(text:String, icon:ImageVector, modifier:Modifier=Modifier, primary:Boolean=false,
                                   action:()->Unit) {
    val day = LocalDaylight.current
    var over by remember { mutableStateOf(false) }
    val active = if(over) pearl else if(primary) day.choice else Color(0x7a303844)
    val foreground = if(over) ink else if(primary) day.onChoice else pearl
    val grow by animateFloatAsState(if(over) 1.045f else 1f,tween(if(LocalLayout.current.reduce) 0 else 140,easing=glide),label="操作焦点")
    Row(modifier.heightIn(min=48.dp).onFocusChanged { over=it.isFocused }.graphicsLayer { scaleX=grow; scaleY=grow }
        .clip(glassPill).background(active).border(if(over) 2.dp else 1.dp,pearl.copy(if(over) .98f else .2f),glassPill)
        .clickable(role=Role.Button,onClick=action).padding(horizontal=20.dp,vertical=9.dp),
        horizontalArrangement=Arrangement.spacedBy(7.dp),verticalAlignment=Alignment.CenterVertically) {
        Icon(icon,null,Modifier.size(24.dp),tint=foreground)
        Text(text,style=typography.titleMedium,color=foreground,fontWeight=FontWeight.Bold,maxLines=1,
            overflow=TextOverflow.Ellipsis)
    }
}
