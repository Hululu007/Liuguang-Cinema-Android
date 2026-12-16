package cn.liuguang.cinema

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
