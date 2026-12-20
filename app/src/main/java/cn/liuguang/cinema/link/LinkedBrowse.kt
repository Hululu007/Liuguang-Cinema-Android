package cn.liuguang.cinema.link

import cn.liuguang.cinema.catalog.requiresDirectory
import cn.liuguang.cinema.catalog.settingsDirectory
import cn.liuguang.cinema.data.*
import org.json.JSONObject
import java.util.UUID

// CinemaModel also opens untagged JSON menus, forms and QR cards locally.
// Treat their entire IDs as private before either wire format can create
// a playable row, a folder handle or an ordinary detail identifier.
internal fun Film.linkedPresentation(site: Site): Boolean =
    '{' in id && site.requiresDirectory && sitePresentation(id)

internal fun CatalogPage.linkedCards(site: Site, permitted: Boolean): CatalogPage {
    val safe = if (site.requiresDirectory && films.any { '{' in it.id && !it.isCatalogAction })
        copy(films = films.map { film ->
            if (!film.isCatalogAction && film.linkedPresentation(site)) film.copy(vodTag="action") else film
        })
    else this
    if (!permitted && safe.categories.isEmpty() && safe.films.isNotEmpty() &&
        safe.films.all { it.isCatalogAction || site.settingsDirectory && it.isCatalogFolder })
        throw UserProblem("interaction-permission")
    return safe
}

/** Read-only projections, owned by one authenticated connection. Menu commands
 * and private media grants live in different stores and are never accepted here. */
internal class LinkedBrowse(now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private data class Evidence(val site: Site, val film: Film, val filters: Map<String,String>,
                                val depth: Int, val hidden: Boolean)
    private val folders = BoundHandles<Evidence>(1024, 2 * 1024 * 1024, now)
    private val details = BoundHandles<Evidence>(4096, 4 * 1024 * 1024, now)
    private val salt = UUID.randomUUID().toString()

    internal class Selection(val request: CatalogRequest, val listing: Film? = null, val folder: Film? = null,
                             val depth: Int = 0, val exposedId: String = "", val token: String = "")

    fun select(site: Site, operation: String, value: String, page: Int, fields: Map<String,String>,
               card: String?): Selection {
        if (operation == "folder") {
            if (fields.isNotEmpty() || card != null || site.settingsDirectory) throw UserProblem("unsupported")
            val entry = folders.read(site.hash,value)
            if (entry.site !== site || !entry.film.isCatalogFolder) throw UserProblem("expired")
            return Selection(CatalogRequest("category",entry.film.id,page,entry.filters),
                folder = entry.film, depth = entry.depth)
        }
        if (card == null) {
            if (operation == "detail" && reserved(value)) throw UserProblem("expired")
            return Selection(CatalogRequest(operation,value,page,fields))
        }
        if (operation != "detail" || page != 1 || fields.isNotEmpty()) throw UserProblem("unsupported")
        val entry = details.read(site.hash,card)
        val expected = if (entry.hidden) ENTRY + card else entry.film.id
        if (entry.site !== site || expected != value || !DetailIdentity.mediaCard(entry.film))
            throw UserProblem("expired")
        return Selection(CatalogRequest("detail",entry.film.id),listing = entry.film,exposedId = value,token = card)
    }

    fun project(site: Site, selection: Selection, page: CatalogPage,
                episode: ((Film,Int,Int) -> String)?, action: ((Film) -> String?)?): JSONObject {
        val request = selection.request
        val detail = request.op == "detail"
        val folder = selection.folder
        val safe = if (folder == null && !detail) page else page.copy(categories = emptyList(), filters = null)
        val filtered = if (detail) safe.copy(films=safe.films.filter { it.id == request.value }) else safe
        return filtered.linkedCards(site,action != null).wire(detail,site,request.op == "search",episode,action) { film ->
            if (film.site != site.hash) return@wire JSONObject()
            if (film.isCatalogAction) return@wire null
            if (film.localShelfTitle) {
                if (detail || request.op == "search" && site.scriptSource?.uz != true ||
                    DetailIdentity.metadata(site,film.id,film) == null) return@wire JSONObject()
                // A session-local display key is not a provider ID. Never query or
                // persist it. Send only the public hints needed for a title search.
                return@wire label(film,TITLE + node(film)).apply {
                    if (length() != 0) put("vod_tag","title")
                }
            }
            if (detail && film.vodTag == UzVideoRows.TITLE && site.scriptSource?.uz == true && !site.fromPeer &&
                selection.token.isNotEmpty() && film.lines.isEmpty()) {
                return@wire label(film,selection.exposedId).apply {
                    if (length() != 0) put("lgc_card",selection.token).put("vod_tag","title")
                }
            }
            if (film.isCatalogFolder && site.settingsDirectory && action == null) return@wire JSONObject()
            if (film.isCatalogFolder && !site.settingsDirectory) {
                if (detail || selection.depth >= 32 || !validId(film.id) || film.id.trimStart().startsWith("{"))
                    return@wire JSONObject()
                val row = label(film,"")
                if (row.length() == 0) return@wire row
                val filters = if (request.op == "category") request.filters.toMap() else emptyMap()
                val entry = Evidence(site,light(film),filters,selection.depth + 1,true)
                val handle = folders.issue(site.hash,entry,weight(entry))
                return@wire row.put("vod_id",FOLDER + handle).put("vod_tag","folder").put("lgc_node",node(film))
            }
            if (site.settingsDirectory && action != null && film.lines.isEmpty()) return@wire null
            if (site.settingsDirectory || !DetailIdentity.mediaCard(film))
                return@wire if (folder != null || privatePath.containsMatchIn(film.id)) JSONObject() else null
            if (detail) {
                val exposed = selection.exposedId.ifBlank { film.id }
                val row = if (exposed.startsWith(ENTRY)) label(film,exposed) else film.wire(false)
                if (row.length() == 0) return@wire row
                if (selection.token.isNotEmpty()) row.put("lgc_card",selection.token)
                if (selection.token.isNotEmpty() && site.recommendationShelf && !site.fromPeer && film.lines.isEmpty())
                    row.put("vod_tag","title")
                return@wire row
            }
            if (!validId(film.id) || reserved(film.id)) return@wire JSONObject()
            val hidden = folder != null && !SyncRow.portableId(film.id) || privatePath.containsMatchIn(film.id)
            if (!hidden && (!site.requiresDirectory || site.fromPeer ||
                site.recommendationShelf && film.lines.isNotEmpty())) return@wire null
            val card = DetailIdentity.selectFile(site,folder,film)
            val row = if (hidden || folder != null) label(film,card.id) else film.wire(false)
            if (row.length() == 0) return@wire row
            val entry = Evidence(site,light(card),emptyMap(),selection.depth,hidden)
            val handle = details.issue(site.hash,entry,weight(entry))
            if (hidden) row.put("vod_id",ENTRY + handle).put("lgc_node",node(film))
            row.put("lgc_card",handle)
        }
    }

    private fun node(film: Film) = (salt + film.identity).sha256().take(32)

    private fun light(film: Film) = Film(film.site,film.id,film.name,picture=film.picture,year=film.year,
        area=film.area,director=film.director,vodTag=film.vodTag,folderDetailKey=film.folderDetailKey)

    private fun weight(entry: Evidence): Int = with(entry.film) {
        128 + id.length + name.length + picture.length + year.length + area.length + director.length +
            entry.filters.entries.sumOf { it.key.length + it.value.length }
    }

    private fun label(film: Film, id: String): JSONObject {
        if (film.name.isBlank() || film.name.length > 512 || film.name.any(Char::isISOControl) ||
            privatePath.containsMatchIn(film.name) || ":/" in film.name || ":\\" in film.name) return JSONObject()
        val row = JSONObject().put("vod_id",id).put("vod_name",film.name)
        if (film.year.matches(year)) row.put("vod_year",film.year)
        val poster = CoverArt.wireUrl(film.picture)
        if (Net.isPublicEndpoint(poster)) row.put("vod_pic",poster)
        return row
    }

    private fun validId(value: String) = value.length in 1..8192 && value.none(Char::isISOControl)

    companion object {
        const val TITLE = "lgc-title:"
        const val ENTRY = "lgc-entry:"
        const val FOLDER = "lgc-folder:"
        private val year = Regex("[0-9]{4}")
        private val privatePath = Regex("""(?i)(?:^|[\s：(\[=])(?:file:|content:|smb:|[a-z]:[\\/]|[\\/]|%(?:2f|5c))""")
        private fun reserved(value: String) = value.startsWith(LOCAL_SHELF) || value.startsWith("lgc-") &&
            listOf(TITLE,ENTRY,FOLDER,"lgc-action:","lgc-phone:","lgc-id:").any(value::startsWith)
    }
}
