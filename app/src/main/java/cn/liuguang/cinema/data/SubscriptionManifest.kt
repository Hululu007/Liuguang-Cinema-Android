package cn.liuguang.cinema.data

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

/** Separate data, script candidates and UZ-only roles. No extension is
 * trusted, downloaded or evaluated while reading a subscription. */
internal object SubscriptionManifest {
    private val kinds = setOf(10, 100, 101, 200, 300, 400)
    private val categories = mapOf(100 to "视频", 101 to "视频", 200 to "推荐", 300 to "网盘", 400 to "弹幕")
    private fun isUz(row: JSONObject): Boolean {
        if (!row.has("api")) return false
        val type = row.optInt("type",-1)
        // A key on a recognized extension does not make its environment
        // a trusted TVBox site. Keep keyed CMS and ordinary scripts intact.
        return type in categories || !row.has("key") && (type in kinds || row.has("codeID"))
    }
    private fun videoIdentity(address: String) = address.toHttpUrlOrNull()?.newBuilder()
        ?.fragment(null)?.build()?.toString() ?: address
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

    fun array(rows: JSONArray, base: String, wrapper: JSONObject = JSONObject(),
              parentRestriction: String? = null): JSONObject {
        if (rows.length() > 4096) throw UserProblem("订阅条目过多，请分批导入")
        val uz = rows.objects().any(::isUz)
        val sites = JSONArray()
        val urls = wrapper.optJSONArray("urls") ?: JSONArray()
        val lives = wrapper.optJSONArray("lives") ?: JSONArray()
        val modules = JSONArray()
        val candidates = arrayListOf<Pair<JSONObject,JSONObject>>()
        val seen = hashSetOf<String>()
        val blockedVideos = hashMapOf<String,String>()
        val inherited = if (uz) parentRestriction ?: UzVideoSource.restriction(wrapper) else null
        if (uz) wrapper.keys().asSequence().filter { UzVideoSource.restrictedField(it) }.toList().forEach { wrapper.remove(it) }
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i)
            if (row == null || !row.has("api")) {
                if (row != null || rows.opt(i) is String) urls.put(rows.get(i))
                continue
            }
            val type = row.optInt("type",-1)
            if (!uz || row.has("key") && type !in categories || type in 1..4) {
                sites.put(row)
                continue
            }
            if (type != 0 && type !in kinds || row.optInt("deprecated",0) == 1 || row.optBoolean("deprecated")) continue
            val raw = (row.opt("api") as? String)?.trim().orEmpty()
            if (raw.isEmpty() || raw.length > 4096) continue
            val address = absolute(base, raw)
            if (!address.web()) continue
            if (type == 100 || type == 101) {
                // Conflicting video records must not strip an access
                // requirement just because the less strict one came first.
                UzVideoSource.restriction(row)?.let { reason ->
                    val identity = videoIdentity(address)
                    if (blockedVideos[identity] != "protected") blockedVideos[identity] = reason
                }
            }
            if (!seen.add("$type\n$address")) continue
            val name = row.text("name").take(160).ifBlank { address.label() }
            val item = JSONObject().put("name",name)
            when (type) {
                0 -> {
                    val xml = address.substringBefore('?').endsWith(".xml",true) || address.contains("at=xml",true)
                    sites.put(item.put("type",if (xml) 0 else 1).put("api",address))
                }
                10 -> lives.put(item.put("url",address))
                else -> {
                    val version = row.text("version").take(48).takeIf { it.matches(Regex("[0-9A-Za-z._-]+")) }.orEmpty()
                    modules.put(item.put("api",address).put("type",type).put("version",version))
                    val blocked = inherited ?: UzVideoSource.restriction(row)
                    if (blocked != null) item.put("status",blocked)
                    else if (type == 100 || type == 101) {
                        val home = row.text("webSite").ifBlank { row.text("website") }
                        val instanceHash = if (type == 100) UzVideoSource.instanceDigest(row.text("instance")) else ""
                        if (instanceHash == null) {
                            item.put("status","instance")
                            continue
                        }
                        val source = UzVideoSource.restore(JSONObject().put("script",address).put("uzType",type)
                            .put("version",version).put("webSite",home).put("instanceHash",instanceHash))
                        if (source == null) item.put("status","address")
                        else candidates.add(item to source.site(name))
                    }
                }
            }
        }
        // Keep the original CMS order and its default selection. A long
        // extension list must not displace declared sites from CatalogCodec.
        for ((module,site) in candidates) {
            val restriction = blockedVideos[videoIdentity(module.text("api"))]
            if (restriction != null) module.put("status",restriction)
            else if (sites.length() >= 2048) module.put("status","limit")
            else {
                sites.put(site)
                module.put("status","candidate")
            }
        }
        if (modules.length() > 0) wrapper.put("uzExtensions",modules)
        if (lives.length() > 0) wrapper.put("lives",lives)
        if (urls.length() > 0) wrapper.put("urls",urls)
        return wrapper.put("sites",sites)
    }

    fun normalize(doc: JSONObject, base: String, parentRestriction: String? = null): JSONObject {
        if (doc.has("msg") && doc.text("msg").isNotBlank() && !doc.has("sites") && !doc.has("lives")) return doc
        val sites = doc.optJSONArray("sites")
        if (sites != null) {
            if (sites.objects().any(::isUz))
                return array(sites,base,doc,parentRestriction)
            return doc
        }
        if (doc.has("lives") || RepositoryInput.collectionKeys.any(doc::has)) return doc
        val entries = doc.optJSONArray("data") ?: doc.optJSONArray("list")
        if (entries != null && entries.objects().any { it.has("api") || it.has("sourceUrl") || it.has("url") })
            return array(entries,base,parentRestriction=parentRestriction ?: UzVideoSource.restriction(doc))
        if (doc.has("api") && doc.has("type") && !doc.has("msg"))
            return array(JSONArray().put(doc),base,parentRestriction=parentRestriction)
        return doc
    }

    fun moduleNames(doc: JSONObject) = doc.objects("uzExtensions").take(4096).mapNotNull { module ->
        val kind = categories[module.optInt("type",-1)] ?: return@mapNotNull null
        val name = module.text("name").take(160)
        val reason = when (module.text("status")) {
            "candidate" -> "可核对目录脚本"
            "protected" -> "需要原应用验证或解密"
            "environment" -> "需要专属环境配置"
            "address" -> "缺少可用的公开地址"
            "instance" -> "缺少可核对的目录实例名"
            "limit" -> "超出目录数量上限"
            else -> when (module.optInt("type")) {
                200 -> "需要 UZ 推荐页接口"
                300 -> "需要 UZ 网盘工具接口"
                400 -> "需要 UZ 弹幕接口"
                else -> "刷新订阅后核对格式"
            }
        }
        if (name.isEmpty() || !module.text("api").web()) null else "$kind · $name · $reason"
    }
}
