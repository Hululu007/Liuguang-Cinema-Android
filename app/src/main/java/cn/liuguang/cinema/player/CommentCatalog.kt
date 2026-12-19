package cn.liuguang.cinema.player

import cn.liuguang.cinema.BuildConfig
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

internal enum class CommentSource(val label: String) {
    Iqiyi("爱奇艺"), Tencent("腾讯视频"), Bili("哔哩哔哩"), Dandan("弹弹play"),
    Aiyifan("爱壹帆"), Renren("人人")
}
internal data class CommentEpisode(val id: String, val title: String, val number: Int?, val durationMs:Long=0L)
internal data class CommentSeries(val source: CommentSource, val id: String, val title: String,
    val year: String, val embedded: List<CommentEpisode>, val kind:CommentKind=CommentKind.Unknown,
    val total:Int=0) {
    val description get() = listOf(source.label,kind.label,year.takeIf { it!=id }.orEmpty(),
        if (total>0) "共${total}集" else "").filter(String::isNotBlank).distinct().joinToString(" · ")
}
internal data class CommentMatch(val source: CommentSource, val episode: CommentEpisode, val title: String)
internal data class CommentResults(val shows: List<CommentSeries>, val failures: Map<CommentSource,String>) {
    val unavailable get() = failures.keys
}
internal data class CommentConnection(val ok: Boolean, val message: String, val latencyMs: Long, val target: String = "")
internal fun interface CommentHttp {
    suspend fun fetch(url: String, headers: Map<String,String>, body: String?, limit: Int): ByteArray
}

/** User-initiated or explicitly enabled public lookups. No site login, episode URL, file hash or account identifier. */
internal class CommentCatalog(private val credentials: () -> String = { "" },
    private val http: CommentHttp = CommentHttp { url, headers, body, limit ->
        Net.read(url, headers, limit, publicOnly = true, method = if (body == null) "GET" else "POST",
            body = body?.toRequestBody("application/json".toMediaType()), timeoutSeconds = 7,
            follow = false, singleAttempt = body != null || headers.containsKey("X-Signature")).bytes
    },
    private val relay: () -> String = { "" }) {
    internal var archive: CommentArchive.Session? = null
    internal var health: CommentHealth? = null
    companion object {
        const val KEY = "comments.dandan"
        const val RELAY_KEY = "comments.dandan.relay"
        const val DEFAULT_RELAY = "https://danmaku.cryoconite.cn"
        private const val SEARCH = "https://pbaccess.video.qq.com/trpc.videosearch.mobile_search.MultiTerminalSearch/MbSearch?vplatform=2"
        private const val DETAIL = "https://pbaccess.video.qq.com/trpc.universal_backend_service.page_server_rpc.PageServer/GetPageData?video_appid=3000010&vplatform=2"
        private const val BILI = "https://api.bilibili.com"
        private const val DD = "https://api.dandanplay.net"
        private val tags = Regex("<[^>]{1,200}>")
        private val serial = Regex("""(?i)^(?:第|EP?\.?|S\d+E)?\s*0*(\d{1,4})(?:\s*[话集期章]|\s|[._:-]|$)""")
        fun number(name: String) = serial.find(name.trim())?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }
        fun clean(raw: String) = raw.take(256).replace(tags,"").filterNot(Char::isISOControl).trim().take(90)
        private val id = Regex("[a-zA-Z0-9_-]{1,48}")
        private val tv = Regex("[0-9]{4,24}")
        private val numeric = Regex("[1-9][0-9]{0,19}")
        private val biliId = Regex("BV[a-zA-Z0-9]{10}|(?:av|ss)[0-9]{1,20}")
        private val extra = Regex("预告|花絮|先导片|试看|片花|预览|(?i)trailer")
        fun validAccount(app: String, secret: String) = app.length in 1..128 && secret.length in 1..512 &&
            app.all { it.code in 33..126 } && secret.none { it.isISOControl() }
        internal fun normalizeRelay(address: String): String? {
            val raw = address.trim()
            if (raw.isEmpty()) return null
            val uri = runCatching { java.net.URI(raw) }.getOrNull() ?: return null
            if (!uri.scheme.equals("https", true) || uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null ||
                uri.rawAuthority.isNullOrBlank() || uri.port != -1 && uri.port != 443 || '@' in uri.rawAuthority) return null
            val host = uri.host?.lowercase()?.trimEnd('.') ?: return null
            if (!host.contains('.') || host.endsWith(".local") || host.endsWith(".localhost")) return null
            val parsed = raw.toHttpUrlOrNull() ?: return null
            if (!Net.publicTarget(parsed)) return null
            val path = uri.rawPath.orEmpty()
            if (path.length > 64 || ".." in path || '\\' in path || path.any { it.code <= 32 || it.code > 126 }) return null
            val basePath = if (path.isBlank() || path == "/") "" else "/" + path.trim('/')
            return "https://$host$basePath"
        }
        fun parseRelays(raw: String?, strict: Boolean = false): List<String> {
            if (raw.isNullOrBlank()) return emptyList()
            val out = LinkedHashSet<String>()
            for (part in raw.split(',', ';', '\r', '\n')) {
                val value = part.trim()
                if (value.isEmpty()) continue
                val normalized = normalizeRelay(value)
                if (normalized == null) {
                    if (strict) return emptyList()
                    continue
                }
                out.add(normalized)
            }
            return out.toList()
        }
        fun buildRelayUrl(base: String, pathAndQuery: String): String =
            base.trimEnd('/') + "/" + pathAndQuery.trimStart('/')
        internal fun allowedDelivery(target: String, path: String): Boolean {
            if (!path.startsWith("/api/v2/comment/")) return false
            val uri = runCatching { java.net.URI(target) }.getOrNull() ?: return false
            return uri.scheme.equals("https", true) && (uri.port == -1 || uri.port == 443) &&
                uri.host.equals("cas2.dandanplay.net", true) && uri.rawUserInfo == null && uri.rawFragment == null &&
                (uri.rawQuery?.length ?: 0) <= 4096 &&
                uri.path == "/api" + path.removePrefix("/api/v2")
        }
        fun signature(app: String, timestamp: String, path: String, secret: String): String {
            val bytes = (app + timestamp + path + secret).toByteArray()
            return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes))
        }
    }

    internal val publicComments = PublicComments(http)
    @Volatile private var preferredDefault = 0

    private fun config(): JSONObject? = credentials().trim().takeIf { it.startsWith("{") }
        ?.let { runCatching { JSONObject(it) }.getOrNull() }
    private fun credentialPair(): Pair<String,String>? {
        val data = config() ?: return null
        val app = data.text("app")
        val secret = data.text("secret")
        return if (validAccount(app,secret)) app to secret else null
    }
    private fun relays(): List<String> {
        val custom = parseRelays(relay().trim().ifEmpty { config()?.text("relay").orEmpty() })
        val defaults = parseRelays(DEFAULT_RELAY)
        val ordered = ArrayList<String>(custom.size + defaults.size)
        ordered.addAll(custom)
        if (defaults.isNotEmpty()) {
            val start = preferredDefault.coerceIn(0, defaults.size - 1)
            for (i in defaults.indices) {
                val next = defaults[(start + i) % defaults.size]
                if (next !in ordered) ordered.add(next)
            }
        }
        return ordered
    }
    private fun dandanHeaders(url: String, app: String, secret: String): Map<String,String> {
        require(url.startsWith("$DD/api/v2/"))
        val seconds = (System.currentTimeMillis()/1000).toString()
        return mapOf("X-AppId" to app,"X-Timestamp" to seconds,
            "X-Signature" to signature(app,seconds,url.removePrefix(DD).substringBefore('?'),secret),
            "User-Agent" to "LiuguangCinema/${BuildConfig.VERSION_NAME} (DanDanPlay-OpenAPI)")
    }
    private fun relayHeaders(path: String, direct: Boolean): Map<String,String> {
        val out = linkedMapOf("User-Agent" to "LiuguangCinema/${BuildConfig.VERSION_NAME} (DanDanPlay Relay)")
        if (direct && path.startsWith("/api/v2/comment/")) out["X-Relay-Delivery"] = "direct"
        return out
    }
    private fun validateRelay(bytes: ByteArray, path: String) {
        val text = bytes.toString(Charsets.UTF_8).trimStart('\uFEFF', ' ', '\n', '\r', '\t')
        if (!text.startsWith("{")) return
        val doc = runCatching { JSONObject(RepositoryInput.normalizeJson(text)) }.getOrNull() ?: return
        if (doc.optBoolean("success", true).not()) throw IllegalStateException("relay error")
        if (path.startsWith("/api/v2/search/episodes") && doc.optJSONArray("animes") == null &&
            doc.has("success"))
            throw IllegalStateException("relay search invalid")
    }
    private suspend fun viaRelay(relay: String, path: String, query: String, body: String?, limit: Int): ByteArray {
        val headers = relayHeaders(path, true)
        val address = buildRelayUrl(relay, query)
        val payload = http.fetch(address, headers, body, limit)
        validateRelay(payload, path)
        if (path.startsWith("/api/v2/comment/") && headers.containsKey("X-Relay-Delivery")) {
            val doc = runCatching {
                JSONObject(RepositoryInput.normalizeJson(payload.toString(Charsets.UTF_8)))
            }.getOrNull()
            val delivery = doc?.text("deliveryUrl").orEmpty()
            if (delivery.isNotBlank() && allowedDelivery(delivery, path)) {
                try {
                    return http.fetch(delivery, mapOf("Accept" to "application/json",
                        "User-Agent" to "LiuguangCinema/${BuildConfig.VERSION_NAME}"), null, limit)
                } catch (ex: CancellationException) { throw ex }
                catch (_: Exception) {
                    return http.fetch(address, relayHeaders(path, false), body, limit)
                }
            }
        }
        return payload
    }
    private suspend fun dandanRequest(url: String, body: String?, limit: Int): ByteArray {
        val pathAndQuery = url.removePrefix(DD)
        val relays = relays()
        val pair = credentialPair()
        if (pair != null) {
            try {
                return http.fetch(url, dandanHeaders(url, pair.first, pair.second), body, limit)
            } catch (ex: CancellationException) { throw ex }
            catch (ex: Exception) {
                if (relays.isEmpty()) throw ex
            }
        }
        if (relays.isEmpty()) throw UserProblem("请先在字幕与弹幕设置中填写弹弹play凭据或签名中继地址")
        var last: Exception? = null
        for (relay in relays) {
            try {
                val result = viaRelay(relay, url.removePrefix(DD).substringBefore('?'), pathAndQuery, body, limit)
                val defaults = parseRelays(DEFAULT_RELAY)
                val index = defaults.indexOf(relay)
                if (index >= 0) preferredDefault = index
                return result
            } catch (ex: CancellationException) { throw ex }
            catch (ex: Exception) { last = ex }
        }
        throw UserProblem("弹弹play 签名中继暂不可用，请检查网络或更换中继地址")
    }
    suspend fun testConnection(): CommentConnection {
        val started = System.nanoTime()
        val target = if (credentialPair() != null) "官方 API" else relays().firstOrNull().orEmpty()
        return try {
            val path = "/api/v2/search/episodes"
            val url = "$DD$path?anime=" + java.net.URLEncoder.encode("你的名字", "UTF-8") + "&v2=true"
            val payload = dandanRequest(url, null, 512 * 1024)
            val data = JSONObject(RepositoryInput.normalizeJson(payload.toString(Charsets.UTF_8)))
            val ok = data.optBoolean("success", true) && data.optJSONArray("animes") != null
            val latency = (System.nanoTime() - started) / 1_000_000L
            CommentConnection(ok, if (ok) "弹弹play 服务连接正常 · ${latency} ms" else "服务未返回有效剧集列表", latency, target)
        } catch (ex: CancellationException) { throw ex }
        catch (ex: Exception) {
            val latency = (System.nanoTime() - started) / 1_000_000L
            CommentConnection(false, ex.forUser(), latency, target)
        }
    }

    private fun headers(source: CommentSource, url: String) = when (source) {
        CommentSource.Renren, CommentSource.Aiyifan -> error("Separate comment transport")
        CommentSource.Iqiyi -> mapOf("Referer" to "https://www.iqiyi.com/")
        CommentSource.Tencent -> mapOf("Origin" to "https://v.qq.com", "Referer" to "https://v.qq.com/")
        CommentSource.Bili -> mapOf("Referer" to "https://www.bilibili.com/")
        CommentSource.Dandan -> error("Signed DanDanPlay transport")
    }
    internal suspend fun bytes(source: CommentSource, url: String, limit: Int = 2*1024*1024) =
        if (source == CommentSource.Dandan) dandanRequest(url,null,limit)
        else http.fetch(url,headers(source,url),null,limit)
    private suspend fun json(source: CommentSource, url: String, body: JSONObject? = null): JSONObject {
        val response = if (source == CommentSource.Dandan) dandanRequest(url,body?.toString(),4*1024*1024)
        else http.fetch(url,headers(source,url),body?.toString(),4*1024*1024)
        val data = JSONObject(RepositoryInput.normalizeJson(response.toString(Charsets.UTF_8)))
        if (source == CommentSource.Dandan && !data.optBoolean("success",true))
            throw UserProblem("弹弹play 未返回结果，请核对本机凭据")
        return data
    }

    suspend fun search(term: String, sources: List<CommentSource>): CommentResults = withContext(Dispatchers.Default) {
        val query = term.trim()
        if (query.length !in 1..80 || query.any(Char::isISOControl) || query.contains("://"))
            throw UserProblem("请输入片名，或使用 BV、av、ss 编号")
        val jobs = sources.distinct().map { source -> async {
            try { Triple(source, lookup(source,query), "") }
            catch (ex: CancellationException) { throw ex }
            catch (ex: Exception) { Triple(source, emptyList(), ex.forUser()) }
        } }.awaitAll()
        val shows = jobs.flatMap { it.second }.filter { it.title.isNotBlank() }.distinctBy { it.source to it.id }
            .sortedByDescending { it.title.equals(query,true) }.take(32)
        CommentResults(shows,jobs.filter { it.third.isNotEmpty() }.associate { it.first to it.third })
    }
    private suspend fun lookup(source: CommentSource, query: String): List<CommentSeries> = when (source) {
        CommentSource.Aiyifan -> publicComments.searchIyf(query)
        CommentSource.Renren -> publicComments.searchRr(query)
        CommentSource.Iqiyi -> {
            val url = urlParams("https://search.video.iqiyi.com/o?if=html5&pageNum=1&pageSize=10","key" to query)
            json(source,url).getJSONObject("data").objects("docinfos").take(12).mapNotNull { item ->
                val album = item.optJSONObject("albumDocInfo") ?: return@mapNotNull null
                val key = album.text("albumId")
                val list = iqiyi(album.objects("videoinfos"))
                if (!numeric.matches(key) && list.isEmpty()) return@mapNotNull null
                CommentSeries(source,key.ifBlank { list.first().id },clean(album.text("albumTitle")),
                    CommentMetadata.year(album.text("releaseDate")),list,CommentKind.read(album.text("channelName")),album.optInt("totalNumber").takeIf { it in 1..9999 } ?: 0)
            }
        }
        CommentSource.Tencent -> {
            val req = JSONObject().put("version","25042201").put("clientType",1).put("filterValue","")
                .put("uuid",UUID.randomUUID().toString()).put("retry",0).put("query",query)
                .put("pagenum",0).put("isPrefetch",true).put("pagesize",12).put("queryFrom",0)
                .put("searchDatakey","").put("transInfo","").put("isneedQc",true).put("preQid","")
                .put("adClientInfo","").put("extraInfo",JSONObject().put("isNewMarkLabel","1").put("multi_terminal_pc","1"))
            // The normal list can contain just a MainNeed placeholder followed by short clips.
            // The complete covers are in areaBoxList, including alternate cuts of the same title.
            val data = json(source,SEARCH,req).getJSONObject("data")
            val featured = data.objects("areaBoxList").take(6).flatMap { it.objects("itemList").take(20) }
            val ordinary = data.optJSONObject("normalList")?.objects("itemList").orEmpty().take(32)
            (featured + ordinary).mapNotNull { item ->
                val card = item.optJSONObject("videoInfo") ?: return@mapNotNull null
                val cid = item.optJSONObject("doc")?.text("id")?.takeIf(id::matches) ?: return@mapNotNull null
                val list = card.objects("episodeSites").asSequence().map { site ->
                    site.objects("episodeInfoList").take(500).mapNotNull { tencent(it) }
                }.firstOrNull { it.isNotEmpty() }.orEmpty()
                if (list.isEmpty() && card.optJSONObject("videoDoc") != null && card.optJSONObject("coverDoc") == null)
                    return@mapNotNull null
                val label = clean(card.text("title"))
                if (extra.containsMatchIn(label)) return@mapNotNull null
                CommentSeries(source,cid,label,CommentMetadata.year(card.text("year")),list,CommentKind.read(card.text("typeName")+" "+card.text("type")),CommentMetadata.total(card.text("updateInfo")))
            }
        }
        CommentSource.Dandan -> json(source,urlParams("$DD/api/v2/search/episodes","anime" to query,"v2" to true))
            .objects("animes").take(20).mapNotNull { show ->
                val list = show.objects("episodes").take(500).mapNotNull { row ->
                    episode(row.text("episodeId").takeIf(numeric::matches),row.text("episodeTitle"))
                }
                if (list.isEmpty()) null else CommentSeries(source,show.text("animeId").ifBlank { list.first().id },
                    clean(show.text("animeTitle")),CommentMetadata.year(show.text("year")),list,CommentKind.read(show.text("typeDescription")))
            }
        CommentSource.Bili -> {
            if (!biliId.matches(query)) {
                val result=json(source,urlParams("$BILI/x/web-interface/search/all/v2","keyword" to query))
                if (result.optInt("code")!=0) throw UserProblem("公开搜索暂不可用，可手动输入节目编号")
                result.getJSONObject("data").objects("result").asSequence()
                    .filter { it.text("result_type") in setOf("media_bangumi","media_ft") }
                    .flatMap { section -> section.objects("data").asSequence().map { it to section.text("result_type") } }
                    .take(16).mapNotNull { (entry,section) ->
                        val season=entry.text("season_id").takeIf(numeric::matches) ?: return@mapNotNull null
                        CommentSeries(source,"ss"+season,clean(entry.text("title")),
                            CommentMetadata.biliYear(entry),emptyList(),CommentMetadata.biliKind(entry,section),
                            CommentMetadata.total(entry.text("index_show")))
                    }.toList()
            } else {
            val season = query.startsWith("ss")
            val url = when {
                season -> "$BILI/pgc/view/web/season?season_id=${query.drop(2)}"
                query.startsWith("av") -> "$BILI/x/web-interface/view?aid=${query.drop(2)}"
                else -> "$BILI/x/web-interface/view?bvid=$query"
            }
            val row = json(source,url).getJSONObject(if (season) "result" else "data")
            if (season && row.has("season_id") && row.text("season_id")!=query.drop(2)) throw UserProblem("弹幕节目已变化，请重新匹配")
            val list = row.objects(if (season) "episodes" else "pages").take(500).mapNotNull { ep ->
                if (extra.containsMatchIn(ep.text("badge"))) null else episode(ep.text("cid").takeIf(numeric::matches),
                    if (season) ep.text("title") + " " + ep.text("long_title") else ep.text("part"),ep.optInt("page"))?.copy(
                        durationMs = (if (season) ep.optLong("duration") else ep.optLong("duration") * 1000L).coerceIn(0L,86_400_000L))
            }
            val total=row.optInt("total").takeIf { it in 1..9999 } ?: if (row.optInt("is_finish")==1 ||
                row.optJSONObject("publish")?.optInt("is_finish")==1) list.size else 0
            listOf(CommentSeries(source,query,clean(row.text("title")),CommentMetadata.biliYear(row),list,
                CommentMetadata.biliKind(row),total))
            }
        }
    }

    private fun episode(key: String?, raw: String, order: Int = 0): CommentEpisode? {
        if (key == null || !id.matches(key)) return null
        val title = clean(raw)
        if (extra.containsMatchIn(title)) return null
        val n = order.takeIf { it in 1..9999 } ?: number(title)
        val label = if (n != null && (title.isBlank() || title.toIntOrNull() == n)) "第${n}集" else title.ifBlank { "正片" }
        return CommentEpisode(key,label,n)
    }
    private fun iqiyi(rows: List<JSONObject>) = rows.take(500).mapNotNull { row ->
        episode(row.text("tvId").takeIf(tv::matches),
            row.text("itemTitle").ifBlank { row.text("subTitle") }.ifBlank { row.text("shortTitle") }.ifBlank { row.text("name") },
            row.optInt("itemNumber",row.optInt("order")))
    }
    private fun tencent(row: JSONObject): CommentEpisode? {
        if (row.text("isTrailer") in setOf("true","1") || row.text("is_trailer") in setOf("true","1")) return null
        return episode(row.text("vid").ifBlank { row.text("id") },row.text("title").ifBlank { row.text("play_title") })
    }
    suspend fun forMatching(show: CommentSeries, preferred:Int?):CommentSeries? {
        if (show.source != CommentSource.Bili || !show.id.startsWith("ss") || show.embedded.isNotEmpty())
            return show.copy(embedded=episodes(show,preferred))
        val full=withContext(Dispatchers.Default) { lookup(show.source,show.id).singleOrNull() } ?: return null
        return full.copy(title=full.title.ifBlank { show.title },year=full.year.ifBlank { show.year },
            kind=full.kind.takeUnless { it==CommentKind.Unknown } ?: show.kind,
            total=full.total.takeIf { it>0 } ?: show.total)
    }

    suspend fun episodes(show: CommentSeries, preferred: Int?, all: Boolean = false): List<CommentEpisode> = withContext(Dispatchers.Default) {
        val known = show.embedded
        if (!all && (preferred != null && known.any { it.number == preferred } || preferred == null && known.isNotEmpty()))
            return@withContext known.distinctBy { it.id }
        val expanded = try {
            when (show.source) {
                CommentSource.Aiyifan -> publicComments.episodesIyf(show.id)
                CommentSource.Renren -> publicComments.episodesRr(show.id)
                CommentSource.Bili -> if (biliId.matches(show.id)) lookup(show.source,show.id).firstOrNull()?.embedded.orEmpty() else emptyList()
                CommentSource.Iqiyi -> {
                    if (!numeric.matches(show.id)) emptyList() else {
                        val url = "https://pcw-api.iqiyi.com/albums/album/avlistinfo?page=1&size=100&aid=${show.id}"
                        iqiyi(json(show.source,url).getJSONObject("data").objects("epsodelist"))
                    }
                }
                CommentSource.Tencent -> {
                    require(id.matches(show.id))
                    val args = JSONObject().put("req_from","web_vsite").put("page_id","vsite_episode_list")
                        .put("page_type","detail_operation").put("id_type","1").put("page_size","100")
                        .put("cid",show.id).put("vid","").put("lid","").put("page_num","")
                        .put("page_context","").put("detail_page_type","1")
                    val body = JSONObject().put("page_params",args).put("has_cache",1)
                    json(show.source,DETAIL,body).getJSONObject("data").objects("module_list_datas").asSequence()
                        .flatMap { it.objects("module_datas") }.flatMap { it.optJSONObject("item_data_lists")?.objects("item_datas").orEmpty() }
                        .take(500).mapNotNull { it.optJSONObject("item_params")?.let(::tencent) }.toList()
                }
                else -> emptyList()
            }
        } catch (ex: CancellationException) { throw ex }
        catch (ex: Exception) { if (all || known.isEmpty()) throw ex else emptyList() }
        (expanded + known).distinctBy { it.id }.take(500)
    }
}
