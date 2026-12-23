package cn.liuguang.cinema.data

import cn.liuguang.cinema.catalog.MediaPageFailure
import cn.liuguang.cinema.catalog.DirectoryPlayerProbe
import cn.liuguang.cinema.catalog.DirectoryPlayerProbe.Target as ProbeTarget
import cn.liuguang.cinema.catalog.DirectoryGap
import cn.liuguang.cinema.catalog.DirectoryGapProblem
import cn.liuguang.cinema.catalog.WebSniffer
import cn.liuguang.cinema.catalog.XbpqEngine
import cn.liuguang.cinema.catalog.requiresDirectory
import cn.liuguang.cinema.player.MagnetStream
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/** Native TVBox HTTP and playback parsing pipeline. */
internal object EpisodeAddress {
    fun needsLookup(site: Site?, episode: String): Boolean = site != null &&
        (episode.startsWith("proxy://", true) || episode.startsWith("push://", true) ||
            site.xbpq || site.requiresDirectory ||
            (site.t4 && site.directApi.isNotEmpty() && !episode.mediaUrl()) || site.playUrl.isNotBlank())

    private fun rawPrefix(site: Site): String = site.playUrl.trim().let {
        if (it.startsWith("json:", true)) it.substring(5) else it
    }

    fun endpoint(site: Site, line: String, id: String): String {
        if (id.isBlank() || id.length > 8192 || id.any(Char::isISOControl) || line.length > 256)
            throw UserProblem("分集标识无效")
        val prefix = rawPrefix(site)
        if (prefix.isNotBlank()) {
            val escaped = URLEncoder.encode(id, "UTF-8").replace("+","%20")
            val base = if (prefix.startsWith("/") || prefix.startsWith(".")) absolute(site.directApi,prefix) else prefix
            val address = when {
                base.contains("{url}") -> base.replace("{url}",escaped)
                base.endsWith("=") || base.endsWith("/") -> base + escaped
                else -> throw UserProblem("未识别播放前缀，请选择直连线路")
            }
            if (!address.web() || address.toHttpUrl().fragment != null) throw UserProblem("不支持此播放前缀")
            return address
        }
        if (!site.t4 || !site.directApi.web()) throw UserProblem("该线路没有可请求的播放地址")
        val builder = site.directApi.toHttpUrl().newBuilder().setQueryParameter("play",id).setQueryParameter("flag",line)
        if (site.type == 4 && site.ext != null && site.ext != JSONObject.NULL) builder.setQueryParameter("extend",site.ext.toString())
        return builder.build().toString()
    }

    internal data class Extracted(
        val choices: List<StreamChoice>,
        val headers: Map<String, String>,
        val parse: Boolean,
        val jx: Boolean,
        val parseUrl: String,
        val danmaku: String,
        val subtitle: String,
        val choiceHeaders: Map<String, Map<String, String>> = emptyMap(),
        val emptyAddress: Boolean = false,
        val refusal: String? = null,
        val unsupportedDirect: String? = null,
        val fallbackPageUrl: String = ""
    ) {
        fun checkPermission() {
            refusal?.let { throw UserProblem(it) }
        }
    }

    // Classify a response with no usable target. The UI and diagnostic trail
    // must never echo a provider's free-form error, ticket, account or URL.
    private fun refusal(layers: List<JSONObject>): String? {
        val notices = layers.flatMap { layer -> listOf("msg","message","error","reason")
            .mapNotNull { (layer.opt(it) as? String)?.take(2048) } }
        val codes = layers.flatMap { layer -> listOf("code","status","errorCode","errno").map { layer.text(it) } }
        fun has(vararg words: String) = notices.any { text -> words.any(text::contains) }
        return when {
            has("会员","付费","购买","订阅后") -> "站点提示需要会员或付费权益，请在官方服务确认"
            has("验证","验证码") -> "站点要求播放验证，请在官方服务确认后重试"
            has("过期","已失效") -> "站点提示播放信息已过期，请刷新详情后重试"
            has("客户端","官方应用") -> "站点提示需使用官方客户端，请在对应应用查看"
            "401" in codes || layers.any { flag(it,"needLogin") || flag(it,"needAuth") } ->
                "站点要求登录或授权，请检查账号后重试"
            "403" in codes || has("权限","受限","无权","限制播放","不可播放") -> "站点限制了当前播放请求，请检查账号与播放权限"
            else -> null
        }
    }

    private fun headerMap(raw: Any?): Map<String, String> {
        val obj = when (raw) {
            is JSONObject -> raw
            is String -> raw.trim().takeIf { it.length in 2..16384 && it.startsWith("{") }
                ?.let { runCatching { JSONObject(RepositoryInput.normalizeJson(it)) }.getOrNull() }
            else -> null
        } ?: return emptyMap()
        if (obj.length() > 64) return emptyMap()
        val out = linkedMapOf<String, String>()
        for (key in obj.keys()) {
            if (!key.matches(Regex("[A-Za-z0-9!#$%&'*+.^_`|~-]{1,128}"))) continue
            val value = obj.optString(key)
            if (value.length in 1..4096 && !value.hasSiteMarker() && value.none { it.isISOControl() || it == '\r' || it == '\n' })
                out[key] = value
        }
        return out
    }

    private fun flag(row: JSONObject, name: String): Boolean =
        row.text(name).lowercase() !in setOf("", "0", "false", "null")

    private fun isDirectStreamProtocol(url: String): Boolean =
        url.startsWith("rtsp://", true) || url.startsWith("rtmp://", true) ||
            url.startsWith("rtmps://", true) || MagnetStream.isMagnet(url)

    internal fun directAfterBlank(gap: DirectoryGap, id: String): Boolean =
        (gap == DirectoryGap.EMPTY_PLAYER || gap == DirectoryGap.MISSING_PLAYER || gap == DirectoryGap.PROXY_ONLY) &&
            id.length <= 16384 && Net.isPublicEndpoint(id) && id.mediaUrl() && !id.hasSiteMarker() &&
            !isLoginPage(id) && CloudShare.parse(id) == null

    internal fun proxyAfterMissing(gap: DirectoryGap, id: String): Boolean {
        if (gap != DirectoryGap.PROXY_ONLY || !id.startsWith("proxy://",true) ||
            id.length !in 9..8192 || '#' in id || id.hasSiteMarker() || id.any(Char::isISOControl)) return false
        val fields = id.substring(8).removePrefix("?").split('&',limit=129)
        if (fields.size !in 1..127) return false
        return fields.all { field ->
            val name = field.substringBefore('=')
            name.isNotEmpty() && name.all { it.isLetterOrDigit() || it in "_.-" } &&
                !name.equals("site",true) && !name.equals("range",true)
        }
    }

    private fun interaction(site: Site, request: Playback, row: JSONObject) {
        val imageKeys = listOf("imageUrl", "image", "img", "pic", "qrcodeUrl", "qrUrl")
        fun presentation(doc: JSONObject): Boolean =
            listOf("imageUrl", "qrcodeUrl", "qrUrl", "qrcode", "qr", "qrcodeContent").any { doc.text(it).isNotBlank() } ||
                doc.text("type").lowercase() in setOf("qrcode", "qr", "image", "img", "input", "edit", "menu", "select", "msg", "dialog") ||
                doc.text("actionId").isNotBlank() && listOf("msg", "option", "options", "fields").any(doc::has)
        fun raise(payload: String, dispatch: Boolean): Nothing {
            if (site.fromPeer) throw UserProblem("联动站点需要在来源设备完成授权")
            if (payload.length !in 1..65536) throw UserProblem("站点交互内容无效")
            if (!dispatch && (site.publicOnly || request.publicOnly || request.film.publicOnly)) {
                val doc = JSONObject(payload)
                val images = imageKeys.map(doc::text) + if (doc.text("type").lowercase() in setOf("image", "img", "qrcode", "qr")) listOf(doc.text("msg")) else emptyList()
                if (images.any { it.web() && !Net.isPublicEndpoint(it) })
                    throw UserProblem("站点交互未返回公开地址")
            }
            throw SitePlaybackInteractionException(site, request, payload, dispatch)
        }
        // A presentation may contain its next submit action. Do not discard the QR/form for that command.
        if (presentation(row)) raise(row.toString(), false)
        when (val action = row.opt("action")) {
            is JSONObject -> if (action.length() > 0) raise(action.toString(),
                !presentation(action) && listOf("msg", "option", "options", "fields").none(action::has))
            is String -> if (action.isNotBlank()) {
                val payload = action.trim()
                if (payload.startsWith("{")) {
                    val doc = JSONObject(RepositoryInput.normalizeJson(payload))
                    raise(doc.toString(), !presentation(doc) && listOf("msg", "option", "options", "fields").none(doc::has))
                }
                raise(payload, true)
            }
        }
        if (row.text("actionId").isNotBlank()) raise(row.toString(), true)
    }

    // Legacy TV catalogs may advertise a playlist via the host application's
    // local /m3u8 service. Never contact this port. Its single parameter is
    // transport data, not an instruction to relax the public media policy.
    private val playlistEnvelope = Regex("""^http://(?:127\.0\.0\.1|localhost):9997/m3u8\?url=""")
    private fun directPlaylist(raw: String): String? {
        val start = playlistEnvelope.find(raw) ?: return raw
        val value = raw.substring(start.value.length)
        if (value.isEmpty() || '&' in value || '#' in value) return null
        // A raw signed URL is already encoded for its CDN. Only unwrap the
        // outer encoding and never translate literal '+' characters to spaces.
        if (value.startsWith("http://",true) || value.startsWith("https://",true))
            return value.takeIf { '\uFFFD' !in it && Net.isPublicEndpoint(it) }
        val text = try {
            val decoded = java.net.URLDecoder.decode(value.replace("+","%2B"),"UTF-8")
            if (decoded.startsWith("aHR0c")) {
                val decoder = if ('-' in decoded || '_' in decoded) java.util.Base64.getUrlDecoder()
                    else java.util.Base64.getDecoder()
                decoder.decode(decoded).toString(Charsets.UTF_8)
            } else decoded
        } catch (_: IllegalArgumentException) { return null }
        return text.takeIf { '#' !in it && '\uFFFD' !in it && Net.isPublicEndpoint(it) }
    }

    /** Only decode containers in known response fields. Never URL-decode a signed
     * address or interpret arbitrary text (such as a message or a header) as a URL. */
    private fun container(raw: Any?): Any? {
        if (raw !is String) return raw
        val text = raw.trim()
        return try {
            when {
                text.startsWith('{') && text.endsWith('}') -> JSONObject(RepositoryInput.normalizeJson(text))
                text.startsWith('[') && text.endsWith(']') -> JSONArray(RepositoryInput.normalizeJson(text))
                else -> raw
            }
        } catch (_: UserProblem) {
            raw
        } catch (_: org.json.JSONException) {
            // Invalid auxiliary metadata must not mask an independently valid URL.
            raw
        }
    }

    private val rowAddresses = listOf("url","play_url","playUrl","v")
    private val notQualityLabels = setOf(
        "header","headers","referer","user-agent","cookie","authorization","sub","subtitle","subtitles",
        "danmaku","danmu","pic","poster","image","imageurl","img","cover","logo","icon","thumbnail",
        "title","name","quality","label","msg","message","desc","error","reason","code","status",
        "type","action","actionid","qrcode","qr","qrurl","qrcodeurl","qrcodecontent","link","web",
        "values","position","parse","jx","data","result")

    private fun JSONObject.rowAddress(): String = rowAddresses.firstNotNullOfOrNull {
        (opt(it) as? String)?.takeIf(String::isNotBlank)
    }.orEmpty()

    private val deniedWords = listOf(
        "登录","登陆","扫码","授权","会员","付费","购买","订阅","权限","无权",
        "受限","限制","禁止","封禁","验证","过期","失效","官方","客户端",
        "地区","版权","风控","频繁","限流",
        "permission","auth","login","vip","forbidden","denied","captcha","verify",
        "unauthorized","expired","region","blocked","rate limit","too many"
    )
    private fun permitsEmptyText(value: String): Boolean {
        val text = value.trim().lowercase()
        if (text.isEmpty()) return true
        if (text.length > 240) return false
        // "资源失效" / "线路失效" / "地址失效" / "播放地址失效" are benign dead-line notices, unlike credential expiry.
        val sanitized = text.replace("播放地址失效","").replace("资源失效","")
            .replace("线路失效","").replace("地址失效","")
        return deniedWords.none(sanitized::contains)
    }
    private fun permitsEmptyResponse(layer: JSONObject): Boolean =
        (!layer.has("list") || layer.optJSONArray("list")?.length()==0) &&
            listOf("code","status").all { key ->
                layer.text(key).lowercase() in setOf("","0","1","200","ok","success")
            } && listOf("errorCode","errno").all { layer.text(it) in setOf("","0") } &&
            (!layer.has("success") || layer.text("success").lowercase() in setOf("true","1")) &&
            listOf("login","auth","permission","needLogin","needAuth").none(layer::has) &&
            listOf("msg","message","error","reason").all { key ->
                permitsEmptyText(layer.text(key))
            }

    internal fun extract(site: Site, request: Playback, from: String, text: String): Extracted {
        val value = text.trim().trimStart('\uFEFF')
        if (value.length > 512 * 1024) throw UserProblem("站点播放响应过大")
        val doc = when {
            value.web() || isDirectStreamProtocol(value) || value.startsWith("proxy://", true) || value.startsWith("push://", true) ->
                JSONObject().put("url", value)
            value.startsWith("{") -> JSONObject(RepositoryInput.normalizeJson(value))
            value.startsWith("[") -> JSONObject().put("urls", JSONArray(RepositoryInput.normalizeJson(value)))
            value.length in 1..2048 && !value.startsWith("<") && listOf("登录", "扫码", "授权").any(value::contains) ->
                JSONObject().put("type", "msg").put("msg", value)
            else -> throw UserProblem("线路未返回直连媒体，可尝试其他线路")
        }
        // Both TVBox's top-level response and wrapped HTTP JSON occur in existing adapters.
        val layers = arrayListOf(doc)
        var data = doc
        for (level in 1..4) {
            val child = listOf("data","result").firstNotNullOfOrNull { key ->
                when (val item = container(data.opt(key))) {
                    is JSONObject -> item
                    is JSONArray -> JSONObject().put("urls",item)
                    else -> null
                }
            } ?: break
            data = child
            layers += child
        }
        layers.forEach { interaction(site, request, it) }
        val prefix = layers.asReversed().firstNotNullOfOrNull { layer ->
            (layer.opt("playUrl") as? String)?.trim()?.takeIf { it.isNotBlank() &&
                listOf("url", "play_url", "urls").any { key -> layer.has(key) && !layer.isNull(key) } }
        }.orEmpty()
        val originField = layers.asReversed().firstNotNullOfOrNull { layer ->
            val primary = listOf("url", "play_url", "urls", "playUrl").firstNotNullOfOrNull { key ->
                if (key == "playUrl" && prefix.isNotEmpty()) null else
                    container(layer.opt(key)?.takeUnless { it == JSONObject.NULL || it is String && it.isBlank() })
            } ?: layer.takeIf { it.optJSONArray("values") != null } ?: return@firstNotNullOfOrNull null
            // Some SDKs always serialize an empty single URL beside the real
            // qualities. Only consider that same response's explicit array.
            // A rejected URL, private address or unsupported schema cannot
            // silently fall through to another field, endpoint or operation.
            val empty = primary is JSONArray && primary.length() == 0 || primary is JSONObject && primary.length() == 0
            val alternate = if (empty && prefix.isEmpty() && layers.all { response ->
                permitsEmptyResponse(response) && listOf("msg","message","error","reason").all {
                    response.text(it).lowercase() in setOf("","成功","ok","success")
                }
            })
                (container(layer.opt("urls")) as? JSONArray)?.takeIf { it.length() > 0 } else null
            layer to (alternate ?: primary)
        }
        val media = originField?.second
        if (media is JSONObject) interaction(site,request,media)
        val parse = layers.any { flag(it, "parse") } || media is JSONObject && flag(media,"parse")
        val jx = layers.any { flag(it, "jx") } || media is JSONObject && flag(media,"jx")
        val restricted = site.publicOnly || request.publicOnly || request.film.publicOnly
        val choices = ArrayList<StreamChoice>()
        var parserTarget = ""
        var rowParse = false
        var rowJx = false
        var fallbackPage = ""
        val choiceHeaders = linkedMapOf<String, Map<String, String>>()
        val headers = layers.asReversed().firstNotNullOfOrNull {
            (it.opt("header") ?: it.opt("headers"))?.takeUnless { h -> h == JSONObject.NULL }
        }.let(::headerMap)
        fun normalize(raw: String, parser: Boolean = false): String? {
            val trimmed = raw.trim().let { if (it.startsWith("//")) "https:$it" else it }
            if (trimmed.length !in 1..16384 || trimmed.any(Char::isISOControl) || trimmed.hasSiteMarker()) return null
            if (prefix.isEmpty() && (trimmed.startsWith("proxy://", true) || trimmed.startsWith("push://", true) || isDirectStreamProtocol(trimmed))) {
                return if (trimmed.startsWith("proxy://?", true)) "proxy://" + trimmed.substring(9) else trimmed
            }
            // TVBox Result.getRealUrl is playUrl + url; playUrl is not a second quality.
            val target = if (prefix.isEmpty() && !parse && !jx && !parser && site.isSpider && !site.fromPeer &&
                restricted) directPlaylist(trimmed) ?: return null else prefix + trimmed
            val url = if (target.startsWith("/") || target.startsWith("./") || target.startsWith("../")) absolute(from,target) else target
            if (!url.web() || url.length > 16384 || url.hasSiteMarker() || isLoginPage(url)) return null
            if (!parse && !jx && !parser && isNonMediaPage(url)) {
                if (fallbackPage.isEmpty() && (!restricted || Net.isPublicEndpoint(url)) &&
                    Regex("""\.(?:html?|php)(?:$|[?#])""", RegexOption.IGNORE_CASE).containsMatchIn(url.toHttpUrl().encodedPath)) {
                    fallbackPage = url
                }
                return null
            }
            if (restricted && !Net.isPublicEndpoint(url)) return null
            return url
        }
        fun add(label: String, source: String, extra: Map<String, String> = emptyMap(), metadata: JSONObject? = null) {
            val parseRow = metadata != null && flag(metadata,"parse")
            val jxRow = metadata != null && flag(metadata,"jx")
            val url = normalize(source, parseRow || jxRow) ?: return
            if (parseRow || jxRow) {
                // A marked row is never a direct quality. Retain its parser and headers
                // only as the fallback when the response has no usable direct stream.
                if (parserTarget.isBlank() && choices.isEmpty()) {
                    parserTarget = url
                    rowParse = parseRow
                    rowJx = jxRow
                    choiceHeaders[url] = combineHeaders(headers,extra)
                }
                return
            }
            if (choices.size >= 32 || choices.any { it.url == url }) return
            if (choices.isEmpty() && parserTarget.isNotEmpty()) choiceHeaders.remove(parserTarget)
            val height = metadata?.let(StreamMetrics::height) ?: 0
            val title = label.trim().takeIf { it.length in 1..48 && it.none(Char::isISOControl) && !it.contains("://") }
                ?: if (height > 0) "${height}p" else "画质 ${choices.size+1}"
            choices += StreamChoice(title,url,metadata?.let(StreamMetrics::bps) ?: 0L,height,
                metadata?.let(StreamMetrics::fps) ?: 0f)
            // Row headers belong to that row, not every quality in the response.
            val combined = combineHeaders(headers,extra)
            choiceHeaders[url] = if (prefix.isEmpty() && playlistEnvelope.containsMatchIn(source.trim()))
                playbackScopedHeaders(source.trim(),url,combined) else combined
        }
        fun entry(row: JSONObject, fallback: String = "") {
            if (listOf("action","actionId","qrcode","qr","qrcodeUrl","qrUrl","qrcodeContent","fields","options")
                    .any { !row.isNull(it) && row.text(it).isNotBlank() } ||
                row.text("type").lowercase() in setOf("qrcode","qr","image","img","input","edit","menu","select","msg","dialog")) return
            try { CatalogCodec.verifyStatus(row) } catch (_: UserProblem) { return }
            val name = listOf("name", "title", "quality", "n").firstNotNullOfOrNull { row.text(it).takeIf(String::isNotBlank) }.orEmpty().ifBlank { fallback }
            add(name,row.rowAddress(),headerMap(row.opt("header") ?: row.opt("headers")),row)
        }
        fun labelOrAddress(value: String) = value.web() || isDirectStreamProtocol(value) ||
            value.startsWith("proxy://", true) || value.startsWith("push://", true) ||
            value.startsWith("/") || value.startsWith("./") || value.startsWith("../")
        // FongMi UrlAdapter: [label,url,...], or {values:[{n,v},...],position:...}.
        fun array(media: JSONArray) {
            var i = 0
            while (i < minOf(64, media.length()) && choices.size < 32) {
                when (val item = media.opt(i++)) {
                    is JSONObject -> entry(item)
                    is JSONArray -> if (item.length() == 2) {
                        val label = item.opt(0) as? String
                        val address = item.opt(1) as? String
                        if (label != null && label.length in 1..48 && !labelOrAddress(label) && "://" !in label &&
                            address != null && labelOrAddress(address)) add(label,address)
                    }
                    is String -> {
                        val next = media.opt(i) as? String
                        if (labelOrAddress(item)) add("", item)
                        else if (next != null && labelOrAddress(next) && !item.contains("://")) {
                            add(item, next)
                            i++
                        }
                    }
                }
            }
        }
        when (media) {
            is String -> {
                val row = originField.first
                val title = row.text("quality").ifBlank { row.text("label") }
                val trimmed = media.trim()
                val direct = trimmed.web() || trimmed.startsWith("//") || isDirectStreamProtocol(trimmed) ||
                    trimmed.startsWith("proxy://", true) || trimmed.startsWith("push://", true)
                val multi = !direct && (('$' in trimmed) ||
                    ('#' in trimmed && Regex("""(?:https?://|proxy://|//)""", RegexOption.IGNORE_CASE).findAll(trimmed).count() >= 2))
                if (multi) {
                    trimmed.split('#').take(32).forEach { part ->
                        val entry = part.trim()
                        if (entry.isEmpty()) return@forEach
                        val sep = entry.indexOf('$')
                        if (sep > 0 && sep < entry.lastIndex) add(entry.substring(0, sep), entry.substring(sep + 1), metadata = row)
                        else add(title, entry, metadata = row)
                    }
                } else {
                    add(title, media, metadata = row)
                }
            }
            is JSONObject -> when {
                media.optJSONArray("values") != null -> {
                    val values = media.getJSONArray("values")
                    array(values)
                    val position = media.optInt("position", 0)
                    if (position in 0 until minOf(64, values.length())) {
                        val selected = values.optJSONObject(position)?.rowAddress()?.let(::normalize)
                        val index = choices.indexOfFirst { it.url == selected }
                        if (index > 0) choices.add(0, choices.removeAt(index))
                    }
                }
                rowAddresses.any(media::has) -> entry(media)
                else -> media.keys().asSequence().take(32).forEach { key ->
                    if (key.lowercase() in notQualityLabels) return@forEach
                    when (val item = media.opt(key)) {
                        is String -> add(key, item)
                        is JSONObject -> entry(item, key)
                    }
                }
            }
            is JSONArray -> array(media)
        }
        if (choices.isEmpty() && parserTarget.isBlank() && !parse && !jx) {
            layers.asReversed().firstNotNullOfOrNull(::loginNotice)?.let { interaction(site,request,it) }
            // A raw provider envelope is valid only for an identified file on
            // this line. Keep explicit player URLs, parser instructions and
            // provider denials authoritative. This never grants media cookies.
            if (prefix.isEmpty() && request.film.site == site.hash && !request.live && request.cast == null &&
                request.cacheId.isEmpty() && refusal(layers) == null) {
                val line = request.film.lines.getOrNull(request.line)
                val raw = line?.episodes?.getOrNull(request.index)?.url
                val file = if (line != null && raw != null)
                    CloudEpisode.parse(raw,CloudEpisode.lineService(line.name)?.provider) else null
                if (file != null && layers.indices.all { index ->
                        DrivePlayerReply.accepted(file.link.provider,file.fileId,layers[index],layers.getOrNull(index-1))
                    }) {
                    for (layer in layers) {
                        val rows = DrivePlayerReply.rows(file.link.provider,file.fileId,layer)
                        if (rows.isEmpty()) continue
                        for (row in rows) add(row.name,row.url,metadata=row.metrics)
                        break
                    }
                }
            }
        }
        val danmaku = data.text("danmaku").ifEmpty { data.text("danmu") }.ifEmpty { doc.text("danmaku") }
        val subtitle = data.text("sub").ifEmpty { data.text("subtitle") }.ifEmpty { data.text("subtitles") }
            .ifEmpty { doc.text("sub") }.ifEmpty { doc.text("subtitle") }.ifEmpty { doc.text("subtitles") }
        val parseUrl = choices.firstOrNull()?.url ?: parserTarget
        // A missing field alone is not proof of an empty media response. In
        // particular a denial or an unrecognized provider schema must stop here.
        val refusal = if (choices.isEmpty() && parserTarget.isBlank()) refusal(layers) else null
        val emptyAddress = refusal==null && !parse && !jx && prefix.isEmpty() && choices.isEmpty() && parserTarget.isBlank() &&
            (media == null || media is JSONArray && media.length()==0 || media is JSONObject && media.length()==0) &&
            layers.any { layer ->
                listOf("url","play_url","urls","playUrl").any(layer::has) ||
                    // Some players return an explicit empty list instead of an empty URL.
                    // A bare catalog list cannot establish playback intent.
                    layer.optJSONArray("list")?.length()==0 &&
                        listOf("parse","jx").all { layer.text(it).lowercase() in setOf("0","false") }
            } &&
            layers.all(::permitsEmptyResponse)
        val unsupported = if (refusal == null && !emptyAddress && !parse && !jx && parseUrl.isEmpty() &&
            choices.isEmpty()) {
            layers.asReversed().firstNotNullOfOrNull { NativePlaylist.directValue(site, it) }
                ?: (media as? JSONArray)?.let { arr ->
                    (0 until minOf(8, arr.length())).firstNotNullOfOrNull { i ->
                        when (val item = arr.opt(i)) {
                            is String -> item.trim().takeIf { NativePlaylist.candidate(it) }
                            is JSONObject -> item.rowAddress().trim().takeIf { NativePlaylist.candidate(it) }
                            else -> null
                        }
                    }
                }
        } else null
        return Extracted(choices,headers,parse || choices.isEmpty() && rowParse,
            jx || choices.isEmpty() && rowJx,parseUrl,danmaku,subtitle,choiceHeaders,emptyAddress,refusal,unsupported,
            if (choices.isEmpty() && !parse && !jx) fallbackPage else "")
    }

    fun result(site: Site, request: Playback, from: String, text: String): Playback {
        val parsed = extract(site, request, from, text)
        parsed.checkPermission()
        if (parsed.parse || parsed.jx) throw UserProblem("该线路需要额外解析，请切换直连线路")
        val url = parsed.choices.firstOrNull()?.url ?: throw UserProblem("线路未给出可用的网络媒体地址")
        val origin = from.takeIf(String::web) ?: url
        val permitted = playbackHeaders(site, origin, url, parsed.choiceHeaders[url] ?: parsed.headers)
        val shared = permitted.filter { (key, value) -> parsed.choices.all { choice ->
            playbackHeaders(site, origin, choice.url, parsed.choiceHeaders[choice.url] ?: parsed.headers)
                .entries.any { it.key.equals(key, true) && it.value == value }
        } }
        return request.copy(stream = url, resolvedIndex = request.index, headers = shared,
            publicOnly = site.publicOnly || request.publicOnly || request.film.publicOnly,
            streams = if (parsed.choices.size > 1) parsed.choices else emptyList(),
            danmaku = parsed.danmaku.ifEmpty { request.danmaku },
            subtitle = parsed.subtitle.ifEmpty { request.subtitle })
    }
}

private fun isLoginPage(url: String): Boolean {
    if (!url.web()) return false
    val path = url.toHttpUrl().encodedPath.lowercase().trimEnd('/')
    return Regex("(?:^|/)(?:login|signin|sign-in|authorize|oauth|qrcode)(?:[/.]|$)").containsMatchIn(path)
}

private fun isNonMediaPage(url: String): Boolean = url.web() &&
    Regex("\\.(?:html?|png|jpe?g|gif|svg|webp)$", RegexOption.IGNORE_CASE)
        .containsMatchIn(url.toHttpUrl().encodedPath)

private fun combineHeaders(vararg maps: Map<String, String>): Map<String, String> {
    val out = linkedMapOf<String, String>()
    for (map in maps) for ((key, value) in map) {
        if (!key.matches(Regex("[A-Za-z0-9!#$%&'*+.^_`|~-]{1,128}")) ||
            value.length !in 1..4096 || value.hasSiteMarker() || value.any(Char::isISOControl)) continue
        out.keys.firstOrNull { it.equals(key, true) }?.let(out::remove)
        out[key] = value
    }
    return out
}

/** Parser calls must not receive cookies, bearer tokens or custom keys from a media origin. */
internal fun playbackScopedHeaders(origin: String, target: String, headers: Map<String, String>): Map<String, String> {
    val same = origin.web() && target.web() && origin.toHttpUrl().let { source ->
        target.toHttpUrl().let { destination -> source.scheme == destination.scheme &&
            source.host == destination.host && source.port == destination.port }
    }
    val safe = setOf("user-agent", "accept", "accept-language", "content-type", "referer", "origin", "range")
    return combineHeaders(headers).filterKeys { same || it.lowercase() in safe }
}

internal fun playbackParsePayload(mediaUrl: String, target: String, headers: Map<String, String>): ByteArray =
    JSONObject().put("url", mediaUrl).put("header", JSONObject(playbackScopedHeaders(mediaUrl, target, headers)))
        .toString().toByteArray(Charsets.UTF_8)

private fun siteHeaderOrigin(site: Site): String = site.directApi.ifBlank {
    when (val ext = site.ext) {
        is String -> ext.takeIf(String::web).orEmpty()
        is JSONObject -> listOf("url", "host", "siteUrl", "site_url").firstNotNullOfOrNull { ext.text(it).takeIf(String::web) }.orEmpty()
        else -> ""
    }.ifBlank { site.source }
}

private fun playbackHeaders(site: Site, from: String, target: String, extra: Map<String, String>): Map<String, String> =
    combineHeaders(playbackScopedHeaders(siteHeaderOrigin(site), target, site.headers),
        // An opaque spider id has no HTTP origin. Its explicitly returned headers bind to its media row.
        playbackScopedHeaders(from.takeIf(String::web) ?: target, target, extra))

internal inline fun <T> playbackAttempt(block: () -> T): T? = try { block() }
    catch (e: CancellationException) { throw e }
    catch (e: SitePlaybackInteractionException) { throw e }
    catch (e: BiliVerificationNeeded) { throw e }
    catch (e: BiliPermissionProblem) { throw e }
    catch (e: MediaPageFailure) { throw e }
    catch (_: Exception) { null }

private val urlTemplate = Regex("""\{url\}|%7Burl%7D""",RegexOption.IGNORE_CASE)

/** Only a real page may contain embedded HTML media. Never scan arbitrary
 * fields in a JSON response for links, even when its URL list was empty. */
internal fun parserPageMedia(text: String, from: String, rules: List<SniffRule>, publicOnly: Boolean): String? {
    val page = text.trimStart('\uFEFF',' ','\t','\r','\n')
    if (!page.startsWith('<') || isLoginPage(from) || page.contains("type=\"password\"",true) ||
        page.contains("type='password'",true)) return null
    return WebSniffer.extractMedia(page, from, rules, publicOnly)?.takeUnless { it.hasSiteMarker() }
}

/** Keep parser options in place. A stale or empty url= in the middle of a
 * signed query is not a place to append text to the last parameter. */
internal fun parserTarget(template: String,media: String): String? {
    if (!media.web() || media.length > 16384 || template.length !in 1..4096) return null
    val base = template.substringBefore('#')
    val encoded = URLEncoder.encode(media,"UTF-8").replace("+","%20")
    if (urlTemplate.containsMatchIn(base)) {
        val authority = base.substringAfter("://").substringBefore('/').substringBefore('?')
        if (urlTemplate.containsMatchIn(authority)) return null
        return urlTemplate.replace(base,encoded).takeIf(String::web)
    }
    if (!base.web()) return null
    val endpoint = base.toHttpUrlOrNull() ?: return null
    val fields = endpoint.encodedQuery.orEmpty().split('&').filterIndexed { index,field ->
        field.isNotEmpty() && !endpoint.queryParameterName(index).equals("url",true)
    }
    return endpoint.newBuilder().encodedQuery((fields+"url=$encoded").joinToString("&"))
        .build().toString()
}

internal object ParserHealth {
    private data class Stat(val failures: Int = 0, val cooldownUntilMs: Long = 0L, val avgLatencyMs: Long = 0L)
    private val stats = HashMap<String, Stat>()
    @Synchronized fun clear() = stats.clear()
    @Synchronized fun order(parses: List<ParseItem>, now: Long = System.currentTimeMillis()): List<ParseItem> {
        if (parses.size <= 1) return parses
        return parses.sortedWith(compareBy<ParseItem> {
            val s = stats[it.url.sha256()]
            if (s != null && s.cooldownUntilMs > now) 1 else 0
        }.thenBy {
            stats[it.url.sha256()]?.failures ?: 0
        }.thenBy {
            val lat = stats[it.url.sha256()]?.avgLatencyMs ?: 0L
            if (lat > 0L) lat else 3000L
        })
    }
    @Synchronized fun success(url: String, latencyMs: Long) {
        val key = url.sha256()
        val prev = stats[key]
        val avg = if (prev == null || prev.avgLatencyMs <= 0L) latencyMs else (prev.avgLatencyMs * 2 + latencyMs) / 3
        if (stats.size >= 128 && key !in stats) stats.clear()
        stats[key] = Stat(0, 0L, avg.coerceAtLeast(1L))
    }
    @Synchronized fun failure(url: String, now: Long = System.currentTimeMillis()) {
        val key = url.sha256()
        val prev = stats[key] ?: Stat()
        val failures = prev.failures + 1
        val cooldown = if (failures >= 2) now + minOf(300_000L, 45_000L * failures) else 0L
        if (stats.size >= 128 && key !in stats) stats.clear()
        stats[key] = prev.copy(failures = failures, cooldownUntilMs = cooldown)
    }
}

private suspend fun Catalog.resolveParses(request: Playback, site: Site, mediaUrl: String,
                                          headers: Map<String, String>, publicOnly: Boolean, timeoutSeconds: Long,
                                          onQualities: (Map<String, Map<String, String>>) -> Unit): Playback? {
    if (!Net.isPublicEndpoint(mediaUrl) || isLoginPage(mediaUrl) || CloudShare.parse(mediaUrl) != null) return null
    val repository = repositoryFor(site) ?: return null
    val rawCandidates = repository.parses.filter { it.type in 1..3 }
    if (rawCandidates.isEmpty()) return null
    val ordered = (if (publicOnly) rawCandidates else ParserHealth.order(rawCandidates)).take(10)
    val perCallTimeout = timeoutSeconds.coerceIn(4, 8)
    suspend fun tryParse(parse: ParseItem): Playback? {
        val target = parserTarget(parse.url, mediaUrl) ?: return null
        if (publicOnly && !Net.isPublicEndpoint(target)) return null
        val started = System.nanoTime()
        val extraHeaders = parseExtraHeaders(parse.ext)
        val scoped = playbackScopedHeaders(mediaUrl, target, headers)
        val requestHeaders = combineHeaders(scoped, extraHeaders)
        val attempts = ArrayList<Pair<String, ByteArray?>>()
        val payload = playbackParsePayload(mediaUrl, target, headers)
        when (parse.type) {
            1 -> attempts += "GET" to null
            2 -> attempts += "POST" to payload
            else -> { attempts += "GET" to null; attempts += "POST" to payload }
        }
        for ((method, body) in attempts) {
            val attemptHeaders = if (method == "POST") {
                linkedMapOf<String, String>().apply {
                    putAll(requestHeaders)
                    if (keys.none { it.equals("Content-Type", true) }) put("Content-Type", "application/json; charset=utf-8")
                }
            } else requestHeaders
            val response = try {
                Net.exchange(target, method, attemptHeaders, body, 512 * 1024, publicOnly, perCallTimeout, allowAnyPort = true)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { continue }
            currentCoroutineContext().ensureActive()
            if (response.code !in 200..299) continue
            val text = response.catalogText(512 * 1024)
            val parsed = playbackAttempt { EpisodeAddress.extract(site, request, response.url, text) }
            parsed?.checkPermission()
            if (parsed?.parse == true || parsed?.jx == true) continue
            val url = parsed?.choices?.firstOrNull()?.url
                ?: parserPageMedia(text, response.url, repository.rules, publicOnly)
            if (url == null || isLoginPage(url) || (!url.web() && !url.startsWith("proxy://", true))) continue
            val mapped = mapProxy(url, site)
            if (publicOnly && !Net.isPublicEndpoint(mapped) && !ownsPlaybackProxy(mapped,site.hash)) continue
            if (!publicOnly) ParserHealth.success(parse.url, (System.nanoTime() - started) / 1_000_000L)
            val finalHeaders = combineHeaders(playbackScopedHeaders(mediaUrl, url, headers),
                playbackScopedHeaders(response.url, url, parsed?.choiceHeaders?.get(url) ?: parsed?.headers.orEmpty()))
            val choices = parsed?.choices.orEmpty().filter { choice ->
                !publicOnly || Net.isPublicEndpoint(choice.url) || choice.url.startsWith("proxy://", true)
            }.map { choice -> choice.copy(url = mapProxy(choice.url, site)) }
            onQualities(parsed?.choices.orEmpty().associate { choice -> mapProxy(choice.url, site) to
                combineHeaders(playbackScopedHeaders(mediaUrl, choice.url, headers),
                    playbackScopedHeaders(response.url, choice.url, parsed?.choiceHeaders?.get(choice.url).orEmpty())) })
            return request.copy(stream = mapped, resolvedIndex = request.index, headers = finalHeaders,
                publicOnly = publicOnly, streams = if (choices.size > 1) choices else emptyList(),
                danmaku = parsed?.danmaku?.ifEmpty { request.danmaku } ?: request.danmaku,
                subtitle = parsed?.subtitle?.ifEmpty { request.subtitle } ?: request.subtitle)
        }
        if (!publicOnly) ParserHealth.failure(parse.url)
        return null
    }
    for (wave in ordered.chunked(3)) {
        val winner = coroutineScope {
            val jobs = wave.mapIndexed { idx, parse ->
                async {
                    if (idx > 0) delay(idx * 180L)
                    tryParse(parse)
                }
            }
            val remaining = jobs.toMutableList()
            var found: Playback? = null
            while (remaining.isNotEmpty() && found == null) {
                val finished = kotlinx.coroutines.selects.select<Pair<Deferred<Playback?>, Playback?>> {
                    remaining.forEach { d -> d.onAwait { d to it } }
                }
                remaining.remove(finished.first)
                if (finished.second != null) {
                    found = finished.second
                    remaining.forEach { it.cancel() }
                }
            }
            found
        }
        if (winner != null) return winner
    }
    return null
}

private fun parseExtraHeaders(ext: Any?): Map<String, String> {
    val obj = when (ext) {
        is JSONObject -> ext.optJSONObject("header") ?: ext.optJSONObject("headers") ?: ext
        is String -> ext.trim().takeIf { it.startsWith("{") }?.let { runCatching { JSONObject(it) }.getOrNull() }
        else -> null
    } ?: return emptyMap()
    val out = linkedMapOf<String, String>()
    for (key in obj.keys()) {
        if (!key.matches(Regex("[A-Za-z0-9!#$%&'*+.^_`|~-]{1,128}"))) continue
        val value = obj.optString(key)
        if (value.length in 1..4096 && !value.hasSiteMarker() && value.none { it.isISOControl() }) out[key] = value
    }
    return out
}

private fun Catalog.playbackWith(request: Playback, site: Site, url: String, headers: Map<String, String>,
                                  choices: List<StreamChoice>, danmaku: String, subtitle: String,
                                  publicOnly: Boolean,
                                  choiceHeaders: Map<String, Map<String, String>> = emptyMap(),
                                  onQualities: (Map<String, Map<String, String>>) -> Unit = {}): Playback {
    val mapped = mapProxy(url, site)
    val mappedChoices = choices.filter { choice -> !publicOnly || Net.isPublicEndpoint(choice.url) ||
        choice.url.startsWith("proxy://", true) || ownsPlaybackProxy(choice.url,site.hash) }.map { choice -> choice.copy(url = mapProxy(choice.url, site)) }
    onQualities(mappedChoices.associate { choice -> choice.url to (choiceHeaders[choice.url] ?: headers) })
    return request.copy(stream = mapped, resolvedIndex = request.index, headers = headers, publicOnly = publicOnly,
        streams = if (mappedChoices.size > 1) mappedChoices else emptyList(),
        danmaku = danmaku.ifEmpty { request.danmaku }, subtitle = subtitle.ifEmpty { request.subtitle })
}

/** Optional quality headers are delivered only after cancellation and source-session checks. */
internal suspend fun Catalog.preparePlayback(request: Playback, recoverEmpty: Boolean = false,
    gesture: Boolean = false, onQualities: ((Map<String, Map<String, String>>) -> Unit)? = null): Playback {
    currentCoroutineContext().ensureActive()
    if (request.live || request.cacheId.isNotEmpty()) return request
    val site = find(request.film.site)
    if (site != null && !authorized(site) && canAutoEnable(site)) ensureLocal(site)
    val stamp = playbackRevision
    var qualities: Map<String, Map<String, String>> = emptyMap()
    fun checkSession() {
        if (site != null && (find(site.hash) !== site || !authorized(site) || playbackRevision != stamp))
            throw UserProblem("仓库或授权已变化，请重新选择片源")
        if (request.siteMedia?.usable(this) == false) throw UserProblem("站点账号授权已变化，请重新选择片源")
    }
    val answer = try {
        resolveSameEpisode(request,site,recoverEmpty,::checkSession) { candidate ->
            qualities = emptyMap()
            val capture = SiteMediaCapture(candidate)
            val context = if (gesture && candidate === request) capture + cn.liuguang.cinema.catalog.DirectoryGesture()
                else capture
            val prepared = capture.attach(withContext(context) {
                preparePlaybackCurrent(candidate) { qualities = it }
            })
            if (prepared.siteMedia?.usable(this) == false) throw UserProblem("站点账号授权已变化，请重新选择片源")
            prepareManifest(prepared)
        }
    }
    catch (e: BiliVerificationNeeded) {
        currentCoroutineContext().ensureActive()
        checkSession()
        throw e
    }
    catch (e: BiliPermissionProblem) {
        currentCoroutineContext().ensureActive()
        checkSession()
        throw e
    }
    catch (e: SitePlaybackInteractionException) {
        currentCoroutineContext().ensureActive()
        checkSession()
        throw e
    }
    currentCoroutineContext().ensureActive()
    checkSession()
    if (answer.siteMedia?.usable(this) == false) throw UserProblem("站点账号授权已变化，请重新选择片源")
    val restricted = site?.publicOnly == true || request.publicOnly || request.film.publicOnly
    if (restricted && (answer.episode.url.startsWith("rtsp://",true) || answer.episode.url.startsWith("rtmp://",true) ||
        answer.episode.url.startsWith("rtmps://",true)))
        throw UserProblem("此站点的原生流协议不能安全播放，请选择公开 HTTP 或 HTTPS 线路")
    onQualities?.invoke(qualities)
    // Legacy callers have no per-quality header storage. Never send one quality's credentials to another.
    return if (onQualities == null && answer.streams.size > 1) answer.copy(headers = answer.headers.filter { (key, value) ->
        qualities.values.all { headers -> headers.entries.any { it.key.equals(key, true) && it.value == value } }
    }) else answer
}

/** The flags describe which routes this repository can actually resolve.
 * An explicit empty list opts out of external parsing for this component. */
internal fun Repository?.playerArguments(flag: String, id: String): JSONObject {
    val vip = if (this != null && raw.has("flags")) flags
        else listOf("youku","qq","iqiyi","letv","sohu","mgtv","bilibili","pptv")
    return JSONObject().put("flag",flag).put("id",id).put("vip",JSONArray(vip))
}

private suspend fun Catalog.preparePlaybackCurrent(request: Playback,
    onQualities: (Map<String, Map<String, String>>) -> Unit): Playback {
    if (request.live || request.cacheId.isNotEmpty()) return request
    val site = find(request.film.site) ?: run {
        val hash = request.film.site
        if (hash.length == 64 && hash.all { it in '0'..'9' || it in 'a'..'f' }) throw UserProblem("仓库已更新，请重新选择片源")
        return request
    }
    if (!authorized(site)) throw UserProblem("站点授权已变化，请重新确认")
    val id = request.episode.url
    val publicOnly = site.publicOnly || request.publicOnly || request.film.publicOnly
    fun permitted(address: String) = !publicOnly || Net.isPublicEndpoint(address) || ownsPlaybackProxy(address,site.hash)
    if (request.stream.isNotEmpty() && request.resolvedIndex == request.index) {
        if (!permitted(id)) throw UserProblem("此站点没有返回公开媒体地址")
        return request.copy(publicOnly = publicOnly)
    }
    // Official episode pages may be returned by a general catalog. Resolve
    // them locally before invoking site parsers. Never send session data to
    // the component and keep the original line/index for history and resume.
    BiliWebPage.parse(id)?.let { return publicBili(site,request,it) }
    if (site.bili) return publicBili(site, request)
    val timeout = site.timeout.takeIf { it in 1..120 }?.toLong() ?: 12L
    val repository = repositoryFor(site)
    val rules = repository?.rules.orEmpty()

    val inspected = mutableSetOf<String>()
    suspend fun sniffAndFallback(sourceUrl: String, headers: Map<String, String>,explicit: Boolean = false): Playback? {
        if (!sourceUrl.web() || isLoginPage(sourceUrl) || !permitted(sourceUrl)) return null
        if (sourceUrl.mediaUrl())
            return playbackWith(request,site,sourceUrl,headers,emptyList(),"","",publicOnly)
        if (!inspected.add(sourceUrl) || ownsPlaybackProxy(sourceUrl,site.hash)) return null
        val sniffed = playbackAttempt {
            withTimeoutOrNull(12_000) { sniff(sourceUrl,headers,rules,explicit && !site.fromPeer,publicOnly) }
        }
        currentCoroutineContext().ensureActive()
        if (sniffed != null && sniffed.url.web() && !isLoginPage(sniffed.url) && permitted(sniffed.url)) {
            val sniffHeaders = linkedMapOf<String, String>().apply {
                putAll(playbackScopedHeaders(sourceUrl, sniffed.url, headers))
                putAll(playbackScopedHeaders(sourceUrl, sniffed.url, sniffed.headers))
                if (sniffed.userAgent.isNotBlank() && keys.none { it.equals("User-Agent", true) })
                    put("User-Agent", sniffed.userAgent)
            }
            return playbackWith(request, site, sniffed.url, sniffHeaders, emptyList(), "", "", publicOnly)
        }
        return null
    }

    suspend fun parsePage(parsed: EpisodeAddress.Extracted,target: String,headers: Map<String,String>): Playback? {
        if (!target.web() || isLoginPage(target) || !permitted(target)) return null
        BiliWebPage.parse(target)?.let { return publicBili(site,request,it) }
        // parse=1 asks the host to open a player page. Only jx=1 selects the
        // repository's parser endpoints. Do not forward other player URLs to them.
        if (parsed.jx) {
            val resolved = withTimeoutOrNull(16_000) {
                resolveParses(request,site,target,headers,publicOnly,timeout,onQualities)
            }
            if (resolved != null && resolved.stream.web()) return resolved
        }
        val found = sniffAndFallback(target,headers,parsed.parse && !parsed.jx)
            ?: if (parsed.parse && !parsed.jx && Net.isPublicEndpoint(target) &&
                repository?.parses?.any { it.type in 1..3 } == true) {
                withTimeoutOrNull(10_000) {
                    resolveParses(request,site,target,headers,publicOnly,timeout,onQualities)
                }?.takeIf { it.stream.web() }
            } else null
        if (found == null) return null
        return found.copy(danmaku=parsed.danmaku.ifBlank { found.danmaku },
            subtitle=parsed.subtitle.ifBlank { found.subtitle })
    }

    // Keep native commands, per-quality headers and explicit parser requests separate.
    if (site.xbpq || site.requiresDirectory) {
        var playerText: String? = null
        var playerError: Throwable? = null
        var emptyAddress = false
        var unsupported = false
        try {
            playerText = if (site.xbpq) XbpqEngine.playerContent(site, request.currentLine.name, id) else {
                val args = repository.playerArguments(request.currentLine.name,id)
                val digest = if (site.scriptSource?.uz == true && !site.fromPeer) siteGrant(site) else null
                if (digest == null) spiderCall(site,"player",id,args)
                else {
                    val revision = playbackRevision
                    val page = UzPlayerPage(site,rules,current={
                        playbackRevision == revision && siteGrant(site) == digest
                    })
                    withContext(page) { spiderCall(site,"player",id,args) }
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: SitePlaybackInteractionException) { throw e }
        catch (e: BiliVerificationNeeded) { throw e }
        catch (e: BiliPermissionProblem) { throw e }
        catch (e: UzPlayerPage.Failure) { throw e }
        catch (e: DirectoryGapProblem) {
            // A blank method is not a prompt, an empty JSON URL, or permission
            // to invoke another component, probe a page, or switch lines.
            currentCoroutineContext().ensureActive()
            val direct = when {
                e.gap == DirectoryGap.MISSING_PLAYER && site.requiresDirectory && !site.fromPeer &&
                    (CloudShare.parse(id) != null || MagnetStream.isMagnet(id)) && !id.hasSiteMarker() ->
                    request.copy(stream=id,resolvedIndex=request.index,headers=emptyMap(),publicOnly=publicOnly)
                EpisodeAddress.proxyAfterMissing(e.gap,id) && site.requiresDirectory && !site.fromPeer -> {
                    // A proxy-only component already owns its episode address.
                    // Bind it to this site's transport before allowing any I/O.
                    val mapped = mapProxy(id,site)
                    if (!ownsPlaybackProxy(mapped,site.hash)) throw e
                    playbackWith(request,site,mapped,site.headers,emptyList(),"","",publicOnly)
                }
                EpisodeAddress.directAfterBlank(e.gap,id) && permitted(id) ->
                    playbackWith(request,site,id,playbackHeaders(site,id,id,emptyMap()),emptyList(),"","",publicOnly)
                e.gap == DirectoryGap.EMPTY_PLAYER && !site.fromPeer && id.web() &&
                    id.count { it == '@' } < 2 && !isLoginPage(id) && permitted(id) && CloudShare.parse(id) == null -> {
                    try {
                        sniffAndFallback(id, playbackHeaders(site, id, id, emptyMap()), explicit = true)
                    } catch (_: MediaPageFailure) {
                        null
                    } ?: throw e
                }
                else -> throw e
            }
            currentCoroutineContext()[DirectoryPlayerProbe]?.recovered?.invoke(e.gap)
            return direct
        }
        catch (e: Exception) { playerError = e }
        currentCoroutineContext().ensureActive()
        if (!playerText.isNullOrBlank()) {
            val parsed = playbackAttempt { EpisodeAddress.extract(site, request, id, playerText.orEmpty()) }
            if (parsed != null) {
                currentCoroutineContext()[DirectoryPlayerProbe]?.inspect?.let { inspect ->
                    val address = parsed.parseUrl
                    val kind = when {
                        parsed.unsupportedDirect != null -> ProbeTarget.Unsupported
                        address.startsWith("proxy://",true) -> ProbeTarget.Proxy
                        isOwnProxy(address) -> ProbeTarget.Own
                        address.mediaUrl() -> ProbeTarget.Media
                        Net.isPublicEndpoint(address) -> ProbeTarget.External
                        address.web() -> ProbeTarget.Private
                        else -> ProbeTarget.None
                    }
                    inspect(DirectoryPlayerProbe.Shape(request.line,parsed.parse,parsed.jx,parsed.choices.size,
                        kind,parsed.refusal != null,parsed.emptyAddress))
                }
                parsed.checkPermission()
                emptyAddress = parsed.emptyAddress
                parsed.unsupportedDirect?.let { value ->
                    if (NativePlaylist.candidate(value)) {
                        val scoped = playbackHeaders(site,id,value,parsed.headers)
                        val manifest = NativePlaylist.load(value,scoped)
                            ?: throw UserProblem("线路返回的内容不是可识别的播放清单，请更换线路")
                        return playbackWith(request,site,value,scoped,emptyList(),parsed.danmaku,
                            parsed.subtitle,publicOnly=true).copy(manifest=manifest)
                    }
                    unsupported = NativePlaylist.isOpaque(value)
                }
                val spiderOwned = site.requiresDirectory && !site.fromPeer
                val headerOrigin = if (spiderOwned) parsed.parseUrl else (id.takeIf(String::web) ?: parsed.parseUrl)
                val baseHeaders = playbackHeaders(site, headerOrigin, parsed.parseUrl,
                    parsed.choiceHeaders[parsed.parseUrl] ?: parsed.headers)
                val target = parsed.parseUrl
                if (parsed.parse || parsed.jx) {
                    parsePage(parsed,target,baseHeaders)?.let { return it }
                    playerError = UserProblem(when {
                        target.isBlank() -> "站点请求解析但没有返回目标地址，请切换线路"
                        parsed.jx -> "站点解析未返回播放地址，请检查原站或切换线路"
                        else -> "播放页没有返回媒体地址，请检查原站或切换线路"
                    })
                } else if (parsed.choices.isNotEmpty()) {
                    val first = parsed.choices.first().url
                    val unwrapped = if (first.startsWith("push://", true)) first.substring(7).trim() else first
                    BiliWebPage.parse(unwrapped)?.let { return publicBili(site,request,it) }
                    if (CloudShare.parse(unwrapped) != null || MagnetStream.isMagnet(unwrapped)) {
                        return request.copy(stream = unwrapped, resolvedIndex = request.index, publicOnly = publicOnly)
                    }
                    val finalUrl = mapProxy(first, site)
                    if (finalUrl.web() || finalUrl.startsWith("rtsp://", true) ||
                        finalUrl.startsWith("rtmp://", true) || finalUrl.startsWith("rtmps://", true)) {
                        if (finalUrl.web() && !permitted(finalUrl)) throw UserProblem("此站点没有返回公开媒体地址")
                        val qualities = parsed.choices.associate { choice ->
                            val rowOrigin = if (spiderOwned) choice.url else headerOrigin
                            mapProxy(choice.url, site) to
                                playbackHeaders(site, rowOrigin, choice.url, parsed.choiceHeaders[choice.url] ?: parsed.headers)
                        }
                        return playbackWith(request, site, first, baseHeaders, parsed.choices,
                            parsed.danmaku, parsed.subtitle, publicOnly, qualities, onQualities)
                    }
                } else if (parsed.fallbackPageUrl.isNotBlank() && parsed.refusal == null) {
                    sniffAndFallback(parsed.fallbackPageUrl, baseHeaders, explicit = true)?.let { found ->
                        return found.copy(danmaku = parsed.danmaku.ifBlank { found.danmaku },
                            subtitle = parsed.subtitle.ifBlank { found.subtitle })
                    }
                }
            }
        }
        val unwrappedId = if (id.startsWith("push://", true)) id.substring(7).trim() else id
        if (site.requiresDirectory && !site.fromPeer && (CloudShare.parse(unwrappedId) != null || MagnetStream.isMagnet(unwrappedId))) {
            // An explicit handoff is handled above. Never convert an error,
            // empty result or refused parse into a host download.
            if (playerError is UserProblem) throw playerError
            if (emptyAddress) throw EmptyPlaybackAddress()
            if (unsupported) throw UnsupportedDirectAddress()
            throw UserProblem("本站没有交回可用地址，请核对本站的授权、下载任务和播放方案")
        }
        if (CloudShare.parse(unwrappedId) != null || MagnetStream.isMagnet(unwrappedId) ||
            id.startsWith("rtsp://", true) || id.startsWith("rtmp://", true) || id.startsWith("rtmps://", true)) {
            return request.copy(stream = unwrappedId, resolvedIndex = request.index, publicOnly = publicOnly)
        }
        if (id.web()) {
            if (EpisodeAddress.needsLookup(site, id) || !id.mediaUrl()) {
                sniffAndFallback(id, playbackHeaders(site, id, id, emptyMap()))?.let { return it }
            }
            if (id.mediaUrl() && !isLoginPage(id) && permitted(id)) {
                val finalUrl = mapProxy(id, site)
                if (finalUrl.web()) return playbackWith(request, site, id, playbackHeaders(site, id, id, emptyMap()),
                    emptyList(), "", "", publicOnly)
            }
        }
        if (id.startsWith("proxy://", true)) {
            val mapped = mapProxy(id, site)
            if (mapped.web()) return playbackWith(request, site, id, site.headers, emptyList(), "", "", publicOnly)
        }
        // The directory bridge only returns our closed set of user-facing faults.
        // Preserve the actionable reason, never a raw provider exception or URL.
        if (playerError is UserProblem) throw playerError
        if (playerError != null && !publicOnly) throw playerError
        if (emptyAddress) throw EmptyPlaybackAddress()
        if (unsupported) throw UnsupportedDirectAddress()
        throw UserProblem("站点没有返回可播放地址，请切换线路")
    }

    if (!EpisodeAddress.needsLookup(site, id)) {
        if (MagnetStream.isMagnet(id) || id.startsWith("rtsp://", true) ||
            id.startsWith("rtmp://", true) || id.startsWith("rtmps://", true)) {
            return request.copy(stream = id, resolvedIndex = request.index, headers = site.headers, publicOnly = publicOnly)
        }
        if (id.startsWith("proxy://", true)) {
            val mapped = mapProxy(id, site)
            if (mapped.web()) return request.copy(stream = mapped, resolvedIndex = request.index, headers = site.headers, publicOnly = publicOnly)
        }
        if (!permitted(id)) throw UserProblem("此站点没有返回公开媒体地址，请切换线路")
        if (isLoginPage(id)) throw UserProblem("线路未给出可用的网络媒体地址")
        if (isNonMediaPage(id)) {
            sniffAndFallback(id, playbackHeaders(site, id, id, emptyMap()))?.let { return it }
            throw UserProblem("线路未给出可用的网络媒体地址")
        }
        return request.copy(headers = playbackHeaders(site, id, id, emptyMap()), publicOnly = publicOnly)
    }

    val resolved = withContext(Dispatchers.IO) {
        val url = EpisodeAddress.endpoint(site, request.currentLine.name, id)
        val answer = Net.read(url, playbackScopedHeaders(siteHeaderOrigin(site), url, site.headers),
            limit = 512 * 1024, publicOnly = publicOnly, timeoutSeconds = timeout, allowAnyPort = true)
        val parsed = EpisodeAddress.extract(site, request, answer.url, answer.catalogText())
        parsed.checkPermission()
        val baseHeaders = playbackHeaders(site, answer.url, parsed.parseUrl,
            parsed.choiceHeaders[parsed.parseUrl] ?: parsed.headers)
        if (parsed.parse || parsed.jx) {
            val target = parsed.parseUrl.ifBlank { id }
            parsePage(parsed,target,baseHeaders)?.let { return@withContext it }
            throw UserProblem("该线路需要额外解析，请切换直连线路")
        }
        if (parsed.emptyAddress) throw EmptyPlaybackAddress()
        if (parsed.choices.isEmpty()) throw UserProblem("线路未给出可用的网络媒体地址")
        val first = parsed.choices.first().url
        if (CloudShare.parse(first) != null || MagnetStream.isMagnet(first)) {
            return@withContext request.copy(stream = first, resolvedIndex = request.index, publicOnly = publicOnly)
        }
        val finalUrl = mapProxy(first, site)
        if (finalUrl.web() && !permitted(finalUrl)) throw UserProblem("此站点没有返回公开媒体地址")
        val qualities = parsed.choices.associate { choice -> mapProxy(choice.url, site) to
            playbackHeaders(site, answer.url, choice.url, parsed.choiceHeaders[choice.url] ?: parsed.headers) }
        playbackWith(request, site, first, baseHeaders, parsed.choices, parsed.danmaku, parsed.subtitle, publicOnly,
            qualities, onQualities)
    }
    currentCoroutineContext().ensureActive()
    if (find(site.hash) !== site || !authorized(site)) throw UserProblem("仓库或授权已变化，请重新选择片源")
    return resolved
}
