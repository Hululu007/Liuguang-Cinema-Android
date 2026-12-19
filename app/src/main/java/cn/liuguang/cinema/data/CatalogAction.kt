package cn.liuguang.cinema.data

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/** Opaque, transient instruction attached to one card. Neither the detail ID
 * nor the bookmark/peer wire format carries the value of an action field. */
class CatalogAction private constructor(internal val payload: String) {
    internal val id = "action:" + payload.sha256()
    override fun toString() = "CatalogAction"

    internal companion object {
        fun parse(value: Any): CatalogAction? {
            val text = when (value) {
                is String -> value
                is JSONObject -> if (value.length() == 0) return null else value.toString()
                else -> return null
            }
            if (text.length !in 1..8192 || text.any(Char::isISOControl) || text.isBlank()) return null
            return CatalogAction(text.trim())
        }

        // Type 4 actions are direct responses. No cross-origin fetches, local
        // destinations, credentials, redirects, ambient headers, or retry.
        fun endpoint(site: Site, value: String): String? {
            if (site.fromPeer || site.type != 4 || value.length !in 1..8192 ||
                !Net.isPublicEndpoint(site.directApi) || !Net.isPublicEndpoint(value)) return null
            val origin = site.directApi.toHttpUrlOrNull() ?: return null
            val target = value.toHttpUrlOrNull() ?: return null
            if (target.scheme != origin.scheme || target.host != origin.host || target.port != origin.port ||
                target.fragment != null) return null
            return target.toString()
        }
    }
}
