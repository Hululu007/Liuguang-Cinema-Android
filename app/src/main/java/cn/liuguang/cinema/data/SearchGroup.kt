package cn.liuguang.cinema.data

data class SearchGroup(val film: Film,val choices: List<Film>)

fun groupSearch(results: List<Film>): List<SearchGroup> = groupSearch(results, emptySet(), "")

fun groupSearch(results: List<Film>, preferredSites: Set<String> = emptySet(), selectedSite: String = ""): List<SearchGroup> {
    val unique = results.distinctBy(Film::identity)
    fun orderChoices(list: List<Film>): List<Film> {
        if (list.size < 2 || (preferredSites.isEmpty() && selectedSite.isEmpty())) return list
        return list.sortedBy { film ->
            when {
                selectedSite.isNotEmpty() && film.site == selectedSite -> 0
                film.site in preferredSites -> 1
                else -> 2
            }
        }
    }
    val byId = HashMap<String,List<Film>>()
    for ((title, batch) in unique.filterNot { it.isCatalogAction || it.isCatalogFolder }.groupBy { it.work.title }) {
        if (title.isEmpty() || batch.size < 2) continue
        val byYear = batch.groupBy { it.work.year }
        // Only include missing years when they cannot join different remakes.
        if (byYear.keys.count(String::isNotEmpty) <= 1) {
            if (canGroup(batch)) {
                val ordered = orderChoices(batch)
                ordered.forEach { byId[it.identity] = ordered }
            }
        } else for ((year, group) in byYear) {
            if (year.isNotEmpty() && canGroup(group)) {
                val ordered = orderChoices(group)
                ordered.forEach { byId[it.identity] = ordered }
            }
        }
    }
    val emitted = HashSet<String>()
    return unique.mapNotNull { film ->
        val choices = byId[film.identity] ?: listOf(film)
        val primary = choices.first()
        if (emitted.add(primary.identity)) SearchGroup(primary,choices) else null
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

/** Grouped search keeps different cuts visible. The switcher can also offer the
 * individual cuts for explicit selection, ordered by available evidence. Never
 * carry progress until the chosen detail and both episode identities are checked. */
internal fun Film.switchCandidates(rows: List<Film>): List<Film> {
    val target = this
    if (target.isCatalogAction || target.isCatalogFolder || target.work.title.isEmpty()) return emptyList()
    val desired = lines.maxOfOrNull { it.episodes.size } ?: 0
    fun score(candidate: Film): Int {
        val other = candidate.work
        var result = 0
        if (work.year.isNotEmpty() && work.year == other.year) result += 12
        if (work.directors.isNotEmpty() && work.directors.any { it in other.directors }) result += 10
        if (picture.isNotBlank() && picture == candidate.picture) result += 7
        if (remark.isNotBlank() && remark == candidate.remark) result += 4
        if (desired > 1 && candidate.lines.any { it.episodes.size == desired }) result += 3
        if (work.region.isNotEmpty() && work.region == other.region) result += 2
        return result
    }
    return rows.asSequence().filter {
        it.site != site && !it.isCatalogFolder && !it.isCatalogAction && sameWorkAs(it)
    }.distinctBy(Film::identity).map { it to score(it) }.sortedByDescending { it.second }.map { it.first }.toList()
}


// A source hand-off leaves independent per-site records. Give the newest one
// a single home tile only with positive work metadata. Do not merge the vault.
internal fun List<Film>.recentWorks(limit:Int):List<Film> {
    if (limit<=0) return emptyList()
    val seen=hashSetOf<String>()
    val result=ArrayList<Film>(minOf(size,limit))
    fun catalog(f:Film)=f.site!="local" && !f.site.startsWith("server:") && !f.site.startsWith("ephemeral:")
    for (film in this) {
        if (!seen.add(film.identity)) continue
        if (catalog(film) && film.work.year.isNotEmpty() && film.work.directors.isNotEmpty() &&
            result.any { old ->
                old.site!=film.site && catalog(old) && old.work.year==film.work.year &&
                    old.work.directors.isNotEmpty() && old.sameWorkAs(film) &&
                    (old.genre.isBlank() || film.genre.isBlank() || old.genre==film.genre)
            }) continue
        result+=film
        if (result.size==limit) break
    }
    return result
}

/** A failed prepare often reports zero, even when we handed off mid-episode. Once
 * ready, a seek to zero is intentional and must be honored. */
internal fun Playback.handoffPosition(position: Long, prepared: Boolean, rolling: Boolean): Long =
    if (live || rolling) 0L else position.coerceAtLeast(if (prepared) 0L else start.coerceAtLeast(0L))
