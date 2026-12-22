package cn.liuguang.cinema.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.CinemaModel
import cn.liuguang.cinema.Screen
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** After dismissing the touch keyboard, a focused editor can still ask the
 * list to scroll it back into view over the result the user is revealing.
 * Only release that editor after an actual show/hide cycle. */
@Composable private fun Modifier.releaseFilterAfterIme(enabled: Boolean): Modifier {
    if (!enabled) return this
    val ime = WindowInsets.ime
    val density = LocalDensity.current
    val focus = LocalFocusManager.current
    var editing by remember { mutableStateOf(false) }
    LaunchedEffect(editing,ime,density) {
        if (!editing) return@LaunchedEffect
        snapshotFlow { ime.getBottom(density) }.first { it > 0 }
        snapshotFlow { ime.getBottom(density) }.first { it == 0 }
        if (editing) focus.clearFocus()
    }
    return onFocusChanged { editing=it.isFocused }
}

/** One visible section at a time. A search spans the whole page. Keep the
 * section strip outside the list so a long group never hides the way back. */
@Composable internal fun SettingsPage(
    model: CinemaModel, page: Screen, back: () -> Unit = { model.back() },
    actions: @Composable RowScope.() -> Unit = {},
    blocks: LazyListScope.(Set<String>, String) -> Unit
) {
    val layout = LocalLayout.current
    val groups = SettingsDirectory.topics(page)
    val order = remember(page) { groups.map { it.id } }
    val pending = model.settingsTarget?.takeIf { it.first == page }?.second?.takeIf { it in order }
    var selected by rememberSaveable(page) { mutableStateOf(pending ?: order.first()) }
    var query by rememberSaveable(page) { mutableStateOf("") }
    var searching by rememberSaveable(page) { mutableStateOf(false) }
    val always = page == Screen.Settings
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val lists = order.map { rememberLazyListState() }
    val activeList = lists[order.indexOf(selected)]
    val searchLists = order.map { rememberLazyListState() }
    val topics = remember(page) { order.associateWith { FocusRequester() } }
    val searchBox = remember(page) { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val visible = model.screen == page
    LaunchedEffect(visible,layout.tv) {
        if (visible && layout.tv) {
            withFrameNanos { }
            runCatching { topics.getValue(selected).requestFocus() }
        }
    }
    fun pick(id: String) {
        if (!layout.tv) focus.clearFocus()
        query = ""
        searching = false
        if (selected == id) scope.launch { activeList.scrollToItem(0) }
        selected = id
    }
    LaunchedEffect(pending) {
        if (pending != null) {
            pick(pending)
            lists[order.indexOf(pending)].scrollToItem(0)
            model.settingsTarget = null
        }
    }
    val filtering = query.isNotBlank()
    fun leaveSearch() {
        focus.clearFocus()
        query = ""
        searching = false
    }
    BackHandler(model.screen == page && (searching || filtering)) { leaveSearch() }
    Column(Modifier.fillMaxSize()) {
        Head(page.title, { if (filtering || searching) leaveSearch() else back() }) {
            // A floating control over the list intercepts taps on trailing switches
            // and on the last chip of a horizontal picker in compact windows.
            val current = if (searching) searchLists[order.indexOf(selected)] else activeList
            if (!layout.tv && visible && current.canScrollBackward) {
                FeedTopButton {
                    scope.launch {
                        if (layout.reduce) current.scrollToItem(0) else current.animateScrollToItem(0)
                    }
                }
            }
            if (!layout.small || !searching) actions()
            if (filtering || searching) Tool(Icons.Outlined.Close,"结束搜索") { leaveSearch() }
            else if (!always) Tool(Icons.Outlined.Search,"查找选项") {
                searching = true
                scope.launch {
                    searchLists[order.indexOf(selected)].scrollToItem(0)
                    // The first lazy item owns focus only once the row is mounted.
                    withFrameNanos { }
                    if (searching && model.screen == page) runCatching { searchBox.requestFocus() }
                }
            }
        }
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
            val split = (layout.tv || layout.tablet) && maxWidth >= 610.dp * scale.coerceAtMost(1.32f)
            val rail = if (split) (maxWidth*.31f).coerceIn(182.dp,310.dp) else 0.dp
            val width = (maxWidth - rail).coerceAtMost(820.dp)
            Row(Modifier.fillMaxSize(),horizontalArrangement=Arrangement.Center) {
                if (split) {
                    FeedColumn(Modifier.width(rail).fillMaxHeight(),
                        viewport=Modifier.testTag("settings-topics"),
                        inside=Modifier.padding(start=layout.edge,end=6.dp,top=layout.gap,bottom=24.dp),
                        enabled=model.screen == page,tvBack=!searching && !filtering,
                        verticalArrangement=Arrangement.spacedBy(6.dp)) {
                        groups.forEachIndexed { index,group ->
                            TopicButton(page,group,selected==group.id && !filtering,true,
                                Modifier.fillMaxWidth().focusRequester(topics.getValue(group.id))
                                    .focusProperties {
                                        up = groups.getOrNull(index-1)?.let { topics.getValue(it.id) } ?: FocusRequester.Default
                                        down = groups.getOrNull(index+1)?.let { topics.getValue(it.id) } ?: FocusRequester.Cancel
                                    }) { pick(group.id) }
                        }
                    }
                }
                Column(Modifier.width(width).fillMaxHeight()) {
                    if (!split) {
                        val edge = if (layout.small) 10.dp else layout.edge
                        val fixed = width-edge*2 >= 52.dp * scale * groups.size
                        val scroll = rememberScrollState()
                        Row(Modifier.fillMaxWidth().padding(horizontal=edge,vertical=4.dp)
                            .clip(controlRadius).background(palette.onSurface.copy(.055f))
                            .then(if (fixed) Modifier else Modifier.horizontalScroll(scroll)).padding(3.dp)) {
                            groups.forEach { group ->
                                TopicButton(page,group,selected==group.id && !filtering,false,
                                    (if (fixed) Modifier.weight(1f) else Modifier.widthIn(min=56.dp*scale))
                                        .focusRequester(topics.getValue(group.id))) { pick(group.id) }
                            }
                        }
                    }
                    CompositionLocalProvider(LocalLayout provides layout.copy(width=width)) {
                        JoinedPages(selected, order, Modifier.fillMaxWidth().weight(1f)) { key ->
                            val list = (if (searching) searchLists else lists)[order.indexOf(key)]
                            val term = query.trim()
                            val matches = if (!filtering) setOf(key) else
                                groups.filter { it.matches(term,layout.tv) }.map { it.id }.toSet()
                            val related = if (page == Screen.Settings && filtering)
                                SettingsDirectory.related(page,term,layout.tv) else emptyList()
                            val firstHit = remember(page,key) { FocusRequester() }
                            val relatedOnly = layout.tv && matches.isEmpty() && related.isNotEmpty()
                            FeedList(Modifier.fillMaxSize().imePadding(),viewport=Modifier.testTag("settings-list")
                                .then(if (layout.tv && split) Modifier.focusProperties {
                                    onExit = {
                                        if (requestedFocusDirection == androidx.compose.ui.focus.FocusDirection.Left)
                                            topics.getValue(selected).requestFocus()
                                    }
                                }.focusGroup() else Modifier),state=list,enabled=key == selected && model.screen == page,
                                tvBack=!searching && !filtering,topInHeader=true,
                                verticalArrangement=Arrangement.spacedBy(layout.gap),
                                contentPadding=PaddingValues(start=layout.edge,end=layout.edge,top=layout.gap,bottom=32.dp)) {
                                if (always || searching) item("filter") {
                                    val field = Modifier.testTag("settings-filter").focusRequester(searchBox)
                                        .releaseFilterAfterIme(!layout.tv && visible && key==selected)
                                    // A single-line editor may consume Down at the end of a query.
                                    // On TV reveal the first cross-page hit before transferring focus.
                                    val navigation = field.then(if (relatedOnly) Modifier.focusProperties { down = firstHit } else Modifier)
                                        .onPreviewKeyEvent { event ->
                                            if (!layout.tv || event.key != Key.DirectionDown || event.type != KeyEventType.KeyDown)
                                                return@onPreviewKeyEvent false
                                            keyboard?.hide()
                                            if (relatedOnly) {
                                                if (list.layoutInfo.visibleItemsInfo.any { it.key == "related" }) {
                                                    firstHit.requestFocus()
                                                } else {
                                                    scope.launch {
                                                        list.scrollToItem(1)
                                                        withFrameNanos { }
                                                        if (model.screen == page && selected == key && query.trim() == term &&
                                                            list.layoutInfo.visibleItemsInfo.any { it.key == "related" })
                                                            firstHit.requestFocus()
                                                    }
                                                }
                                            } else {
                                                focus.moveFocus(androidx.compose.ui.focus.FocusDirection.Down)
                                            }
                                            true
                                        }
                                    Field("搜索设置",query,navigation,limit=50) { query=it }
                                }
                                if (matches.isEmpty() && related.isEmpty()) item("empty") {
                                    Hint("本页没有匹配的设置，可在「我的」查找其他功能。")
                                } else {
                                    if (matches.isNotEmpty()) blocks(matches,term)
                                    if (related.isNotEmpty()) section("related") {
                                        Section("相关设置")
                                        Panel {
                                            related.forEachIndexed { index,(target,topic) ->
                                                val anchor = if (relatedOnly && index == 0)
                                                    Modifier.focusRequester(firstHit) else Modifier
                                                Box(anchor) {
                                                    Entry(topic.title,target.title + " · " + topic.hint,Icons.Outlined.Tune) {
                                                        focus.clearFocus()
                                                        model.openSetting(target,topic.id)
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable private fun TopicButton(page: Screen, group: SettingsTopic, selected: Boolean, wide: Boolean,
                                    modifier: Modifier, choose: () -> Unit) {
    val layout = LocalLayout.current
    val fill by animateColorAsState(
        if (selected) palette.primary.copy(if(wide) .14f else .11f) else Color.Transparent,
        tween(if(layout.reduce) 0 else 125),label="设置分组")
    val ink = if (selected) palette.primary else palette.onSurface
    val reveal = remember { BringIntoViewRequester() }
    LaunchedEffect(selected,wide) { if (selected) reveal.bringIntoView() }
    Column(modifier.heightIn(min=if(wide) 72.dp else 46.dp).bringIntoViewRequester(reveal)
        .testTag("topic-${page.name}-${group.id}").focusRing(controlRadius,stationary=true)
        .clip(controlRadius).background(fill).drawBehind {
            if (selected) {
                val sizePx = 3.dp.toPx()
                val bar = if (wide) Size(sizePx,24.dp.toPx()) else Size(15.dp.toPx(),sizePx)
                val offset = if (wide) Offset(0f,(size.height - bar.height)/2)
                    else Offset((size.width - bar.width)/2,size.height - bar.height)
                drawRoundRect(ink,offset,bar,CornerRadius(sizePx))
            }
        }.selectable(selected,role=Role.Tab,onClick=choose)
        .padding(horizontal=if(wide) 13.dp else 4.dp,vertical=if(wide) 12.dp else 6.dp),
        horizontalAlignment=if(wide) Alignment.Start else Alignment.CenterHorizontally,
        verticalArrangement=Arrangement.spacedBy(3.dp,Alignment.CenterVertically)) {
        Text(if(wide) group.title else group.label,style=if(wide) typography.titleMedium else typography.labelLarge,
            color=ink,maxLines=if(wide) 2 else 1,overflow=TextOverflow.Ellipsis)
        if (wide) Text(group.hint,style=typography.bodySmall,color=palette.onSurfaceVariant,
            maxLines=2,overflow=TextOverflow.Ellipsis)
    }
}
