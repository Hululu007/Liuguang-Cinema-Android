package cn.liuguang.cinema.data

import org.json.JSONArray
import org.json.JSONObject

/** A subscription describes data and UZ-hosted modules. Never interpret an extension URL
 * as a CMS, live playlist, TVBox component or a declaration of trust. */
internal object SubscriptionManifest {
    private val kinds = setOf(10, 100, 101, 200, 300, 400)
    private val categories = mapOf(100 to "视频", 101 to "视频", 200 to "推荐", 300 to "网盘", 400 to "弹幕")
    private val mirrors = Regex("备用|备份|镜像|後備|備用|\\b(?:backup|mirror)\\b", RegexOption.IGNORE_CASE)
    fun isMirror(name: String) = mirrors.containsMatchIn(name.take(128))

    // Some HTTP gateways prepend one or more PHP diagnostics even to valid JSON.
    // Accept only a small sequence of diagnostic lines. Never scrape a web page.
    fun payload(value: String): String {
        if (!value.startsWith("<br", true) && !value.startsWith("<b>", true)) return value
        val prefix = value.take(8192)
        var offset = 0
        var hasWarning = false
        for (line in prefix.lineSequence().take(40)) {
            val part = line.trim()
            when {
                part.startsWith("{") || part.startsWith("[") -> {
                    if (!hasWarning) return value
                    val body = value.substring(offset).trim()
                    return if (body.endsWith("}") || body.endsWith("]")) body else value
                }
                part.isBlank() || part.equals("<br />",true) || part.equals("<br>",true) -> Unit
                listOf("<b>Warning</b>:", "<b>Notice</b>:", "<b>Deprecated</b>:").any { part.startsWith(it, true) } -> hasWarning = true
                else -> return value
            }
            offset = prefix.indexOf('\n',offset).let { if (it == -1) prefix.length else it + 1 }
        }
        return value
    }

    fun array(rows: JSONArray, base: String, wrapper: JSONObject = JSONObject()): JSONObject {
        if (rows.length() > 4096) throw UserProblem("订阅条目过多，请分批导入")
        val uz = rows.objects().any {
            it.has("api") && !it.has("key") && (it.optInt("type",-1) in kinds || it.has("codeID"))
        }
        val sites = JSONArray()
        val urls = wrapper.optJSONArray("urls") ?: JSONArray()
        val lives = wrapper.optJSONArray("lives") ?: JSONArray()
        val modules = JSONArray()
        val seen = hashSetOf<String>()
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i)
            if (row == null || !row.has("api")) {
                if (row != null || rows.opt(i) is String) urls.put(rows.get(i))
                continue
            }
            val type = row.optInt("type",-1)
            if (!uz || row.has("key") || type in 1..4) {
                sites.put(row)
                continue
            }
            if (type != 0 && type !in kinds || row.optInt("deprecated",0) == 1) continue
            val raw = (row.opt("api") as? String)?.trim().orEmpty()
            if (raw.isEmpty() || raw.length > 4096) continue
            val address = absolute(base, raw)
            if (!address.web() || !seen.add("$type\n$address")) continue
            val name = row.text("name").take(160).ifBlank { address.label() }
            val item = JSONObject().put("name",name)
            when (type) {
                0 -> {
                    val xml = address.substringBefore('?').endsWith(".xml",true) || address.contains("at=xml",true)
                    sites.put(item.put("type",if (xml) 0 else 1).put("api",address))
                }
                10 -> lives.put(item.put("url",address))
                else -> modules.put(item.put("api",address).put("type",type).put("version",row.text("version").take(48)))
            }
        }
        if (modules.length() > 0) wrapper.put("uzExtensions",modules)
        if (lives.length() > 0) wrapper.put("lives",lives)
        if (urls.length() > 0) wrapper.put("urls",urls)
        return wrapper.put("sites",sites)
    }

    fun normalize(doc: JSONObject, base: String): JSONObject {
        if (doc.has("msg") && doc.text("msg").isNotBlank() && !doc.has("sites") && !doc.has("lives")) return doc
        val sites = doc.optJSONArray("sites")
        if (sites != null) {
            if (sites.objects().any { !it.has("key") && it.has("api") && it.optInt("type",-1) in kinds })
                return array(sites,base,doc)
            return doc
        }
        if (doc.has("lives") || RepositoryInput.collectionKeys.any(doc::has)) return doc
        val entries = doc.optJSONArray("data") ?: doc.optJSONArray("list")
        if (entries != null && entries.objects().any { it.has("api") || it.has("sourceUrl") || it.has("url") })
            return array(entries,base)
        if (doc.has("api") && doc.has("type") && !doc.has("msg")) return array(JSONArray().put(doc),base)
        return doc
    }

    fun moduleNames(doc: JSONObject) = doc.objects("uzExtensions").take(4096).mapNotNull { module ->
        val kind = categories[module.optInt("type",-1)] ?: return@mapNotNull null
        val name = module.text("name").take(160)
        if (name.isEmpty() || !module.text("api").web()) null else "$kind · $name"
    }
}
