package cn.liuguang.cinema.data

import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CharacterCodingException
import java.util.Base64
import java.util.zip.GZIPInputStream

/** Text and data envelopes only. No expression evaluation, class loading or executable URL schemes. */
internal object RepositoryInput {
    const val LIMIT = 16 * 1024 * 1024
    const val ADDRESS_LIMIT = 50

    /** Recognize only whole lines, never scrape links from comments, JSON or a playlist.
     * Return one over the limit so the UI can reject rather than silently truncate. */
    fun addresses(input: String): List<String> {
        if (input.length > 262144) return emptyList()
        val urls = linkedSetOf<String>()
        for (line in input.lineSequence()) {
            val candidate = line.trim().trim('\uFEFF','\u200B').trim()
            if (candidate.isEmpty()) continue
            if (candidate.length > 4096 || !candidate.web()) return emptyList()
            urls.add(candidate)
            if (urls.size > ADDRESS_LIMIT) break
        }
        return urls.toList()
    }

    fun text(input: ByteArray, hint: String = "", limit: Int = LIMIT): String {
        if (input.size > limit) throw UserProblem("文件超过容量限制")
        val data = if (input.size > 2 && input[0] == 31.toByte() && input[1] == 139.toByte())
            GZIPInputStream(input.inputStream()).use { it.bounded(limit) } else input
        val mark = if (data.size > 1) ((data[0].toInt() and 255) shl 8) or (data[1].toInt() and 255) else 0
        val explicit = Regex("""(?i)charset\s*=\s*["']?([a-z0-9_-]+)""").find(hint)?.groupValues?.get(1)?.lowercase()
        val chars = when {
            mark == 0xfffe -> Charsets.UTF_16LE
            mark == 0xfeff -> Charsets.UTF_16BE
            data.size >= 3 && mark == 0xefbb && data[2] == 0xbf.toByte() -> Charsets.UTF_8
            explicit in setOf("gb2312","gbk","gb18030","cp936") -> Charset.forName("GB18030")
            explicit == "big5" && Charset.isSupported("Big5") -> Charset.forName("Big5")
            else -> Charsets.UTF_8
        }
        return try {
            chars.newDecoder().decode(ByteBuffer.wrap(data)).toString()
        } catch (_: CharacterCodingException) {
            if (chars == Charsets.UTF_8) String(data, Charset.forName("GB18030")) else String(data, Charsets.UTF_8)
        }.trimStart('\uFEFF')
    }

    private fun unwrap(value: String): String {
        val raw = SubscriptionManifest.payload(value.trim().trimStart('\uFEFF').trimStart())
        if (raw.startsWith("{") || raw.startsWith("[") || raw.startsWith("//") || raw.startsWith("/*")) return raw
        val payload = raw.substringAfterLast("**").substringAfter("base64,").removePrefix("base64://").filterNot(Char::isWhitespace)
        if (payload.length <= LIMIT * 4 / 3 + 4) {
            val decoded = runCatching {
                val decoder = if ('-' in payload || '_' in payload) Base64.getUrlDecoder() else Base64.getDecoder()
                text(decoder.decode(payload)).trimStart()
            }.getOrNull()
            if (decoded != null && (decoded.startsWith("{") || decoded.startsWith("[") ||
                    decoded.startsWith("/*") || decoded.startsWith("//"))) return decoded
        }
        throw UserProblem("没有识别出仓库内容，请检查地址或授权")
    }

    fun clean(value: String): String = normalizeJson(unwrap(value), multiline = true)

    // Remove comments and trailing commas only outside quoted strings. Bound depth before JSONObject recurses.
    fun normalizeJson(source: String, multiline: Boolean = false): String {
        val out = StringBuilder(source.length)
        var cursor = 0
        var quote = '\u0000'
        var escaped = false
        var depth = 0
        var last = -1
        while (cursor < source.length) {
            val c = source[cursor++]
            if (quote != '\u0000') {
                if (multiline && !escaped) when (c) {
                    '\n' -> out.append("\\n")
                    '\r' -> out.append("\\r")
                    '\t' -> out.append("\\t")
                    else -> out.append(c)
                } else out.append(c)
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == quote) { quote = '\u0000'; last = out.lastIndex }
                continue
            }
            when {
                c == '"' || c == '\'' -> quote = c
                c == '/' && source.getOrNull(cursor) == '/' -> {
                    while (cursor < source.length && source[cursor] !in "\n\r") cursor++
                    continue
                }
                c == '/' && source.getOrNull(cursor) == '*' -> {
                    val end = source.indexOf("*/",cursor + 1)
                    if (end < 0) throw UserProblem("配置注释未结束")
                    cursor = end + 2
                    out.append(' ')
                    continue
                }
                c == '{' || c == '[' -> if (++depth > 56) throw UserProblem("仓库嵌套过深")
                c == '}' || c == ']' -> {
                    if (--depth < 0) throw UserProblem("配置括号不匹配")
                    if (last >= 0 && out[last] == ',') out[last] = ' '
                }
            }
            out.append(c)
            if (!c.isWhitespace()) last = out.lastIndex
        }
        if (quote != '\u0000' || depth != 0) throw UserProblem("仓库内容不完整")
        return out.toString()
    }

    internal val collectionKeys = listOf("urls", "storeHouse", "storehouse", "warehouses", "仓库", "sources")

    fun document(value: String, origin: String): JSONObject {
        val raw = value.trimStart('\uFEFF',' ','\n','\r','\t')
        fun liveList(text: String): JSONObject {
            LiveCodec.parse(text,origin)
            return JSONObject().put("lives",JSONArray().put(JSONObject().put("name",origin.label())
                .put("url",origin.takeIf(String::web).orEmpty()).put("inline",text)))
        }
        if (LivePlaylist.isText(raw)) return liveList(raw)
        val content = clean(RepositoryTransport.unpack(raw.trimEnd()) ?: raw)
        if (content.trimStart().startsWith("[")) {
            val rows = JSONArray(content)
            return if (LivePlaylist.isChannels(rows)) liveList(content) else SubscriptionManifest.array(rows,origin)
        }
        val doc = JSONObject(content)
        val nested = doc.optJSONObject("data")
        val source = if (nested != null && !doc.has("sites") && !doc.has("lives") && collectionKeys.none(doc::has)
            && doc.text("msg").isBlank() && doc.optInt("code",1) >= 0) nested else doc
        if (!source.has("sites") && !source.has("lives") && !source.has("api") && collectionKeys.none(source::has)
            && source.text("msg").isBlank() && source.optInt("code",1) >= 0 &&
            (source.has("channels") || source.has("groups") ||
                listOf("data","list").any { key -> source.optJSONArray(key)?.let { LivePlaylist.isChannels(it) } == true }))
            return liveList(source.toString())
        return SubscriptionManifest.normalize(source,origin,if (source !== doc) UzVideoSource.restriction(doc) else null)
    }

    fun children(origin: String, doc: JSONObject): List<Pair<String,String>> {
        val found = linkedMapOf<String,String>()
        val localOrigin = LocalRepositoryStorage.isManagedFile(origin)
        for (field in collectionKeys) {
            if (found.size >= 120) break
            val list = doc.optJSONArray(field) ?: continue
            for (i in 0 until minOf(120,list.length())) {
                if (found.size >= 120) break
                val row = list.optJSONObject(i)
                val url = when {
                    row != null -> row.text("url").ifBlank { row.text("sourceUrl") }.ifBlank { row.text("地址") }
                    list.opt(i) is String -> list.getString(i)
                    else -> ""
                }
                val address = if (localOrigin) LocalRepositoryStorage.resolveRelative(origin, url) else absolute(origin, url)
                if (!address.web() && !(localOrigin && LocalRepositoryStorage.samePackage(origin, address))) continue
                found.putIfAbsent(address,row?.run { text("name").ifBlank { text("sourceName") }.ifBlank { text("名称") } }.orEmpty())
            }
        }
        return found.toList()
    }
}
