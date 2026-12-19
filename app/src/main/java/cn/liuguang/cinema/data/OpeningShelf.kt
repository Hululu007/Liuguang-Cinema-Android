package cn.liuguang.cinema.data

import cn.liuguang.cinema.catalog.settingsDirectory
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/** Used only for an unfiltered entry into a directory. Never rewrite an explicit
 * category selection. Keep the raw home and category ids for the next page. */
internal data class OpeningShelf(val category: String, val page: CatalogPage)

/** A cold native component can return a successful but completely empty
 * first page while it finishes loading its catalogue. Retry only that shape on
 * initial entry. Preserve a usable native list and explicit refresh semantics. */
internal suspend fun Site.enterHome(refresh: Boolean, read: suspend (Boolean) -> CatalogPage): CatalogPage {
    currentCoroutineContext().ensureActive()
    val first = read(refresh)
    currentCoroutineContext().ensureActive()
    if (refresh || !isSpider || fromPeer || hostTool() != SiteTool.None || settingsDirectory ||
        first.films.isNotEmpty() || first.categories.isNotEmpty() || first.filters != null ||
        protocol !in setOf(DirectoryProtocol.Standard,DirectoryProtocol.Shelf,DirectoryProtocol.CloudPlayback)) return first
    return withTimeoutOrNull(4500L) {
        kotlinx.coroutines.delay(320L)
        val next = read(true)
        currentCoroutineContext().ensureActive()
        next
    } ?: first
}

internal suspend fun Site.openingShelf(
    home: CatalogPage,
    query: suspend (CatalogRequest) -> CatalogPage
): OpeningShelf {
    currentCoroutineContext().ensureActive()
    if (home.films.isNotEmpty()) return OpeningShelf("",home)
    val ids = home.categories.asSequence().map { it.id }.filter { it.isNotBlank() && it.length <= 8192 }
        .distinct().take(3).toList()
    if (ids.isEmpty()) return OpeningShelf("",home)
    suspend fun read(id: String): OpeningShelf {
        currentCoroutineContext().ensureActive()
        val page = query(CatalogRequest("category",id))
        currentCoroutineContext().ensureActive()
        return OpeningShelf(id,page)
    }

    val first = read(ids.first())
    if (first.page.films.isNotEmpty() || ids.size == 1 || hostTool() != SiteTool.None ||
        settingsDirectory && !wallpaperDirectory) return first
    // A successful empty first shelf is common in rotating recommendation feeds.
    // Only read category pages, stop at the first usable one, never open a card.
    // A site prompt or a failed request must propagate through the normal UI path.
    return withTimeoutOrNull(2400L) {
        for (index in 1..ids.lastIndex) {
            val shelf = read(ids[index])
            if (shelf.page.films.isNotEmpty()) return@withTimeoutOrNull shelf
        }
        first
    } ?: first
}
