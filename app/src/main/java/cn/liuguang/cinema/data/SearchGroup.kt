package cn.liuguang.cinema.data

data class SearchGroup(val film: Film,val choices: List<Film>)

fun groupSearch(results: List<Film>): List<SearchGroup> {
    val unique = results.distinctBy(Film::identity)
    val byId = HashMap<String,List<Film>>()
    for ((title, batch) in unique.filterNot { it.isCatalogAction || it.isCatalogFolder }.groupBy { it.work.title }) {
        if (title.isEmpty() || batch.size < 2) continue
        val byYear = batch.groupBy { it.work.year }
        // Only include missing years when they cannot join different remakes.
        if (byYear.keys.count(String::isNotEmpty) <= 1) {
            if (canGroup(batch)) batch.forEach { byId[it.identity] = batch }
        } else for ((year, group) in byYear) {
            if (year.isNotEmpty() && canGroup(group)) group.forEach { byId[it.identity] = group }
        }
    }
    return unique.mapNotNull { film ->
        val choices = byId[film.identity] ?: listOf(film)
        if (choices.first() === film) SearchGroup(film,choices) else null
    }
}

private fun canGroup(group: List<Film>): Boolean {
    if (group.size < 2) return false
    val sites = HashSet<String>()
    var region = ""
    var common: Set<String>? = null
    for (film in group) {
        if (!sites.add(film.site)) return false // keep alternate cuts visible
        val work = film.work
        if (work.region.isNotEmpty()) {
            if (region.isNotEmpty() && region != work.region) return false
            region = work.region
        }
        if (work.directors.isNotEmpty()) {
            common = common?.intersect(work.directors) ?: work.directors
            if (common.isEmpty()) return false
        }
    }
    return true
}
