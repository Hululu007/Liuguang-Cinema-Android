package cn.liuguang.cinema.data

import java.io.IOException
import kotlinx.coroutines.*
import org.json.JSONObject

/** The name, canonical URL and digest come only from the publisher. Mirrors carry APK bytes only. */
internal data class UpdateOffer(val tag: String, val size: Long = 0L, val sha256: String = "", val notes: String = "") {
    val version = AndroidRelease.fromStableTag(tag)
    val fileName = "Liuguang-Cinema-Android-${version.name}.apk"
    val url = "${ReleaseSource.WEB}/download/$tag/$fileName"

    init {
        require(size in 0..ReleaseSource.MAX)
        require(sha256.isEmpty() || sha256.matches(Regex("[a-f0-9]{64}")))
    }
}

internal class ReleaseSource(private val http: UpdateHttp) {
    suspend fun latest(): UpdateOffer = withContext(Dispatchers.IO) {
        try {
            api(JSONObject(http.metadata(API,"application/vnd.github+json")))
        } catch (error: Exception) {
            if (error is CancellationException || error is UserProblem) throw error
            // The latest web endpoint is served independently of the anonymous API quota.
            // A malformed tag or an explicitly unpublished release is never accepted.
            ensureActive()
            val body = JSONObject(http.metadata("$WEB/latest","application/json"))
            if (body.optBoolean("draft") || body.optBoolean("prerelease")) throw UserProblem("没有可核对的正式版")
            UpdateOffer(body.getString("tag_name"), notes = body.optString("body").trim().take(1200))
        }
    }

    suspend fun verifiedOffer(offer: UpdateOffer): UpdateOffer = withContext(Dispatchers.IO) {
        if (offer.sha256.isNotEmpty()) return@withContext offer
        val digest = try {
            webDigest(http.metadata("$WEB/expanded_assets/${offer.tag}","text/html"),offer)
        } catch (_: IOException) { null }
        if (digest != null) return@withContext offer.copy(sha256 = digest)
        val hash = checksum(http.metadata(offer.url+".sha256","application/octet-stream",4096),offer)
        offer.copy(sha256 = hash)
    }

    companion object {
        const val REPO = "binchen6/Liuguang-Cinema-Android"
        const val WEB = "https://github.com/$REPO/releases"
        const val API = "https://api.github.com/repos/$REPO/releases/latest"
        const val MAX = 512L * 1024 * 1024

        // Keep this order aligned with Windows GitHubMirrorService.ChinaMirrors.
        val mirrors = listOf("gh-proxy.com","cdn.gh-proxy.org","edgeone.gh-proxy.org","gh-proxy.org","ghfast.top")
        private val sha = Regex("""sha256:([0-9a-fA-F]{64})(?![0-9a-fA-F])""")

        fun api(json: JSONObject): UpdateOffer {
            AndroidRelease.read(json)
            val notes = json.optString("body").trim().take(1200)
            val offer = UpdateOffer(json.getString("tag_name"), notes = notes)
            val assets = json.optJSONArray("assets") ?: return offer
            val matching = (0 until assets.length()).mapNotNull { assets.optJSONObject(it) }
                .filter { it.optString("name") == offer.fileName }
            if (matching.isEmpty()) return offer
            val apk = matching.singleOrNull() ?: throw UserProblem("发现同名安装包，请核对正式发布页")
            val size = apk.optLong("size")
            if (apk.optString("browser_download_url") != offer.url || size !in 1..MAX ||
                apk.optString("state","uploaded") != "uploaded")
                throw UserProblem("安装包地址、大小或发布状态不符")
            val digest = if (apk.isNull("digest")) "" else apk.optString("digest")
            val hash = if (digest.isEmpty()) "" else sha.matchEntire(digest)?.groupValues?.get(1)?.lowercase()
                ?: throw UserProblem("安装包摘要格式不正确")
            return offer.copy(size=size,sha256=hash)
        }

        fun webDigest(html: String, offer: UpdateOffer): String? {
            val href = "href=\""+offer.url.removePrefix("https://github.com")+"\""
            val i = html.indexOf(href)
            if (i < 0 || i != html.lastIndexOf(href)) return null
            val row = html.substring(i, minOf(i+8192,html.length)).substringBefore("</li>").substringBefore("<li ")
            return sha.findAll(row).map { it.groupValues[1].lowercase() }.distinct().singleOrNull()
        }

        fun checksum(raw: String, offer: UpdateOffer): String {
            val parts = raw.trim().split(Regex("""[ \t]+\*?"""),limit=2)
            if (parts.size != 2 || parts[1] != offer.fileName || !parts[0].matches(Regex("[a-fA-F0-9]{64}")))
                throw UserProblem("未取得官方安装包校验值，请重试或前往发布页")
            return parts[0].lowercase()
        }
    }
}
