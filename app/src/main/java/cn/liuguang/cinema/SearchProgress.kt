package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.catalog.DirectoryGap
import cn.liuguang.cinema.catalog.DirectoryGapProblem
import cn.liuguang.cinema.catalog.componentId
import cn.liuguang.cinema.catalog.requiresDirectory
import cn.liuguang.cinema.catalog.settingsDirectory
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

enum class SearchPhase { Queued, Running, Complete, Failed, Timeout, Verify, Expired, Forbidden }

/** Local submission only. An edited draft or a different source subset is
 * not another page of the user's original search, even with the same text. */
internal class SearchSubmission(private val term: String, private val scope: String,
                                selected: Set<String>, val revision: Long) {
    private val subset = if (scope == CUSTOM_SCOPE) selected.toSet() else emptySet()
    var bound = false
    private var retired = false
    fun retire() { retired = true }
    fun matches(value: String, target: String, selected: Set<String>, access: Long) =
        !retired && term == value && revision == access && scope == target && (scope != CUSTOM_SCOPE || subset == selected)
}

data class SiteProgress(
    val name: String, val page: Int, val phase: SearchPhase = SearchPhase.Queued,
    val found: Int = 0, val elapsedMs: Long = 0L, val alternate:String = ""
) {
    val waiting get() = phase == SearchPhase.Queued || phase == SearchPhase.Running
    val failed get() = !waiting && phase != SearchPhase.Complete
}

/** A verifier must return to the same failed row. A copied row with the
 * same label, word and page can belong to a new search or a second attempt. */
internal class SearchVerification private constructor(
    val site: String, private val term: String, private val row: SiteProgress
) {
    val query = row.alternate.ifEmpty { term }
    fun current(state: SearchState, draft: String) = state.keyword == term && draft.trim() == term &&
        state.sites[site] === row
    companion object {
        fun pending(state: SearchState, site: String? = null): SearchVerification? {
            val row = state.sites.entries.firstOrNull {
                it.value.phase == SearchPhase.Verify && (site == null || site == it.key)
            } ?: return null
            return SearchVerification(row.key,state.keyword,row.value)
        }
    }
}

/** Main-dispatcher owner for one keyword, scope and catalog generation. Retry
 * joins the same per-component and global limits, never a second global search. */
internal class SearchBatch(
    parent: CoroutineScope,
    private val initial: SearchState,
    private val sites: List<Site>,
    private val pages: MutableMap<String,Int>,
    concurrency: Int,
    private val query: suspend (Site,Int,Boolean) -> CatalogPage,
    private val publish: (SearchState) -> Unit,
    private val clock: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    private val secondary: (suspend (Site,String,Int,Boolean)->CatalogPage)? = null,
    private val firstTimeoutMs: Long = 18_000L
) {
    private val lifetime = SupervisorJob(parent.coroutineContext[Job])
    private val scope = CoroutineScope(parent.coroutineContext + lifetime)
    private val slots = Semaphore(concurrency.coerceAtLeast(1))
    private val components = mutableMapOf<String,Semaphore>()
    private val apiLanes = mutableMapOf<String,Semaphore>()
    private val progress = initial.sites.toMutableMap()
    private val seen = initial.results.mapTo(hashSetOf(),Film::identity)
    private var results = initial.results
    private var pending = 0
    private val alternate=if (secondary!=null) SearchRelevance(initial.keyword).alternate() else null
    private val broaden=if (alternate==null) emptySet() else sites.asSequence().filter {
        !it.bili && !it.curated && !it.settingsDirectory
    }.take(8).map { it.hash }.toSet()

    private suspend fun matchedPage(page:CatalogPage,term:String)=withContext(Dispatchers.Default) {
        val matcher=SearchRelevance(term)
        page.copy(films=page.films.filter {
            !it.isCatalogAction && !it.isCatalogFolder && matcher.score(it)>0
        })
    }

    fun start(refresh: Boolean, page: Map<String,Int>) {
        for (site in sites) {
            val number=page[site.hash] ?: 1
            progress[site.hash] = SiteProgress(site.name,number,
                alternate=if (number>1) initial.sites[site.hash]?.alternate.orEmpty() else "")
            pending++
        }
        emit()
        sites.forEach { visit(it,refresh) }
    }

    val active get() = lifetime.isActive
    fun cancel() { lifetime.cancel() }

    fun retry(site: Site): Boolean {
        val old = progress[site.hash] ?: return false
        if (!lifetime.isActive || !old.failed) return false
        progress[site.hash] = SiteProgress(site.name,old.page,alternate=old.alternate)
        pending++
        emit()
        visit(site,true)
        return true
    }

    private fun visit(site: Site, refresh: Boolean) {
        scope.launch {
            val key = site.hash
            val row = progress.getValue(key)
            var started = clock()
            var used = row.alternate
            suspend fun request() = slots.withPermit {
                ensureActive()
                progress[key] = row.copy(phase=SearchPhase.Running)
                emit()
                started = clock()
                val result = withTimeoutOrNull(firstTimeoutMs) {
                    val more=secondary
                    if (more!=null && row.alternate.isNotEmpty()) {
                        return@withTimeoutOrNull matchedPage(more(site,row.alternate,row.page,refresh),row.alternate)
                    }
                    val primary=query(site,row.page,refresh)
                    ensureActive()
                    if (more==null || row.page!=1 || primary.films.isNotEmpty() || primary.pages>1 ||
                        alternate==null || key !in broaden) return@withTimeoutOrNull primary
                    // Share both semaphores and the existing timeout. An empty answer
                    // is valid, a failed secondary attempt cannot turn it into an error.
                    val remaining=minOf(2400L,(firstTimeoutMs-500L)-(clock()-started))
                    if (remaining<750L) return@withTimeoutOrNull primary
                    val extra=try {
                        withTimeoutOrNull(remaining) { matchedPage(more(site,alternate,1,refresh),alternate) }
                    } catch (error:Exception) {
                        currentCoroutineContext().ensureActive()
                        null
                    }
                    if (extra==null || extra.films.isEmpty()) primary
                    else { used=alternate; extra }
                }
                // One cold component can outlive the first query while it is
                // being prepared. Give its warm session one short chance, using
                // the same permits. Never send a second fan-out across a catalog.
                if (result != null || refresh || row.page != 1 || sites.size > 2 ||
                    !site.requiresDirectory || site.fromPeer || site.settingsDirectory ||
                    site.curated || site.bili) return@withPermit result
                ensureActive()
                withTimeoutOrNull(2_800L) { query(site,1,true) }
            }
            var count = 0
            val phase = try {
                val answer = if (site.requiresDirectory) {
                    val component = components.getOrPut(site.componentId) { Semaphore(if (site.fromPeer) 1 else 4) }
                    if (site.isSpider && !site.script && !site.fromPeer && site.api.isNotBlank()) {
                        apiLanes.getOrPut("${site.componentId}:${site.api}") { Semaphore(1) }.withPermit {
                            component.withPermit { request() }
                        }
                    } else component.withPermit { request() }
                } else request()
                ensureActive()
                if (answer == null) SearchPhase.Timeout else {
                    val add = answer.films.filter { seen.add(it.identity) }
                    count = add.size
                    if (answer.pages > row.page && count > 0) pages[key] = row.page + 1
                    else pages.remove(key)
                    if (add.isNotEmpty()) results = results + add
                    SearchPhase.Complete
                }
            } catch (e: CancellationException) {
                ensureActive() // Do not publish a canceled query. An individually canceled site can be retried.
                SearchPhase.Failed
            } catch (e: Exception) {
                when (e) {
                    is BiliVerificationNeeded -> SearchPhase.Verify
                    is BiliPermissionProblem -> if (e.expired) SearchPhase.Expired else SearchPhase.Forbidden
                    is DirectoryGapProblem -> if (e.gap == DirectoryGap.EMPTY_SEARCH) SearchPhase.Complete else SearchPhase.Failed
                    else -> SearchPhase.Failed
                }
            }
            ensureActive()
            progress[key] = row.copy(phase=phase,found=count,alternate=used,elapsedMs=(clock()-started).coerceAtLeast(0))
            pending--
            emit()
        }
    }

    private fun emit() {
        if (!lifetime.isActive) return
        val errors = progress.values.count(SiteProgress::failed)
        val problem = when {
            pending != 0 -> ""
            progress.isEmpty() -> "当前范围没有已授权的可搜索站点"
            results.isNotEmpty() -> ""
            pages.values.any { it == 1 } -> "本批未找到影片，可以继续搜索其他站点"
            progress.values.any { it.phase == SearchPhase.Verify } -> BiliDirectory.verification
            progress.values.any { it.phase == SearchPhase.Expired } -> "哔哩哔哩登录已过期，请重新登录后再搜索"
            progress.values.any { it.phase == SearchPhase.Forbidden } -> "当前哔哩哔哩账号没有访问权限"
            errors == progress.size -> "未能连接所选站点，请检查仓库和网络"
            else -> "没有找到相关影片，试试缩短片名或换一个站点"
        }
        publish(initial.copy(loading=pending>0,results=results,problem=problem,next=pages.toMap(),
            finished=progress.size-pending,total=progress.size,errors=errors,sites=progress.toMap()))
    }
}

internal const val CUSTOM_SCOPE = "@selected"
internal fun matchesScope(site: String, scope: String, subset: Set<String>) =
    when (scope) { "" -> true; CUSTOM_SCOPE -> site in subset; else -> site == scope }

internal enum class SearchSort(val label: String) { Match("相关度"), Year("年份"), Sources("来源数量") }
internal data class SearchFilter(val genre: String = "",val year: String = "",val area: String = "",
                                 val sort: SearchSort = SearchSort.Match,
                                 val currentRepoOnly: Boolean = false) {
    val applied get() = genre.isNotEmpty() || year.isNotEmpty() || area.isNotEmpty() || sort != SearchSort.Match || currentRepoOnly
    fun groups(films: List<Film>,keyword: String): List<SearchGroup> = groups(films,keyword,emptySet(),"")
    fun groups(films: List<Film>,keyword: String,preferredSites: Set<String>,selectedSite: String = ""): List<SearchGroup> {
        val repoScoped = if (currentRepoOnly && preferredSites.isNotEmpty()) films.filter { it.site in preferredSites } else films
        val filtered = if (genre.isBlank() && year.isBlank() && area.isBlank()) repoScoped else repoScoped.filter {
            (year.isBlank() || it.work.year == year) && (genre.isBlank() || it.genre == genre) &&
                (area.isBlank() || it.work.region == area)
        }
        val matcher=SearchRelevance(keyword)
        // Compute once per result, outside the O(n log n) comparison loop.
        // Prioritize current-repository matches on default relevance ordering.
        val ordered=groupSearch(filtered,preferredSites,selectedSite).map { group ->
            val base = group.choices.maxOf(matcher::score)
            val inCurrentRepo = preferredSites.isNotEmpty() && group.choices.any { it.site in preferredSites }
            val inSelected = selectedSite.isNotEmpty() && group.choices.any { it.site == selectedSite }
            Triple(group,base,if (inSelected) 2 else if (inCurrentRepo) 1 else 0)
        }
        val relevance=compareByDescending<Triple<SearchGroup,Int,Int>> { it.second / 100 }
            .thenByDescending { it.third }
            .thenByDescending { it.second }
        val comparator=when (sort) {
            SearchSort.Match -> relevance
            SearchSort.Year -> compareByDescending<Triple<SearchGroup,Int,Int>> { it.first.film.work.year }.then(relevance)
            SearchSort.Sources -> compareByDescending<Triple<SearchGroup,Int,Int>> { it.first.choices.size }.then(relevance)
        }
        return ordered.sortedWith(comparator).map { it.first }
    }
}
