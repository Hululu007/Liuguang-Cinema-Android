package cn.liuguang.cinema.data

import cn.liuguang.cinema.catalog.requiresDirectory
import org.json.JSONObject

/** Map an explicit login request to text only. Error codes, credentials and
 * unrelated commands must never be reinterpreted as QR data or actions. */
internal fun loginNotice(row: JSONObject): JSONObject? {
    val message = sequenceOf("msg","message").mapNotNull { row.opt(it) as? String }
        .map { it.trim() }.firstOrNull { text ->
            text.length in 1..2048 && !text.startsWith('<') &&
                (listOf("登录","扫码","授权","绑定账号","绑定网盘").any(text::contains) ||
                    (text.contains("cookie",true) || text.contains("token",true)) &&
                        listOf("配置","未设置","填写","失效","过期").any(text::contains))
        } ?: return null
    return JSONObject().put("type","msg").put("msg",message)
}

internal fun sitePresentation(raw: String): Boolean = catalogPresentation(raw) != null

private val presentationKeys = listOf("options","option","imageUrl","image","img","qrcode","qr",
    "fields","qrUrl","qrcodeUrl","qrcodeContent")
private val presentationTypes = setOf("qrcode","qr","image","img","input","edit","menu","select","msg","dialog")
private val envelopeKeys = setOf("data","result","status","code","success","message","msg","page","pagecount",
    "limit","total") + CatalogContainers.categories
private val requestWords = listOf("请先","请登录","需登录","需要登录","未登录","扫码","配置","已过期","已失效","请授权")

private fun JSONObject.hasContent(): Boolean {
    if (listOf("vod","vod_id","vod_name","vod_play_url","vod_play_list","vod_content").any(::has)) return true
    return (CatalogContainers.categories + CatalogContainers.lists).any {
        if (it == "data" || it == "result") (optJSONArray(it)?.length() ?: 0) > 0
        else !isNull(it) && optJSONArray(it)?.length() != 0
    }
}

/** A data/result object can contain the complete native UI. Only traverse
 * unambiguous response envelopes. A status or command alone is never a UI. */
private fun nestedPresentation(root: JSONObject): String? {
    var item = root
    for (level in 1..CatalogContainers.DEPTH) {
        if (item.keys().asSequence().any { it !in envelopeKeys } ||
            !item.isNull("data") && !item.isNull("result")) return null
        try { CatalogCodec.verifyStatus(item) } catch (_: UserProblem) { return null }
        val child = item.optJSONObject("data") ?: item.optJSONObject("result") ?: return null
        if (child.hasContent()) return null
        item = child
        if (!child.isNull("data") || !child.isNull("result")) continue
        if (child.has("id") && child.has("name") ||
            listOf("url","urls","playUrl","play_url","parse","jx","id_token","token","cookie")
                .any(child::has)) return null
        try { CatalogCodec.verifyStatus(child) } catch (_: UserProblem) { return null }
        val type = child.text("type").lowercase()
        val ui = when (type) {
            "menu","select" -> listOf("options","option","msg").any { (child.optJSONArray(it)?.length() ?: 0) > 0 }
            "dialog" -> listOf("options","option","fields").any { (child.optJSONArray(it)?.length() ?: 0) > 0 }
            "edit","input" -> listOf("fields","msg").any { (child.optJSONArray(it)?.length() ?: 0) > 0 } ||
                child.has("actionId") && (child.opt("msg") is String || child.opt("tip") is String)
            "qrcode","qr","image","img" -> (presentationKeys + "msg").any {
                (child.opt(it) as? String)?.isNotBlank() == true
            }
            else -> false
        }
        if (ui) {
            val payload = child.toString()
            return payload.takeIf { it.length <= 65536 }
        }
        val notice = loginNotice(child) ?: return null
        val text = notice.text("msg")
        if (listOf("成功","已登录","已扫码","已授权","完成授权").any(text::contains)) return null
        return notice.toString().takeIf { requestWords.any(text::contains) }
    }
    return null
}

internal fun catalogPresentation(raw: String): String? {
    val json = runCatching { CatalogContainers.expand(JSONObject(RepositoryInput.normalizeJson(raw.trim()))) }
        .getOrNull() ?: return null
    if (json.hasContent()) return null
    if (presentationKeys.any(json::has) || json.text("type").lowercase() in presentationTypes ||
        json.has("actionId") && json.has("msg")) return raw
    if (raw.length <= 65536 && (json.optJSONObject("data") != null || json.optJSONObject("result") != null))
        return nestedPresentation(json)
    // An informational banner next to a usable result isn't an access challenge.
    if (listOf("data","result","url","urls","playUrl","play_url","action","actionId").any {
            !json.isNull(it) && (json.opt(it) as? String)?.isBlank() != true && json.optJSONArray(it)?.length() != 0
        })
        return null
    val notice = loginNotice(json) ?: return null
    // Several SDKs emit an empty list even for a login challenge. Keep
    // ordinary empty search pages with optional sign-in banners empty.
    if ((CatalogContainers.categories + CatalogContainers.lists).any(json::has) &&
        requestWords.none(notice.text("msg")::contains)) return null
    return notice.toString()
}

/** A player response that requires user interaction, never a playable stream.
 * dispatchAction distinguishes an action command from an already returned UI description.
 * Keep this in the current resolver session; do not persist or log payloads. */
internal class SiteCatalogInteractionException(val site: Site, val payload: String) : Exception("站点需要交互") {
    override fun toString(): String = "SiteCatalogInteractionException: ${message}"
}

internal class SitePlaybackInteractionException(
    val site: Site,
    val request: Playback,
    val payload: String,
    val dispatchAction: Boolean
) : Exception("站点需要扫码、登录或确认授权") {
    override fun toString(): String = "SitePlaybackInteractionException: ${message}"

    /** Only a plain login notice can offer a locally owned share. Preserve
     * native QR codes, input, poll/submit actions and service denials verbatim. */
    fun linkedEpisode(): CloudEpisode? {
        if (dispatchAction || site.fromPeer || !site.requiresDirectory || request.live ||
            request.cacheId.isNotBlank() || request.film.site != site.hash || payload.length !in 2..4096) return null
        val message = runCatching { JSONObject(payload) }.getOrNull() ?: return null
        if (message.text("type").lowercase() != "msg" ||
            message.keys().asSequence().any { it !in setOf("type","msg","message","title") }) return null
        val notice = loginNotice(message)?.text("msg") ?: return null
        if (listOf("付费","开通","会员","购买","受限","禁止","封禁","无权","权限不足","验证失败","验证码")
                .any(notice::contains)) return null
        val signIn = LoginSite.detect(notice)
        val line = CloudEpisode.lineService(request.currentLine.name)
        if (signIn == LoginSite.BILI || line == LoginSite.BILI ||
            signIn != null && line != null && signIn != line) return null
        return CloudEpisode.parse(request.episode.url,(signIn ?: line)?.provider)
    }
}
