package cn.liuguang.cinema.link

import cn.liuguang.cinema.data.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

internal const val REPOS = 1
internal const val HISTORY = 2
internal const val FAVORITES = 4
internal const val PREFERENCES = 8
internal const val ALL = 15
internal const val MAX_ROWS = 480
internal const val RECENT_ROWS = 8

internal fun rotateRows(rows: Collection<SyncRow>, after: String, limit: Int): List<SyncRow> {
    val sorted = rows.sortedBy { it.identity }
    return (sorted.filter { it.identity > after } + sorted.filter { it.identity <= after }).take(limit)
}

internal data class SyncPage(val rows: List<SyncRow>, val remaining: Int) {
    val nextCursor get() = if (remaining == 0) "" else rows.last().identity
}

// Imports rotate past failed URLs. Outbound pages instead stop at the end of a
// sweep, even if fewer than MAX_ROWS remain. Edits behind the cursor go next time.
internal fun batchRows(rows: Collection<SyncRow>, after: String): SyncPage {
    val ordered = rows.asSequence().filter { it.identity > after }
        .groupingBy { it.key }.reduce { _, a, b -> if (b.at > a.at) b else a }
        .values.sortedBy { it.identity }
    val result = mutableListOf<SyncRow>()
    var bytes = 0
    for (row in ordered) {
        if (result.size >= MAX_ROWS) break
        val size = row.json().toString().toByteArray().size + 1
        if (bytes + size > 512 * 1024) break
        bytes += size
        result += row
    }
    check(result.isNotEmpty() || ordered.isEmpty())
    return SyncPage(result, ordered.size - result.size)
}

internal data class SyncRow(val scope: Int, val id: String, val at: Long,
    val site: String = "", val title: String = "", val line: String = "", val episode: String = "",
    val position: Long = 0L, val duration: Long = 0L, val value: String = "") {
    val key get() = "$scope|$site|$id"
    val identity by lazy { key.sha256() }
    val filmId get() = (site + "\u0000" + id).sha256()
    fun confidential(privacy: LinkedPrivacy): Boolean = scope == HISTORY &&
        (privacy.confidential(id) || privacy.confidential(title) || privacy.confidential(line) || privacy.confidential(episode))
    fun json() = JSONObject().put("scope",scope).put("id",id).put("at",at)
        .put("site",site).put("title",title).put("line",line).put("episode",episode)
        .put("position",position).put("duration",duration).put("value",value)
    fun valid(scopes: Int, now: Long): Boolean {
        if (scope and scopes == 0 || at !in 1..(now + 60_000)) return false
        if (scope == PREFERENCES) return site.isEmpty() && title.isEmpty() && line.isEmpty() &&
            episode.isEmpty() && position==0L && duration==0L && LinkedChoices.valid(id,value)
        if (value.isNotEmpty() || title.isBlank() || !title.safe(160)) return false
        if (scope != HISTORY && (line.isNotEmpty() || episode.isNotEmpty() || position != 0L || duration != 0L)) return false
        if (scope == REPOS) return site.isEmpty() && publicRepository(id)
        return scope in setOf(HISTORY,FAVORITES) && site.isKey() && portableId(id) &&
            line.safe(64) && episode.safe(96) &&
            position in 0..5_184_000_000L && duration in 0..5_184_000_000L && (duration == 0L || position <= duration)
    }
    companion object {
        private val privateMarkers = listOf("token=", "password=", "apikey=", "cookie=", "cookie:",
            "local-shelf:", "lgc-title:", "lgc-folder:", "lgc-entry:",
            "authorization:", "authorization=", "sessdata=", "bduss=", "lg_site=", "lgc-action:", "lgc-phone:", "lgc-id:",
            "://",":\\","\\\\")
        private val escapedAscii = Regex("%[0-7][0-9a-fA-F]")
        private fun String.portableContent(): Boolean {
            val normalized = if ('%' in this) escapedAscii.replace(replace("%25","%")) {
                it.value.substring(1).toInt(16).toChar().toString()
            } else this
            val compact = normalized.filterNot(Char::isWhitespace)
            return normalized.none(Char::isISOControl) && privateMarkers.none { compact.contains(it,true) }
        }
        // Opaque work IDs may contain separators, but never carry session handles or credentials.
        internal fun portableId(id: String) = id.length in 1..512 && id !in setOf(".","..") &&
            id.all { it.isLetterOrDigit() || it in "_-.~:=+" } &&
            id.portableContent()
        fun read(row: JSONObject): SyncRow {
            val scope = row.optInt("scope")
            // A legacy favorite may reuse a history object. Only consume its card fields.
            if (scope == FAVORITES) return SyncRow(scope,row.text("id"),row.optLong("at"),row.text("site"),
                row.text("title"),value = row.text("value"))
            return SyncRow(scope,row.text("id"),row.optLong("at"),row.text("site"),
                row.text("title"),row.text("line"),row.text("episode"),row.optLong("position"),row.optLong("duration"),row.text("value"))
        }
        fun publicRepository(url: String): Boolean {
            if (url.length !in 9..512 || !url.web() || url.any { it in "?#@\\" }) return false
            val parsed = url.toHttpUrlOrNull() ?: return false
            return Net.publicTarget(parsed) && parsed.pathSegments.all { segment ->
                segment.length < 100 && listOf("token","password","apikey").none { segment.contains(it,true) }
            }
        }
        private fun String.safe(limit: Int) = length <= limit && none(Char::isISOControl) && "://" !in this && portableContent()
    }
}
