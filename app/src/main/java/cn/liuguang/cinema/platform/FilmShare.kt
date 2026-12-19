package cn.liuguang.cinema.platform

import cn.liuguang.cinema.data.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Only the original public page or an explicitly public episode can leave the app.
 * No Playback object is accepted here. Resolved streams, headers, API endpoints,
 * private shares and local file locations are deliberately unavailable. */
internal class ShareDraft(val film: Film, val line: Int, val index: Int, val position: Long = 0)

internal object FilmShare {
    private val pointer = Regex("""(?i)\b(?:[a-z][a-z0-9+.\-]*://|magnet:|www\.)[^\s<>]+""")
    private val secretPath = Regex("""(?i)(?:token|ticket|cookie|password|passwd|session|sign(?:ature)?[=_/-]|access_key|auth[_/-]?key|secret|bearer|/api/|/proxy/|/login/|/dav/|/webdav/|[a-z0-9_-]{48,})""")
    private val pageForm = Regex("""(?i)/(?:watch|video|bangumi|vod(?:play|detail)?|play|film|movie|detail|show|v)(?:[/._-]|$)""")
    private val biliKey = Regex("""bili:([1-9][0-9]{0,18}):([1-9][0-9]{0,18}):([0-9]{1,19})""")
    private val stableKeys = setOf("id","v","vid","cid","aid","bvid","p","page","ep","epid","season_id","episode","season")
    private val stableValue = Regex("""[a-zA-Z0-9_-]{1,32}""")
    private val tracking = setOf("spm","from","ref","share_source","share_medium","share_plat","share_session_id")
    private fun publicPage(raw: String, declared: Boolean): String? {
        if (raw.length !in 10..2048 || raw.any(Char::isISOControl) || '\\' in raw) return null
        val address = raw.toHttpUrlOrNull()?.takeIf { Net.publicTarget(it) && it.encodedUsername.isEmpty() &&
            it.encodedPassword.isEmpty() } ?: return null
        val path = address.pathSegments.joinToString("/")
        if (path.any(Char::isISOControl) || '%' in path || path.contains('=') ||
            address.pathSegments.any { '/' in it || '\\' in it || '@' in it } ||
            secretPath.containsMatchIn("/$path") || CloudShare.parse(raw) != null ||
            address.host.endsWith(".bilivideo.com") || address.host.endsWith(".bilivideo.cn")) return null
        BiliWebPage.parse(raw)?.let { return it.address }
        val media = runCatching { raw.mediaUrl() }.getOrDefault(false)
        if (!declared && !media && !pageForm.containsMatchIn("/$path")) return null
        val url = address.newBuilder().query(null).fragment(null)
        for (key in address.queryParameterNames) {
            val lower = key.lowercase()
            if (lower in tracking || lower.startsWith("utm_")) continue
            val value = address.queryParameterValues(key).singleOrNull() ?: return null
            if (media || lower !in stableKeys || !stableValue.matches(value)) return null
            url.addQueryParameter(key,value)
        }
        return url.build().takeUnless { it.encodedPath == "/" && it.querySize == 0 }?.toString()
    }

    fun link(film: Film, line: Int, index: Int): String? {
        if (film.site in setOf("local","download","live","cloud","cast") || film.site.startsWith("drive:") ||
            film.site.startsWith("server:") || film.site.startsWith("ephemeral:") ||
            film.isCatalogAction || film.isCatalogFolder) return null
        val episode = film.lines.getOrNull(line)?.episodes?.getOrNull(index)
        val raw = episode?.url.orEmpty()
        biliKey.matchEntire(raw)?.let { key ->
            val (aid,cid,ep) = key.destructured
            if (ep!="0") return "https://www.bilibili.com/bangumi/play/ep$ep"
            val base = BiliWebPage.parse(film.webPage)?.takeUnless { it.season }?.id ?: "av$aid"
            val page = episode?.publicPart?.takeIf { it > 0 }?.let { "p=$it" } ?: "cid=$cid"
            return "https://www.bilibili.com/video/$base?$page"
        }
        BiliWebPage.parse(raw)?.let { return it.address }
        // Prefer a stable episode page and the publisher's landing page over a CDN file.
        val exact = publicPage(raw,false)
        return exact?.takeUnless { it.mediaUrl() } ?: publicPage(film.webPage,true) ?: exact
            ?: publicPage(film.id,false)
    }

    private fun clean(raw: String, limit: Int): String =
        CinemaShare.sanitizeText(raw.take(8192).replace(pointer," "),limit)
            .replace(Regex("""[\u202a-\u202e\u2066-\u2069]"""),"").trim()
    fun details(film: Film, episode: String): String {
        val name = clean(film.name,150)
        val part = clean(episode,100).takeUnless { it == name }.orEmpty()
        val facts = listOf(film.year,film.area,film.genre,film.remark).map { clean(it,42) }.filter { it.isNotBlank() }.distinct()
        return listOfNotNull(
            name.takeIf { it.isNotBlank() }?.let { "《$it》" + if (part.isEmpty()) "" else " · $part" },
            facts.joinToString(" · ").takeIf { it.isNotBlank() },
            clean(film.director,80).takeIf { it.isNotBlank() }?.let { "导演  $it" },
            clean(film.actor,130).takeIf { it.isNotBlank() }?.let { "主演  $it" },
            clean(film.description,420).takeIf { it.isNotBlank() }
        ).joinToString("\n")
    }

    fun text(details: String?, link: String?, position: Long?): String = listOfNotNull(
        details?.takeIf { it.isNotBlank() },
        position?.takeIf { it>0 }?.let { "看到 " + formatTime(it) },
        link?.takeIf { it.isNotBlank() }
    ).joinToString("\n")
}
