package cn.liuguang.cinema.player

import cn.liuguang.cinema.data.*
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/** Guest comment lookups only. No playback URL, account, device ID or persistent cookie is used.
 * Query parameters are taken from the current title and validated identifiers, never remote URLs. */
internal class PublicComments(private val http: CommentHttp) {
    private val identifier = Regex("[a-zA-Z0-9_-]{1,96}")
    private val referer = mapOf("Referer" to "https://www.iyf.tv/", "Origin" to "https://www.iyf.tv")
    private fun digest(value: String) = MessageDigest.getInstance("MD5").digest(value.toByteArray()).hex()
    private fun doc(data: ByteArray) = RepositoryInput.normalizeJson(data.toString(Charsets.UTF_8)).trim()
    private var iyfConfig: Pair<String,String>? = null

    private suspend fun iyf(path: String, vararg fields: Pair<String,String>): JSONObject {
        val config=iyfConfig ?: run {
            val page = http.fetch("https://www.iyf.tv/",
                referer+("User-Agent" to "LiuguangCinema/${cn.liuguang.cinema.BuildConfig.VERSION_NAME}"),null,3*1024*1024).toString(Charsets.UTF_8)
            fun part(pattern: String) = Regex(pattern).find(page)?.groupValues?.get(1)
                ?: throw UserProblem("爱壹帆公开目录暂时不可用")
            val id=part(""""pConfig"\s*:\s*\{\s*"publicKey"\s*:\s*"([^"\r\n]{1,256})"""")
            val nonce=part(""""privateKey"\s*:\s*\[\s*"([^"\r\n]{1,256})"""")
            (id to nonce).also { iyfConfig=it }
        }
        val query = fields.joinToString("&") { it.first+"="+it.second }
        val origin=if (path=="/v3/list/briefsearch") "https://rankv21.tripdata.app" else "https://m10.iyf.tv"
        val url=urlParams(origin+path,*fields,"vv" to digest(config.first+"&"+query.lowercase()+"&"+config.second),
            "pub" to config.first)
        return JSONObject(doc(http.fetch(url,referer,null,5*1024*1024))).getJSONObject("data")
    }

    private fun info(data: JSONObject): List<JSONObject> = data.optJSONObject("info")?.let { listOf(it) } ?: data.objects("info")

    private fun playList(data: JSONObject?): List<CommentEpisode> {
        val list=data?.opt("playList") ?: return emptyList()
        fun episode(key: String, value: JSONObject, index: Int): CommentEpisode? {
            if (!identifier.matches(key)) return null
            val name=CommentCatalog.clean(value.text("name"))
            val no=CommentCatalog.number(name) ?: value.optInt("id").takeIf { it in 1..9999 }
            return CommentEpisode(key,name.ifBlank { "第${no?:index}集" },no)
        }
        return when(list) {
            is JSONArray -> (0 until minOf(list.length(),500)).mapNotNull { i ->
                list.optJSONObject(i)?.let { episode(it.text("key"),it,i+1) }
            }
            is JSONObject -> list.keys().asSequence().take(500).mapIndexedNotNull { i,k ->
                list.optJSONObject(k)?.let { episode(k,it,i+1) }
            }.toList()
            else -> emptyList()
        }
    }

    suspend fun searchIyf(query: String): List<CommentSeries> {
        val body=iyf("/v3/list/briefsearch","tags" to query,"orderby" to "4","page" to "1","size" to "10",
            "desc" to "1","isserial" to "-1")
        return info(body).asSequence().flatMap { it.objects("result") }.take(24).mapNotNull {
            val key=it.text("contxt").ifBlank { it.text("key") }.takeIf(identifier::matches) ?: return@mapNotNull null
            CommentSeries(CommentSource.Aiyifan,key,CommentCatalog.clean(it.text("title")),it.text("postTime").take(4),
                playList(it.optJSONObject("languagesPlayList")))
        }.toList()
    }

    suspend fun episodesIyf(vid: String): List<CommentEpisode> {
        require(identifier.matches(vid))
        return playList(info(iyf("/v3/video/languagesplaylist","cinema" to "1","vid" to vid,"lsk" to "1",
            "taxis" to "0","cid" to "0,1,4,152")).firstOrNull())
    }

    private suspend fun commentsIyf(id: String): List<TimedText.Cue> {
        val key=info(iyf("/v3/video/play","cinema" to "1","id" to id,"a" to "0","lang" to "none","usersign" to "1",
            "region" to "GL.","device" to "0","isMasterSupport" to "1")).firstOrNull()?.text("uniqueKey")
            ?.takeIf(identifier::matches) ?: throw UserProblem("未找到本集弹幕")
        val data=iyf("/api/video/getBarrage","cinema" to "1","page" to "1","size" to "30000","uniqueKey" to key)
        return info(data).take(30000).mapNotNull { row ->
            val mode=when(row.optInt("position")) { 1 -> TimedText.Cue.TOP; 2 -> TimedText.Cue.BOTTOM; else -> TimedText.Cue.SCROLL }
            cue(row.optDouble("second"),row.text("color"),mode,row.text("contxt").ifBlank { row.text("content") })
        }
    }
    private fun cue(seconds: Double, color: String, mode: Int, raw: String): TimedText.Cue? {
        val text=CommentCatalog.clean(raw)
        if (!seconds.isFinite() || seconds !in 0.0..86400.0 || text.isBlank()) return null
        val rgb=if (color.startsWith('#') || color.startsWith("0x") || color.length==6 && color.any { !it.isDigit() })
            color.removePrefix("#").removePrefix("0x").toIntOrNull(16) else color.toIntOrNull()
        val ms=(seconds*1000).toLong()
        return TimedText.Cue(ms,ms+8000,text,(rgb ?: 0xffffff) or -0x1000000,mode)
    }

    private suspend fun rr(path: String, vararg fields: Pair<String,String>): String {
        val host=if (path.startsWith("/v1/produce/danmu/")) "https://static-dm.qwdjapp.com" else "https://api.gorafie.com"
        val time=System.currentTimeMillis().toString()
        // Same public checksum convention as RenrenDanmakuSource. No account or hardware headers.
        val canonical=path+"t"+time+fields.joinToString("") { it.first+it.second }
        val headers=mapOf("clientVersion" to "1.2.2","p" to "Android","clienttype" to "android_qwtv_RRSP",
            "pkt" to "rrmj","t" to time,"sign" to digest(canonical+"cf65GPholnICgyw1xbrpA79XVkizOdMq"),"et" to "2")
        return doc(http.fetch(urlParams(host+path,*fields),headers,null,5*1024*1024))
    }

    suspend fun searchRr(query: String) = JSONObject(rr("/qwtv/search","num" to "30","searchNext" to "",
        "searchWord" to query,"well" to "match")).objects("data").take(30).mapNotNull { row ->
        val id=row.text("id").takeIf(identifier::matches) ?: return@mapNotNull null
        CommentSeries(CommentSource.Renren,id,CommentCatalog.clean(row.text("title")),row.text("year").take(4),emptyList())
    }

    suspend fun episodesRr(id: String): List<CommentEpisode> {
        require(identifier.matches(id))
        val body=JSONObject(rr("/qwtv/drama/details","caption" to "0","clarity" to "HD","episodeId" to "",
            "hevcOpen" to "1","isAgeLimit" to "false","seriesId" to id)).getJSONObject("data")
        return body.objects("episodeList").take(500).mapNotNull { entry ->
            val key=entry.text("sid").takeIf(identifier::matches) ?: return@mapNotNull null
            val title=CommentCatalog.clean(entry.text("title"))
            val number=entry.optInt("episodeNo").takeIf { it>0 } ?: CommentCatalog.number(title)
            CommentEpisode(key,title.ifEmpty { number?.let { "第${it}集" } ?: "正片" },number)
        }
    }

    suspend fun comments(source: CommentSource, id: String): List<TimedText.Cue> {
        require(identifier.matches(id))
        if (source==CommentSource.Aiyifan) return commentsIyf(id)
        require(source==CommentSource.Renren)
        val body=rr("/v1/produce/danmu/EPISODE/$id")
        val array=if (body.startsWith('[')) JSONArray(body) else JSONObject(body).getJSONArray("data")
        return (0 until minOf(30000,array.length())).mapNotNull { i ->
            val row=array.optJSONObject(i) ?: return@mapNotNull null
            val fields=row.text("p").split(',',limit=8)
            if (fields.size<7) return@mapNotNull null
            cue(fields.first().toDoubleOrNull() ?: return@mapNotNull null,fields[3],TimedText.Cue.SCROLL,row.text("d"))
        }
    }
}
