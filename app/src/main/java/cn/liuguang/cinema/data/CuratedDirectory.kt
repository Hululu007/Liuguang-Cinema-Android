package cn.liuguang.cinema.data

import java.util.Locale
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

/** Public title lists found in TVBox subscriptions. The card opens a work, never a made-up stream. */
internal class CuratedDirectory(private val get: suspend (String) -> String = { url ->
    Net.read(url,mapOf("Referer" to "https://movie.douban.com/"),512*1024,publicOnly=true,
        timeoutSeconds=9,follow=false).text()
}) {
    private val cache = linkedMapOf<String,Pair<Long,CatalogPage>>()
    private val gate = kotlinx.coroutines.sync.Semaphore(3)

    suspend fun query(site: Site, request: CatalogRequest, refresh: Boolean = false): CatalogPage {
        val url = when (request.op) {
            "home","category" -> {
                val section = if (request.op == "home") sections.first()
                    else sections.firstOrNull { it.key == request.value } ?: throw UserProblem("请重新选择片单分类")
                val tag = request.filters["tag"]?.takeIf { it in section.tags } ?: section.tags.first()
                val sort = request.filters["sort"]?.takeIf { it in sorts.keys } ?: "recommend"
                urlParams(root+"search_subjects","type" to section.kind,"tag" to tag,"page_limit" to size,
                    "page_start" to (request.page-1)*size,"sort" to sort)
            }
            "detail" -> {
                if (!digits.matches(request.value)) throw UserProblem("作品编号不正确，请刷新片单")
                urlParams(root+"subject_abstract","subject_id" to request.value)
            }
            "search" -> {
                if (request.page != 1) return CatalogPage(page=request.page,pages=request.page)
                if (!FilmDiscovery.canSuggest(request.value)) return CatalogPage()
                urlParams(root+"subject_suggest","q" to request.value)
            }
            else -> throw UserProblem("片单不支持此操作")
        }
        // Shared metadata only. Never cache the user's search terms or site-specific state here.
        val keep = request.op != "search"
        val now = System.nanoTime()
        val snapshot = synchronized(cache) {
            if (!refresh && keep) cache[url]?.takeIf { now-it.first in 0..180_000_000_000L }?.second else null
        }
        val result = snapshot ?: run {
            gate.acquire()
            try {
                val raw = get(url)
                currentCoroutineContext().ensureActive()
                val page = decode(raw,request)
                if (keep && page.films.isNotEmpty()) synchronized(cache) {
                    if (cache.size >= 48) cache.remove(cache.keys.first())
                    cache[url] = System.nanoTime() to page
                }
                page
            } finally { gate.release() }
        }
        return result.copy(films=result.films.map { it.copy(site=site.hash) })
    }

    private fun decode(raw: String, request: CatalogRequest): CatalogPage {
        val rows = when (request.op) {
            "search" -> JSONArray(raw)
            "detail" -> JSONArray().put(JSONObject(raw).getJSONObject("subject"))
            else -> JSONObject(raw).getJSONArray("subjects")
        }
        val films = rows.objects().take(48).mapNotNull { row ->
            if (request.op == "search" && row.text("type") !in setOf("movie","tv")) return@mapNotNull null
            val id = row.text("id").takeIf(digits::matches) ?: return@mapNotNull null
            val title = row.text("title").takeIf { it.length in 1..140 && it.none(Char::isISOControl) && "://" !in it }
                ?: return@mapNotNull null
            if (request.op=="detail" && id != request.value) return@mapNotNull null
            val art = row.text("cover").ifBlank { row.text("img") }.toHttpUrlOrNull()?.takeIf {
                it.isHttps && Net.publicTarget(it) && (it.host.domain("doubanio.com") || it.host.domain("douban.com"))
            }?.toString().orEmpty()
            val types = row.optJSONArray("types")?.strings().orEmpty()
            val note = row.text("episodes_info").ifBlank {
                (types.take(2) + row.text("duration")).filter(String::isNotEmpty).joinToString(" · ")
            }
            Film("",id,title,picture=art,remark=note,year=row.text("release_year").ifEmpty { row.text("year") }.take(4),
                area=row.text("region").take(32),score=row.text("rate").takeIf { it.toDoubleOrNull()?.let { n -> n in 0.1..10.0 } == true }.orEmpty(),
                actor=row.optJSONArray("actors")?.strings().orEmpty().take(12).joinToString(" / "),
                director=row.optJSONArray("directors")?.strings().orEmpty().take(5).joinToString(" / "),publicOnly=true)
        }.distinctBy { it.id }
        if (films.isEmpty() && (request.op=="home" || request.op=="detail"))
            throw UserProblem("片单暂未返回作品，请稍后重试")
        val more = request.op in setOf("home","category") && rows.length() >= size
        return CatalogPage(if (request.op=="home") categories else emptyList(),films,request.page,
            if (more) request.page+1 else request.page, if (request.op=="home") filters() else null)
    }

    companion object {
        // A declared JAR or extension owns its catalogue and refresh semantics. In
        // particular, Piandan/Doudou/Guard are not aliases for Douban's public lists.
        private val aliases = setOf("csp_douban","csp_douban2")
        fun supports(site: Site) = site.type == 3 && site.api.lowercase(Locale.ROOT) in aliases &&
            site.jar.isBlank() && (site.ext == null || site.ext == JSONObject.NULL || site.ext is String && site.ext.isBlank())
        private const val root = "https://movie.douban.com/j/"
        private const val size = 24
        private val digits = Regex("[1-9][0-9]{0,11}")
        private class Section(val key: String,val title: String,val kind: String,vararg val tags: String)
        private val sections = listOf(
            Section("hot","热门电影","movie","热门","最新","豆瓣高分","华语","欧美","韩国","日本"),
            Section("tv","热播剧集","tv","热门","国产剧","美剧","英剧","韩剧","日剧"),
            Section("show","综艺","tv","综艺","国内综艺","国外综艺"),
            Section("anime","动画","tv","日本动画","国产动画"),
            Section("doc","纪录片","tv","纪录片"),
            Section("classic","高分经典","movie","豆瓣高分","经典","冷门佳片"))
        private val categories = sections.map { Category(it.key,it.title) }
        private val sorts = linkedMapOf("recommend" to "热度","time" to "最新","rank" to "高分")
        private fun filters() = JSONObject().also { target ->
            for (section in sections) {
                val values = JSONArray()
                fun append(key: String,name: String,choices: Map<String,String>) {
                    val options = JSONArray()
                    choices.forEach { (value,label) -> options.put(JSONObject().put("n",label).put("v",value)) }
                    values.put(JSONObject().put("key",key).put("name",name).put("value",options))
                }
                if (section.tags.size > 1) append("tag","类型",section.tags.associateWith { it })
                append("sort","排序",sorts)
                target.put(section.key,values)
            }
        }
    }
}
