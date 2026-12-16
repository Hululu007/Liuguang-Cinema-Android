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

internal data class SyncRow(val scope: Int, val id: String, val at: Long,
    val site: String = "", val title: String = "", val line: String = "", val episode: String = "",
    val position: Long = 0L, val duration: Long = 0L, val value: String = "") {
    val key get() = "$scope|$site|$id"
    val identity by lazy { key.sha256() }
    val filmId get() = (site + "\u0000" + id).sha256()
    fun json() = JSONObject().put("scope",scope).put("id",id).put("at",at)
        .put("site",site).put("title",title).put("line",line).put("episode",episode)
        .put("position",position).put("duration",duration).put("value",value)
    fun valid(scopes: Int, now: Long): Boolean {
        if (scope and scopes == 0 || at !in 1..(now + 60_000)) return false
        if (scope == PREFERENCES) return id in Vault.preferences && when (id) {
            "scale" -> scale.matches(value) && value.toDouble() in .90..1.25
            "theme" -> value in setOf("system","classicLight","classicDark","summerLight","summerNight")
            else -> value == "true" || value == "false"
        }
        if (title.isBlank() || !title.safe(160)) return false
        if (scope == REPOS) return publicRepository(id)
        return scope in setOf(HISTORY,FAVORITES) && site.isKey() && id.length in 1..192 &&
            id.all { it.isLetterOrDigit() || it in "_-.~" } && line.safe(64) && episode.safe(96) &&
            position in 0..5_184_000_000L && duration in 0..5_184_000_000L && (duration == 0L || position <= duration)
    }
    companion object {
        private val scale = Regex("""[01](?:\.\d{1,4})?""")
        fun read(row: JSONObject) = SyncRow(row.optInt("scope"),row.text("id"),row.optLong("at"),row.text("site"),
            row.text("title"),row.text("line"),row.text("episode"),row.optLong("position"),row.optLong("duration"),row.text("value"))
        fun publicRepository(url: String): Boolean {
            if (url.length !in 9..512 || !url.web() || url.any { it in "?#@\\" }) return false
            val parsed = url.toHttpUrlOrNull() ?: return false
            return Net.publicTarget(parsed) && parsed.pathSegments.all { segment ->
                segment.length < 100 && listOf("token","password","apikey").none { segment.contains(it,true) }
            }
        }
        private fun String.safe(limit: Int) = length <= limit && none(Char::isISOControl) && "://" !in this && !contains("token=",true)
    }
}
