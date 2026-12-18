package cn.liuguang.cinema.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.lazy.rememberLazyListState
import kotlinx.coroutines.launch
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import org.json.JSONArray

@Composable private fun SearchHistory(model: CinemaModel,recent: List<String>,first: FocusRequester,submit: (String) -> Unit) {
    var editing by rememberSaveable { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    if (confirm) Confirm("清空最近搜索？","这台设备上的搜索记录将被移除。","清空",{ confirm = false }) {
        model.store.put("searches",null); confirm = false
    }
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("最近搜索",Modifier.weight(1f),style = typography.titleMedium,fontWeight = FontWeight.Bold)
            if (editing) {
                TextButton({ confirm = true }) { Text("全部清空") }
                TextButton({ editing = false }) { Text("完成") }
            } else Tool(Icons.Outlined.DeleteOutline,"管理最近搜索") { editing = true }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            recent.take(if (editing) 20 else 6).forEachIndexed { i,word ->
                Row(Modifier.then(if (i==0) Modifier.focusRequester(first) else Modifier).heightIn(min = 48.dp).focusRing(glassPill).clip(glassPill)
                    .clickable(role = Role.Button,onClickLabel = if (editing) "删除搜索记录" else "搜索") {
                        if (editing) model.store.put("searches",JSONArray(recent-word)) else submit(word)
                    }.padding(vertical = 5.dp),verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.glass(glassPill,Optic.Control).padding(horizontal = 13.dp,vertical = 9.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),verticalAlignment = Alignment.CenterVertically) {
                        Text(word,Modifier.weight(1f,false),style = typography.labelLarge,maxLines = 1,overflow = TextOverflow.Ellipsis)
                        if (editing) Icon(Icons.Outlined.Close,null,Modifier.size(16.dp))
                    }
                }
            }
        }
    }
}

@Composable internal fun MoreHits(model: CinemaModel) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        TextButton({
            val current = model.search
            if (!current.loading && current.next.isNotEmpty() && current.keyword == model.query.trim())
                model.searchFor(current.keyword,append = true)
        }) { Text(if (model.search.next.values.any { it == 1 }) "继续搜索其他站点" else "加载更多结果") }
    }
}

@Composable internal fun SearchHit(model: CinemaModel, group: SearchGroup) {
    val film = group.film
    var picking by remember(film.identity) { mutableStateOf(false) }
    val many = group.choices.size > 1
    val origin = model.catalog.find(film.site)?.name.orEmpty()
    FilmSummary(model,film,Modifier.focusRing(radius,Optic.Card).clip(radius)
        .clickable(role = Role.Button,onClickLabel = "打开详情") { model.open(film) },site = origin) {
        if (many) {
            Row(Modifier.focusRing(glassPill).clip(glassPill).heightIn(min = 48.dp)
                .clickable(role = Role.Button,onClickLabel = "查看其他片源") { picking = true }, verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.glass(glassPill,Optic.Control).padding(start = 10.dp,end = 7.dp,top = 9.dp,bottom = 9.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("${group.choices.size} 个源",style = typography.labelMedium)
                    Icon(Icons.Outlined.ExpandMore,null,Modifier.size(18.dp))
                }
            }
        } else Tool(Icons.Outlined.PlayCircleOutline,"播放" + film.name) { model.open(film,playNow = true) }
    }
    if (picking) SearchChoices(model,group) { picking=false }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun Search(model: CinemaModel) {
    val layout = LocalLayout.current
    val fontScale = LocalDensity.current.fontScale
    val margin = if (layout.rail) layout.edge else 16.dp
    val store = model.store
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val focus = remember { FocusRequester() }
    val recentFocus = remember { FocusRequester() }
    val editor = remember { FocusRequester() }
    val submitButton = remember { FocusRequester() }
    var typing by remember { mutableStateOf(false) }
    var keyboardShown by remember { mutableStateOf(false) }
    val ime = WindowInsets.isImeVisible
    fun finishTyping() {
        typing=false
        keyboardShown=false
        // Some older phones immediately restore the first text field when
        // the window loses its only focus target. Hand focus to the visible
        // action before dismissing the IME. A tap can still reopen the field.
        if (!layout.tv && (model.query.isBlank() || !submitButton.requestFocus())) focusManager.clearFocus()
        keyboard?.hide()
    }
    BackHandler(layout.tv && typing) { finishTyping() }
    LaunchedEffect(layout.tv,typing,ime) {
        if (layout.tv && typing) {
            if (ime) keyboardShown=true
            else if (keyboardShown) finishTyping()
        }
    }
    val state = model.search
    val revision by store.revision.collectAsState()
    val recent = remember(revision) { if (store.flag("private")) emptyList() else store.array("searches").strings() }
    val repositories by model.catalog.entries.collectAsState()
    val generation by model.catalog.generation.collectAsState()
    val scopes = remember(repositories,generation) { model.catalog.sites().filter { it.searchable && model.catalog.authorized(it) }.distinctBy { it.hash } }
    var edited by remember { mutableStateOf(false) }
    fun submit(value: String = model.query,scope: String = model.searchScope) {
        if (value.isBlank()) return
        edited=false
        finishTyping()
        model.searchFor(value,scope)
    }
    fun selectScope(target: String) {
        if (target == model.searchScope) return
        if (model.query.isBlank()) model.searchScope = target else submit(scope=target)
    }
    val term = model.query.trim()
    val input = term.isBlank() || term != state.keyword
    val discoverable = input && scopes.isNotEmpty() && !store.flag("private")
    val popular = discoverable && store.flag(FilmDiscovery.POPULAR)
    val suggest = discoverable && store.flag(FilmDiscovery.SUGGEST)
    val discovery = if (model.screen == Screen.Search && (popular || suggest))
        discoveryRows(model,term,edited,popular,suggest) else emptyList()
    val grid = key(input,state.keyword,model.searchScope,popular,suggest) { rememberLazyGridState() }
    val items = remember(state.results) { groupSearch(state.results) }
    val suggestions = remember(model.page,term,model.searchScope) {
        (model.page.current.films + model.page.home.films).asSequence()
            .filter { model.searchScope.isEmpty() || it.site == model.searchScope }
            .filter { term.isBlank() || it.name.contains(term,true) || it.actor.contains(term,true) || it.director.contains(term,true) }
            .distinctBy { it.identity }.take(9).toList()
    }
    val usable = layout.width - layout.safeTv*2
    val split = layout.rail && usable >= 684.dp && scopes.isNotEmpty()
    val side = if(split) (usable*.235f).coerceIn(182.dp,292.dp) else 0.dp
    var last by rememberSaveable(model.searchScope,state.keyword,input) { mutableStateOf("") }
    var restore by remember(grid,layout.tv) { mutableStateOf(layout.tv) }
    val resultFocus = remember { FocusRequester() }
    val scopeFocus = remember { FocusRequester() }
    val scopeIndex = scopes.indexOfFirst { it.hash==model.searchScope }+1
    val scopeList = rememberLazyListState(scopeIndex)
    val work = rememberCoroutineScope()
    val target = if(input) last else items.firstOrNull { it.film.identity==last }?.film?.identity
        ?: items.firstOrNull()?.film?.identity.orEmpty()
    fun cardModifier(id:String) = if (!layout.tv) Modifier else {
        val request = if (id==target) Modifier.focusRequester(resultFocus) else Modifier
        request.onFocusChanged { if(it.isFocused) last=id }.onPreviewKeyEvent { event ->
            if (!split || event.type!=KeyEventType.KeyDown || event.key!=Key.DirectionLeft ||
                grid.layoutInfo.visibleItemsInfo.none { it.key==id && it.column==0 }) return@onPreviewKeyEvent false
            // Rows in the scope rail have a different height from film cards.
            // Always go back to the active filter, even after browsing a long list.
            if (scopeList.layoutInfo.visibleItemsInfo.any { it.index==scopeIndex }) scopeFocus.requestFocus()
            else {
                work.launch {
                    scopeList.scrollToItem(scopeIndex)
                    withFrameNanos {}
                    if (model.screen==Screen.Search && last==id &&
                        scopeList.layoutInfo.visibleItemsInfo.any { it.index==scopeIndex }) scopeFocus.requestFocus()
                }
                true
            }
        }
    }
    NextPage(grid,!input && !state.loading && state.next.isNotEmpty(),fillFirstScreen = false) { model.searchFor(state.keyword,append = true) }
    Column(Modifier.fillMaxSize().onPreviewKeyEvent { key ->
        if (layout.tv && key.type==KeyEventType.KeyDown && !input && state.loading &&
            (key.key==Key.DirectionDown || key.key==Key.DirectionUp || key.key==Key.DirectionLeft || key.key==Key.DirectionRight))
            restore=false
        if(layout.tv && key.key==Key.Search) {
            if (key.type==KeyEventType.KeyUp) typing=true
            true
        } else false
    }) {
        Column(Modifier.fillMaxWidth().headerSurface(feather = 10.dp, divider = true)) {
        Row(Modifier.fillMaxWidth().padding(start = if (layout.rail) 12.dp else 2.dp,
            end = if (layout.rail) 16.dp else 4.dp, top = 6.dp,bottom = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement=Arrangement.spacedBy(if(layout.tv) 10.dp else 0.dp)) {
            Tool(Icons.AutoMirrored.Outlined.ArrowBack,"返回") { keyboard?.hide();model.back() }
            if (layout.rail && !layout.tv) Text("搜索",Modifier.padding(end = 18.dp),style = typography.headlineSmall)
            val hint = "片名、演员或导演"
            if (layout.tv && !typing) {
                Row(Modifier.weight(1f).heightIn(min=50.dp).focusRequester(focus)
                    .focusProperties {
                        if(term.isEmpty() && recent.isNotEmpty() && grid.layoutInfo.visibleItemsInfo.any { it.key=="recent" })
                            down=recentFocus
                    }
                    .focusRing(glassPill).clip(glassPill).glass(glassPill,Optic.Control)
                    .semantics { contentDescription=hint }.clickable(role=Role.Button,onClickLabel="输入关键词") { typing=true }
                    .padding(horizontal=18.dp,vertical=9.dp),verticalAlignment=Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.spacedBy(9.dp)) {
                    Icon(Icons.Outlined.Search,null)
                    Text(model.query.ifEmpty { hint },Modifier.weight(1f),style=typography.bodyLarge,maxLines=1,overflow=TextOverflow.Ellipsis)
                    if (layout.width>=800.dp && fontScale<1.5f) Text("确定输入",style=typography.bodySmall,color=palette.onSurfaceVariant)
                }
                if (model.query.isNotBlank()) Tool(Icons.Outlined.Cancel,"清空输入") { model.clearSearch();focus.requestFocus() }
            } else QuickSearch(model.query,hint,Modifier.weight(1f).focusRequester(if(layout.tv) editor else focus),{ submit() }) {
                edited=it.isNotBlank()
                if (it.isBlank()) model.clearSearch() else model.query = it
            }
            if(!layout.tv || term.isNotEmpty()) TextButton({ submit() },modifier=Modifier
                .then(if (layout.tv) Modifier else Modifier.focusRequester(submitButton)
                    .focusProperties { canFocus = term.isNotEmpty() })
                .focusRing(),enabled = term.isNotEmpty(),
                contentPadding = PaddingValues(horizontal = 10.dp)) {
                Text("搜索",style = typography.titleSmall,fontWeight = FontWeight.Bold)
            }
        }
        if (!split && scopes.isNotEmpty()) Box(Modifier.padding(horizontal = margin, vertical = 2.dp)) {
            Tags(listOf("全部站点") + scopes.map { it.name }, scopes.indexOfFirst { it.hash == model.searchScope }+1) {
                selectScope(scopes.getOrNull(it-1)?.hash.orEmpty())
            }
        }
        }
        if (state.loading && !input) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp),color = LocalDaylight.current.indicator)
        val space = usable - margin*2 - side - if(split) margin else 0.dp
        val columns = when {
            layout.tv && layout.rail -> layout.columns(space,horizontal=true).coerceIn(2,6)
            !input -> ((space+11.dp)/(395.dp*fontScale.coerceIn(1f,1.35f))).toInt().coerceIn(1,3)
            layout.rail -> layout.columns(space)
            layout.width < 340.dp || fontScale > 1.25f -> 2
            else -> 3
        }
        Row(Modifier.fillMaxSize().then(if(split) Modifier.padding(start=margin,top=9.dp) else Modifier)) {
            if (split) SearchScopeRail(scopes,scopeIndex,side,scopeList,scopeFocus,
                {
                    if (layout.tv && target.isNotEmpty() && grid.layoutInfo.visibleItemsInfo.any { it.key==target })
                        right=resultFocus
                },::selectScope)
            LazyVerticalGrid(GridCells.Fixed(columns),Modifier.weight(1f).fillMaxHeight().testTag("search-list"),
                state=grid,contentPadding = PaddingValues(horizontal=margin,vertical=if(split) 8.dp else margin),
                horizontalArrangement = Arrangement.spacedBy(11.dp),verticalArrangement = Arrangement.spacedBy(14.dp)) {
                if (input) {
                    if (term.isEmpty() && recent.isNotEmpty()) full("recent") { SearchHistory(model,recent,recentFocus) { submit(it) } }
                    if (scopes.isEmpty()) full("scope") {
                        Hint(if (repositories.isEmpty()) "导入片源后即可搜索。" else "还没有已授权的可搜索站点。","管理片源") { model.go(Screen.Sources) }
                    }
                    // Keep the first key stable while a public list arrives. Otherwise
                    // the grid anchors the catalog and puts the new row above the fold.
                    if (popular || suggest) full("discover") {
                        if (discovery.isNotEmpty()) DiscoveryShelf(discovery,term.isEmpty()) { submit(it) }
                    }
                    if (suggestions.isNotEmpty()) {
                        full("suggestions") {
                            Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
                                Text(if (term.isBlank()) "当前片单" else "片单内匹配",Modifier.weight(1f),style = typography.titleMedium,fontWeight = FontWeight.Bold)
                                Text(model.selected?.name.orEmpty(),Modifier.widthIn(max = 150.dp),color = palette.onSurfaceVariant,
                                    style = typography.bodySmall,maxLines = 1,overflow = TextOverflow.Ellipsis)
                            }
                        }
                        items(suggestions,key = { it.identity }) {
                            CatalogPoster(model,it,cardModifier(it.identity),if(layout.tv) CatalogLayout.Wide else CatalogLayout.Poster)
                        }
                    } else if (term.isNotBlank() && scopes.isNotEmpty()) full("submit") {
                        Entry("搜索「$term」",model.catalog.find(model.searchScope)?.name ?: "全部站点",Icons.Outlined.Search) { submit() }
                    }
                } else {
                    full("state") {
                        Text("${items.size} 部  ·  已查 ${state.finished}/${state.total} 站" +
                            if (state.errors > 0) "  ·  ${state.errors} 站暂不可用" else "",
                            color = palette.onSurfaceVariant,style = typography.bodySmall)
                    }
                    if (state.problem.isNotBlank()) full("error") {
                        val context = androidx.compose.ui.platform.LocalContext.current
                        when {
                            state.problem == BiliDirectory.verification -> Hint(state.problem,"到 B 站验证") {
                                model.startBiliVerification(state.keyword) { model.searchFor(state.keyword, model.searchScope) }
                            }
                            state.next.values.any { it == 1 } -> Text(state.problem,style=typography.bodyMedium)
                            else -> Hint(state.problem,"重试") { submit() }
                        }
                    }
                    val single = !layout.tv && !state.loading && items.size==1 &&
                        space>=210.dp && layout.height>=380.dp
                    if (single) full(items.first().film.identity) { SingleSearchHit(model,items.first()) }
                    else items(items,key = { it.film.identity },
                        span = if(layout.tv && items.size==1 && space>=480.dp) { _ -> GridItemSpan(maxLineSpan) } else null) {
                        if (layout.tv) TvSearchHit(model,it,cardModifier(it.film.identity),items.size==1 && space>=480.dp)
                        else SearchHit(model,it)
                    }
                    if (!state.loading && state.next.isNotEmpty()) full("more") { MoreHits(model) }
                }
            }
        }
    }
    // The same search page may be reused by a channel or detail action while
    // its exit transition is still running. Dismiss the old editor on a new
    // submission, but allow reopening it without disturbing pagination.
    LaunchedEffect(state.started,layout.tv) {
        if (!layout.tv && model.screen==Screen.Search && state.started>0L && model.query.trim()==state.keyword) {
            finishTyping()
        }
    }
    LaunchedEffect(typing,layout.tv) {
        if (model.screen!=Screen.Search) return@LaunchedEffect
        if (!layout.tv) {
            if(state.keyword.isBlank()) focus.requestFocus()
        } else {
            withFrameNanos {}
            if(model.screen!=Screen.Search) return@LaunchedEffect
            if(typing) { editor.requestFocus(); keyboard?.show() }
            else if(target.isEmpty() || !restore) focus.requestFocus()
        }
    }
    LaunchedEffect(grid,target,layout.tv) {
        if (restore && target.isNotEmpty() && model.screen==Screen.Search) {
            withFrameNanos {}
            if (model.screen==Screen.Search && !typing) {
                restore=false
                if (!runCatching { resultFocus.requestFocus() }.getOrDefault(false)) focus.requestFocus()
            }
        }
    }
}
