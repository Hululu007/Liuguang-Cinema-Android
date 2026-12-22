package cn.liuguang.cinema

import cn.liuguang.cinema.data.CatalogPage
import cn.liuguang.cinema.data.Site
import cn.liuguang.cinema.data.Film

/** Only owned by the current browse path. A directory is never a selected home site. */
internal class DirectoryFolder(val site: Site, val entry: Film, val depth: Int,
                               val filters: Map<String,String> = emptyMap(),
                               val returnDrive: Site? = null) {
    // A settings home has no category ID. Only an explicit UI shortcut
    // constructs it. Children continue through the regular category endpoint.
    fun settingsRows(home: CatalogPage): CatalogPage {
        check(returnDrive != null)
        val groups = home.categories.mapNotNull { category ->
            val key = category.id
            if (key.isBlank() || key.length > 65536 || key.any(Char::isISOControl) ||
                key.trimStart().startsWith("{") || category.name.isBlank()) return@mapNotNull null
            Film(site.hash,key,category.name,vodTag="folder")
        }
        return CatalogPage(films=(home.films + groups).distinctBy { it.identity })
    }

    val id get() = entry.id
    val name get() = entry.name
    data class Revision(val catalog: Long, val drives: Long, val bili: Long)
    data class Listing(val version: Revision, val page: CatalogPage)

    var saved: Listing? = null
    var index = 0
    var offset = 0
    var focus = ""
}
