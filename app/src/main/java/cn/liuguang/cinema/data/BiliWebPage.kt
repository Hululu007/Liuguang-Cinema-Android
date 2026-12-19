package cn.liuguang.cinema.data

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/** A catalog can publish a Bilibili part directly instead of a bili: key.
 * Only an official URL identifies the video. Never reuse the supplied query,
 * headers or referer for a signed-in API request. */
internal class BiliWebPage private constructor(val id: String, val part: Int?, val cid: Long?) {
    val season get() = id.startsWith("ss") || id.startsWith("ep")
    val address get() = "https://www.bilibili.com/" + (if (season) "bangumi/play/" else "video/") +
        id + listOfNotNull(part?.let { "p=$it" },cid?.let { "cid=$it" }).let {
            if (it.isEmpty()) "" else it.joinToString("&","?")
        }

    /** Identify the exact raw row before preview filtering or de-duplication
     * can change the apparent index. Never replace a missing part with #1. */
    fun episode(data: JSONObject): String {
        fun invalid(): Nothing = throw UserProblem("哔哩哔哩分集已变化，请重新选择")
        if (id.startsWith("av") && data.text("aid") != id.drop(2) ||
            id.startsWith("BV") && data.text("bvid") != id ||
            id.startsWith("ss") && data.text("season_id") != id.drop(2)) invalid()
        val rows = data.objects(if (season) "episodes" else "pages")
        val selected = rows.withIndex().singleOrNull { (index,row) ->
            val correct = when {
                id.startsWith("ep") -> row.text("id") == id.drop(2)
                season -> true
                part == null && cid != null -> true
                else -> row.optInt("page",index+1) == (part ?: 1)
            }
            correct && (cid == null || row.optLong("cid") == cid)
        }?.value ?: invalid()
        val aid = (if (season) selected else data).optLong("aid")
        val content = selected.optLong("cid")
        val episode = if (season) selected.optLong("id") else 0
        if (aid <= 0 || content <= 0 || season && episode <= 0) invalid()
        return "bili:$aid:$content:$episode"
    }

    companion object {
        private val video = Regex("/video/(BV[a-zA-Z0-9]{10}|av[1-9][0-9]{0,18})/?")
        private val season = Regex("/bangumi/play/((?:ep|ss)[1-9][0-9]{0,18})/?")
        private val hosts = setOf("www.bilibili.com","bilibili.com","m.bilibili.com")
        fun parse(raw: String): BiliWebPage? {
            if (raw.length !in 20..8192 || !raw.contains("bilibili.com",true) ||
                '\\' in raw || raw.any { it.isISOControl() }) return null
            val url = raw.toHttpUrlOrNull() ?: return null
            if (url.host !in hosts || url.port != okhttp3.HttpUrl.defaultPort(url.scheme) ||
                url.username.isNotEmpty() || url.password.isNotEmpty()) return null
            val path = url.encodedPath
            val id = (video.matchEntire(path) ?: season.matchEntire(path))?.groupValues?.get(1) ?: return null
            fun number(key: String): Long? {
                val values = url.queryParameterValues(key)
                if (values.isEmpty()) return null
                return values.singleOrNull()?.takeIf { it.length in 1..19 && it.all { c -> c in '0'..'9' } }
                    ?.toLongOrNull()?.takeIf { it > 0 } ?: throw UserProblem("哔哩哔哩分集参数无效")
            }
            val part = number("p")?.let {
                if (it > Int.MAX_VALUE || id.startsWith("ep") || id.startsWith("ss"))
                    throw UserProblem("哔哩哔哩分集参数无效")
                it.toInt()
            }
            return BiliWebPage(id,part,number("cid"))
        }
    }
}
