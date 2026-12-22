package cn.liuguang.cinema.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val tvFilter = listSaver<SearchFilter,String>(
    save={ listOf(it.genre,it.year,it.area,it.sort.name) },
    restore={ SearchFilter(it[0],it[1],it[2],SearchSort.valueOf(it[3])) }
)

@Composable internal fun TvSearch(model: CinemaModel) {
    val layout = LocalLayout.current
    val live = model.screen == Screen.Search
    val pad = remember { TvKeypad() }
    val keyboard = LocalSoftwareKeyboardController.current
    val state = model.search
    val term = model.query.trim()
    val scope = model.searchScope
    val subset = model.searchSubset
    val revision by model.store.revision.collectAsState()
    val repos by model.catalog.entries.collectAsState()
    val generation by model.catalog.generation.collectAsState()
    val sites = remember(repos,generation,model.selected?.source,model.selected?.hash) {
        val activeRepo = model.selected?.source.orEmpty()
        val activeHash = model.selected?.hash.orEmpty()
        model.catalog.sites().filter {
            it.offersSearch && (model.catalog.authorized(it) || model.catalog.canAutoEnable(it))
        }.distinctBy { it.hash }.sortedWith(compareBy<Site> {
            if (activeHash.isNotEmpty() && it.hash == activeHash) 0
            else if (activeRepo.isNotEmpty() && it.source == activeRepo) 1
            else 2
        })
    }
    val private = remember(revision) { model.store.flag("private") }
    val recent = remember(revision) { if (private) emptyList() else model.store.array("searches").strings() }
    var edited by rememberSaveable(state.keyword) { mutableStateOf(false) }
    val input = term.isBlank() || term != state.keyword || edited
    val matches = if (live && input)
        tvWords(model,term,recent,private,revision,generation,edited && sites.isNotEmpty()) else TvMatches()
    val words = matches.choices
    var confirmation by remember(live,scope,subset,generation,private) { mutableStateOf<String?>(null) }
    val suggestions = remember(term,model.page,scope,subset) {
        if (term.isNotEmpty()) emptyList() else (model.page.current.films + model.page.home.films)
            .filter { it.vodTag.isBlank() && matchesScope(it.site,scope,subset) }.distinctBy { it.identity }.take(12)
    }
    var filter by rememberSaveable(state.keyword,scope,subset,stateSaver=tvFilter) { mutableStateOf(SearchFilter()) }
    val currentRepoHashes = remember(repos,generation,model.selected?.source) { model.currentRepoSiteHashes() }
    val selectedSiteHash = model.selected?.hash.orEmpty()
    val groups = key(state.started,scope,subset,filter,currentRepoHashes,selectedSiteHash) {
        val items by produceState<List<SearchGroup>>(emptyList(),state.results) {
            value = withContext(Dispatchers.Default) {
                filter.groups(state.results,state.keyword,currentRepoHashes,selectedSiteHash)
            }
        }
        items
    }
    val scopes = remember { FocusRequester() }
    val entry = remember { FocusRequester() }
    val previous = remember { FocusRequester() }
    val result = remember { FocusRequester() }
    val hasRepoOnly = currentRepoHashes.isNotEmpty()
    val repoOnly = scope == CUSTOM_SCOPE && hasRepoOnly && subset == currentRepoHashes
    val rawIndex = sites.indexOfFirst { it.hash == scope }
    val index = when {
        repoOnly -> 1
        scope == CUSTOM_SCOPE -> -1
        rawIndex < 0 -> 0
        else -> rawIndex + if (hasRepoOnly) 2 else 1
    }
    val scopeList = rememberLazyListState(index.coerceAtLeast(0))
    val work = rememberCoroutineScope()
    val grid = key(input,term,scope,subset,filter) { rememberLazyGridState() }
    var picking by remember { mutableStateOf(false) }
    var last by rememberSaveable(state.keyword,scope,input) { mutableStateOf("") }
    var seekResult by remember { mutableStateOf(!input) }
    // In a large repository a whole batch can be empty while more sites are
    // still queued. Give the continuation hint actual focus for the Down key.
    val pendingBatch = !input && !state.loading && state.results.isEmpty() &&
        state.problem.isNotBlank() && state.problem != BiliDirectory.verification && state.next.values.any { it == 1 }
    val target = when {
        input -> last
        pendingBatch -> "error"
        else -> groups.firstOrNull { it.film.identity == last }?.film?.identity ?: groups.firstOrNull()?.film?.identity.orEmpty()
    }
    val entryKey = when {
        !input -> null
        term.isNotEmpty() -> "words"
        recent.isNotEmpty() -> "recent"
        else -> null
    }
    val targetVisible by remember(grid,target) {
        derivedStateOf { target.isNotEmpty() && grid.layoutInfo.visibleItemsInfo.any { it.key==target } }
    }
    fun change(text: String) {
        if (text.length > 128 || text == model.query) return
        confirmation = null
        seekResult = false
        edited = true
        model.editSearch(text)
    }
    fun submit(text: String,newScope: String=scope) {
        if (text.isBlank()) return
        confirmation = null
        pad.typing = false
        keyboard?.hide()
        edited = false
        seekResult = true
        last = ""
        model.searchFor(text,newScope,submitted=true)
    }
    fun typed() {
        // The IME may confirm before the composition with the last keystroke.
        confirmation = model.query.trim().takeIf { it.isNotEmpty() }
    }
    // A lazy row may retain a chip across an edit, a submit and a cache hit.
    // The current draft decides whether a scope change also filters the results.
    val chooseScope by rememberUpdatedState<(String) -> Unit> { value ->
        if (scope != value) {
            if (input) model.searchScope = value else submit(term,value)
        }
    }
    fun openScopePicker() {
        confirmation = null
        if (sites.isEmpty()) model.go(Screen.Sources) else picking=true
    }
    fun restoreScope() {
        work.launch {
            if (index >= 0 && scopeList.layoutInfo.visibleItemsInfo.none { it.index==index }) {
                scopeList.scrollToItem(index)
                withFrameNanos {}
            }
            if (model.screen==Screen.Search && model.searchScope==scope && !pad.typing && pad.group==0 &&
                (index < 0 || scopeList.layoutInfo.visibleItemsInfo.any { it.index==index })) scopes.requestFocus()
        }
    }
    fun focusChoices(destination: FocusRequester = entry) {
        // A lazy row/grid may have disposed the selected site or first suggestion.
        // Remount it before moving focus, and ignore a delayed move after another edit.
        when {
            entryKey != null -> work.launch {
                if (grid.layoutInfo.visibleItemsInfo.none { it.key==entryKey }) {
                    grid.scrollToItem(0)
                    withFrameNanos {}
                }
                if (model.screen==Screen.Search && model.query.trim()==term && !pad.typing && pad.group==0 &&
                    model.searchScope==scope && grid.layoutInfo.visibleItemsInfo.any { it.key==entryKey }) destination.requestFocus()
            }
            !input && targetVisible -> result.requestFocus()
            else -> restoreScope()
        }
    }
    fun card(id: String): Modifier {
        val modifier = if (id==target) Modifier.focusRequester(result) else Modifier
        return modifier.onFocusChanged { if (it.isFocused) last=id }.onPreviewKeyEvent { event ->
            if (event.key != Key.DirectionLeft || event.type != KeyEventType.KeyDown ||
                grid.layoutInfo.visibleItemsInfo.none { it.key==id && it.column==0 }) false
            else { restoreScope(); true }
        }
    }
    if (picking) ScopePicker(model,sites,{ picking=false }) { chosen ->
        if (!input) seekResult=true
        model.selectSearchSites(chosen,submit=!input)
    }
    val feed = rememberFeed(grid)
    BoxWithConstraints(Modifier.fillMaxSize().testTag("tv-search").padding(vertical=6.dp,horizontal=8.dp)
        // Give a multi-source result first refusal on Menu. Elsewhere it opens the
        // searchable site picker without walking a long row of individual sites.
        .tvRelease(scope,enabled=live && !pad.typing && pad.group==0,afterChildren=true) {
            openScopePicker()
        }.onPreviewKeyEvent { event ->
            if (!live) return@onPreviewKeyEvent false
            if (event.key==Key.Escape) {
                if (event.type==KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount==0)
                    when {
                        pad.group!=0 -> pad.close()
                        pad.typing -> { pad.dismissEditor(); keyboard?.hide() }
                        else -> model.back()
                    }
                return@onPreviewKeyEvent true
            }
            if (event.type==KeyEventType.KeyDown && event.key in listOf(Key.DirectionUp,Key.DirectionDown,
                    Key.DirectionLeft,Key.DirectionRight)) seekResult=false
            pad.handle(event,{ change(model.query+it) },{ change(deleteTvLetter(model.query)) })
        }) {
        val tight = maxWidth < 650.dp
        val gap = if (tight) 10.dp else 22.dp
        val left = minOf(maxWidth*.48f,(maxWidth*.36f).coerceIn(258.dp,388.dp))
        val space = maxWidth-left-gap
        val columns = if (space<360.dp) 1 else layout.columns(space,true).coerceIn(2,5)
        val height = maxHeight
        Row(Modifier.fillMaxSize(),horizontalArrangement=Arrangement.spacedBy(gap)) {
            Column(Modifier.width(left).fillMaxHeight(),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                if (height>=370.dp && !pad.typing) Row(Modifier.fillMaxWidth(),
                    verticalAlignment=Alignment.CenterVertically) {
                    Tool(Icons.AutoMirrored.Outlined.ArrowBack,"返回") { model.back() }
                    Text("搜索",style=typography.titleLarge,fontWeight=FontWeight.Bold)
                    if (!tight) {
                        val hint = when {
                            left / LocalDensity.current.fontScale >= 258.dp -> "首字母 · 拼音 · 混输"
                            left / LocalDensity.current.fontScale >= 206.dp -> "首字母 · 拼音"
                            else -> "拼音混输"
                        }
                        Text(hint,Modifier.weight(1f).padding(start=12.dp).testTag("tv-spelling-hint"),
                            style=typography.bodySmall,textAlign=androidx.compose.ui.text.style.TextAlign.End,
                            color=palette.onSurfaceVariant,maxLines=1,overflow=TextOverflow.Ellipsis)
                    }
                }
                TvSearchKeys(pad,model.query,Modifier.fillMaxWidth().weight(1f),{focusChoices()},live,::change,::typed)
            }
            Column(Modifier.weight(1f).fillMaxHeight().testTag("tv-search-right")) {
                TvScopes(sites,scope,subset.size,scopeList,scopes,pad.field,if (!input && targetVisible)
                    result else null,{ chooseScope(it) },::openScopePicker,
                    repoOnlyAvailable = hasRepoOnly, repoOnlySelected = repoOnly,
                    onSelectRepoOnly = {
                        if (!input) seekResult = true
                        model.selectSearchSites(currentRepoHashes, submit = !input, keepSubset = true)
                    })
                if (!input) SearchSummary(model,state,groups.size,filter) { filter=it }
                if (state.loading && !input) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
                BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
                    val inset = 7.dp
                    val gutter = 12.dp
                    // The first two rows remain legible at TV viewing distance.
                    // Use the actual right pane after the scope bar and current font metrics.
                    val previewRatio = if (input && recent.isEmpty() && suggestions.isNotEmpty() &&
                        sites.isNotEmpty() && columns>=2) with(LocalDensity.current) {
                        val heading = typography.titleMedium.lineHeight.toDp()
                        val caption = typography.titleSmall.lineHeight.toDp() + 7.dp
                        val width = (maxWidth - inset*2 - gutter*(columns-1))/columns
                        val image = (maxHeight - inset*2 - gutter*2 - heading)/2 - caption
                        if (image>0.dp) (width/image).takeIf { it in 1.4f..2.15f } else null
                    } else null
                    LazyVerticalGrid(GridCells.Fixed(columns),Modifier.fillMaxSize().testTag("search-list").then(feed.input),
                        state=grid,contentPadding=PaddingValues(inset),horizontalArrangement=Arrangement.spacedBy(gutter),
                        verticalArrangement=Arrangement.spacedBy(gutter)) {
                        if (input) {
                            if (term.isBlank() && recent.isNotEmpty()) full("recent") {
                                SearchHistory(model,recent,entry) { submit(it) }
                            }
                            if (term.isNotEmpty()) full("words") {
                                TvWords(term,words,entry,previous,pad.field) { submit(it) }
                            }
                            if (sites.isEmpty()) full("scope") {
                                Hint(if (repos.isEmpty()) "导入片源后即可搜索。" else "暂无可搜索的站点。","管理片源") {
                                    model.go(Screen.Sources)
                                }
                            }
                            if (matches.previews.isNotEmpty()) {
                                full("matched") {
                                    Text("片单中的影片",Modifier.testTag("tv-preview-heading"),
                                        style=typography.titleMedium,fontWeight=FontWeight.Bold)
                                }
                                val single = matches.previews.size==1 && space>=430.dp
                                itemsIndexed(matches.previews,key={ _,item -> item.film.identity },
                                    span=if (single) { _,_ -> GridItemSpan(maxLineSpan) } else null) { index,group ->
                                    val modifier = card(group.film.identity).onPreviewKeyEvent { event ->
                                        if (index >= columns || event.key != Key.DirectionUp ||
                                            event.type != KeyEventType.KeyDown) false
                                        else { focusChoices(previous); true }
                                    }
                                    TvSearchHit(model,group,modifier,single)
                                }
                            }
                            if (suggestions.isNotEmpty()) {
                                full("heading") { Text("当前片单",style=typography.titleMedium,fontWeight=FontWeight.Bold) }
                                items(suggestions,key={it.identity}) { film ->
                                    CatalogPoster(model,film,card(film.identity),CatalogLayout.Wide,previewRatio)
                                }
                            }
                        } else {
                            if (filter.applied && state.results.isNotEmpty() && groups.isEmpty() && !state.loading)
                                full("reset") { Hint("当前筛选没有匹配的作品","重置筛选") { filter=SearchFilter() } }
                            if (state.problem.isNotBlank()) full("error") {
                                when {
                                    state.problem == BiliDirectory.verification -> Hint(state.problem,"到 B 站验证") {
                                        model.verifySearchSite(state)
                                    }
                                    pendingBatch -> FeedContinuation("本批没有匹配的影片",feed,Modifier.focusRequester(result))
                                    else -> Hint(state.problem,"重试") { submit(term) }
                                }
                            }
                            val single = groups.size==1 && space>=430.dp
                            items(groups,key={ it.film.identity },span=if (single) { _ -> GridItemSpan(maxLineSpan) } else null) {
                                TvSearchHit(model,it,card(it.film.identity),single)
                            }
                        }
                    }
                    SearchNavigation(model,feed,state,input,picking || pad.typing || pad.group != 0)
                }
            }
        }
    }
    // An IME can finish immediately after its last edit. Await only the in-memory
    // lookup for this exact input. Never wait on a website or submit an older word.
    LaunchedEffect(confirmation,term,matches.ready,pad.typing) {
        if (confirmation != term || !live || pad.typing || model.query.trim() != term) return@LaunchedEffect
        if (!matches.ready && mayBePinyin(term)) return@LaunchedEffect
        val search = tvSearchTerm(term,words)
        if (search == term && words.count { it.exact } > 1 && words.none { it.rank == 0 }) {
            withFrameNanos {}
            if (model.screen == Screen.Search && model.query.trim()==term && !pad.typing) focusChoices()
            confirmation = null
        } else submit(search)
    }
    LaunchedEffect(live,pad.typing) {
        if (!live || pad.typing || pad.group!=0) return@LaunchedEffect
        if (pad.restoreField) {
            pad.restoreField = false
            confirmation = null
            seekResult = false
            pad.field.requestFocus()
            return@LaunchedEffect
        }
        if (!input && target.isNotBlank() || last.isNotEmpty()) seekResult=true
        if (!seekResult || target.isBlank()) pad.field.requestFocus()
    }
    LaunchedEffect(live,seekResult,grid,target,state.loading,matches.ready) {
        if (!live || !seekResult || pad.typing || pad.group!=0 || !matches.ready) return@LaunchedEffect
        if (target.isBlank()) {
            if (!state.loading && state.results.isEmpty()) { seekResult=false; pad.field.requestFocus() }
            return@LaunchedEffect
        }
        withFrameNanos {}
        if (model.screen==Screen.Search && !pad.typing && pad.group==0 && seekResult) {
            seekResult=false
            if (grid.layoutInfo.visibleItemsInfo.none { it.key==target } || !result.requestFocus()) pad.field.requestFocus()
        }
    }
}

@Composable private fun TvScopes(sites: List<Site>,scope: String,count: Int,list: LazyListState,
                                  selected: FocusRequester,field: FocusRequester,result: FocusRequester?,
                                  choose: (String)->Unit,open: ()->Unit,
                                  repoOnlyAvailable: Boolean = false, repoOnlySelected: Boolean = false,
                                  onSelectRepoOnly: (() -> Unit)? = null) {
    val custom = scope == CUSTOM_SCOPE && !repoOnlySelected
    val offset = if (repoOnlyAvailable) 2 else 1
    val rawIndex = sites.indexOfFirst { it.hash==scope }
    val selectedChip = when {
        repoOnlySelected -> 1
        custom -> -1
        rawIndex < 0 -> 0
        else -> rawIndex + offset
    }
    Row(Modifier.fillMaxWidth().testTag("search-scopes"),verticalAlignment=Alignment.CenterVertically) {
        LazyRow(Modifier.weight(1f).focusGroup(),state=list,contentPadding=PaddingValues(6.dp),
            horizontalArrangement=Arrangement.spacedBy(7.dp)) {
            items(sites.size + offset, key = { idx ->
                when {
                    idx == 0 -> "all"
                    repoOnlyAvailable && idx == 1 -> "current-repo"
                    else -> sites[idx - offset].hash
                }
            }) { idx ->
                val isAll = idx == 0
                val isRepoOnly = repoOnlyAvailable && idx == 1
                val site = if (!isAll && !isRepoOnly) sites.getOrNull(idx - offset) else null
                val active = idx == selectedChip
                Box(Modifier.testTag("search-site-$idx")
                    .then(if(active) Modifier.focusRequester(selected) else Modifier)
                    .focusProperties {
                        if (idx==0) left=field
                        if (result!=null) down=result
                    }
                    .heightIn(min=43.dp).widthIn(max=174.dp)
                    .focusRing(glassPill).clip(glassPill)
                    .then(if(active) Modifier.selectedPill(glassPill) else Modifier)
                    .semantics { this.selected=active }
                    .clickable(role=Role.RadioButton) {
                        if (isRepoOnly) onSelectRepoOnly?.invoke()
                        else choose(site?.hash.orEmpty())
                    }
                    .padding(horizontal=13.dp,vertical=6.dp),contentAlignment=Alignment.Center) {
                    Text(when {
                        isAll -> "全部站点"
                        isRepoOnly -> "仅当前仓"
                        else -> site?.name.orEmpty()
                    },style=typography.labelLarge,
                        fontWeight=if (active) FontWeight.Bold else FontWeight.Normal,
                        maxLines=1,overflow=TextOverflow.Ellipsis)
                }
            }
        }
        Row(Modifier.then(if (custom) Modifier.focusRequester(selected) else Modifier)
            .heightIn(min=44.dp).focusRing(controlRadius).clip(controlRadius)
            .clickable(role=Role.Button,onClickLabel="选择搜索范围",onClick=open)
            .padding(horizontal=9.dp),verticalAlignment=Alignment.CenterVertically) {
            Icon(Icons.Outlined.FilterList,null,Modifier.size(18.dp),tint=palette.primary)
            Text(if (scope == CUSTOM_SCOPE) " $count 站" else " 范围",style=typography.labelLarge,color=palette.primary)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun TvWords(term: String,words: List<TvPrediction>,first: FocusRequester,
                                previous: FocusRequester,field: FocusRequester,submit: (String)->Unit) {
    val raw = words.none { it.title.equals(term,true) }
    Column(verticalArrangement=Arrangement.spacedBy(12.dp)) {
        Text(if (words.isEmpty()) "搜索关键词" else "猜你想搜",style=typography.titleMedium,fontWeight=FontWeight.Bold)
        FlowRow(horizontalArrangement=Arrangement.spacedBy(10.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            val names = words.map { it.title } + if (raw) listOf(term) else emptyList()
            var lastWord by rememberSaveable(term) { mutableStateOf("") }
            val restore = names.indexOf(lastWord).coerceAtLeast(0)
            names.forEachIndexed { index,name -> key(name) {
                val original = raw && index==names.lastIndex
                var focused by remember { mutableStateOf(false) }
                Row(Modifier.testTag(if (original) "tv-literal" else "tv-prediction-$index")
                    .then(if(index==0) Modifier.focusRequester(first).focusProperties { left=field } else Modifier)
                    .then(if(index==restore) Modifier.focusRequester(previous) else Modifier)
                    .heightIn(min=48.dp).onFocusChanged {
                        focused=it.isFocused
                        if (it.isFocused) lastWord=name
                    }.focusRing(radius).clip(radius)
                    .background(when {
                        focused -> palette.primary
                        index==0 -> palette.primaryContainer
                        else -> palette.surface.copy(.82f)
                    })
                    .clickable(role=Role.Button) { submit(name) }
                    .padding(horizontal=14.dp,vertical=9.dp),verticalAlignment=Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    val ink = when {
                        focused -> palette.onPrimary
                        index==0 -> palette.onPrimaryContainer
                        else -> palette.onSurface
                    }
                    Icon(if(original) Icons.Outlined.Search else Icons.Outlined.Movie,null,Modifier.size(18.dp),tint=ink)
                    Text(if(original) "按原文搜「$name」" else name,style=typography.titleSmall,
                        maxLines=1,overflow=TextOverflow.Ellipsis,color=ink)
                }
            } }
        }
    }
}
