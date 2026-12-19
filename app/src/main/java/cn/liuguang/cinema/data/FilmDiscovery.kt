package cn.liuguang.cinema.data

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

/** Discovery items are titles, never catalog IDs, play links or transferable authorizations. */
internal data class DiscoveryTitle(val title:String,val year:String,val rating:String,val id:String,val cover:String = "")

internal class FilmDiscovery(
    private val read:suspend (String)->String = { url ->
        Net.read(url,mapOf("Referer" to "https://movie.douban.com/"),limit=256*1024,
            publicOnly=true,timeoutSeconds=5,follow=false,singleAttempt=true).text()
    },
    private val clock:()->Long = { System.nanoTime()/1_000_000L }
) {
    private val gate = Mutex()
    private val throttle = Mutex()
    private var list = emptyList<DiscoveryTitle>()
    private var retryAt = Long.MIN_VALUE
    private var nextQuery = Long.MIN_VALUE

    suspend fun popular(retry: Boolean = false,allowed:()->Boolean = { true }):List<DiscoveryTitle> = gate.withLock {
        if (!allowed()) return@withLock emptyList()
        if (clock()>=retryAt || (retry && list.isEmpty())) {
            val rows = request { if (allowed()) parse(read(popularUrl),false) else emptyList() }
            currentCoroutineContext().ensureActive()
            if (!allowed()) return@withLock emptyList()
            if (rows.isNotEmpty()) list=rows
            retryAt=clock()+if(rows.isEmpty()) 90_000L else 6*3_600_000L
        }
        list
    }

    // Transient suggestions never leave a per-keyword cache behind.
    suspend fun hints(input:String,allowed:()->Boolean = { true }):List<DiscoveryTitle> {
        val term = input.trim()
        if(!canSuggest(term) || !allowed()) return emptyList()
        throttle.withLock {
            val now = clock()
            if(nextQuery>now) delay((nextQuery-now).coerceAtMost(900))
            nextQuery=clock()+900
        }
        return request {
            if (!allowed()) return@request emptyList()
            val url = "https://movie.douban.com/j/subject_suggest".toHttpUrl().newBuilder()
                .addQueryParameter("q",term).build().toString()
            parse(read(url),true)
        }
    }

    private suspend fun request(body:suspend () -> List<DiscoveryTitle>): List<DiscoveryTitle> {
        return try { withContext(Dispatchers.IO) { body() } }
        catch(e:CancellationException) { throw e }
        catch(_:Exception) { currentCoroutineContext().ensureActive(); emptyList() }
    }

    companion object {
        const val POPULAR="discovery.popular"
        const val SUGGEST="discovery.suggest"
        const val SITE_HINTS="discovery.siteHints"
        const val popularUrl = "https://movie.douban.com/j/search_subjects?type=movie&tag=%E7%83%AD%E9%97%A8&page_limit=24&page_start=0"
        private val digits=Regex("[1-9][0-9]{0,11}")
        private val years=Regex("(?:19|20)[0-9]{2}")
        private val titleCharacters=Regex("[\\p{L}\\p{N} ·、，。《》！：？!,.?（）()—-]{2,42}")
        fun canSuggest(text:String) = titleCharacters.matches(text) && text.any { it.isLetter() } &&
            !text.contains(Regex("[0-9]{7,}|[a-zA-Z0-9]{20,}")) &&
            !text.contains("www.",true) && !text.startsWith("http",true)
        fun searchPage(title:String):String =
            "https://www.douban.com/search".toHttpUrl().newBuilder().addQueryParameter("cat","1002")
                .addQueryParameter("q",title.trim().take(90)).build().toString()

        fun parse(json:String,suggestions:Boolean):List<DiscoveryTitle> {
            val rows = if(suggestions) JSONArray(json) else JSONObject(json).optJSONArray("subjects") ?: return emptyList()
            return (0 until minOf(rows.length(),40)).mapNotNull { n ->
                val row=rows.optJSONObject(n) ?: return@mapNotNull null
                if (suggestions && row.text("type") !in setOf("movie","tv")) return@mapNotNull null
                val id=row.text("id")
                val title=row.text("title").trim()
                if (!digits.matches(id) || title.length !in 1..80 || title.any(Char::isISOControl) ||
                    title.contains("://") || title.startsWith("magnet:",true)) return@mapNotNull null
                val address=row.text("url")
                if (address.isNotBlank()) {
                    val url=address.toHttpUrlOrNull() ?: return@mapNotNull null
                    if (!url.isHttps || url.host!="movie.douban.com" || url.port!=443 ||
                        url.pathSegments.filter(String::isNotEmpty)!=listOf("subject",id)) return@mapNotNull null
                }
                val year=row.text("year").takeIf(years::matches).orEmpty()
                val score=row.text("rate").takeIf { it.toDoubleOrNull()?.let { it in 0.1..10.0 }==true }.orEmpty()
                val rawCover = CoverArt.upgradeDoubanUrl(row.text("cover").ifBlank { row.text("img") })
                val cover = rawCover.takeIf { it.web() && Net.isPublicWeb(it) }.orEmpty()
                DiscoveryTitle(title,year,score,id,cover)
            }.distinctBy { it.id }.take(if(suggestions) 6 else 24)
        }
    }
}
