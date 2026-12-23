package cn.liuguang.cinema.catalog

import cn.liuguang.cinema.data.*
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.Charset
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup

/** Native TVBox rule engine for XBPQ / XYQHiker / XYQBiu and AppYsV2-style sites. */
object XbpqEngine {
    private val aliases = setOf(
        "csp_xbpq", "csp_xbpqguard", "csp_hbpqcat", "csp_xbpqcat", "csp_xyqhiker", "csp_xyqbiu",
        "csp_appys", "csp_appysv2", "csp_appv2"
    )
    private val cache = ConcurrentHashMap<String, JSONObject>()

    fun matches(api: String): Boolean = api.trim().lowercase() in aliases

    private suspend fun loadRule(site: Site, reload: Boolean): JSONObject? {
        val key = site.hash + ":" + (site.ext?.toString().orEmpty().takeIf { it.length <= 512 } ?: site.ext.toString().hashCode())
        if (!reload) cache[key]?.let { return it }
        val raw = site.ext
        val parsed: JSONObject? = when (raw) {
            is JSONObject -> raw
            is String -> {
                val text = raw.trim()
                when {
                    text.startsWith("{") -> runCatching { JSONObject(RepositoryInput.normalizeJson(text)) }.getOrNull()
                    text.startsWith("[") -> runCatching { JSONObject().put("list", JSONArray(RepositoryInput.normalizeJson(text))) }.getOrNull()
                    !site.fromPeer && LocalRepositoryStorage.isManagedForSite(site, text) -> runCatching {
                        val bytes = LocalRepositoryStorage.readBytes(text, 2 * 1024 * 1024)
                        val body = RepositoryInput.text(bytes, "", 2 * 1024 * 1024).trimStart('\uFEFF', ' ', '\n', '\r', '\t')
                        JSONObject(RepositoryInput.normalizeJson(body))
                    }.getOrNull()
                    text.startsWith("http://", true) || text.startsWith("https://", true) ||
                        text.startsWith("./") || text.startsWith("../") || text.startsWith("/") -> {
                        val url = if (text.startsWith("http://", true) || text.startsWith("https://", true)) text
                        else absolute(site.repositoryBase.ifBlank { site.source }, text)
                        if (!url.web()) null else runCatching {
                            val response = Net.read(url, site.headers, limit = 2 * 1024 * 1024,
                                publicOnly = site.publicOnly, timeoutSeconds = site.timeout.takeIf { it > 0 }?.toLong() ?: 12,
                                allowAnyPort = true)
                            val body = response.catalogText(2 * 1024 * 1024).trimStart('\uFEFF', ' ', '\n', '\r', '\t')
                            JSONObject(RepositoryInput.normalizeJson(body))
                        }.getOrNull()
                    }
                    text.startsWith("base64://") || text.startsWith("clan://") -> runCatching {
                        val value = text.substringAfter("://")
                        val bytes = if (text.startsWith("base64://")) Base64.getDecoder().decode(value)
                        else Base64.getDecoder().decode(value.substringAfter("base64,").substringAfterLast("**"))
                        JSONObject(RepositoryInput.normalizeJson(String(bytes, Charsets.UTF_8)))
                    }.getOrNull()
                    else -> runCatching {
                        val bytes = Base64.getDecoder().decode(text.replace('-', '+').replace('_', '/'))
                        JSONObject(RepositoryInput.normalizeJson(String(bytes, Charsets.UTF_8)))
                    }.getOrNull()
                }
            }
            else -> null
        }
        if (parsed != null) {
            if (cache.size > 32) cache.clear()
            cache[key] = parsed
        }
        return parsed
    }

    private fun JSONObject.field(vararg names: String): String {
        for (name in names) {
            val value = opt(name) ?: continue
            if (value == JSONObject.NULL) continue
            val text = when (value) {
                is String -> value.trim()
                is JSONArray -> (0 until value.length()).joinToString(",") { value.optString(it) }
                is JSONObject -> ""
                else -> value.toString().trim()
            }
            if (text.isNotEmpty()) return text
        }
        return ""
    }

    private fun JSONObject.hasField(vararg names: String): Boolean = names.any { has(it) && text(it).isNotBlank() }

    private fun charsetOf(rule: JSONObject): Charset {
        val raw = rule.field("charset", "编码", "encoding").lowercase()
        return when (raw) {
            "", "utf-8", "utf8" -> Charsets.UTF_8
            "gb2312", "gbk", "gb18030", "gb-2312", "cp936" -> Charset.forName("GB18030")
            "big5" -> if (Charset.isSupported("Big5")) Charset.forName("Big5") else Charsets.UTF_8
            else -> runCatching { Charset.forName(raw) }.getOrDefault(Charsets.UTF_8)
        }
    }

    private fun encodeParam(value: String, charset: Charset): String =
        URLEncoder.encode(value, charset.name()).replace("+", "%20")

    private fun substitute(template: String, key: String, page: Int, id: String, filters: Map<String, String>,
                           charset: Charset = Charsets.UTF_8, encodeTokens: Boolean = true): String {
        val encodedKey = if (encodeTokens) encodeParam(key, charset) else key
        val encodedId = if (encodeTokens) encodeParam(id, charset) else id
        var out = template
            .replace("**", encodedKey)
            .replace("{wd}", encodedKey)
            .replace("fysearch", encodedKey)
            .replace("{key}", encodedKey)
            .replace("{cateId}", encodedId)
            .replace("{catePg}", page.toString())
            .replace("{pg}", page.toString())
            .replace("{page}", page.toString())
            .replace("fyclass", encodedId)
            .replace("fypage", page.toString())
            .replace("fyid", encodedId)
            .replace("{id}", encodedId)
        for ((k, v) in filters) out = out.replace("{{fl.$k}}", v).replace("{{fl.$k||}}", v)
        val section = Regex("""\[([^\]]+)]$""").find(out)
        if (section != null) {
            val first = section.groupValues[1]
            out = if (page <= 1) out.substring(0, section.range.first) + first
            else out.substring(0, section.range.first)
        }
        return out
    }

    private fun encodeFormTemplate(template: String, key: String, page: Int, id: String,
                                   filters: Map<String, String>, charset: Charset): String =
        template.split('&').joinToString("&") { part ->
            val rawName = part.substringBefore('=')
            val named = '=' in part
            val rawValue = if (named) part.substringAfter('=') else ""
            val name = encodeParam(substitute(rawName, key, page, id, filters, charset, encodeTokens = false), charset)
            if (!named) name else name + "=" +
                encodeParam(substitute(rawValue, key, page, id, filters, charset, encodeTokens = false), charset)
        }

    private fun charsetHint(bytes: ByteArray, contentType: String, rule: JSONObject): String {
        val explicit = rule.field("charset", "编码", "encoding")
        if (explicit.isNotEmpty()) return "charset=$explicit"
        if (contentType.isNotEmpty()) return contentType
        val ascii = String(bytes, 0, minOf(bytes.size, 2048), Charsets.ISO_8859_1)
        Regex("""charset\s*=\s*["']?([\w-]+)""", RegexOption.IGNORE_CASE).find(ascii)?.groupValues?.get(1)?.let { return "charset=$it" }
        return ""
    }

    private fun decode(bytes: ByteArray, contentType: String, rule: JSONObject): String =
        RepositoryInput.text(bytes, charsetHint(bytes, contentType, rule), 6 * 1024 * 1024)

    private fun fragmentPolicy(rule: JSONObject, site: Site): Pair<Map<String, String>, String> {
        val headers = linkedMapOf<String, String>()
        headers.putAll(site.headers)
        val fromRule = rule.optJSONObject("headers") ?: rule.optJSONObject("header")
        if (fromRule != null) {
            for (key in fromRule.keys()) {
                val value = fromRule.optString(key)
                if (key.length in 1..128 && value.length in 1..4096 && value.none { it.isISOControl() }) headers[key] = value
            }
        }
        return headers to rule.field("method", "请求方式", "postType")
    }

    private data class Fetched(val url: String, val text: String)

    private suspend fun fetch(site: Site, rule: JSONObject, url: String, key: String = "", page: Int = 1,
                              id: String = "", filters: Map<String, String> = emptyMap(), timeout: Long = 12): Fetched {
        val charset = charsetOf(rule)
        val address = substitute(url, key, page, id, filters, charset).let { value ->
            when {
                value.startsWith("http://", true) || value.startsWith("https://", true) -> value
                value.startsWith("//") -> "https:" + value
                value.isBlank() -> ""
                else -> absolute(rule.field("homeUrl", "主页url", "host").ifBlank { site.repositoryBase.ifBlank { site.source } }, value)
            }
        }
        if (!address.web()) throw UserProblem("站点地址不可用，请检查仓库规则")
        val (headers, methodHint) = fragmentPolicy(rule, site)
        fun present(value: Any?): Boolean = value != null && value != JSONObject.NULL && value != false &&
            !(value is String && value.isBlank())
        val globalPost = rule.opt("post")?.takeIf { present(it) }
        val searchPost = listOf("搜索post", "搜索POST", "searchPost").firstNotNullOfOrNull { name ->
            rule.opt(name)?.takeIf { present(it) }
        }
        val postData = rule.opt("postData")?.takeIf { present(it) }
        val searchData = rule.opt("searchData")?.takeIf { present(it) }
        val isSearch = key.isNotEmpty()
        val postConfig = if (isSearch) searchPost ?: searchData ?: globalPost ?: postData
        else globalPost ?: postData
        val method = if (methodHint.equals("POST", true) || postConfig != null ||
            isSearch && rule.optBoolean("searchPost")) "POST" else "GET"
        var body: String? = null
        var requestHeaders = headers
        if (method == "POST") {
            val contentType = rule.field("contentType").ifBlank {
                requestHeaders.entries.firstOrNull { it.key.equals("Content-Type", true) }?.value.orEmpty()
            }.ifBlank { "application/x-www-form-urlencoded" }
            if (!requestHeaders.keys.any { it.equals("Content-Type", true) }) requestHeaders = requestHeaders + ("Content-Type" to contentType)
            fun form(): Boolean = !contentType.contains("json", true) && !contentType.contains("xml", true)
            body = when (val config = postConfig) {
                is Boolean -> null
                is JSONObject -> if (form()) config.keys().asSequence().joinToString("&") { name ->
                    val raw = config.optString(name)
                    val value = substitute(raw, key, page, id, filters, charset, encodeTokens = false)
                    encodeParam(name, charset) + "=" + encodeParam(value, charset)
                } else JSONObject().apply {
                    config.keys().forEach { name ->
                        val raw = config.opt(name)
                        put(name, if (raw is String)
                            substitute(raw, key, page, id, filters, charset, encodeTokens = false) else raw)
                    }
                }.toString()
                is JSONArray -> if (form()) (0 until config.length()).mapNotNull { index ->
                    val row = config.optJSONObject(index) ?: return@mapNotNull null
                    val name = row.field("name", "key", "k")
                    val raw = row.field("value", "v", "val")
                    val value = substitute(raw, key, page, id, filters, charset, encodeTokens = false)
                    encodeParam(name, charset) + "=" + encodeParam(value, charset)
                }.joinToString("&") else config.toString()
                is String -> when {
                    config.trimStart().startsWith("{") || config.trimStart().startsWith("[") ->
                        substitute(config, key, page, id, filters, charset, encodeTokens = false)
                    form() -> encodeFormTemplate(config, key, page, id, filters, charset)
                    else -> substitute(config, key, page, id, filters, charset, encodeTokens = false)
                }
                else -> rule.field(if (isSearch) "searchData" else "postData", if (isSearch) "postData" else "searchData")
                    .let { value ->
                        when {
                            value.isEmpty() -> ""
                            value.trimStart().startsWith("{") || value.trimStart().startsWith("[") ->
                                substitute(value, key, page, id, filters, charset, encodeTokens = false)
                            form() -> encodeFormTemplate(value, key, page, id, filters, charset)
                            else -> substitute(value, key, page, id, filters, charset, encodeTokens = false)
                        }
                    }
            }
            if (body.isNullOrEmpty() && key.isNotEmpty()) body = "wd=" + encodeParam(key, charset)
        }
        val response = Net.exchange(address, method, requestHeaders, body?.toByteArray(charset),
            6 * 1024 * 1024, publicOnly = site.publicOnly, timeoutSeconds = timeout.coerceIn(2, 30),
            allowAnyPort = true)
        if (response.code !in 200..399) throw UserProblem("站点返回 HTTP ${response.code}")
        return Fetched(response.url, decode(response.bytes, response.headers["Content-Type"].orEmpty(), rule))
    }

    private fun boundaryPattern(value: String): String {
        if (value.isEmpty()) return ""
        val out = StringBuilder()
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '*') {
                while (i + 1 < value.length && value[i + 1] == '*') i++
                out.append("[\\s\\S]*?")
            } else if (c == '\\' && i + 1 < value.length && value[i + 1] == '&') {
                out.append("&")
                i++
            } else out.append(Regex.escape(c.toString()))
            i++
        }
        return out.toString()
    }

    private fun jsonPath(source: String, path: String): Any? {
        val doc: Any = runCatching {
            val t = source.trimStart('\uFEFF', ' ', '\n', '\r', '\t')
            if (t.startsWith("[")) JSONArray(t) else JSONObject(t)
        }.getOrNull() ?: return null
        var current: Any? = doc
        var clean = path.trim().removePrefix("json:").removePrefix("$.").removePrefix("$")
        if (clean.startsWith(".")) clean = clean.drop(1)
        val tokens = ArrayList<String>()
        var i = 0
        while (i < clean.length) {
            when (clean[i]) {
                '.' -> i++
                '[' -> {
                    val end = clean.indexOf(']', i)
                    if (end < 0) return null
                    tokens.add(clean.substring(i + 1, end).trim('\'', '"'))
                    i = end + 1
                }
                else -> {
                    val start = i
                    while (i < clean.length && clean[i] != '.' && clean[i] != '[') i++
                    tokens.add(clean.substring(start, i))
                }
            }
        }
        for (token in tokens) {
            if (token.isEmpty()) continue
            current = when (val c = current) {
                is JSONObject -> c.opt(token)
                is JSONArray -> token.toIntOrNull()?.let { c.opt(it) }
                else -> null
            } ?: return null
        }
        return current
    }

    private fun valueString(value: Any?): String = when (value) {
        null, JSONObject.NULL -> ""
        is String -> value
        is Number, is Boolean -> value.toString()
        else -> value.toString()
    }

    private fun extractOnce(source: String, raw: String, base: String): String {
        var rule = raw.trim()
        if (rule.isEmpty()) return ""
        val jsonAt = rule.indexOf("json:")
        if (jsonAt == 0) return valueString(jsonPath(source, rule.substring(5))).trim()
        // Literal prefix + extraction rule, used by XBPQ rules.
        val plus = rule.indexOf('+')
        if (plus > 0 && !rule.substring(0, plus).contains("&&") &&
            (rule.startsWith("http://") || rule.startsWith("https://") || rule.startsWith("//") || rule.startsWith("/"))) {
            return rule.substring(0, plus) + extractOnce(source, rule.substring(plus + 1), base)
        }
        if (rule.startsWith("css:")) {
            val body = rule.removePrefix("css:")
            val parts = body.split("&&", limit = 2)
            val doc = Jsoup.parse(source, base.ifBlank { "" })
            val element = doc.select(parts[0].trim()).firstOrNull() ?: return ""
            return if (parts.size > 1) attributeOrText(element, parts[1].trim()) else element.outerHtml()
        }
        val mark = rule.indexOf("&&")
        if (mark >= 0) {
            val left = rule.substring(0, mark)
            val right = rule.substring(mark + 2)
            if (left.isEmpty() && right.isEmpty()) return source
            val regex = Regex(boundaryPattern(left) + "([\\s\\S]*?)" + boundaryPattern(right))
            return regex.find(source)?.groupValues?.get(1) ?: ""
        }
        if (rule.length > 2 && rule.startsWith("/") && rule.endsWith("/")) {
            val regex = runCatching { Regex(rule.substring(1, rule.length - 1)) }.getOrNull() ?: return ""
            return regex.find(source)?.groupValues?.getOrNull(1) ?: regex.find(source)?.value.orEmpty()
        }
        return ""
    }

    private fun extract(source: String, rule: String, base: String = ""): String {
        if (rule.isBlank()) return ""
        for (alternative in rule.split("||")) {
            val value = extractOnce(source, alternative.trim(), base)
            if (value.isNotBlank()) return value
        }
        return ""
    }

    private fun extractAll(source: String, rule: String, base: String = ""): List<String> {
        if (rule.isBlank()) return emptyList()
        for (alternative in rule.split("||")) {
            val value = extractAllOnce(source, alternative.trim(), base)
            if (value.isNotEmpty()) return value
        }
        return emptyList()
    }

    private fun extractAllOnce(source: String, rule: String, base: String): List<String> {
        if (rule.isEmpty()) return emptyList()
        if (rule.startsWith("css:")) {
            val doc = Jsoup.parse(source, base.ifBlank { "" })
            return doc.select(rule.removePrefix("css:").trim()).map { it.outerHtml() }.take(500)
        }
        val mark = rule.indexOf("&&")
        if (mark < 0) {
            // A selector without boundaries is treated as a CSS selector when possible.
            if (rule.contains('.') || rule.contains('#') || rule.matches(Regex("[a-zA-Z][\\w:-]*"))) {
                val doc = Jsoup.parse(source, base.ifBlank { "" })
                val selected = doc.select(rule)
                if (selected.isNotEmpty()) return selected.map { it.outerHtml() }.take(500)
            }
            return emptyList()
        }
        val left = rule.substring(0, mark)
        val right = rule.substring(mark + 2)
        val regex = Regex(boundaryPattern(left) + "([\\s\\S]*?)" + boundaryPattern(right))
        return regex.findAll(source).map { it.groupValues[1] }.take(500).toList()
    }

    private fun attributeOrText(element: org.jsoup.nodes.Element, spec: String): String {
        val lower = spec.lowercase()
        return when (lower) {
            "", "text", "text()" -> element.text()
            "html", "innerhtml" -> element.html()
            "outerhtml" -> element.outerHtml()
            else -> element.attr(spec)
        }
    }

    private fun clean(value: String): String {
        if (value.isBlank()) return ""
        val text = if (value.contains('<') || value.contains('&')) Jsoup.parseBodyFragment(value).text() else value
        return text.replace(Regex("\\s+"), " ").trim()
    }

    private fun absoluteUrl(base: String, value: String): String {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true) || trimmed.startsWith("rtsp://", true)) return trimmed
        if (trimmed.startsWith("//")) return "https:$trimmed"
        if (base.isBlank()) return trimmed
        return absolute(base, trimmed)
    }

    private fun field(row: String, rule: JSONObject, vararg names: String): String {
        for (name in names) {
            val selector = rule.field(name)
            if (selector.isNotEmpty()) {
                val value = extract(row, selector)
                if (value.isNotBlank()) return value
            }
        }
        return ""
    }

    private fun extractRows(source: String, rule: JSONObject, search: Boolean, base: String): List<JSONObject> {
        val arrayRule = if (search) rule.field("搜索数组", "searchArray", "搜索", "数组") else rule.field("数组", "list", "一级")
        if (arrayRule.isBlank()) {
            // drpy style 一级: "selector;title;pic;note;id"
            val first = rule.field("一级")
            if (first.contains(';')) return extractDrpyRows(source, first, rule, base)
            return parseJsonRows(source, rule, search, base)
        }
        if (arrayRule.startsWith("json:") || (source.trimStart().let { it.startsWith("{") || it.startsWith("[") }) &&
            !arrayRule.contains("&&") && !arrayRule.startsWith("css:") && !arrayRule.contains("<") && !arrayRule.contains("=")) {
            return parseJsonRowsArray(source, rule, search, arrayRule, base)
        }
        val rows = extractAll(source, arrayRule, base)
        if (rows.isEmpty()) return parseJsonRows(source, rule, search, base)
        return rows.mapNotNull { row -> buildRow(row, rule, search, base, null) }
    }

    private fun extractDrpyRows(source: String, spec: String, rule: JSONObject, base: String): List<JSONObject> {
        val parts = spec.split(';')
        if (parts.size < 2) return emptyList()
        val selector = parts[0].trim()
        val rows = extractAll(source, selector, base)
        val fields = parts.drop(1)
        return rows.mapNotNull { row ->
            val title = fields.getOrNull(0)?.let { extract(row, it, base) }.orEmpty()
            val pic = fields.getOrNull(1)?.let { extract(row, it, base) }.orEmpty()
            val note = fields.getOrNull(2)?.let { extract(row, it, base) }.orEmpty()
            val idRaw = fields.getOrNull(3)?.let { extract(row, it, base) }.orEmpty()
            val link = absoluteUrl(base, idRaw)
            val id = if (rule.field("detailUrl", "详情url").isNotBlank()) idRaw else link.ifBlank { idRaw }
            if (id.isBlank()) return@mapNotNull null
            JSONObject().put("vod_id", id).put("vod_name", clean(title).ifBlank { id })
                .put("vod_pic", absoluteUrl(base, pic)).put("vod_remarks", clean(note))
        }
    }

    private fun parseJsonRows(source: String, rule: JSONObject, search: Boolean, base: String): List<JSONObject> {
        val arrayRule = if (search) rule.field("搜索数组", "searchArray") else rule.field("数组")
        return parseJsonRowsArray(source, rule, search, arrayRule.ifBlank { "data.list" }, base)
    }

    private fun parseJsonRowsArray(source: String, rule: JSONObject, search: Boolean, arrayPath: String,
                                   base: String): List<JSONObject> {
        val value = jsonPath(source, arrayPath) ?: return emptyList()
        val array = when (value) {
            is JSONArray -> value
            is JSONObject -> {
                val list = value.optJSONArray("list") ?: value.optJSONArray("data") ?: value.optJSONArray("videos")
                list ?: return emptyList()
            }
            else -> return emptyList()
        }
        val out = ArrayList<JSONObject>()
        for (i in 0 until minOf(array.length(), 500)) {
            val row = array.optJSONObject(i) ?: continue
            buildRow(row.toString(), rule, search, base, row)?.let { out += it }
        }
        return out
    }

    private fun buildRow(row: String, rule: JSONObject, search: Boolean, base: String, json: JSONObject?): JSONObject? {
        fun read(vararg names: String): String {
            if (json != null) {
                for (name in names) {
                    val selector = rule.field(name)
                    val key = selector.removePrefix("json:").removePrefix("$.").ifBlank { name }
                    if (rule.hasField(name)) {
                        val direct = jsonPath(row, rule.field(name))
                        if (direct != null && valueString(direct).isNotBlank()) return valueString(direct)
                    }
                    val direct = jsonPath(row, key)
                    if (direct != null && valueString(direct).isNotBlank()) return valueString(direct)
                }
            }
            for (name in names) {
                val selector = rule.field(name)
                if (selector.isNotBlank()) {
                    val value = extract(row, selector)
                    if (value.isNotBlank()) return value
                }
            }
            return ""
        }
        val prefixes = if (search) arrayOf("搜索标题", "搜索图片", "搜索副标题", "搜索链接") else emptyArray()
        val title = read(*(prefixes.getOrNull(0)?.let { arrayOf(it) } ?: emptyArray()), "标题", "title", "名称", "name")
        val pic = read(*(prefixes.getOrNull(1)?.let { arrayOf(it) } ?: emptyArray()), "图片", "pic", "cover", "vod_pic")
        val note = read(*(prefixes.getOrNull(2)?.let { arrayOf(it) } ?: emptyArray()), "副标题", "备注", "note", "remarks")
        val link = read(*(prefixes.getOrNull(3)?.let { arrayOf(it) } ?: emptyArray()), "链接", "link", "url", "href", "id", "vod_id")
        if (link.isBlank()) return null
        val detailTemplate = rule.field("detailUrl", "详情url", "详情链接")
        val id = if (detailTemplate.isNotBlank()) link else absoluteUrl(base, link).ifBlank { link }
        if (id.isBlank() || title.isBlank() && json == null) return null
        return JSONObject().put("vod_id", id).put("vod_name", clean(title).ifBlank { id })
            .put("vod_pic", absoluteUrl(base, pic)).put("vod_remarks", clean(note))
    }

    private fun categories(rule: JSONObject): List<Category> {
        val list = ArrayList<Category>()
        val array = rule.optJSONArray("class") ?: rule.optJSONArray("classes") ?: rule.optJSONArray("分类")
        if (array != null) {
            for (i in 0 until minOf(256, array.length())) {
                val row = array.optJSONObject(i) ?: continue
                val id = row.field("type_id", "id", "type", "value")
                val name = row.field("type_name", "name", "title")
                if (id.isNotBlank() && name.isNotBlank() && list.none { it.id == id }) list += Category(id, clean(name))
            }
        }
        if (list.isEmpty()) {
            val text = rule.field("分类", "classes")
            if (text.isNotBlank()) {
                for (entry in text.split('#')) {
                    val parts = entry.trim().split('$')
                    if (parts.size >= 2) {
                        val name = parts[0].trim()
                        val id = parts[1].trim()
                        if (name.isNotEmpty() && id.isNotEmpty() && list.none { it.id == id }) list += Category(id, name)
                    } else if (parts.size == 1 && parts[0].isNotBlank()) {
                        val value = parts[0].trim()
                        if (list.none { it.id == value }) list += Category(value, value)
                    }
                }
            }
        }
        return list
    }

    private fun parseDetail(rule: JSONObject, html: String, url: String, id: String): Film {
        val title = clean(field(html, rule, "详情标题", "标题", "name", "title")).ifBlank {
            Jsoup.parse(html, url).title().trim().ifBlank { id }
        }
        val pic = absoluteUrl(url, field(html, rule, "详情图片", "图片", "pic"))
        val content = clean(field(html, rule, "简介", "内容", "描述", "description", "content"))
        val lines = ArrayList<Line>()
        val lineBlocks = extractAll(html, rule.field("线路数组", "lineSelector", "线路"), url)
        val playBlocks = extractAll(html, rule.field("播放数组", "playListSelector", "播放容器"), url)
        val lineSpec = rule.field("线路标题", "lineTitle", "线路名称")
        val itemSpec = rule.field("播放列表", "播放项", "episodeSelector")
        val nameSpec = rule.field("播放标题", "播放名称", "episodeTitle")
        val linkSpec = rule.field("播放链接", "播放地址", "episodeUrl", "播放url")
        fun episodeFromBlock(block: String): Episode? {
            val name = clean(extract(block, nameSpec, url)).ifBlank {
                if (block.trimStart().startsWith("<")) Jsoup.parseBodyFragment(block, url).selectFirst("a")?.text()?.trim().orEmpty() else ""
            }
            var link = extract(block, linkSpec, url).trim()
            if (link.isBlank() && block.trimStart().startsWith("<")) {
                val anchor = Jsoup.parseBodyFragment(block, url).selectFirst("a[href]")
                link = anchor?.attr("href").orEmpty()
            }
            if (link.isBlank() || link.startsWith("javascript:", true)) return null
            val resolved = resolveEpisodeLink(rule, url, link, id)
            return Episode(name.ifBlank { "第 ${lines.sumOf { it.episodes.size } + 1} 集" }.take(256), resolved)
        }
        if (lineBlocks.isNotEmpty()) {
            for (i in lineBlocks.indices) {
                val lineName = clean(extract(lineBlocks[i], lineSpec, url)).ifBlank { "线路 ${i + 1}" }.take(256)
                val container = playBlocks.getOrNull(i) ?: lineBlocks[i]
                val blocks = if (itemSpec.isNotBlank()) extractAll(container, itemSpec, url) else emptyList()
                val episodes = if (blocks.isNotEmpty()) blocks.mapNotNull(::episodeFromBlock)
                else Jsoup.parseBodyFragment(container, url).select("a[href]").mapNotNull { anchor ->
                    val link = anchor.attr("href")
                    if (link.isBlank() || link.startsWith("javascript:", true)) null
                    else Episode(anchor.text().trim().ifBlank { "正片" }.take(256),
                        resolveEpisodeLink(rule, url, link, id))
                }
                if (episodes.isNotEmpty()) lines += Line(lineName, episodes.take(5000))
            }
        } else if (playBlocks.isNotEmpty()) {
            for (i in playBlocks.indices) {
                val blocks = if (itemSpec.isNotBlank()) extractAll(playBlocks[i], itemSpec, url) else emptyList()
                val episodes = if (blocks.isNotEmpty()) blocks.mapNotNull(::episodeFromBlock)
                else Jsoup.parseBodyFragment(playBlocks[i], url).select("a[href]").mapNotNull { anchor ->
                    val link = anchor.attr("href")
                    if (link.isBlank() || link.startsWith("javascript:", true)) null
                    else Episode(anchor.text().trim().ifBlank { "正片" }.take(256),
                        resolveEpisodeLink(rule, url, link, id))
                }
                if (episodes.isNotEmpty()) lines += Line("线路 ${i + 1}", episodes.take(5000))
            }
        } else {
            val blocks = if (itemSpec.isNotBlank()) extractAll(html, itemSpec, url) else emptyList()
            val episodes = if (blocks.isNotEmpty()) blocks.mapNotNull(::episodeFromBlock) else {
                Jsoup.parse(html, url).select("a[href]").mapNotNull { anchor ->
                    val href = anchor.attr("href")
                    val text = anchor.text().trim()
                    if (href.isBlank() || href.startsWith("javascript:", true) || href.startsWith("#")) null
                    else if (Regex("""(?i)(播放|第\s*\d+\s*集|正片|HD|BD|TS|TC|更新至)""").containsMatchIn(text) ||
                        text.matches(Regex("""\d+"""))) Episode(text.ifBlank { "正片" }.take(256), resolveEpisodeLink(rule, url, href, id))
                    else null
                }.distinctBy { it.url }.take(5000)
            }
            if (episodes.isNotEmpty()) lines += Line("线路 1", episodes)
        }
        if (lines.isEmpty()) {
            val player = playerUrlFromHtml(html, rule, url)
            if (player.isNotBlank()) lines += Line("线路 1", listOf(Episode("正片", player)))
        }
        if (title.isBlank() && lines.isEmpty() && content.isBlank()) throw UserProblem("站点没有返回可识别内容")
        return Film("", id, title, pic, remark = "", description = content, lines = lines)
    }

    private fun resolveEpisodeLink(rule: JSONObject, pageUrl: String, link: String, filmId: String): String {
        val raw = link.trim()
        val playTemplate = rule.field("playUrl", "播放url", "播放前缀")
        if (playTemplate.isNotBlank() && !raw.startsWith("http://", true) && !raw.startsWith("https://", true)) {
            val encoded = URLEncoder.encode(raw, "UTF-8").replace("+", "%20")
            val value = when {
                playTemplate.contains("{url}") -> playTemplate.replace("{url}", encoded)
                playTemplate.contains("{id}") -> playTemplate.replace("{id}", encoded)
                playTemplate.endsWith("=") || playTemplate.endsWith("/") -> playTemplate + encoded
                else -> playTemplate
            }
            val resolved = absoluteUrl(pageUrl, value)
            if (resolved.web()) return resolved
        }
        return absoluteUrl(pageUrl, raw).ifBlank { raw }
    }

    private fun playerUrlFromHtml(html: String, rule: JSONObject, pageUrl: String): String {
        val spec = rule.field("跳转播放链接", "playerUrl", "player")
        val raw = if (spec.isNotBlank()) extract(html, spec, pageUrl) else ""
        val jsonText = raw.ifBlank {
            Regex("""player_aaaa\s*=\s*(\{[\s\S]*?})\s*(?:;|</script>)""").find(html)?.groupValues?.get(1).orEmpty()
        }
        var url = ""
        var encrypt = 0
        if (jsonText.isNotBlank()) {
            val fixed = jsonText.trim().trimEnd(';')
            runCatching { JSONObject(fixed) }.getOrNull()?.let { obj ->
                url = obj.optString("url").ifBlank { obj.optString("vod_play_url") }
                encrypt = obj.optString("encrypt").toIntOrNull() ?: 0
            }
            if (url.isBlank()) {
                url = Regex("""["']?url["']?\s*:\s*["']([^"']+)["']""").find(fixed)?.groupValues?.get(1).orEmpty()
                encrypt = Regex("""["']?encrypt["']?\s*:\s*["']?(\d+)""").find(fixed)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            }
        }
        if (url.isBlank() && spec.isNotBlank()) url = raw
        if (url.isBlank()) {
            val matches = Regex("""https?://[^\s"'<>\\]+?\.(?:m3u8|mp4|flv|mpd|mkv)(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE)
                .findAll(html).map { it.value.replace("\\/", "/") }.firstOrNull().orEmpty()
            url = matches
        }
        return decodePlayerUrl(url, encrypt, pageUrl)
    }

    private fun decodePlayerUrl(value: String, encrypt: Int, pageUrl: String): String {
        var text = value.trim().replace("\\/", "/")
        if (text.isBlank()) return ""
        if (text.contains("\\u")) {
            text = runCatching {
                Regex("""\\u([0-9a-fA-F]{4})""").replace(text) { match ->
                    match.groupValues[1].toInt(16).toChar().toString()
                }
            }.getOrDefault(text)
        }
        if (text.startsWith("http://", true) || text.startsWith("https://", true) || text.startsWith("rtsp://", true)) return text
        if (encrypt == 1 || encrypt == 2) {
            runCatching {
                val decoded = runCatching { String(Base64.getDecoder().decode(text.replace('-', '+').replace('_', '/').padEnd((text.length + 3) / 4 * 4, '=')), Charsets.UTF_8) }.getOrNull()
                if (decoded != null && (decoded.web() || decoded.startsWith("http"))) text = decoded
                else text = URLDecoder.decode(text, "UTF-8")
            }
        } else if (!text.web() && !text.startsWith("/") && !text.startsWith(".")) {
            runCatching {
                val decoded = String(Base64.getDecoder().decode(text), Charsets.UTF_8)
                if (decoded.web()) text = decoded
            }
        }
        return absoluteUrl(pageUrl, text).ifBlank { text }
    }

    private fun appBase(site: Site, rule: JSONObject): String {
        val direct = rule.field("api", "url", "siteUrl", "site_url", "host", "endpoint", "baseUrl")
        if (direct.web()) return direct
        val raw = site.ext
        if (raw is String && raw.trim().let { it.startsWith("http://", true) || it.startsWith("https://", true) }) return raw.trim()
        return ""
    }

    private fun isRuleRule(rule: JSONObject): Boolean = listOf(
        "数组", "一级", "标题", "分类url", "搜索url", "线路数组", "播放数组", "播放列表", "主页url", "homeUrl"
    ).any { rule.has(it) && rule.opt(it) != JSONObject.NULL && rule.text(it).isNotBlank() }

    private suspend fun appQuery(site: Site, rule: JSONObject, request: CatalogRequest): CatalogPage? {
        val base = appBase(site, rule)
        if (base.isBlank()) return null
        val charset = charsetOf(rule)
        val endpoint = { key: String -> rule.field(key).let { raw ->
            when {
                raw.isBlank() -> base
                raw.startsWith("http://", true) || raw.startsWith("https://", true) -> raw
                else -> absoluteUrl(base, raw)
            }
        } }
        suspend fun read(url: String): CatalogPage {
            val response = Net.exchange(url, "GET", site.headers, null, 4 * 1024 * 1024,
                publicOnly = site.publicOnly, timeoutSeconds = site.timeout.takeIf { it > 0 }?.toLong() ?: 12,
                allowAnyPort = true)
            if (response.code !in 200..399) throw UserProblem("站点返回 HTTP ${response.code}")
            val text = decode(response.bytes, response.headers["Content-Type"].orEmpty(), rule)
            return CatalogCodec.parse(text, site.hash, request.page, response.url,
                fallbackId = if (request.op == "detail") request.value else "")
        }
        fun attach(url: String, params: Map<String, String>): String {
            val separator = if (url.contains('?')) '&' else '?'
            return url + separator + params.entries.joinToString("&") {
                encodeParam(it.key, charset) + "=" + encodeParam(it.value, charset)
            }
        }
        return when (request.op) {
            "home" -> runCatching { read(endpoint("homeUrl").let { if (it == base) attach(base, mapOf("ac" to "class")) else it }) }
                .recoverCatching { read(base) }.getOrNull()
            "category" -> runCatching {
                val target = rule.field("categoryUrl", "cateUrl", "分类url")
                if (target.isNotBlank()) read(substitute(absoluteUrl(base, target), "", request.page, request.value, request.filters, charset))
                else read(attach(base, mapOf("ac" to "videolist", "t" to request.value, "pg" to request.page.toString())))
            }.getOrNull()
            "search" -> runCatching {
                val target = rule.field("searchUrl", "搜索url")
                if (target.isNotBlank()) read(substitute(absoluteUrl(base, target), request.value, request.page, "", request.filters, charset))
                else read(attach(base, mapOf("ac" to "videolist", "wd" to request.value, "pg" to request.page.toString())))
            }.getOrNull()
            "detail" -> runCatching {
                val target = rule.field("detailUrl", "详情url")
                if (target.isNotBlank()) read(substitute(absoluteUrl(base, target), "", 1, request.value, request.filters, charset))
                else read(attach(base, mapOf("ac" to "detail", "ids" to request.value)))
            }.getOrNull()
            else -> null
        }
    }

    private fun detailUrl(rule: JSONObject, filmId: String, page: Int, filters: Map<String, String>): String {
        val template = rule.field("detailUrl", "详情url", "详情链接")
        if (template.isNotBlank()) {
            val value = substitute(template, "", page, filmId, filters, charsetOf(rule))
            return absoluteUrl(rule.field("homeUrl", "主页url", "host").ifBlank { rule.field("url") }, value)
        }
        return filmId
    }

    private fun categoryUrl(rule: JSONObject, category: String, page: Int, filters: Map<String, String>): String {
        val template = rule.field("分类url", "cateUrl", "categoryUrl", "url", "类别url")
        if (template.isBlank()) return ""
        val value = substitute(template, "", page, category, filters, charsetOf(rule))
        return absoluteUrl(rule.field("homeUrl", "主页url", "host"), value)
    }

    private fun searchUrl(rule: JSONObject, key: String, page: Int, filters: Map<String, String>): String {
        val template = rule.field("搜索url", "searchUrl", "搜索地址")
        if (template.isBlank()) return ""
        val value = substitute(template, key, page, "", filters, charsetOf(rule))
        return absoluteUrl(rule.field("homeUrl", "主页url", "host"), value)
    }

    suspend fun query(site: Site, request: CatalogRequest, reload: Boolean = false): CatalogPage {
        val rule = loadRule(site, reload)
        if (rule != null && !isRuleRule(rule) || rule == null && (site.api.equals("csp_AppYsV2", true) || site.api.equals("csp_AppV2", true) || site.api.equals("csp_AppYs", true))) {
            val fallback = rule?.let { appQuery(site, it, request) } ?: run {
                val empty = JSONObject().put("url", site.ext?.toString().orEmpty())
                appQuery(site, empty, request)
            }
            if (fallback != null) {
                return if (request.op == "detail") fallback.copy(films = fallback.films.map { film ->
                    film.copy(site = site.hash, lines = film.lines)
                }) else fallback.copy(films = fallback.films.map { it.copy(site = site.hash) })
            }
        }
        if (rule == null) throw UserProblem("站点规则未读取到，请检查规则地址")
        val timeout = site.timeout.takeIf { it > 0 }?.toLong() ?: 12L
        return when (request.op) {
            "home" -> {
                val classes = categories(rule)
                val homeUrl = rule.field("homeUrl", "主页url", "主页", "url")
                var films: List<Film> = emptyList()
                if (homeUrl.isNotBlank() && (rule.hasField("推荐") || rule.hasField("数组") || rule.hasField("一级"))) {
                    val page = runCatching {
                        val target = absoluteUrl(rule.field("homeUrl", "主页url", "host"), substitute(homeUrl, "", 1, "", request.filters))
                        val fetched = fetch(site, rule, target, page = 1, timeout = timeout)
                        rowsToFilms(extractRows(fetched.text, rule, false, fetched.url), site, rule, fetched.url, fetched.text)
                    }.getOrDefault(emptyList())
                    films = page
                }
                if (classes.isEmpty() && films.isEmpty()) throw UserProblem("站点没有返回分类或列表")
                CatalogPage(categories = classes, films = films)
            }
            "category" -> {
                val url = categoryUrl(rule, request.value, request.page, request.filters)
                if (url.isBlank()) throw UserProblem("此站点没有分类地址")
                val fetched = fetch(site, rule, url, page = request.page, id = request.value, filters = request.filters, timeout = timeout)
                val films = rowsToFilms(extractRows(fetched.text, rule, false, fetched.url), site, rule, fetched.url, fetched.text)
                CatalogPage(films = films, page = request.page,
                    pages = if (films.size >= 20) request.page + 1 else request.page)
            }
            "search" -> {
                val url = searchUrl(rule, request.value, request.page, request.filters)
                if (url.isBlank()) throw UserProblem("此站点没有搜索接口")
                val fetched = fetch(site, rule, url, key = request.value, page = request.page, filters = request.filters, timeout = timeout)
                val films = rowsToFilms(extractRows(fetched.text, rule, true, fetched.url), site, rule, fetched.url, fetched.text)
                CatalogPage(films = films, page = request.page,
                    pages = if (films.size >= 20) request.page + 1 else request.page)
            }
            "detail" -> {
                val url = detailUrl(rule, request.value, 1, request.filters)
                if (!url.web()) throw UserProblem("作品地址无效")
                val fetched = fetch(site, rule, url, id = request.value, filters = request.filters, timeout = timeout)
                if (fetched.text.trimStart().let { it.startsWith("{") || it.startsWith("[") } && rule.hasField("二级").not()) {
                    val parsed = CatalogCodec.parse(fetched.text, site.hash, 1, fetched.url)
                    if (parsed.films.isNotEmpty()) return CatalogPage(films = parsed.films.map { it.copy(site = site.hash) })
                }
                val film = parseDetail(rule, fetched.text, fetched.url, request.value)
                CatalogPage(films = listOf(film.copy(site = site.hash)))
            }
            else -> throw UserProblem("不支持的目录操作")
        }
    }

    private fun rowsToFilms(rows: List<JSONObject>, site: Site, rule: JSONObject, base: String, source: String): List<Film> {
        val mapped = rows.mapNotNull { row ->
            val id = row.optString("vod_id")
            val name = row.optString("vod_name")
            if (id.isBlank() || name.isBlank()) null else Film(site.hash, id, name, row.optString("vod_pic"),
                remark = row.optString("vod_remarks"))
        }.distinctBy { it.id }
        if (mapped.isNotEmpty() || !source.trimStart().let { it.startsWith("{") || it.startsWith("[") }) return mapped
        val parsed = runCatching { CatalogCodec.parse(source, site.hash, 1, base) }.getOrNull()
        return parsed?.films.orEmpty()
    }

    suspend fun playerContent(site: Site, flag: String, id: String): String {
        val rule = loadRule(site, false) ?: JSONObject()
        val headers = fragmentPolicy(rule, site).first
        fun result(parse: Int, url: String, header: Map<String, String> = headers): String =
            JSONObject().put("parse", parse).put("url", url).put("header", JSONObject(header)).put("from", flag).toString()
        val direct = id.trim()
        if (Regex("""(?i)\.(m3u8|mp4|flv|mpd|mkv|mov|webm)(?:[?#]|$)""").containsMatchIn(direct) && direct.web())
            return result(0, direct)
        if (direct.startsWith("proxy://")) return result(0, direct)
        if (!direct.web()) {
            val template = rule.field("playUrl", "播放url", "播放前缀")
            val built = resolveEpisodeLink(rule, rule.field("homeUrl", "主页url", "host"), direct, id)
            if (built.web()) return playerContent(site, flag, built)
            if (template.isBlank()) return result(1, direct)
        }
        val timeout = site.timeout.takeIf { it > 0 }?.toLong() ?: 12L
        val fetched = fetch(site, rule, direct, timeout = timeout)
        val found = playerUrlFromHtml(fetched.text, rule, fetched.url)
        if (found.isNotBlank() && found != fetched.url) {
            val isMedia = Regex("""(?i)\.(m3u8|mp4|flv|mpd|mkv|mov|webm)(?:[?#]|$)""").containsMatchIn(found) ||
                found.contains("m3u8") || found.contains(".mp4")
            return result(if (isMedia) 0 else 1, found)
        }
        val noSniff = rule.field("免嗅", "免嗅探").let { it == "1" || it.equals("true", true) }
        if (noSniff && direct.web()) return result(0, direct)
        return result(1, fetched.url.ifBlank { direct })
    }

    suspend fun liveContent(site: Site, url: String): String {
        val rule = loadRule(site, false)
        val timeout = site.timeout.takeIf { it > 0 }?.toLong() ?: 12L
        val response = Net.exchange(url, "GET", site.headers, null, 4 * 1024 * 1024,
            publicOnly = site.publicOnly, timeoutSeconds = timeout, allowAnyPort = true)
        if (response.code !in 200..399) throw UserProblem("直播源返回 HTTP ${response.code}")
        return decode(response.bytes, response.headers["Content-Type"].orEmpty(), rule ?: JSONObject())
    }
}
