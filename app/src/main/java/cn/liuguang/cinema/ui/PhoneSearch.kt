package cn.liuguang.cinema.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.lazy.rememberLazyListState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import org.json.JSONArray

@Composable internal fun SearchHistory(model: CinemaModel,recent: List<String>,first: FocusRequester,submit: (String) -> Unit) {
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

@Composable internal fun BoxScope.SearchNavigation(model: CinemaModel, feed: FeedScroll, state: SearchState,
                                                  input: Boolean, overlay: Boolean) {
    FeedNavigation(feed, next = state.next.takeIf { !input && it.isNotEmpty() },
        loading = state.loading, enabled = !overlay && model.screen == Screen.Search && !model.picker) {
        if (model.screen == Screen.Search && model.search === state && !model.picker && !input)
            model.searchFor(state.keyword,append = true)
    }
}

/** A command or folder in a search response belongs to its own site, even
 * when it happens to share a title and a raw id with a video. */
@Composable internal fun SearchTool(model: CinemaModel, film: Film, target: CatalogTarget,
                                   origin: String, modifier: Modifier = Modifier) {
    Column(Modifier.fillMaxWidth().testTag("search-tool"),verticalArrangement=Arrangement.spacedBy(5.dp)) {
        Text(listOf(target.label,origin).filter(String::isNotBlank).joinToString(" · "),
            style=typography.labelLarge,color=palette.onSurfaceVariant,maxLines=2,overflow=TextOverflow.Ellipsis)
        CatalogPoster(model,film,modifier,CatalogLayout.List)
    }
}

@Composable internal fun SearchHit(model: CinemaModel, group: SearchGroup) {
    val film = group.film
    var picking by remember(film.identity) { mutableStateOf(false) }
    val many = group.choices.size > 1
    val site = model.catalog.find(film.site)
    val target = film.target(site)
    val inCurrentRepo = site != null && model.selected?.source?.isNotBlank() == true && site.source == model.selected?.source
    val origin = site?.name.orEmpty().let { if (inCurrentRepo && it.isNotBlank()) "$it · 当前仓库" else it }
    if (!many && target.tool) {
        SearchTool(model,film,target,origin)
        return
    }
    FilmSummary(model,film,Modifier.focusRing(radius,Optic.Card).clip(radius)
        .filmAction(if (target.tool) "选择来源" else "打开详情") {
            if (target.tool) picking=true else model.open(film)
        },site = origin) {
        if (many) {
            Row(Modifier.focusRing(glassPill).clip(glassPill).heightIn(min = 48.dp)
                .clickable(role = Role.Button,onClickLabel = "查看其他片源") { picking = true }, verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.glass(glassPill,Optic.Control).padding(start = 10.dp,end = 7.dp,top = 9.dp,bottom = 9.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("${group.choices.size} 个源",style = typography.labelMedium)
                    Icon(Icons.Outlined.ExpandMore,null,Modifier.size(18.dp))
                }
            }
        } else if (target==CatalogTarget.Video) Tool(Icons.Outlined.PlayCircleOutline,"播放" + film.name) {
            model.open(film,playNow = true)
        }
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
    val submitButton = remember { FocusRequester() }
    fun finishTyping() {
        // Some older phones immediately restore the first text field when
        // the window loses its only focus target. Hand focus to the visible
        // action before dismissing the IME. A tap can still reopen the field.
        if (model.query.isBlank() || !submitButton.requestFocus()) focusManager.clearFocus()
        keyboard?.hide()
    }
    val state = model.search
    val revision by store.revision.collectAsState()
    val recent = remember(revision) { if (store.flag("private")) emptyList() else store.array("searches").strings() }
    val repositories by model.catalog.entries.collectAsState()
    val generation by model.catalog.generation.collectAsState()
    val scopes = remember(repositories,generation,model.selected?.source,model.selected?.hash) {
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
    var edited by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    val custom = model.searchScope == CUSTOM_SCOPE
    if (picking) ScopePicker(model,scopes,{ picking=false }) { chosen ->
        edited=false
        finishTyping()
        model.selectSearchSites(chosen)
    }
    fun submit(value: String = model.query,scope: String = model.searchScope) {
        if (value.isBlank()) return
        edited=false
        finishTyping()
        model.searchFor(value,scope,submitted=true)
    }
    fun selectScope(target: String) {
        if (target == model.searchScope) return
        if (model.query.isBlank()) model.searchScope = target else submit(scope=target)
    }
    val term = model.query.trim()
    val input = term.isBlank() || term != state.keyword
    val discoverable = input && scopes.isNotEmpty() && !store.flag("private")
    val popular = discoverable && store.flag(FilmDiscovery.POPULAR)
    val suggest = discoverable && term.isNotBlank()
    val discovery = if (model.screen == Screen.Search && (popular || suggest))
        discoveryRows(model,term,edited,popular,suggest) else null
    var filter by remember(state.keyword,model.searchScope,model.searchSubset) { mutableStateOf(SearchFilter()) }
    val grid = key(input,state.keyword,model.searchScope,model.searchSubset,popular,suggest,filter) { rememberLazyGridState() }
    val currentRepoHashes = remember(repositories,generation,model.selected?.source) { model.currentRepoSiteHashes() }
    val selectedSiteHash = model.selected?.hash.orEmpty()
    val items = key(state.started,model.searchScope,model.searchSubset,filter,currentRepoHashes,selectedSiteHash) {
        val groups by produceState<List<SearchGroup>>(emptyList(),state.results) {
            value = withContext(Dispatchers.Default) {
                filter.groups(state.results,state.keyword,currentRepoHashes,selectedSiteHash)
            }
        }
        groups
    }
    val suggestions = key(model.page,term,model.searchScope,model.searchSubset,input) {
        val page = model.page
        val scope = model.searchScope
        val subset = model.searchSubset
        val rows by produceState<List<Film>>(emptyList()) {
            if (input) value = withContext(Dispatchers.Default) {
                val pool = (page.current.films.asSequence() + page.home.films.asSequence())
                    .filter { matchesScope(it.site,scope,subset) }.distinctBy { it.identity }
                if (term.isBlank()) pool.take(9).toList() else {
                    val matcher = SearchRelevance(term)
                    pool.take(500).map { it to matcher.score(it) }.filter { it.second > 0 }
                        .sortedByDescending { it.second }.take(9).map { it.first }.toList()
                }
            }
        }
        rows
    }
    val usable = layout.width - layout.safeTv*2
    val split = layout.rail && usable >= 684.dp && scopes.isNotEmpty()
    val side = if(split) (usable*.235f).coerceIn(182.dp,292.dp) else 0.dp
    val scopeFocus = remember { FocusRequester() }
    val scopeIndex = scopes.indexOfFirst { it.hash==model.searchScope }+1
    val scopeList = rememberLazyListState(scopeIndex)
    val hasRepoOnly = currentRepoHashes.isNotEmpty()
    val repoOnly = custom && hasRepoOnly && model.searchSubset == currentRepoHashes
    val feed = rememberFeed(grid)
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxWidth().headerSurface(feather = 10.dp, divider = true)) {
        Row(Modifier.fillMaxWidth().padding(start = if (layout.rail) 12.dp else 2.dp,
            end = if (layout.rail) 16.dp else 4.dp, top = 6.dp,bottom = 5.dp),
            verticalAlignment=Alignment.CenterVertically) {
            Tool(Icons.AutoMirrored.Outlined.ArrowBack,"返回") { keyboard?.hide();model.back() }
            if (layout.rail) Text("搜索",Modifier.padding(end = 18.dp),style = typography.headlineSmall)
            val hint = "片名、演员或导演"
            QuickSearch(model.query,hint,Modifier.weight(1f).focusRequester(focus),{ submit() }) {
                edited=it.isNotBlank()
                if (it.isBlank()) model.clearSearch() else model.query = it
            }
            TextButton({ submit() },modifier=Modifier.focusRequester(submitButton)
                    .focusProperties { canFocus = term.isNotEmpty() }
                .focusRing(),enabled = term.isNotEmpty(),
                contentPadding = PaddingValues(horizontal = 10.dp)) {
                Text("搜索",style = typography.titleSmall,fontWeight = FontWeight.Bold)
            }
        }
        if (scopes.isNotEmpty()) Row(Modifier.fillMaxWidth().padding(horizontal=margin,vertical=2.dp),
            verticalAlignment=Alignment.CenterVertically) {
            TextButton({ finishTyping(); picking=true },Modifier.focusRing(controlRadius),contentPadding=PaddingValues(horizontal=6.dp)) {
                Icon(Icons.Outlined.FilterList,null,Modifier.size(18.dp))
                Text(if(custom) " ${model.searchSubset.size} 站" else " 范围")
            }
            if (!split) Box(Modifier.weight(1f)) {
                val choices = remember(scopes, hasRepoOnly) {
                    buildList {
                        add("全部站点")
                        if (hasRepoOnly) add("仅当前仓")
                        scopes.forEach { add(it.name) }
                    }
                }
                val selectedTag = when {
                    repoOnly -> 1
                    custom -> -1
                    scopeIndex == 0 -> 0
                    else -> scopeIndex + if (hasRepoOnly) 1 else 0
                }
                Tags(choices, selectedTag) { chosen ->
                    finishTyping()
                    when {
                        chosen == 0 -> selectScope("")
                        hasRepoOnly && chosen == 1 -> model.selectSearchSites(currentRepoHashes, submit = !input, keepSubset = true)
                        else -> selectScope(scopes.getOrNull(chosen - if (hasRepoOnly) 2 else 1)?.hash.orEmpty())
                    }
                }
            }
        }
        }
        if (state.loading && !input) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp),color = LocalDaylight.current.indicator)
        val space = usable - margin*2 - side - if(split) margin else 0.dp
        val columns = when {
            !input -> ((space+11.dp)/(395.dp*fontScale.coerceIn(1f,1.35f))).toInt().coerceIn(1,3)
            layout.rail -> layout.columns(space)
            layout.width < 340.dp || fontScale > 1.25f -> 2
            else -> 3
        }
        Row(Modifier.fillMaxSize().then(if(split) Modifier.padding(start=margin,top=9.dp) else Modifier)) {
            if (split) SearchScopeRail(
                scopes,
                if (custom) -1 else scopeIndex,
                side,
                scopeList,
                scopeFocus,
                {},
                ::selectScope,
                repoOnlyAvailable = hasRepoOnly,
                repoOnlySelected = repoOnly,
                onSelectRepoOnly = {
                    finishTyping()
                    model.selectSearchSites(currentRepoHashes, submit = !input, keepSubset = true)
                }
            )
            Box(Modifier.weight(1f).fillMaxHeight()) {
                LazyVerticalGrid(GridCells.Fixed(columns),Modifier.fillMaxSize().testTag("search-list").then(feed.input),
                    state=grid,contentPadding = PaddingValues(start=margin,end=margin,top=if(split) 8.dp else margin,
                        bottom=feed.bottomInset(if(split) 8.dp else margin)),
                    horizontalArrangement = Arrangement.spacedBy(11.dp),verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    if (input) {
                        if (term.isEmpty() && recent.isNotEmpty()) full("recent") { SearchHistory(model,recent,recentFocus) { submit(it) } }
                        if (scopes.isEmpty()) full("scope") {
                            Hint(if (repositories.isEmpty()) "导入片源后即可搜索。" else "还没有已授权的可搜索站点。","管理片源") { model.go(Screen.Sources) }
                        }
                        // Keep the first key stable while a public list arrives. Otherwise
                        // the grid anchors the catalog and puts the new row above the fold.
                        if (popular || suggest) full("discover") {
                            if (discovery != null && discovery.titles.isNotEmpty())
                                DiscoveryShelf(discovery.titles,term.isEmpty()) { submit(it) }
                            else discovery?.retry?.let { retry ->
                                Hint("暂时没有读到豆瓣热门片单，仍可搜索已选站点。","重试",retry)
                            }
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
                                CatalogPoster(model,it,Modifier,CatalogLayout.Poster)
                            }
                        } else if (term.isNotBlank() && scopes.isNotEmpty()) full("submit") {
                            Entry("搜索「$term」",if (custom) "已选 ${model.searchSubset.size} 站" else model.catalog.find(model.searchScope)?.name ?: "全部站点",Icons.Outlined.Search) { submit() }
                        }
                    } else {
                        full("state") {
                            SearchSummary(model,state,items.size,filter) { filter=it }
                        }
                        if (filter.applied && state.results.isNotEmpty() && items.isEmpty() && !state.loading) full("filter") {
                            Hint("当前筛选没有匹配的作品","重置筛选") { filter=SearchFilter() }
                        }
                        if (state.problem.isNotBlank()) full("error") {
                            when {
                                state.problem == BiliDirectory.verification -> Hint(state.problem,"到 B 站验证") {
                                    model.verifySearchSite(state)
                                }
                                state.next.values.any { it == 1 } -> Text("本批没有匹配的影片，上滑继续搜索其他站点",style=typography.bodyMedium)
                                else -> Hint(state.problem,"重试") { submit() }
                            }
                        }
                        // Only a playable group can use the direct-play cards.
                        val single = !state.loading && items.size==1 && space>=210.dp && layout.height>=380.dp &&
                            items.first().choices.all { it.target(model.catalog.find(it.site))==CatalogTarget.Video }
                        if (single) full(items.first().film.identity) { SingleSearchHit(model,items.first()) }
                        else items(items,key = { it.film.identity }) { SearchHit(model,it) }
                    }
                }
                SearchNavigation(model,feed,state,input,picking)
            }
        }
    }
    // The same search page may be reused by a channel or detail action while
    // its exit transition is still running. Dismiss the old editor on a new
    // submission, but allow reopening it without disturbing pagination.
    LaunchedEffect(state.started) {
        if (model.screen==Screen.Search && state.started>0L && model.query.trim()==state.keyword) {
            finishTyping()
        }
    }
    LaunchedEffect(Unit) {
        if (model.screen==Screen.Search && state.keyword.isBlank()) focus.requestFocus()
    }
}
