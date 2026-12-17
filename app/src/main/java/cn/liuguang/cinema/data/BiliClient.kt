package cn.liuguang.cinema.data

import kotlinx.coroutines.*
import org.json.JSONObject

object BiliClient {
    private const val api = "https://api.bilibili.com"
    private val referer = mapOf("Referer" to "https://www.bilibili.com/")
    data class Folder(val id: Long, val name: String)
    data class Profile(val id: Long,val name: String)
    data class Results(val items: List<Film>, val more: Boolean)
    internal fun data(doc: JSONObject): JSONObject {
        when(doc.optInt("code", -1)) {
            0 -> return doc.optJSONObject("data") ?: doc.optJSONObject("result") ?: throw UserProblem("未读取到哔哩哔哩数据")
            -101 -> throw UserProblem("哔哩哔哩登录已过期，请重新扫码")
            -352, -412 -> throw UserProblem("哔哩哔哩暂时限制访问，请稍后再试")
            -403, 53013 -> throw UserProblem("当前账号没有访问权限")
            else -> throw UserProblem("哔哩哔哩暂时无法提供此内容")
        }
    }
    private suspend fun get(store: Vault, path: String): JSONObject {
        val session = store.string("bili.session")
        val headers = if (session.isEmpty()) referer else referer + ("Cookie" to "SESSDATA=$session")
        val response = Net.read(api + path, headers, publicOnly = true)
        currentCoroutineContext().ensureActive()
        if (store.string("bili.session") != session) throw UserProblem("账号已切换，请重新打开")
        return data(JSONObject(response.text()))
    }
    internal fun saveLogin(store: Vault, result: LoginStep.Bili) {
        require(result.profile.id > 0 && result.session.isNotBlank())
        synchronized(store) {
            store.put("bili.profile",JSONObject().put("id",result.profile.id).put("name",result.profile.name))
            store.put("bili.session",result.session)
        }
    }
    fun profile(store: Vault): Profile? {
        if (store.string("bili.session").isEmpty()) return null
        val data = store.json("bili.profile")
        return Profile(data.optLong("id"),data.text("name")).takeIf { it.id > 0 }
    }
    suspend fun folders(store: Vault, profile: Profile): List<Folder> =
        get(store,"/x/v3/fav/folder/created/list-all?up_mid=${profile.id}").objects("list").map {
            Folder(it.optLong("id"), it.text("title"))
        }.filter { it.id > 0 && it.name.isNotBlank() }
    internal fun image(value: String) = when {
        value.startsWith("//") -> "https:$value"
        value.web() -> value.replaceFirst("http://","https://")
        else -> ""
    }
    suspend fun library(store: Vault, profile: Profile, tab: Int, folder: Long, keyword: String,
                        order: Int, page: Int): Results {
        val path = if (tab == 0) urlParams("$api/x/v3/fav/resource/list", "media_id" to folder,
            "pn" to page, "ps" to 20, "platform" to "web", "keyword" to keyword.ifBlank { null },
            "order" to listOf("mtime","pubtime","view")[order.coerceIn(0,2)])
        else urlParams("$api/x/space/bangumi/follow/list", "vmid" to profile.id, "type" to tab, "pn" to page,
            "ps" to 30, "follow_status" to order.takeIf { it in 1..3 })
        val doc = get(store, path.removePrefix(api))
        return parse(doc,tab,page)
    }
    fun parse(doc: JSONObject, tab: Int, page: Int): Results {
        val rows = doc.objects(if (tab == 0) "medias" else "list")
        val entries = rows.mapNotNull { row ->
            val id = if (tab == 0) row.text("bvid").ifBlank { row.text("bv_id") }.ifBlank { "av" + row.text("id") }
                else "ss" + row.text("season_id")
            val name = row.text("title")
            if (!id.matches(Regex("BV[a-zA-Z0-9]{10}|(?:av|ss)[0-9]{1,20}")) || name.isBlank()) return@mapNotNull null
            val label = if (tab == 0) row.optJSONObject("upper")?.text("name") else row.optJSONObject("new_ep")?.text("index_show")
            Film("bili", id, name, image(row.text("cover")), remark = label.orEmpty(), description = row.text("evaluate"),
                webPage = if (tab == 0) "https://www.bilibili.com/video/$id" else "https://www.bilibili.com/bangumi/play/$id")
        }
        return Results(entries, doc.optBoolean("has_more") || (tab != 0 && doc.optInt("total") > 30 * page))
    }
    internal fun detailPath(id: String) = when {
        id.matches(Regex("ss[0-9]+")) -> "/pgc/view/web/season?season_id=" + id.drop(2)
        id.matches(Regex("BV[a-zA-Z0-9]{10}")) -> "/x/web-interface/view?bvid=$id"
        id.matches(Regex("av[0-9]+")) -> "/x/web-interface/view?aid=" + id.drop(2)
        else -> throw UserProblem("无效的哔哩哔哩条目")
    }
    suspend fun detail(store: Vault, film: Film): Film =
        describe(film,get(store,detailPath(film.id)),film.id.startsWith("ss"))

    internal fun describe(film: Film, data: JSONObject, season:Boolean): Film {
        val episodes = data.objects(if (season) "episodes" else "pages").mapIndexedNotNull { i, row ->
            val aid = if (season) row.optLong("aid") else data.optLong("aid")
            val cid = row.optLong("cid")
            val ep = if (season) row.optLong("id") else 0
            if (aid <= 0 || cid <= 0 || season && ep <= 0) return@mapIndexedNotNull null
            val badge = row.text("badge").ifEmpty { row.optJSONObject("badge_info")?.text("text").orEmpty() }
            if (badge in setOf("预告","预告片","花絮","试看","PV")) return@mapIndexedNotNull null
            val label = if (season) listOf(row.text("title"),row.text("long_title"),badge).filter { it.isNotBlank() }.joinToString(" ")
                else row.text("part")
            Episode(label.ifBlank { "第 ${i + 1} 集" }, "bili:$aid:$cid:$ep")
        }.distinctBy { it.url }
        return film.copy(name = data.text("title",film.name), actor = data.optJSONObject("owner")?.text("name") ?: data.text("actors"),
            description = data.text(if (season) "evaluate" else "desc"), lines = if (episodes.isEmpty()) emptyList() else listOf(Line("哔哩哔哩",episodes)))
    }
    suspend fun resolve(store: Vault, play: Playback, personal: Boolean = true): Playback {
        val ref = play.currentLine.episodes[play.index].url.split(':')
        if (ref.size != 4 || ref.first() != "bili" || ref.drop(1).any { it.toLongOrNull() == null }) throw UserProblem("分集标识无效")
        val (_, aid, cid, ep) = ref
        val quality = store.string("bili.quality","80").toIntOrNull() ?: 80
        val path = if (ep == "0") "/x/player/playurl?avid=$aid" else "/pgc/player/web/playurl?ep_id=$ep"
        val address = "$path&cid=$cid&qn=$quality&fnval=1&fnver=0&fourk=0&platform=html5"
        val doc = if (personal) get(store,address) else data(JSONObject(Net.read(api + address,referer,publicOnly=true,follow=false).text()))
        val rows = doc.objects("durl")
        if (rows.size != 1 || doc.optBoolean("is_preview")) throw UserProblem("当前账号未获得完整直连地址，请到官方页面观看")
        val target = rows.first().text("url").replaceFirst("http://","https://")
        if (!target.web() || !target.startsWith("https://")) throw UserProblem("播放地址已失效，请重试")
        return play.copy(stream = target, resolvedIndex = play.index, headers = referer, danmaku =
            "$api/x/v1/dm/list.so?oid=$cid")
    }
}
