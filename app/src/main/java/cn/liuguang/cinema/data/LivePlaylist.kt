package cn.liuguang.cinema.data

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.Base64

/** The same parser validates a local file, a repository entry and a downloaded list.
 * Parsing never opens a nested address, even when it looks like a proxy command. */
internal class LivePlaylist(private val origin: String) {
    private val rows = linkedMapOf<Pair<String,String>,Channel>()
    private var guide = ""
    private var hasSubscriptions = false
    private var defaults = emptyMap<String,String>()
    private var count = 0

    fun parse(raw: String): LiveCodec.Listing {
        val text = raw.trimStart('\uFEFF',' ','\r','\n','\t')
        when {
            text.startsWith("{") -> json(JSONObject(RepositoryInput.normalizeJson(text,true)),DEFAULT_GROUP,0)
            text.startsWith("[") && !text.lineSequence().first().trim().matches(section) ->
                json(JSONArray(RepositoryInput.normalizeJson(text,true)),DEFAULT_GROUP,0)
            else -> lines(text)
        }
        if (rows.isEmpty() && hasSubscriptions) throw UserProblem("这是直播源合集，请到片源管理导入仓库后选择列表")
        if (rows.isEmpty()) throw UserProblem("没有读到可播放频道，请核对 M3U、TXT 或 JSON 列表")
        return LiveCodec.Listing(rows.values.toList(),guide)
    }

    private fun resolve(value: String): String {
        if (value.isBlank() || value.length > 8192 || value.hasSiteMarker() || value.any { it.isISOControl() || it == '\\' }) return ""
        return absolute(origin,value.trim().replace(" ","%20"))
    }
    private fun web(value: String) = resolve(value).takeIf(String::web).orEmpty()

    private fun record(title: String, group: String, value: String, info: Map<String,String>, label: String = "") {
        val name = title.trim().take(160)
        if (name.isEmpty()) return
        val category = group.trim().take(100).ifEmpty { DEFAULT_GROUP }
        val key = category to name
        for (piece in separator.splitToSequence(value)) {
            if (++count > 80000) throw UserProblem("直播线路过多，请分批导入")
            val address = piece.trim()
            if (address.isEmpty() || address.length > 8192) continue
            val suffix = address.substringAfterLast('$',"").trim()
                .takeIf { it.matches(lineName) && '?' !in address && '#' !in address }.orEmpty()
            val path = if (suffix.isEmpty()) address else address.substringBeforeLast('$').trim()
            val link = resolve(path)
            if (!link.web() && !nativeStream(link)) continue
            val previous = rows[key]
            if (previous == null && rows.size >= 20000) throw UserProblem("直播频道过多，请分批导入")
            if (previous != null && (previous.urls.size >= 32 || link in previous.urls)) continue
            val names = previous?.lineNames.orEmpty()
            val display = label.trim().takeIf { it.length in 1..48 && it.none(Char::isISOControl) } ?: suffix
            val labels = if (display.isEmpty()) names else names + (link to display)
            val ua = info["http-user-agent"].orEmpty()
            rows[key] = previous?.copy(urls = previous.urls + link,lineNames = labels,
                userAgent = previous.userAgent.ifBlank { ua }) ?:
                Channel(category,name,listOf(link),web(info["tvg-logo"].orEmpty()),
                    info["tvg-id"].orEmpty().ifBlank { info["tvg-name"].orEmpty() }.take(256),
                    (info["catchup-source"] ?: defaults["catchup-source"]).orEmpty().take(4096),
                    lineNames = labels, userAgent = ua)
        }
    }

    private fun lines(text: String) {
        var group = DEFAULT_GROUP
        var scope = ""
        var info = emptyMap<String,String>()
        var pending: String? = null
        var pendingUa = ""
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (line.length > 65536) throw UserProblem("直播列表中有过长的行，请核对文件格式")
            when {
                line.startsWith("#EXT-X-TARGETDURATION:",true) || line.startsWith("#EXT-X-STREAM-INF:",true) ||
                    line.startsWith("#EXT-X-MEDIA-SEQUENCE:",true) ||
                    line.equals("#EXT-X-ENDLIST",true) && rows.isEmpty() ->
                    throw UserProblem("这是 HLS 视频流，请使用网络播放，或导入包含频道名与地址的列表")
                line.startsWith("#EXTM3U",true) -> {
                    defaults = attributes(line)
                    guide = (defaults["x-tvg-url"] ?: defaults["url-tvg"]).orEmpty().splitToSequence(',')
                        .map(::web).firstOrNull(String::isNotBlank).orEmpty()
                }
                line.startsWith("#EXTINF:",true) -> {
                    val comma = titleSeparator(line)
                    info = attributes(if (comma < 0) line else line.take(comma))
                    pending = (if (comma < 0) "" else line.substring(comma+1)).trim().ifEmpty { info["tvg-name"].orEmpty() }
                    pendingUa = ""
                }
                line.startsWith("#EXTVLCOPT:http-user-agent=",true) -> {
                    val ua = line.substringAfter('=').trim()
                    if (ua.length in 1..512 && ua.all { it.code in 32..126 } && !ua.hasSiteMarker()) pendingUa = ua
                }
                line.startsWith("#EXTGRP:",true) -> scope = line.substringAfter(':').trim()
                line.equals("#genre#",true) -> group = DEFAULT_GROUP
                line.startsWith('#') -> Unit
                pending != null -> {
                    val category = info["group-title"].orEmpty().ifBlank { scope.ifBlank { group } }
                    val merged = if (pendingUa.isNotBlank()) info + ("http-user-agent" to pendingUa) else info
                    record(pending,category,line,merged)
                    pending = null
                    pendingUa = ""
                    scope = ""
                    info = emptyMap()
                }
                else -> {
                    val sep = line.indexOfAny(charArrayOf(',','，','\t'))
                    if (sep <= 0) {
                        if (line.matches(section)) group = line.drop(1).dropLast(1).trim()
                        else if (line.length <= 100 && "://" !in line) group = line.trimEnd('#')
                        continue
                    }
                    val title = line.take(sep).trim()
                    val value = line.substring(sep+1).trim()
                    if (value.startsWith("#genre#",true)) group = title
                    else if (value.matches(txtAddress)) record(title,group,value,emptyMap())
                }
            }
        }
    }

    private fun json(node: Any?, group: String, depth: Int, subscription: Boolean = false) {
        if (depth > 10) throw UserProblem("直播清单嵌套过深")
        if (node is JSONArray) {
            for (i in 0 until node.length()) json(node.opt(i),group,depth+1,subscription)
            return
        }
        if (subscription && (node is String || node is JSONObject && !node.has("channels") &&
            !node.has("groups") && !node.has("list") && !node.has("urls") && node.has("url"))) {
            hasSubscriptions = true
            return
        }
        if (node !is JSONObject) return
        val name = node.field("name","title","channel")
        val category = node.field("group","group-title","category","group_name")
        if (guide.isEmpty()) guide = web(node.field("epg","x-tvg-url","url-tvg"))
        val containers = listOf("channels","groups","list","data","children","lives")
            .filter { key -> node.opt(key).let { it is JSONArray || it is JSONObject || key == "lives" && it is String } }
        if (containers.isNotEmpty()) {
            for (key in containers) json(node.opt(key),category.ifEmpty { name.ifEmpty { group } },depth+1,key == "lives")
            return
        }
        if (name.isEmpty()) return
        val info = mapOf("tvg-id" to node.field("tvg-id","epg_id","tvgId"),
            "tvg-name" to node.field("tvg-name","epg_name","tvgName"),
            "tvg-logo" to node.field("tvg-logo","logo","icon"),
            "catchup-source" to node.field("catchup-source","catchupSource"))
        fun route(value: Any?, label: String = "") {
            if (value is String && value.isNotBlank()) record(name,category.ifEmpty { group },value,info,label)
        }
        val links = node.opt("urls") ?: node.opt("url") ?: node.opt("playurl") ?: node.opt("play_url")
        when (links) {
            is JSONArray -> for (i in 0 until links.length()) {
                val line = links.opt(i)
                if (line is JSONObject) route(line.field("url","playurl","play_url"),line.field("name","title","label"))
                else route(line)
            }
            is JSONObject -> for (key in links.keys()) route(links.opt(key),key)
            else -> route(links)
        }
    }

    companion object {
        private const val DEFAULT_GROUP = "全部频道"
        private val section = Regex("""\[[^"\[\]{}]{1,100}]""")
        private const val ADDRESS = """(?:https?|rtsp|rtmps?)://|/|\.\.?/|[^\s:#?,]+\.(?:m3u8?|flv|ts|mpd|mp4|aac)(?:[?#$]|$)"""
        private val txtAddress = Regex("""(?i)^(?:$ADDRESS).*""")
        private val separator = Regex("""(?i)#\s*(?=$ADDRESS)""")
        private val lineName = Regex("""[\p{L}\p{N} _+·().（）-]{1,48}""")
        private val pair = Regex("""(?<!\S)([\w-]+)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"']+))""")
        private fun attributes(line: String) = pair.findAll(line).associate { match ->
            match.groupValues[1].lowercase() to (match.groups[2] ?: match.groups[3] ?: match.groups[4])!!.value
        }
        private fun titleSeparator(line: String): Int {
            var quote = '\u0000'
            for ((i,c) in line.withIndex()) when {
                quote != '\u0000' -> if (c == quote) quote = '\u0000'
                c == '"' || c == '\'' -> quote = c
                c == ',' -> return i
            }
            return -1
        }
        private fun nativeStream(value: String) = runCatching {
            val uri = URI(value)
            uri.scheme?.lowercase() in setOf("rtsp","rtmp","rtmps") &&
                uri.userInfo == null && uri.host != null && uri.port <= 65535
        }.getOrDefault(false)
        private fun JSONObject.field(vararg keys: String) =
            keys.firstNotNullOfOrNull { (opt(it) as? String)?.trim()?.takeIf(String::isNotEmpty) }.orEmpty()

        fun legacyAddress(address: String): String {
            val prefix = "proxy://do=live&"
            if (address.length > 16384 || !address.startsWith(prefix,true)) return ""
            val parts = address.drop(prefix.length).split('&')
            val index = parts.indices.singleOrNull { parts[it].startsWith("ext=",true) } ?: return ""
            val raw = parts[index].drop(4)
            val value = when {
                raw.web() && '?' in raw -> parts.drop(index).joinToString("&").drop(4)
                raw.web() -> raw
                else -> runCatching {
                    val decoded = java.net.URLDecoder.decode(raw.replace("+","%2B"),"UTF-8")
                    if (decoded.web()) decoded else {
                        val data = decoded.replace('-','+').replace('_','/')
                        String(Base64.getDecoder().decode(data.padEnd((data.length+3)/4*4,'=')),Charsets.UTF_8)
                    }
                }.getOrDefault("")
            }
            return value.takeIf { it.web() && !it.hasSiteMarker() && Net.isPublicWeb(it) }.orEmpty()
        }

        // Preserve the old identity for simple inline TXT-compatible rows. Never flatten
        // metadata, nested branches, punctuation in titles or arrays of alternatives.
        fun inline(channels: JSONArray): String {
            val text = StringBuilder()
            for (index in 0 until channels.length()) {
                val row = channels.optJSONObject(index) ?: return channels.toString()
                val name = row.field("name")
                val address = row.field("url")
                if (row.length() != 2 || name.isEmpty() || name.startsWith('#') ||
                    name.any { it.isISOControl() || it == ',' || it == '，' } || !address.web()) return channels.toString()
                if (index > 0) text.append('\n')
                text.append(name).append(',').append(address)
            }
            return text.toString()
        }

        fun isText(value: String): Boolean {
            // A commented JSON document can contain an API query such as "x=,//".
            // Leave JSON / JSONC to the structural parser even when it contains a URL.
            if (value.startsWith('{') || value.startsWith('<') || value.startsWith("//") || value.startsWith("/*") ||
                value.startsWith('[') && !value.lineSequence().first().trim().matches(section)) return false
            return value.lineSequence().take(96).any { input ->
                val line = input.trim()
                if (line.startsWith("#EXTM3U",true) || line.startsWith("#EXTINF:",true)) return@any true
                val comma = line.indexOfAny(charArrayOf(',','，','\t'))
                comma in 1..160 && !line.startsWith('#') && line.take(comma).let {
                    !it.contains("://") && it.none { c -> c == '{' || c == '}' || c == '"' }
                } && line.substring(comma+1).trim().let {
                    it.startsWith("#genre#",true) || it.length <= 65536 && it.matches(txtAddress)
                }
            }
        }

        /** A plain array of {name,url} can also be a repository subscription. Only
         * claim it when its shape or the referenced media identifies channels. */
        fun isChannels(rows: JSONArray): Boolean {
            var matched = false
            for (i in 0 until rows.length()) {
                val item = rows.optJSONObject(i) ?: return false
                if (item.has("api") || item.has("sites") || item.has("sourceUrl")) return false
                if (item.has("channels") || item.has("playurl") || item.has("play_url") ||
                    item.has("tvg-id") || item.has("group-title") ||
                    item.has("urls") && item.has("name") ||
                    item.field("url").substringBefore('?').substringBefore('#').let { media.matches(it) || nativeStream(it) }) matched = true
            }
            return matched
        }
        private val media = Regex("""(?i).+\.(?:m3u8|flv|ts|mpd|mp4|aac)""")
    }
}
