package cn.liuguang.cinema.data

/** The list may merge choices visually, but an ID, provider and playback history
 * always belong to one result. A missing year or two cuts on one site is ambiguous. */
data class SearchGroup(val film: Film,val choices: List<Film>)

fun groupSearch(results: List<Film>): List<SearchGroup> {
    val buckets = linkedMapOf<Pair<String,String>,MutableList<Film>>()
    val byId = HashMap<String,List<Film>>()
    for (film in results) {
        val title = film.name.trim()
        val year = film.year.trim()
        if (title.isBlank() || year.length != 4 || year.any { !it.isDigit() }) continue
        buckets.getOrPut(title.lowercase() to year) { mutableListOf() }.add(film)
    }
    for (batch in buckets.values) {
        if (batch.size < 2 || batch.distinctBy { it.site }.size != batch.size) continue
        batch.forEach { byId[it.identity] = batch }
    }
    return results.mapNotNull { film ->
        val choices = byId[film.identity] ?: listOf(film)
        if (choices.first() === film) SearchGroup(film,choices) else null
    }
}
