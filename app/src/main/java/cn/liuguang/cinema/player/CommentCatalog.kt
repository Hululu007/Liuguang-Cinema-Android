package cn.liuguang.cinema.player

import cn.liuguang.cinema.BuildConfig
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

internal enum class CommentSource(val label: String) {
    Iqiyi("爱奇艺"), Tencent("腾讯视频"), Bili("哔哩哔哩"), Dandan("弹弹play")
}
internal data class CommentEpisode(val id: String, val title: String, val number: Int?)
internal data class CommentSeries(val source: CommentSource, val id: String, val title: String,
    val year: String, val embedded: List<CommentEpisode>)
internal data class CommentMatch(val source: CommentSource, val episode: CommentEpisode, val title: String)
internal data class CommentResults(val shows: List<CommentSeries>, val failures: Map<CommentSource,String>) {
    val unavailable get() = failures.keys
}
internal fun interface CommentHttp {
    suspend fun fetch(url: String, headers: Map<String,String>, body: String?, limit: Int): ByteArray
}

/** User-initiated public lookups. No site login, episode URL, file hash or account identifier. */
internal class CommentCatalog(private val credentials: () -> String = { "" },
    private val http: CommentHttp = CommentHttp { url, headers, body, limit ->
        Net.read(url, headers, limit, publicOnly = true, method = if (body == null) "GET" else "POST",
            body = body?.toRequestBody("application/json".toMediaType()), timeoutSeconds = 7,
            follow = false, singleAttempt = body != null || headers.containsKey("X-Signature")).bytes
    }) {
    companion object {
        const val KEY = "comments.dandan"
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
        fun signature(app: String, timestamp: String, path: String, secret: String): String {
            val bytes = (app + timestamp + path + secret).toByteArray()
            return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes))
        }
    }

    private fun headers(source: CommentSource, url: String) = when (source) {
        CommentSource.Iqiyi -> mapOf("Referer" to "https://www.iqiyi.com/")
        CommentSource.Tencent -> mapOf("Origin" to "https://v.qq.com", "Referer" to "https://v.qq.com/")
        CommentSource.Bili -> mapOf("Referer" to "https://www.bilibili.com/")
        CommentSource.Dandan -> {
            require(url.startsWith("$DD/api/v2/"))
            val config = credentials().takeIf { it.isNotBlank() }?.let(::JSONObject)
                ?: throw UserProblem("请先在字幕与弹幕设置中填写弹弹play凭据")
            val app = config.text("app")
            val secret = config.text("secret")
            require(validAccount(app,secret))
            val seconds = (System.currentTimeMillis()/1000).toString()
            mapOf("X-AppId" to app,"X-Timestamp" to seconds,
                "X-Signature" to signature(app,seconds,url.removePrefix(DD).substringBefore('?'),secret),
                "User-Agent" to "LiuguangCinema/${BuildConfig.VERSION_NAME} (DanDanPlay-OpenAPI)")
        }
    }
    internal suspend fun bytes(source: CommentSource, url: String, limit: Int = 2*1024*1024) =
        http.fetch(url,headers(source,url),null,limit)
    private suspend fun json(source: CommentSource, url: String, body: JSONObject? = null): JSONObject {
        val response = http.fetch(url,headers(source,url),body?.toString(),4*1024*1024)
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
        CommentSource.Iqiyi -> {
            val url = urlParams("https://search.video.iqiyi.com/o?if=html5&pageNum=1&pageSize=10","key" to query)
            json(source,url).getJSONObject("data").objects("docinfos").take(12).mapNotNull { item ->
                val album = item.optJSONObject("albumDocInfo") ?: return@mapNotNull null
                val key = album.text("albumId")
                val list = iqiyi(album.objects("videoinfos"))
                if (!numeric.matches(key) && list.isEmpty()) return@mapNotNull null
                CommentSeries(source,key.ifBlank { list.first().id },clean(album.text("albumTitle")),
                    clean(album.text("releaseDate").take(4)),list)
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
                CommentSeries(source,cid,label,clean(card.text("year").take(4)).takeUnless { it == "0" }.orEmpty(),list)
            }
        }
        CommentSource.Dandan -> json(source,urlParams("$DD/api/v2/search/episodes","anime" to query,"v2" to true))
            .objects("animes").take(20).mapNotNull { show ->
                val list = show.objects("episodes").take(500).mapNotNull { row ->
                    episode(row.text("episodeId").takeIf(numeric::matches),row.text("episodeTitle"))
                }
                if (list.isEmpty()) null else CommentSeries(source,show.text("animeId").ifBlank { list.first().id },
                    clean(show.text("animeTitle")),clean(show.text("typeDescription")),list)
            }
        CommentSource.Bili -> {
            if (!biliId.matches(query)) throw UserProblem("请输入 BV、av 或 ss 编号")
            val season = query.startsWith("ss")
            val url = when {
                season -> "$BILI/pgc/view/web/season?season_id=${query.drop(2)}"
                query.startsWith("av") -> "$BILI/x/web-interface/view?aid=${query.drop(2)}"
                else -> "$BILI/x/web-interface/view?bvid=$query"
            }
            val row = json(source,url).getJSONObject(if (season) "result" else "data")
            val list = row.objects(if (season) "episodes" else "pages").take(500).mapNotNull { ep ->
                if (extra.containsMatchIn(ep.text("badge"))) null else episode(ep.text("cid").takeIf(numeric::matches),
                    if (season) ep.text("title") + " " + ep.text("long_title") else ep.text("part"),ep.optInt("page"))
            }
            listOf(CommentSeries(source,query,clean(row.text("title")),query,list))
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
    suspend fun episodes(show: CommentSeries, preferred: Int?, all: Boolean = false): List<CommentEpisode> = withContext(Dispatchers.Default) {
        val known = show.embedded
        if (!all && (preferred != null && known.any { it.number == preferred } || preferred == null && known.isNotEmpty()))
            return@withContext known.distinctBy { it.id }
        val expanded = try {
            when (show.source) {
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
