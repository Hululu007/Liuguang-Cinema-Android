package cn.liuguang.cinema.data

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray

/** Only used for local UZ detail rows. A share is an invitation to open
 * the existing drive flow, never an address to decode or send to a peer. */
internal object UzVideoRows {
    const val TITLE = "uz-title"

    fun withShares(film: Film, values: JSONArray): Film {
        val groups = linkedMapOf<Provider,MutableList<Episode>>()
        val used = hashSetOf<String>()
        fun share(raw: String): Pair<Provider,String>? {
            if (raw.length !in 1..8192 || raw.hasSiteMarker() || raw.any(Char::isISOControl)) return null
            val link = CloudShare.parse(raw) ?: return null
            if (link.code.any(Char::isISOControl) || link.code.hasSiteMarker()) return null
            // Drop every supplied parameter except the validated share code.
            val url = if (link.code.isEmpty()) link.official else link.official.toHttpUrl().newBuilder()
                .addQueryParameter("pwd",link.code).build().toString()
            return if (Net.isPublicEndpoint(url)) link.provider to url else null
        }
        for (line in film.lines) for (episode in line.episodes)
            if (episode.url.web()) share(episode.url)?.let { used.add(it.second) }
        for (i in 0 until minOf(values.length(),128)) {
            val raw = values.opt(i) as? String ?: continue
            val (provider,url) = share(raw) ?: continue
            if (!used.add(url)) continue
            val entries = groups.getOrPut(provider) { mutableListOf() }
            entries += Episode("分享 ${entries.size + 1}",url)
        }
        if (groups.isEmpty() && film.lines.isEmpty()) throw UserProblem("此扩展返回的网盘分享暂不支持，请检查原站")
        val extra = groups.map { (provider,entries) -> Line("${provider.label}分享",entries) }
        return film.copy(lines=(film.lines + extra).take(64),publicOnly=true)
    }
}
