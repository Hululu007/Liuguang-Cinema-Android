package cn.liuguang.cinema.ui

import androidx.compose.runtime.*
import cn.liuguang.cinema.CinemaModel
import cn.liuguang.cinema.data.*

internal data class SourceLabel(val name:String,val description:String)

@Composable internal fun rememberSourceLabels(model:CinemaModel,rows:List<Film>):Map<String,SourceLabel> {
    val repositories by model.catalog.entries.collectAsState()
    return remember(repositories,rows) {
        val positions=repositories.withIndex().associate { it.value.origin to it.index+1 }
        sourceLabels(rows) { hash ->
            val site=model.catalog.find(hash)
            val owner=site?.let { model.catalog.repositoryFor(it) }
            site?.name.orEmpty() to positions[owner?.origin]
        }
    }
}

// Prefer real metadata. Separate indistinguishable entries by order within
// the same site without exposing an internal id, path or signed playback URL.
internal fun sourceLabels(rows:List<Film>,lookup:(String)->Pair<String,Int?>):Map<String,SourceLabel> {
    val counts=rows.groupingBy { it.site }.eachCount()
    val sites=counts.keys.associateWith(lookup)
    val current=mutableMapOf<String,Int>()
    return rows.associate { film ->
        val (site,repo)=sites.getValue(film.site)
        val total=counts.getValue(film.site)
        val index=(current[film.site] ?: 0)+1
        current[film.site]=index
        val version=if (total>1) "  ·  $index/$total" else ""
        val title=site.ifBlank { "其他来源" }+version
        val size=film.lines.maxOfOrNull { it.episodes.size } ?: 0
        val hints=listOfNotNull(
            repo?.let { "仓 $it" },
            film.name,
            film.work.year,
            film.remark,
            if (size>1 && !film.remark.contains("${size}集")) "${size} 集" else null,
            if (film.lines.size>1) "${film.lines.size} 条线路" else null,
            film.genre,film.area,
            film.director.take(24)
        ).map { it.trim() }.filter { it.isNotBlank() && !it.contains("://") && it.none(Char::isISOControl) }.distinct()
        film.identity to SourceLabel(title,hints.joinToString(" · "))
    }
}
