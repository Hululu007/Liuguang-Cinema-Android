package cn.liuguang.cinema.data

import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** The provider can rotate its media session when returning a signed file.
 * Keep only cookies applicable to this exact URL. No profile or site write. */
internal class DriveMediaCookies private constructor(
    private val target: String,
    private val cookies: List<Cookie>
) {
    companion object {
        fun read(type: Provider, result: WebResult, address: String): DriveMediaCookies? {
            val host = when (type) {
                Provider.QUARK -> "drive-pc.quark.cn"
                Provider.UC -> "pc-api.uc.cn"
                else -> return null
            }
            val api = result.url.toHttpUrlOrNull() ?: return null
            val media = address.toHttpUrlOrNull() ?: return null
            if (result.code !in 200..299 || !api.isHttps || api.host != host || api.port != 443 ||
                api.encodedPath !in setOf("/1/clouddrive/file/download","/1/clouddrive/file/v2/play") ||
                api.username.isNotEmpty() || api.password.isNotEmpty() || api.fragment != null ||
                !Servers.allowDriveCookie(type,address) || !Net.isPublicEndpoint(address) ||
                address.hasSiteMarker() || media.fragment != null) return null
            val lines = result.headers.values("Set-Cookie")
            if (lines.size !in 1..32 || lines.sumOf { it.length } > 16384) return null
            val cookies = lines.mapNotNull { Cookie.parse(api,it) }.filter {
                it.matches(media) && it.name.matches(cookieName) && it.value.all { c -> c.code in 33..126 && c != ';' } &&
                    !it.value.hasSiteMarker()
            }
            return if (cookies.isEmpty()) null else DriveMediaCookies(media.toString().sha256(),cookies)
        }
        private val cookieName = Regex("[A-Za-z0-9_.-]{1,128}")
    }

    fun merge(address: String, current: String, now: Long = System.currentTimeMillis()): String {
        if (address.toHttpUrlOrNull()?.toString()?.sha256() != target || current.isBlank()) return current
        val pairs = linkedMapOf<String,String>()
        for (pair in current.split(';')) {
            val key = pair.substringBefore('=').trim()
            if ('=' in pair && key.isNotBlank()) pairs[key] = pair.substringAfter('=').trim()
        }
        for (cookie in cookies) {
            if (cookie.expiresAt <= now || cookie.value.isEmpty()) pairs.remove(cookie.name)
            else pairs[cookie.name] = cookie.value
        }
        return pairs.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    override fun toString() = "DriveMediaCookies"
}
