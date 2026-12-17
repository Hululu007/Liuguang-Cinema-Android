package cn.liuguang.cinema

import cn.liuguang.cinema.data.Site

/** Called only for the current query and repository generation. Empty or failed
 * sites are never treated as successful matches. A new submit refreshes the source. */
internal fun SearchState.filterToSite(site: String): SearchState? {
    if (loading || errors != 0 || finished != total) return null
    if (site.isEmpty()) return this
    val rows = results.filter { it.site == site }
    if (rows.isEmpty()) return null
    return copy(results=rows, finished=1, total=1, next=next.filterKeys { it==site })
}

internal fun SearchState.plusSitePage(site:String, page:SearchState):SearchState? {
    if (keyword != page.keyword || revision != page.revision || started != page.started ||
        site !in next || page.loading || page.errors != 0 || page.results.any { it.site != site }) return null
    val list = (results + page.results).distinctBy { it.identity }
    return copy(results = list, next = (next - site) + page.next.filterKeys { it==site })
}

/** A single visitor search covers all Bili shelves. Both the watch-list feed and
 * individual sites retain their own identities when a scope was chosen explicitly. */
internal fun searchOrder(candidates: List<Site>, selected: Site?, pinned: List<String>, next: Map<String,Int>,
                         exclude: Site? = null): List<Site> {
    val ranks = pinned.withIndex().associate { it.value to it.index }
    fun lookup(site: Site) = when {
        site.bili -> "public-bili"
        site.curated -> "public-list"
        else -> site.hash
    }
    val avoid = exclude?.let(::lookup)
    val distinct = candidates.asSequence()
        .filter { it.searchable && (exclude == null || it.changeable && !it.curated) && lookup(it) != avoid }
        .filter { next.isEmpty() || it.hash in next }
        .sortedBy { if (it === selected) -1 else ranks[it.hash] ?: Int.MAX_VALUE }
        .distinctBy(::lookup).toList()
    // Interleave large repositories. Unvisited first pages precede pagination.
    val positions = mutableMapOf<String,Int>()
    return distinct.map { site -> site to (positions[site.source] ?: 0).also { positions[site.source] = it+1 } }
        .sortedWith(compareBy<Pair<Site,Int>> { next[it.first.hash] ?: 1 }
            .thenBy { if (it.first === selected) -1 else ranks[it.first.hash] ?: Int.MAX_VALUE }
            .thenBy { !it.first.builtIn }.thenBy { it.second }).map { it.first }
}
