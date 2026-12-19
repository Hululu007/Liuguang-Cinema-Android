package cn.liuguang.cinema.data

import cn.liuguang.cinema.catalog.requiresDirectory
import cn.liuguang.cinema.catalog.settingsDirectory
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Some local adapters use a decorated list key (page URL, identifier plus
 * flags) and return the bare identifier on detail. Never substitute a merely
 * similar title, numeric substring, a hostname, or the first hit from a list. */
internal object DetailIdentity {
    private fun containsToken(listId: String, detailId: String): Boolean {
        if (detailId.length !in 3..2048 || listId.length <= detailId.length ||
            detailId.any(Char::isISOControl)) return false
        val url = listId.toHttpUrlOrNull()
        if (url != null) {
            // Some adapters use the complete relative path (including the
            // extension) on cards and an absolute URI in the detail response.
            val path = detailId.removePrefix("./").removePrefix("/")
            if (path.isNotEmpty() && '/' in detailId && path.split('/').none { it in setOf("",".","..") } &&
                path.none { it in "?#\\" } && url.encodedPath == "/$path") return true
            if (url.pathSegments.any { it == detailId || it.substringBeforeLast('.',it) == detailId }) return true
            return url.queryParameterNames.any { key ->
                key.lowercase() in setOf("id","vid","vod_id","vodid","aid","mid","sid") &&
                    url.queryParameterValues(key).singleOrNull() == detailId
            }
        }
        // Match complete components only. Never strip a digit or a letter
        // from a different work, or decode an opaque URL as free text.
        val delimiters = "|$#@&=/?:,;~_+"
        val start = listId.indexOf(detailId)
        if (start < 0 || listId.indexOf(detailId,start+1) >= 0) return false
        val end = start + detailId.length
        return (start == 0 || listId[start-1] in delimiters) &&
            (end == listId.length || listId[end] in delimiters)
    }

    /** Preserve a real card from a known metadata shelf only when its own
     * component confirms that it has no detail. Never fabricate a playable line. */
    fun metadata(site: Site,id: String,card: Film?): Film? = card?.takeIf {
        site.recommendationShelf && !site.fromPeer && site.requiresDirectory &&
            it.site == site.hash && id.isNotBlank() && it.id == id && it.name.isNotBlank() &&
            it.vodTag.isBlank() && it.lines.isEmpty() && !id.trimStart().startsWith("{")
    }?.copy(publicOnly=true,webPage="",lyrics="",sidecar="")

    /** Some folder listings include a "线路" file whose opaque key opens all
     * streams for the parent work. The file's label isn't the work title.
     * Only the local folder UI may supply this evidence, never a peer. */
    fun selectFile(site: Site,parent: Film?,item: Film): Film {
        if (parent == null || !parent.vodTag.equals("folder",true) || !item.vodTag.equals("file",true) ||
            !site.requiresDirectory || site.settingsDirectory || site.fromPeer || site.recommendationShelf ||
            item.site != site.hash || parent.site != item.site || parent.id.isBlank() || parent.id == item.id ||
            parent.name.isBlank() || item.id.isBlank() || item.id.length > 8192 || item.lines.isNotEmpty() ||
            item.id.trimStart().startsWith("{") || item.id.any(Char::isISOControl) ||
            listOf("线路","播放源","全部播放").none { it in item.name }) return item
        return Film(item.site,item.id,parent.name,parent.picture,parent.wide,year=parent.year,area=parent.area,
            director=parent.director,publicOnly=parent.publicOnly || item.publicOnly,vodTag="file",folderDetailKey="")
    }

    fun bookmark(row: org.json.JSONObject): Film? {
        val film = CatalogCodec.film(row,row.text("site")) ?: return null
        val fingerprint = row.text("folderDetailKey")
        if (fingerprint.length != 64 || !fingerprint.all { it in '0'..'9' || it in 'a'..'f' }) return film
        return film.copy(folderDetailKey=fingerprint)
    }

    fun bind(response: CatalogPage,id: String,card: Film? = null,site: Site? = null): CatalogPage {
        if (card?.folderDetailKey != null) {
            val entry = response.films.singleOrNull()
            if (site != null && site.requiresDirectory && !site.fromPeer && !site.settingsDirectory &&
                !site.recommendationShelf && card.site == site.hash && card.id == id && entry?.site == card.site &&
                entry.id.isNotBlank() && entry.vodTag.isBlank() && entry.lines.any { it.episodes.isNotEmpty() } &&
                card.sameWorkAs(entry) && (if (card.folderDetailKey.isEmpty()) card.vodTag == "file"
                    else card.folderDetailKey == entry.identity)) {
                return response.copy(films=listOf(entry.copy(id=id,folderDetailKey=entry.identity)))
            }
            throw UserProblem("目录中的作品已变化，请重新打开目录")
        }
        if (response.films.any { it.id == id }) return response
        if (response.films.isEmpty()) {
            if (site != null) metadata(site,id,card)?.let { return response.copy(films=listOf(it)) }
            throw UserProblem("站点没有返回作品详情，请重试或更换来源")
        }
        val match = response.films.singleOrNull()
        if (match != null && card != null && card.site == match.site && card.id == id &&
            match.vodTag.isBlank() && card.vodTag.isBlank() && match.lines.any { it.episodes.isNotEmpty() } &&
            (containsToken(id,match.id) || (match.id.web() && containsToken(match.id,id))) &&
            card.sameWorkAs(match)) {
            // Keep the list key for subsequent refresh, favorites and resume.
            return response.copy(films = listOf(match.copy(id=id)))
        }
        throw UserProblem("该作品已变更，请刷新片单")
    }
}
