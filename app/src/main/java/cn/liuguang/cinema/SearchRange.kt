package cn.liuguang.cinema

import cn.liuguang.cinema.data.*

/** Called only for the current query and repository generation. Empty or failed
 * sites are never treated as successful matches. A new submit refreshes the source. */
internal fun SearchState.filterToSite(site: String): SearchState? {
    if (loading || errors != 0 || finished != total) return null
    if (site.isEmpty()) return this
    val rows = results.filter { it.site == site }
    if (rows.isEmpty()) return null
    return copy(results=rows, finished=1, total=1, next=next.filterKeys { it==site },sites=sites.filterKeys { it==site })
}

internal fun SearchState.plusSitePage(site:String, page:SearchState):SearchState? {
    if (keyword != page.keyword || revision != page.revision || started != page.started ||
        site !in next || page.loading || page.errors != 0 || page.results.any { it.site != site }) return null
    val list = (results + page.results).distinctBy { it.identity }
    return copy(results = list, next = (next - site) + page.next.filterKeys { it==site },
        sites=sites + page.sites.filterKeys { it == site })
}

/** Bili video and series use distinct queries. Collapse mirrors only within
 * the same query type, retaining the site chosen for an explicit scope. */
internal fun searchOrder(candidates: List<Site>, selected: Site?, pinned: List<String>, next: Map<String,Int>,
                         exclude: Site? = null): List<Site> =
    searchOrder(candidates, selected, pinned, next, exclude, selected?.source.orEmpty())

internal fun searchOrder(candidates: List<Site>, selected: Site?, pinned: List<String>, next: Map<String,Int>,
                         exclude: Site?, currentRepo: String): List<Site> {
    val ranks = pinned.withIndex().associate { it.value to it.index }
    val activeRepo = currentRepo.ifBlank { selected?.source.orEmpty() }
    fun lookup(site: Site) = when {
        site.bili -> if (BiliDirectory.searchesSeasons(site)) "bili-series" else "bili-video"
        site.curated -> "public-list"
        else -> site.hash
    }
    val avoid = exclude?.let(::lookup)
    val distinct = candidates.asSequence()
        .filter { it.offersSearch && (exclude == null || it.changeable && !it.curated) && lookup(it) != avoid }
        .filter { next.isEmpty() || it.hash in next }
        .sortedWith(compareBy<Site> { if (it === selected) -1 else 0 }
            .thenBy { if (activeRepo.isNotEmpty() && it.source == activeRepo) 0 else 1 }
            .thenBy { ranks[it.hash] ?: Int.MAX_VALUE })
        .distinctBy(::lookup).toList()
    // Prioritize current repository sites first (interleaving duplicate spider APIs so
    // parallel search lanes never stall on a single per-API mutex), then interleave
    // remaining repositories. Unvisited first pages precede pagination.
    val positions = mutableMapOf<String,Int>()
    val apiDepth = mutableMapOf<String,Int>()
    return distinct.map { site ->
        val repoPos = (positions[site.source] ?: 0).also { positions[site.source] = it + 1 }
        val apiKey = if (site.isSpider && !site.script && site.api.isNotBlank()) "${site.source}\u0000${site.api}" else ""
        val sameApiRank = if (apiKey.isEmpty()) 0 else (apiDepth[apiKey] ?: 0).also { apiDepth[apiKey] = it + 1 }
        Triple(site, repoPos, sameApiRank)
    }.sortedWith(compareBy<Triple<Site,Int,Int>> { next[it.first.hash] ?: 1 }
        .thenBy { if (it.first === selected) -1 else 0 }
        .thenBy { if (activeRepo.isNotEmpty() && it.first.source == activeRepo) 0 else 1 }
        .thenBy { ranks[it.first.hash] ?: Int.MAX_VALUE }
        .thenBy { !it.first.builtIn }
        .thenBy { it.third }
        .thenBy { it.second }).map { it.first }
}

internal fun rankPredictions(query: String, history: List<String>, local: List<String>, remote: List<String>): List<String> {
    val matcher=SearchRelevance(query)
    val seen=hashSetOf<String>()
    val scored=mutableListOf<Triple<String,Int,Int>>()
    for ((tier,pool) in listOf(0 to history,1 to local,2 to remote)) for (raw in pool) {
        val name=raw.trim()
        if (name.length !in 1..128 || name.any(Char::isISOControl) || name.contains("://")) continue
        val relevance=matcher.title(name)
        if (tier<2 && relevance<530 || !seen.add(name.lowercase(java.util.Locale.ROOT))) continue
        scored+=Triple(name,relevance-tier*12,name.length)
    }
    return scored.sortedWith(compareByDescending<Triple<String,Int,Int>> { it.second }.thenBy { it.third })
        .take(8).map { it.first }
}

internal class SearchPredictions(private val clock: () -> Long = { System.nanoTime()/1_000_000 }) {
    private data class Key(val revision: Long,val scope: String,val query: String)
    private data class Entry(val names: List<String>,val expires: Long)
    private val cache = linkedMapOf<Key,Entry>()
    private val slow = linkedMapOf<String,Long>()
    fun clear() { cache.clear(); slow.clear() }
    fun healthy(site: String) = (slow[site] ?: 0L) <= clock()
    fun failed(site: String) { if (slow.size >= 96) slow.remove(slow.keys.first()); slow[site] = clock()+180_000 }
    fun fresh(revision: Long,scope: String,query: String) = cache[Key(revision,scope,query.lowercase(java.util.Locale.ROOT))]?.expires?.let { it > clock() } == true
    fun names(revision: Long,scope: String,query: String): List<String> {
        val text = query.lowercase(java.util.Locale.ROOT)
        cache[Key(revision,scope,text)]?.takeIf { it.expires > clock() }?.let { return it.names }
        return (text.length-1 downTo 2).asSequence().flatMap { length ->
            cache[Key(revision,scope,text.take(length))]?.takeIf { it.expires > clock() }?.names.orEmpty().asSequence()
        }.filter { it.contains(query,true) }.distinct().take(8).toList()
    }
    fun put(revision: Long,scope: String,query: String,names: List<String>) {
        cache.entries.removeAll { it.value.expires <= clock() || it.key.revision != revision }
        if (cache.size >= 64) cache.remove(cache.keys.first())
        cache[Key(revision,scope,query.lowercase(java.util.Locale.ROOT))] = Entry(names.distinct().take(24),clock()+300_000)
    }
}
