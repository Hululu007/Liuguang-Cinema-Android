package cn.liuguang.cinema.link

import cn.liuguang.cinema.data.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.net.URI

internal class LinkedPlayback(now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private val entries = BoundHandles<Playback>(LIMIT,LIMIT,now)

    fun remember(site: Site, film: Film, line: Int, episode: Int): String {
        if (film.site != site.hash || film.isCatalogAction || film.isCatalogFolder || film.localShelfTitle ||
            film.lines.getOrNull(line)?.episodes?.getOrNull(episode) == null) return ""
        return MARKER + entries.issue(site.hash,Playback(film,line,episode))
    }

    fun request(site: Site, token: String): Playback = entries.read(site.hash,token)

    suspend fun resolve(catalog: Catalog, site: Site, token: String, splitAudio: Boolean = false,
                        relay: LinkedMedia? = null, interaction: LinkedInteraction? = null): JSONObject {
        catalog.checkShared(site)
        // The desktop may refresh an evicted episode exactly once, before any
        // provider has been called. A changed grant during resolution is final.
        val input = try { request(site,token) } catch (_: UserProblem) { throw MissingEpisode() }
        val revision = catalog.playbackRevision
        val result = catalog.preparePlayback(input)
        currentCoroutineContext().ensureActive()
        catalog.checkShared(site)
        if (revision != catalog.playbackRevision) throw UserProblem("expired")
        val scoped = result.siteMedia != null || result.cloudSource.isNotEmpty() ||
            result.headers.any { (name,value) -> value.isNotBlank() && name.lowercase() in privateHeaders }
        if (!scoped) {
            try {
                val visible = media(result,splitAudio)
                // The same session privacy projection still runs immediately
                // before sending. A scoped URL can stay entirely on the phone.
                if (relay == null || (interaction?.mayExport(visible) != false &&
                    !needsPhoneHeaders(result,visible))) return visible
            } catch (e: UserProblem) {
                if (e.message != "media" || relay == null) throw e
            }
        }
        if (relay == null || relay.catalog !== catalog || !relay.available(site)) throw UserProblem("media")
        return relay.start(site,result,revision)
    }

    class MissingEpisode : Exception()

    companion object {
        const val MARKER = "lgc-phone:"
        const val LIFETIME = 240_000L
        const val LIMIT = 16_384
        private val privateHeaders = setOf("cookie","authorization","proxy-authorization","x-emby-token","x-api-key")
        private val adaptive = Regex("""(?i)\.(?:m4s|m4a|aac|opus|webm)$""")

        private val relayFile = Regex("""(?i)\.(?:mp4|mov|m4v|m4a|mkv|webm|flv|flac|avi|wav|ogg|opus|ts)$""")
        internal fun needsPhoneHeaders(playback: Playback, visible: JSONObject): Boolean {
            if (playback.audioStream.isNotEmpty() || playback.manifest != null || playback.live) return false
            val address = URI(visible.getString("url"))
            if (!relayFile.containsMatchIn(address.rawPath.orEmpty())) return false
            val headers = visible.getJSONObject("headers")
            return playback.headers.any { (key,value) ->
                value.isNotBlank() && when {
                    key.equals("Origin",true) -> true
                    key.equals("Referer",true) -> value != headers.optString("Referer")
                    else -> false
                }
            }
        }

        private fun permitted(url: String, split: Boolean): Boolean {
            if (url.length !in 1..16384 || url.any(Char::isISOControl) || '|' in url || '$' in url ||
                '#' in url || !Net.isPublicWeb(url) || url.hasSiteMarker()) return false
            val uri = URI(url)
            return uri.rawUserInfo == null && (url.mediaUrl() || split && adaptive.containsMatchIn(uri.rawPath.orEmpty()))
        }

        fun media(playback: Playback, splitAudio: Boolean = false): JSONObject {
            val url = playback.episode.url
            val audio = playback.audioStream
            // Only this raw-address response is restricted. A private drive
            // address cannot be exported as a public, independently usable link.
            if (playback.siteMedia != null || playback.driveMedia != null || playback.cloudSource.isNotEmpty() ||
                playback.film.site.startsWith("server:") || !permitted(url,splitAudio) ||
                audio.isNotEmpty() && (!splitAudio || !permitted(audio,true))) throw UserProblem("media")
            val headers = JSONObject()
            for ((key,value) in playback.headers) {
                if (value.length > 512 || value.any(Char::isISOControl)) continue
                if (key.equals("User-Agent",true)) headers.put("User-Agent",value)
                if (key.equals("Referer",true) && Net.isPublicWeb(value)) {
                    val uri = URI(value)
                    headers.put("Referer",uri.scheme + "://" + uri.rawAuthority + "/")
                }
            }
            return JSONObject().put("url",url).put("headers",headers).apply {
                if (audio.isNotEmpty()) put("audio",audio)
            }
        }
    }
}
