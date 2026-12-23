package cn.liuguang.cinema.data

import cn.liuguang.cinema.catalog.DirectoryPlaceholder
import org.json.JSONArray
import org.json.JSONObject
import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler
import javax.xml.parsers.SAXParserFactory
import java.io.ByteArrayInputStream

object CatalogCodec {
    fun clean(raw: String): String = RepositoryInput.clean(raw)

    fun repository(origin: String, label: String, doc: JSONObject, fromPeer: Boolean = false, address: String = origin): Repository {
        if (doc.text("msg").isNotBlank() && (!doc.has("sites") && !doc.has("lives") || doc.optInt("code", 1) < 0)) throw UserProblem("仓库拒绝了当前请求，请检查授权或地址")
        val managedLocal = !fromPeer && LocalRepositoryStorage.isManagedFile(address)
        val base = if (address.web() || managedLocal) address else ""
        fun resolve(value: String): String = when {
            base.isBlank() -> value
            managedLocal -> LocalRepositoryStorage.resolveRelative(base, value)
            else -> absolute(base, value)
        }
        val component = doc.opt("spider")
        val named = linkedMapOf<String,String>()
        if (component is JSONArray) for (row in component.objects().take(128)) {
            val key = row.text("n").ifEmpty { row.text("name") }
            val value = row.text("v").ifEmpty { row.text("url") }
            if (key.isNotEmpty() && value.isNotEmpty()) named.putIfAbsent(key,value)
        }
        val primary = (component as? String)?.trim().orEmpty().ifEmpty {
            named["default"] ?: named.values.firstOrNull().orEmpty()
        }
        fun declaredJar(row: JSONObject): String {
            val hint = row.text("jar").ifEmpty { row.text("spider") }
            val value = if (hint.isEmpty()) primary else named[hint] ?: hint
            return value
        }
        fun extension(value: Any?, address: Boolean): Any? = when (value) {
            is String -> {
                val delimiter = listOf("$$$", "|", ",").firstOrNull { value.contains(it) && (address || it == "$$$") }
                val pieces = if (delimiter == null) listOf(value) else value.split(delimiter)
                pieces.joinToString(delimiter ?: "") {
                    val s = it.trim()
                    if (s.startsWith("./") || s.startsWith("../") || address && s.startsWith("/")) resolve(s) else it
                }
            }
            is JSONArray -> JSONArray((0 until value.length()).map { extension(value.opt(it), address) })
            is JSONObject -> JSONObject().also { out ->
                value.keys().forEach { key -> out.put(key, extension(value.opt(key), key.lowercase() in setOf(
                    "site", "sites", "siteurl", "siteurls", "site_url", "site_urls", "apidomain", "host", "hosts", "url", "urls",
                    "baseurl", "homeurl", "endpoint"))) }
            }
            else -> value
        }
        val sites = doc.objects("sites").take(2048).map { row ->
            val raw = row.text("api")
            val type = row.optInt("type", if (raw.startsWith("csp_")) 3 else 0)
            val api = if (type in listOf(0, 1, 4) || raw.startsWith(".") || raw.startsWith("/")) resolve(raw) else raw
            val name = row.text("name")
            val rawJar = declaredJar(row)
            val path = rawJar.substringBefore(';')
            val jar = if (rawJar.isBlank()) "" else resolve(path.trim()) + rawJar.drop(path.length)
            val idn = if (!jar.contains("xn--",true) || base.isBlank()) "" else runCatching {
                java.net.URI(base).resolve(path.trim()).takeIf { uri ->
                    uri.rawAuthority.orEmpty().any { it.code > 127 }
                }?.toString().orEmpty()
            }.getOrDefault("")
            val key = row.text("key").ifEmpty { "repo-" + (api + "\n" + name).sha256().take(12) }
            val timeout = row.text("timeout").toIntOrNull()?.coerceIn(0, 120) ?: 0
            Site(origin, key, name.ifEmpty { key }, type, api,
                jar, extension(row.opt("ext"), true),
                row.opt("header"), row.text("playUrl"), row.enabled("searchable"), row.enabled("filterable"), row.enabled("changeable"),
                fromPeer,row.optJSONArray("categories")?.strings().orEmpty().take(256),
                if (!fromPeer && (origin.web() && address!=origin || managedLocal)) base else "",
                row.text("playerType").toIntOrNull()?.coerceIn(0, 16) ?: 0,
                row.text("click").take(512),
                timeout,idn)
        }
        val source = if (origin.web() || (!fromPeer && LocalRepositoryStorage.isManagedFile(origin))) origin
            else "local:" + sites.map { it.digest("file") }.sorted().joinToString("").sha256()
        val liveRows = JSONArray()
        fun collectLives(value: Any?, depth: Int) {
            if (depth > 8) throw UserProblem("直播清单嵌套过深")
            if (value is JSONArray) {
                for (i in 0 until value.length()) {
                    if (liveRows.length() >= 512) break
                    collectLives(value.opt(i),depth+1)
                }
            } else if (value is JSONObject || value is String && value.isNotBlank()) liveRows.put(value)
        }
        collectLives(doc.opt("lives"),0)
        val lives = (0 until minOf(512, liveRows.length())).mapNotNull { i ->
            val row = liveRows.optJSONObject(i) ?: (liveRows.opt(i) as? String)?.let { JSONObject().put("url",it) } ?: return@mapNotNull null
            val channels = row.optJSONArray("channels")
            // Legacy TVBox lists sometimes wrap one playlist URL as proxy://do=live. Only
            // extract an explicit public HTTP(S) address. No request goes to a local proxy.
            val legacy = channels?.takeIf { it.length() == 1 }?.optJSONObject(0)?.optJSONArray("urls")
                ?.takeIf { it.length() == 1 }?.optString(0).orEmpty()
            val address = row.text("url").ifEmpty { legacy.takeIf { it.startsWith("proxy://",true) }.orEmpty() }
            val wrapped = address.startsWith("proxy://",true)
            val url = if (wrapped) LivePlaylist.legacyAddress(address) else
                resolve(address).takeIf { (it.web() || managedLocal && LocalRepositoryStorage.isManagedFile(it)) && !it.hasSiteMarker() }.orEmpty()
            val inline = row.text("inline").ifBlank {
                when {
                    legacy.startsWith("proxy://",true) -> ""
                    channels != null && channels.length() > 0 -> LivePlaylist.inline(channels)
                    row.has("groups") || row.has("list") || row.has("urls") || row.has("play_url") ||
                        row.has("playurl") || row.has("channels") && row.opt("channels") is JSONObject -> row.toString()
                    else -> ""
                }
            }
            if (url.isBlank() && inline.isBlank()) null else LiveSource(row.text("name", "直播"),url,
                resolve(row.text("epg").ifEmpty { doc.text("epg") }),inline,fromPeer,
                row.opt("header") ?: row.opt("headers"),
                row.text("playerType").toIntOrNull()?.coerceIn(0, 16) ?: 0,
                row.text("ua"), row.text("api").take(1024), extension(row.opt("ext"), true),
                if (inline.isNotBlank()) base.ifEmpty { url } else url,wrapped)
        }
        fun list(value: Any?, limit: Int = 64, length: Int = 512): List<String> = when (value) {
            is JSONArray -> (0 until minOf(limit, value.length())).mapNotNull { i ->
                value.optString(i).trim().takeIf { it.length in 1..length && it.none(Char::isISOControl) }
            }
            is String -> value.split(',', '\n').mapNotNull { piece ->
                val trimmed = piece.trim()
                if (trimmed.length in 1..length && trimmed.none(Char::isISOControl)) trimmed else null
            }.take(limit)
            else -> emptyList()
        }
        val parses = doc.objects("parses").take(128).mapNotNull { row ->
            val url = resolve(row.text("url"))
            if (url.isBlank() || url.length > 4096 || url.any(Char::isISOControl)) return@mapNotNull null
            ParseItem(row.text("name").take(128), row.text("type").toIntOrNull()?.coerceIn(0, 3) ?: 0,
                url, extension(row.opt("ext"), true))
        }
        val flags = (doc.opt("flags") as? JSONArray)?.strings().orEmpty().mapNotNull { value ->
            val trimmed = value.trim()
            if (trimmed.length in 1..128 && trimmed.none(Char::isISOControl)) trimmed else null
        }.take(256)
        val ads = when (val value = doc.opt("ads")) {
            is JSONArray -> list(value, 256, 1024)
            is String -> list(value, 256, 1024)
            is JSONObject -> list(value.keys().asSequence().take(256).joinToString("\n"), 256, 1024)
            else -> emptyList()
        }
        val rules = doc.objects("rules").take(128).map { row ->
            SniffRule(list(row.opt("hosts"), 128, 256), list(row.opt("regex"), 128, 1024),
                list(row.opt("exclude"), 128, 1024), row.text("script").take(8192))
        }
        return Repository(origin, label.ifBlank { origin.label() }, doc, sites.map { it.copy(source = source) }, lives,fromPeer, address,
            parses = parses, flags = flags, rules = rules, ads = ads)
    }

    private fun JSONObject.enabled(name: String) = text(name, "1").lowercase() !in listOf("false", "0")

    private val callback=Regex("""[A-Za-z_$][A-Za-z0-9_$.]{0,95}""")
    private fun unwrap(raw:String):String {
        val text=raw.trimStart('\uFEFF',' ','\r','\n','\t').trimEnd()
        if (text.firstOrNull() in listOf('{','[','<','/')) return text
        val at=text.indexOf('(')
        val end=text.trimEnd(';').trimEnd()
        if (at in 1..96 && end.endsWith(')') && callback.matches(text.substring(0,at).trim())) {
            val payload=end.substring(at+1,end.lastIndex).trim()
            if (payload.startsWith('{') && payload.endsWith('}') || payload.startsWith('[') && payload.endsWith(']'))
                return payload
        }
        return text
    }
    internal fun verifyStatus(row:JSONObject) {
        val code=row.text("code").toIntOrNull()
        if(row.text("success").equals("false",true) || row.text("status").lowercase() in setOf("failed","error","denied") ||
            code!=null && (code<0 || code in 400..599) || row.text("code").lowercase() in setOf("error","fail","denied"))
            throw UserProblem("站点拒绝或无法完成请求，请检查登录状态和站点地址")
    }
    private fun JSONObject.rows(vararg keys:String)=keys.firstNotNullOfOrNull { optJSONArray(it) }
    private fun JSONObject.number(vararg keys:String)=keys.firstNotNullOfOrNull { text(it).toIntOrNull()?.takeIf { n -> n>0 } }

    internal fun directory(raw: String, site: Site, request: CatalogRequest, linked: Boolean = false): CatalogPage {
        val local = !site.fromPeer && !linked
        val page = parsePage(raw,site.hash,request.page,"",if (request.op == "detail") request.value else "",
            keepTitles = site.recommendationShelf && local && (request.op == "home" || request.op == "category"),
            localUz = local && site.scriptSource?.uz == true,
            category = if (request.op == "category") request.value else "",
            search = request.op == "search")
        return DirectoryIcon.extract(page,local)
    }

    // An ID-less row in a native recommendation shelf is a title, not an
    // episode. Use a local key for selection and favorites. Never send it to
    // a spider, a parser, or a paired device as the provider's identifier.
    private fun shelfTitle(row: JSONObject, hash: String, explicit: Boolean = false): Film? {
        if (listOf("vod_id","id","action","actionId","cate","vod_tag","vod_play_url",
                "vod_play_list","vod_play_from","url","link","qrcode","qr").any { row.text(it).isNotBlank() }) return null
        val title = row.text("vod_name").plain()
        if (title.isBlank() || title.length>200 || title.none(Char::isLetterOrDigit) ||
            title.any(Char::isISOControl) || title.contains("://") ||
            listOf("正在加载","加载失败","加载中","请稍后","请登录","请先登录","请扫码","验证中","正在更新","初始化中")
                .any { title.startsWith(it) }) return null
        fun image(key: String) = CoverArt.normalizeUrl(row.text(key).takeIf { it.length<=16384 }.orEmpty())
            .takeIf(Net::isPublicEndpoint).orEmpty()
        val picture = image("vod_pic").ifEmpty { image("pic") }
        val wide = image("vod_pic_slide")
        if (!explicit && picture.isEmpty() && wide.isEmpty() && row.text("vod_year").isBlank() &&
            row.text("vod_content").isBlank() && row.text("vod_director").isBlank()) return null
        val key = listOf(title,row.text("vod_year"),row.text("vod_area"),row.text("vod_director"))
            .joinToString("\u0000").sha256()
        return film(row,hash,fallbackId=LOCAL_SHELF+key)?.copy(picture=picture,wide=wide,
            publicOnly=true,webPage="",lyrics="",sidecar="",lines=emptyList())
    }

    fun parse(raw: String, hash: String, page: Int = 1, base: String = "", fallbackId: String = "",
              category: String = ""): CatalogPage =
        parsePage(raw,hash,page,base,fallbackId,false,category=category)

    private fun parsePage(raw: String,hash: String,page: Int,base: String,fallbackId: String,keepTitles: Boolean,
                          localUz: Boolean = false,category: String = "",search: Boolean = false): CatalogPage {
        val text=unwrap(raw)
        val doc=when {
            text.startsWith("<") -> parseXml(text)
            text.startsWith("[") -> JSONObject().put("list", JSONArray(RepositoryInput.normalizeJson(text)))
            else -> CatalogContainers.expand(JSONObject(RepositoryInput.normalizeJson(text)))
        }
        // Keep enclosing metadata while unwrapping the same data/result envelopes used
        // by CMS responses. Every envelope's failure status remains authoritative.
        val envelopes = mutableListOf(doc)
        var data = doc
        for (i in 0 until CatalogContainers.DEPTH) {
            verifyStatus(data)
            if (CatalogContainers.rows(data) != null) break
            val inner = data.optJSONObject("data") ?: data.optJSONObject("result") ?: break
            data = inner
            envelopes += inner
        }
        verifyStatus(data)
        val detail=data.optJSONObject("vod") ?: data
        val rows=CatalogContainers.rows(data)
        val classes=envelopes.asReversed().firstNotNullOfOrNull { layer ->
            CatalogContainers.categories.firstNotNullOfOrNull { layer.optJSONArray(it) }
        }
        if(rows==null && (detail.has("vod_id") || detail!==data || detail.has("id") &&
                (data.has("vod_play_list") || data.has("vod_play_url") || fallbackId.isNotBlank()) ||
                fallbackId.isNotBlank() && (detail.has("vod_play_list") || detail.has("vod_play_url")))) {
            val single=film(detail,hash,base,envelopes.asReversed().firstNotNullOfOrNull { it.optJSONArray("vod_play_list") },fallbackId)
                ?: throw UserProblem("作品信息不完整")
            return CatalogPage(films=listOf(single))
        }
        if(rows==null && classes==null) throw UserProblem("没有读取到可用目录，请检查登录或接口类型")
        val categories=classes?.objects().orEmpty().mapNotNull {
            val id = it.text("type_id").ifEmpty { it.text("id") }
            val name = it.text("type_name").ifEmpty { it.text("name") }.plain()
            if (id.isBlank() || name.isBlank()) null else Category(id, name)
        }.distinctBy { it.id }
        val rawRows = rows?.objects().orEmpty()
        var notice: cn.liuguang.cinema.catalog.DirectoryFault? = null
        val rowObjects = rawRows.filter { row ->
            val state = DirectoryPlaceholder.rowStatus(row,rawRows.size == 1)
            if (state != null) notice = state
            state == null
        }
        if (rowObjects.isEmpty() && categories.isEmpty()) notice?.let { throw UserProblem(it.text) }
        val detailFallback = if (fallbackId.isNotBlank() && rawRows.size == 1) fallbackId else ""
        val outer = if (fallbackId.isNotBlank() && rawRows.size == 1)
            envelopes.asReversed().firstNotNullOfOrNull { it.optJSONArray("vod_play_list") } else null
        val items=rowObjects.mapNotNull { row ->
            if (localUz && row.opt("uzGoSearch") == true) {
                val title = shelfTitle(row,hash,explicit=true) ?: return@mapNotNull null
                return@mapNotNull if (detailFallback.isEmpty()) title
                    else title.copy(id=detailFallback,vodTag=UzVideoRows.TITLE)
            }
            val item = film(row,hash,base,outer,detailFallback)
                ?: return@mapNotNull if (keepTitles) shelfTitle(row,hash) else null
            if (localUz && item.id.startsWith(LOCAL_SHELF)) return@mapNotNull null
            val shares = if (localUz && detailFallback.isNotBlank()) row.optJSONArray("uzPanUrls") else null
            if (shares == null) item else UzVideoRows.withShares(item,shares)
        }
            .distinctBy { if (it.isCatalogFolder) "folder\u0000"+it.id else if (it.isCatalogAction) "action\u0000"+it.id else it.id }
        if(rows!=null && rows.length()>0 && items.isEmpty() && categories.isEmpty()) {
            val hasRejectedUzTitle = rowObjects.any { it.opt("uzGoSearch") == true }
            val recognizable = !hasRejectedUzTitle && rows.objects().any { row ->
                listOf("vod_id","id","vod_name","vod_pic","pic","vod_play_url",
                    "vod_play_list","vod_tag","cate","url","link","action").any { key ->
                    !row.isNull(key) && row.text(key).isNotBlank()
                }
            }
            if (hasRejectedUzTitle || (!search && !recognizable)) throw UserProblem("片单中没有可识别的作品，请检查接口类型")
        }
        fun positive(vararg keys:String)=envelopes.asReversed().firstNotNullOfOrNull { it.number(*keys) }
        val total=positive("total","total_count","totalCount")
        val limit=positive("limit","pageSize","page_size","pagesize","per_page")
        val current=positive("page","current_page","pageIndex","page_index") ?: page.coerceAtLeast(1)
        val pages=positive("pagecount","pageCount","page_count","last_page","total_page","totalPage","pages")
            ?: if(limit!=null && total!=null) (total-1)/limit+1
            else if(items.size>=10 && current<Int.MAX_VALUE) current+1 else current
        return CatalogPage(categories,items,current,pages.coerceAtLeast(current),
            envelopes.asReversed().firstNotNullOfOrNull { it.categoryFilters(category) },
            extensionNotice = localUz && fallbackId.isEmpty() && doc.opt("uzNotice") == true &&
                (categories.isNotEmpty() || items.isNotEmpty()))
    }

    fun film(row: JSONObject, hash: String, base: String = "", outer:JSONArray?=null, fallbackId: String = ""): Film? {
        val rawAction = row.opt("action")
        val command = when {
            rawAction is JSONObject || rawAction is String && rawAction.isNotBlank() ->
                CatalogAction.parse(rawAction) ?: return null
            else -> null
        }
        val cate = row.optJSONObject("cate")
        fun cateField(vararg keys: String): String = keys.firstNotNullOfOrNull { key ->
            cate?.text(key)?.takeIf { it.isNotBlank() }
        }.orEmpty()
        val cateId = cateField("id","type_id","key","value")
        val cateName = cateField("name","title","type_name")
        val id = command?.id ?: row.text("vod_id").ifEmpty { row.text("id") }.ifEmpty { cateId }.ifEmpty { fallbackId }
        val tag = row.text("vod_tag").take(32)
        val kind = when {
            command != null || tag.equals("action",true) -> "action"
            row.optJSONObject("cate") != null || tag.equals("folder",true) -> "folder"
            else -> tag
        }
        val rawName = row.text("vod_name").ifEmpty { row.text("name") }.ifEmpty { cateName }.plain()
        val name = if (rawName.isBlank() && fallbackId.isNotBlank() &&
            (row.has("vod_play_url") || row.has("vod_play_list"))) "正片" else rawName
        if (id.isBlank() || name.isBlank() || name.length > 512) return null
        fun address(raw: String): String {
            val it = raw.trim()
            return if (base.web() && (it.startsWith("/") || it.startsWith("./") || it.startsWith("../"))) absolute(base,it) else it
        }
        fun episode(i: Int, entry: String): Episode? {
            val split = if (entry.startsWith("http://", true) || entry.startsWith("https://", true)) -1 else entry.indexOf('$')
            val url = address(if (split >= 0) entry.drop(split + 1) else entry)
            val label = if (split > 0) entry.take(split).trim() else "第 ${i + 1} 集"
            return if (url.isEmpty() || url.length > 16384 || url.any(Char::isISOControl)) null else Episode(label.take(256),url)
        }
        fun parseEpisodes(text: String) = text.splitToSequence('#').map { it.trim() }.filter(String::isNotEmpty)
            .take(5000).mapIndexedNotNull(::episode).toList()
        val sourceRows=row.optJSONArray("vod_play_from")
        val sources=if(sourceRows==null) row.text("vod_play_from").split("$$$",limit=65) else
            (0 until minOf(64,sourceRows.length())).map { sourceRows.optString(it) }
        fun lineTitle(i:Int)=sources.getOrNull(i).orEmpty().ifBlank { "线路 ${i+1}" }.take(256)
        fun episodeRows(values:JSONArray)=(0 until minOf(5000,values.length())).mapNotNull { i ->
            val data=values.optJSONObject(i)
            if(data==null) {
                val string=values.opt(i) as? String ?: return@mapNotNull null
                return@mapNotNull episode(i,string)
            }
            val raw=address(data.text("url").ifBlank { data.text("play_url") })
            if(raw.length !in 1..16384 || raw.any(Char::isISOControl)) null else
                Episode(data.text("name").ifBlank { data.text("title") }.ifBlank { data.text("episode") }
                    .ifBlank { "第 ${i+1} 集" }.take(256),raw)
        }
        fun structuredLine(index:Int,source:JSONObject):Line? {
            val info=source.optJSONObject("player_info")
            val nameOfLine=source.text("from").ifBlank { source.text("name") }
                .ifBlank { info?.text("show").orEmpty() }.ifBlank { info?.text("name").orEmpty() }
                .ifBlank { lineTitle(index) }.take(256)
            val urls=source.rows("urls","episodes","list","url")
            val episodes=if(urls==null) parseEpisodes(source.text("url").ifBlank { source.text("urls") })
                else episodeRows(urls)
            return if(episodes.isEmpty()) null else Line(nameOfLine,episodes)
        }
        val groups=row.optJSONArray("vod_play_list")?.takeIf { it.length()>0 }
            ?: outer?.takeIf { it.length()>0 } ?: row.optJSONArray("vod_play_url")
        val lines=when {
            groups==null->row.text("vod_play_url").split("$$$",limit=65).take(64).mapIndexedNotNull { index,urls ->
                parseEpisodes(urls).takeIf { it.isNotEmpty() }?.let { Line(lineTitle(index),it) }
            }
            groups.length()>0 && sources.size<=1 && (0 until minOf(groups.length(),5000)).all { index ->
                groups.optJSONObject(index)?.let { group -> group.opt("url") is String && !group.has("from") &&
                    !group.has("player_info") && !group.has("episodes") && !group.has("urls") }==true
            } -> listOfNotNull(episodeRows(groups).takeIf { it.isNotEmpty() }?.let { Line(lineTitle(0),it) })
            else->(0 until minOf(64,groups.length())).mapNotNull { i ->
                when(val value=groups.opt(i)) {
                    is JSONObject->structuredLine(i,value)
                    is JSONArray->episodeRows(value).takeIf { it.isNotEmpty() }?.let { Line(lineTitle(i),it) }
                    is String->parseEpisodes(value).takeIf { it.isNotEmpty() }?.let { Line(lineTitle(i),it) }
                    else->null
                }
            }
        }
        fun image(field: String): String {
            val url = row.text(field).ifEmpty { if (field == "vod_pic") row.text("pic") else "" }
            return if (base.web()) absolute(base, url).takeIf(String::web).orEmpty() else url
        }
        return Film(hash, id, name, image("vod_pic"), image("vod_pic_slide"), row.text("vod_remarks").plain(),
            row.text("vod_year"), row.text("vod_area"), row.text("vod_score"), row.text("vod_actor").plain(),
            row.text("vod_director").plain(), row.text("vod_content").ifBlank { row.text("vod_blurb") }.plain(),
            lines, row.text("vod_lyrics"), row.text("web"), if (hash == "local") row.text("sidecar") else "",
            publicOnly = row.optBoolean("publicOnly"), vodTag = kind, catalogAction = command,
            localSubtitles = if (hash!="local") emptyMap() else row.optJSONObject("localSubtitles")?.let { tracks ->
                tracks.keys().asSequence().take(12).filter { label ->
                    label.length in 1..512 && tracks.text(label).startsWith("content://")
                }.associateWith { label -> tracks.text(label) }
            }.orEmpty(),
            genre = row.text("type_name").ifBlank { row.text("vod_class").substringBefore(",") }.plain().trim().take(30))
    }

    fun String.plain() = replace(Regex("<[^>]{0,2000}>"), "").replace("&nbsp;", " ").replace("&amp;", "&").trim()

    private fun parseXml(text: String): JSONObject {
        val result = JSONObject()
        val types = JSONArray()
        val list = JSONArray()
        val fields = mapOf("id" to "vod_id", "name" to "vod_name", "pic" to "vod_pic", "note" to "vod_remarks",
            "type" to "type_name", "year" to "vod_year", "area" to "vod_area", "actor" to "vod_actor", "director" to "vod_director", "des" to "vod_content")
        secureXml(text, object : DefaultHandler() {
            var film: JSONObject? = null
            var id = ""
            val flags = mutableListOf<String>()
            val urls = mutableListOf<String>()
            val chars = StringBuilder()
            override fun startElement(uri: String, local: String, tag: String, attrs: Attributes) {
                chars.setLength(0)
                when (tag) {
                    "list" -> listOf("page", "pagecount", "total").forEach { result.put(it, attrs.getValue(it)?.toIntOrNull()) }
                    "ty" -> id = attrs.getValue("id").orEmpty()
                    "video" -> { film = JSONObject(); flags.clear(); urls.clear() }
                    "dd" -> flags.add(attrs.getValue("flag").orEmpty())
                }
            }
            override fun characters(ch: CharArray, start: Int, length: Int) { chars.append(ch, start, length) }
            override fun endElement(uri: String, local: String, tag: String) {
                val v = chars.toString().trim()
                when (tag) {
                    "ty" -> types.put(JSONObject().put("type_id", id).put("type_name", v))
                    "dd" -> urls.add(v)
                    "video" -> { list.put(film?.put("vod_play_from", flags.joinToString("$$$"))?.put("vod_play_url", urls.joinToString("$$$"))); film = null }
                    else -> fields[tag]?.let { film?.put(it, v) }
                }
            }
        })
        return result.put("class", types).put("list", list)
    }

    fun secureXml(text: String, handler: DefaultHandler) {
        if (Regex("<!(DOCTYPE|ENTITY)", RegexOption.IGNORE_CASE).containsMatchIn(text))
            throw UserProblem("不接受带外部实体的 XML")
        val parser = SAXParserFactory.newInstance().apply { isNamespaceAware = false; isValidating = false }.newSAXParser()
        parser.parse(ByteArrayInputStream(text.toByteArray()), handler)
    }
}
