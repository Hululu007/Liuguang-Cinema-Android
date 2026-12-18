package cn.liuguang.cinema.data

import cn.liuguang.cinema.catalog.WebSniffer
import cn.liuguang.cinema.catalog.XbpqEngine
import cn.liuguang.cinema.catalog.requiresDirectory
import cn.liuguang.cinema.player.MagnetStream
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrl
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
        val subtitle: String
    )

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
            if (value.length in 1..4096 && value.none { it.isISOControl() || it == '\r' || it == '\n' })
                out[key] = value
        }
        return out
    }

    private fun flag(row: JSONObject, name: String): Boolean =
        row.text(name).lowercase() !in setOf("", "0", "false", "null")

    private fun isDirectStreamProtocol(url: String): Boolean =
        url.startsWith("rtsp://", true) || url.startsWith("rtmp://", true) ||
            url.startsWith("rtmps://", true) || MagnetStream.isMagnet(url)

    internal fun extract(site: Site, request: Playback, from: String, text: String): Extracted {
        val value = text.trim()
        val doc = when {
            value.web() || isDirectStreamProtocol(value) || value.startsWith("proxy://", true) || value.startsWith("push://", true) ->
                JSONObject().put("url", value)
            value.startsWith("{") -> JSONObject(RepositoryInput.normalizeJson(value))
            value.startsWith("[") -> JSONObject().put("urls", JSONArray(RepositoryInput.normalizeJson(value)))
            else -> throw UserProblem("线路未返回直连媒体，可尝试其他线路")
        }
        val data = doc.optJSONObject("data") ?: doc
        val parse = listOf(doc,data).any { flag(it, "parse") }
        val jx = listOf(doc,data).any { flag(it, "jx") }
        val restricted = site.publicOnly || request.publicOnly || request.film.publicOnly
        val choices = ArrayList<StreamChoice>()
        val rawTargets = ArrayList<String>()
        fun normalize(raw: String): String? {
            val trimmed = raw.trim()
            if (trimmed.length !in 1..16384 || trimmed.any(Char::isISOControl)) return null
            if (trimmed.startsWith("proxy://", true) || trimmed.startsWith("push://", true) || isDirectStreamProtocol(trimmed))
                return trimmed
            val url = if (trimmed.startsWith("/") || trimmed.startsWith("./") || trimmed.startsWith("../")) absolute(from,trimmed) else trimmed
            if (!url.web() || url.length > 16384) return null
            if (restricted && !Net.isPublicEndpoint(url)) return null
            return url
        }
        fun add(label: String, source: String, allowParseRow: Boolean = false) {
            val url = normalize(source) ?: return
            if (rawTargets.none { it == url }) rawTargets += url
            if (allowParseRow && choices.any { it.url == url }) return
            val title = label.trim().takeIf { it.length in 1..48 && it.none(Char::isISOControl) && !it.contains("://") }
                ?: "画质 ${choices.size+1}"
            if (choices.none { it.url == url }) choices += StreamChoice(title,url)
        }
        fun entry(row: JSONObject, allowParseRow: Boolean = false) {
            val rowParse = flag(row, "jx") || flag(row, "parse")
            if (rowParse && !allowParseRow) {
                val raw = row.text("url").ifBlank { row.text("play_url") }
                normalize(raw)
                return
            }
            val name = row.text("name").ifBlank { row.text("title") }.ifBlank { row.text("quality") }
            add(name, row.text("url").ifBlank { row.text("play_url") }, allowParseRow)
        }
        fun labelOrAddress(value: String) = value.web() || isDirectStreamProtocol(value) ||
            value.startsWith("proxy://", true) || value.startsWith("push://", true) ||
            value.startsWith("/") || value.startsWith("./") || value.startsWith("../")
        val media = listOf("url","play_url","urls","playUrl").firstNotNullOfOrNull { key ->
            data.opt(key)?.takeUnless { it == JSONObject.NULL || it is String && it.isBlank() }
        } ?: doc.opt("url")?.takeUnless { it == JSONObject.NULL || it is String && it.isBlank() }
        when (media) {
            is String -> add("", media)
            is JSONObject -> if (media.has("url") || media.has("play_url")) entry(media) else {
                media.keys().asSequence().take(32).forEach { key -> (media.opt(key) as? String)?.let { add(key,it) } }
            }
            is JSONArray -> {
                var i = 0
                while (i < minOf(64, media.length()) && choices.size < 32) {
                    when (val item = media.opt(i++)) {
                        is JSONObject -> entry(item)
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
        }
        val headers = headerMap(data.opt("header") ?: data.opt("headers") ?: doc.opt("header") ?: doc.opt("headers"))
        val danmaku = data.text("danmaku").ifEmpty { data.text("danmu") }.ifEmpty { doc.text("danmaku") }
        val subtitle = data.text("sub").ifEmpty { data.text("subtitle") }.ifEmpty { data.text("subtitles") }
            .ifEmpty { doc.text("sub") }.ifEmpty { doc.text("subtitle") }
        val parseUrl = choices.firstOrNull()?.url ?: rawTargets.firstOrNull().orEmpty()
        return Extracted(choices, headers, parse, jx, parseUrl, danmaku, subtitle)
    }

    fun result(site: Site, request: Playback, from: String, text: String): Playback {
        val parsed = extract(site, request, from, text)
        if (parsed.parse || parsed.jx) throw UserProblem("该线路需要额外解析，请切换直连线路")
        val url = parsed.choices.firstOrNull()?.url ?: throw UserProblem("线路未给出可用的网络媒体地址")
        val permitted = parsed.headers.filterValues { it.length <= 4096 }
        return request.copy(stream = url, resolvedIndex = request.index, headers = site.headers + permitted,
            publicOnly = site.publicOnly || request.publicOnly || request.film.publicOnly,
            streams = if (parsed.choices.size > 1) parsed.choices else emptyList(),
            danmaku = parsed.danmaku.ifEmpty { request.danmaku },
            subtitle = parsed.subtitle.ifEmpty { request.subtitle })
    }
}

private fun mergedHeaders(site: Site, extra: Map<String, String>): Map<String, String> =
    site.headers + extra.filterValues { it.length in 1..4096 && it.none(Char::isISOControl) }

private suspend fun Catalog.resolveParses(request: Playback, site: Site, mediaUrl: String,
                                          headers: Map<String, String>, publicOnly: Boolean, timeoutSeconds: Long): Playback? {
    if (mediaUrl.isBlank()) return null
    val repository = repositoryFor(site) ?: return null
    if (repository.parses.isEmpty()) return null
    val encoded = URLEncoder.encode(mediaUrl, "UTF-8")
    for (parse in repository.parses.take(8)) {
        if (parse.type !in 1..3 || !parse.url.web()) continue
        if (publicOnly && !Net.isPublicEndpoint(parse.url)) continue
        val template = parse.url
        val target = when {
            template.contains("{url}") -> template.replace("{url}", encoded)
            template.contains("?url=") || template.contains("&url=") || template.endsWith("=") -> template + encoded
            else -> template + (if (template.contains('?')) "&url=" else "?url=") + encoded
        }
        if (!target.web() || publicOnly && !Net.isPublicEndpoint(target)) continue
        val extraHeaders = parseExtraHeaders(parse.ext)
        val requestHeaders = linkedMapOf<String, String>().apply {
            putAll(headers)
            putAll(extraHeaders)
        }
        val attempts = ArrayList<Pair<String, ByteArray?>>()
        val payload = JSONObject().put("url", mediaUrl).put("header", JSONObject(headers)).toString().toByteArray(Charsets.UTF_8)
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
                Net.exchange(target, method, attemptHeaders, body, 512 * 1024, publicOnly, timeoutSeconds.coerceIn(2, 20), allowAnyPort = true)
            } catch (_: Exception) { continue }
            if (response.code !in 200..399) continue
            val text = response.catalogText(512 * 1024)
            val parsed = runCatching { EpisodeAddress.extract(site, request, response.url, text) }.getOrNull()
            var url = parsed?.choices?.firstOrNull()?.url
            if (url == null && text.trim().let { it.startsWith("{") || it.startsWith("[") }) {
                url = findUrlJson(text, response.url)
            }
            if (url == null) url = WebSniffer.extractMedia(text, response.url)
            if (url == null || (!url.web() && !url.startsWith("proxy://", true))) continue
            val mapped = mapProxy(url, site)
            if (publicOnly && !Net.isPublicEndpoint(mapped) && !isOwnProxy(mapped)) continue
            val finalHeaders = headers + (parsed?.headers ?: emptyMap())
            val choices = parsed?.choices.orEmpty().map { choice ->
                choice.copy(url = mapProxy(choice.url, site))
            }
            return request.copy(stream = mapped, resolvedIndex = request.index, headers = finalHeaders,
                publicOnly = publicOnly, streams = if (choices.size > 1) choices else emptyList(),
                danmaku = parsed?.danmaku?.ifEmpty { request.danmaku } ?: request.danmaku,
                subtitle = parsed?.subtitle?.ifEmpty { request.subtitle } ?: request.subtitle)
        }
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
        if (value.length in 1..4096 && value.none { it.isISOControl() }) out[key] = value
    }
    return out
}

private fun findUrlJson(text: String, base: String): String? {
    val doc = runCatching {
        val trimmed = text.trim().trimStart('\uFEFF')
        val payload = if (trimmed.startsWith("{") || trimmed.startsWith("[")) trimmed else {
            val start = trimmed.indexOf('{')
            val end = trimmed.lastIndexOf('}')
            if (start >= 0 && end > start) trimmed.substring(start, end + 1) else return@runCatching null
        }
        if (payload.startsWith("[")) JSONArray(payload) else JSONObject(payload)
    }.getOrNull() ?: return null
    val queue = ArrayDeque<Any>()
    queue.add(doc)
    var visited = 0
    while (queue.isNotEmpty() && visited++ < 256) {
        when (val current = queue.removeFirst()) {
            is JSONObject -> {
                for (key in listOf("url", "play_url", "playUrl", "src", "link", "video")) {
                    val value = current.opt(key)
                    if (value is String && value.web()) return absolute(base, value)
                }
                for (key in current.keys()) current.opt(key)?.let { if (it is JSONObject || it is JSONArray) queue.add(it) }
            }
            is JSONArray -> for (i in 0 until minOf(32, current.length())) current.opt(i)?.let {
                if (it is JSONObject || it is JSONArray || it is String && it.web()) queue.add(it)
            }
            is String -> if (current.web()) return absolute(base, current)
        }
    }
    return null
}

private fun Catalog.playbackWith(request: Playback, site: Site, url: String, headers: Map<String, String>,
                                  choices: List<StreamChoice>, danmaku: String, subtitle: String,
                                  publicOnly: Boolean): Playback {
    val mapped = mapProxy(url, site)
    val mappedChoices = choices.map { choice -> choice.copy(url = mapProxy(choice.url, site)) }
    return request.copy(stream = mapped, resolvedIndex = request.index, headers = headers, publicOnly = publicOnly,
        streams = if (mappedChoices.size > 1) mappedChoices else emptyList(),
        danmaku = danmaku.ifEmpty { request.danmaku }, subtitle = subtitle.ifEmpty { request.subtitle })
}

internal suspend fun Catalog.preparePlayback(request: Playback): Playback {
    if (request.live || request.cacheId.isNotEmpty()) return request
    val site = find(request.film.site) ?: run {
        val hash = request.film.site
        if (hash.length == 64 && hash.all { it in '0'..'9' || it in 'a'..'f' }) throw UserProblem("仓库已更新，请重新选择片源")
        return request
    }
    if (!authorized(site)) throw UserProblem("站点授权已变化，请重新确认")
    val id = request.episode.url
    val publicOnly = site.publicOnly || request.publicOnly || request.film.publicOnly
    fun permitted(address: String) = !publicOnly || Net.isPublicEndpoint(address) || isOwnProxy(address)
    if (request.stream.isNotEmpty() && request.resolvedIndex == request.index) {
        if (!permitted(id)) throw UserProblem("此站点没有返回公开媒体地址")
        return request.copy(publicOnly = publicOnly)
    }
    if (site.bili) return publicBili(site, request)
    val timeout = site.timeout.takeIf { it in 1..120 }?.toLong() ?: 12L
    val repository = repositoryFor(site)
    val rules = repository?.rules.orEmpty()

    suspend fun sniffAndFallback(sourceUrl: String, headers: Map<String, String>): Playback? {
        val sniffed = runCatching {
            withTimeoutOrNull(12_000) { sniff(sourceUrl, headers, rules) }
        }.getOrNull()
        if (sniffed != null && sniffed.url.web() && permitted(sniffed.url)) {
            val sniffHeaders = linkedMapOf<String, String>().apply {
                putAll(headers)
                putAll(sniffed.headers)
                if (sniffed.userAgent.isNotBlank() && keys.none { it.equals("User-Agent", true) })
                    put("User-Agent", sniffed.userAgent)
            }
            return playbackWith(request, site, sniffed.url, sniffHeaders, emptyList(), "", "", publicOnly)
        }
        if (sourceUrl.web() && sourceUrl.mediaUrl() && permitted(sourceUrl))
            return playbackWith(request, site, sourceUrl, headers, emptyList(), "", "", publicOnly)
        return null
    }

    // Spider playerContent -> proxy:// -> JSON parses -> WebSniffer -> direct fallback.
    if (site.xbpq || site.requiresDirectory) {
        var playerText: String? = null
        var playerError: Throwable? = null
        if (site.xbpq) {
            playerText = runCatching { XbpqEngine.playerContent(site, request.currentLine.name, id) }
                .onFailure { playerError = it }.getOrNull()
        } else {
            val extra = JSONObject().put("flag", request.currentLine.name).put("id", id)
                .put("vip", JSONArray(listOf("youku", "qq", "iqiyi", "letv", "sohu", "mgtv", "bilibili", "pptv")))
            playerText = runCatching { spiderCall(site, "player", id, extra) }
                .onFailure { playerError = it }.getOrNull()
        }
        if (!playerText.isNullOrBlank()) {
            val parsed = runCatching { EpisodeAddress.extract(site, request, id, playerText!!) }.getOrNull()
            if (parsed != null) {
                val baseHeaders = mergedHeaders(site, parsed.headers)
                val target = parsed.parseUrl
                if (parsed.parse || parsed.jx) {
                    if (target.isNotBlank() && target.web()) {
                        val resolved = withTimeoutOrNull(16_000) {
                            resolveParses(request, site, target, baseHeaders, publicOnly, timeout)
                        }
                        if (resolved != null && resolved.stream.web()) return resolved
                        sniffAndFallback(target, baseHeaders)?.let { return it }
                    }
                } else if (parsed.choices.isNotEmpty()) {
                    val first = parsed.choices.first().url
                    if (CloudShare.parse(first) != null || MagnetStream.isMagnet(first)) {
                        return request.copy(stream = first, resolvedIndex = request.index, publicOnly = publicOnly)
                    }
                    val finalUrl = mapProxy(first, site)
                    if (finalUrl.web() || finalUrl.startsWith("rtsp://", true) ||
                        finalUrl.startsWith("rtmp://", true) || finalUrl.startsWith("rtmps://", true)) {
                        if (finalUrl.web() && !permitted(finalUrl)) throw UserProblem("此站点没有返回公开媒体地址")
                        return playbackWith(request, site, first, baseHeaders, parsed.choices,
                            parsed.danmaku, parsed.subtitle, publicOnly)
                    }
                }
            }
        }
        if (CloudShare.parse(id) != null || MagnetStream.isMagnet(id) ||
            id.startsWith("rtsp://", true) || id.startsWith("rtmp://", true) || id.startsWith("rtmps://", true)) {
            return request.copy(stream = id, resolvedIndex = request.index, publicOnly = publicOnly)
        }
        if (id.web()) {
            if (EpisodeAddress.needsLookup(site, id) || !id.mediaUrl()) {
                sniffAndFallback(id, site.headers)?.let { return it }
            }
            if (permitted(id)) {
                val finalUrl = mapProxy(id, site)
                if (finalUrl.web()) return playbackWith(request, site, id, site.headers, emptyList(), "", "", publicOnly)
            }
        }
        if (id.startsWith("proxy://", true)) {
            val mapped = mapProxy(id, site)
            if (mapped.web()) return playbackWith(request, site, id, site.headers, emptyList(), "", "", publicOnly)
        }
        if (playerError != null && !publicOnly) throw playerError!!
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
        return request.copy(headers = site.headers, publicOnly = publicOnly)
    }

    val resolved = withContext(Dispatchers.IO) {
        val url = EpisodeAddress.endpoint(site, request.currentLine.name, id)
        val answer = Net.read(url, site.headers, limit = 512 * 1024, publicOnly = publicOnly, timeoutSeconds = timeout, allowAnyPort = true)
        val parsed = EpisodeAddress.extract(site, request, answer.url, answer.catalogText())
        val baseHeaders = mergedHeaders(site, parsed.headers)
        if (parsed.parse || parsed.jx) {
            val target = parsed.parseUrl.ifBlank { id }
            if (target.web()) {
                val viaParse = withTimeoutOrNull(16_000) {
                    resolveParses(request, site, target, baseHeaders, publicOnly, timeout)
                }
                if (viaParse != null && viaParse.stream.web()) return@withContext viaParse
                sniffAndFallback(target, baseHeaders)?.let { return@withContext it }
            }
            throw UserProblem("该线路需要额外解析，请切换直连线路")
        }
        if (parsed.choices.isEmpty()) throw UserProblem("线路未给出可用的网络媒体地址")
        val first = parsed.choices.first().url
        if (CloudShare.parse(first) != null || MagnetStream.isMagnet(first)) {
            return@withContext request.copy(stream = first, resolvedIndex = request.index, publicOnly = publicOnly)
        }
        val finalUrl = mapProxy(first, site)
        if (finalUrl.web() && !permitted(finalUrl)) throw UserProblem("此站点没有返回公开媒体地址")
        playbackWith(request, site, first, baseHeaders, parsed.choices, parsed.danmaku, parsed.subtitle, publicOnly)
    }
    currentCoroutineContext().ensureActive()
    if (find(site.hash) !== site || !authorized(site)) throw UserProblem("仓库或授权已变化，请重新选择片源")
    return resolved
}
