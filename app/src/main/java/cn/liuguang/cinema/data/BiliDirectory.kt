package cn.liuguang.cinema.data

import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import org.jsoup.Jsoup

/** The public Bili directory is separate from the user's signed-in library.
 * No repository cookie, playback credential or paired-device token is used here. */
internal class BiliDirectory(private val read: suspend (String, Map<String,String>) -> String = { url, headers ->
    Net.read(url, headers, 3*1024*1024, publicOnly=true, timeoutSeconds=9, follow=false).catalogText(6*1024*1024)
}) {
    private data class Visitor(
        val cookie: String,
        val key: String,
        val until: Long,
        val userAgent: String = "",
        val verified: Boolean = false
    )
    internal data class Credentials(
        val cookie: String,
        val buvid3: String,
        val buvid4: String,
        val key: String,
        val userAgent: String = ""
    )
    private data class PageEntry(val expiresAt: Long, val page: CatalogPage)
    private val gate = Mutex()
    private var visitor: Visitor? = null
    private val pageCache = ConcurrentHashMap<String, PageEntry>()
    private val headers = mapOf("Referer" to "https://www.bilibili.com/","Origin" to "https://www.bilibili.com")

    fun clearSession() {
        visitor = null
        pageCache.clear()
    }

    fun clearCache() {
        visitor = null
        pageCache.clear()
        clearShared()
    }

    private fun cleanCookie(raw: String): String {
        val out = linkedMapOf<String, String>()
        for (part in raw.split(';')) {
            val trimmed = part.trim()
            val eq = trimmed.indexOf('=')
            if (eq <= 0) continue
            val name = trimmed.substring(0, eq).trim()
            val value = trimmed.substring(eq + 1).trim()
            if (name.matches(Regex("[A-Za-z0-9_.-]{1,64}")) &&
                value.length in 1..1024 && value.none { it.isISOControl() || it == ';' }) {
                out[name] = value
            }
        }
        return out.entries.take(32).joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun headersFor(guest: Visitor?): Map<String, String> = buildMap {
        putAll(headers)
        if (guest != null) {
            if (guest.cookie.isNotEmpty()) put("Cookie", guest.cookie)
            if (guest.userAgent.isNotEmpty()) put("User-Agent", guest.userAgent)
        }
    }

    private suspend fun fetchWbiKey(cookie: String, userAgent: String): String {
        val reqHeaders = buildMap {
            putAll(headers)
            if (cookie.isNotEmpty()) put("Cookie", cookie)
            if (userAgent.isNotEmpty()) put("User-Agent", userAgent)
        }
        return parseWbiKey(JSONObject(read("$api/x/web-interface/nav", reqHeaders)))
    }

    private fun parseWbiKey(doc: JSONObject): String {
        val data = doc.optJSONObject("data") ?: doc.optJSONObject("result")
        val pair = data?.optJSONObject("wbi_img") ?: throw UserProblem("暂时不能读取哔哩哔哩搜索参数")
        fun image(name: String) = pair.text(name).toHttpUrlOrNull()?.pathSegments?.lastOrNull()?.substringBeforeLast('.').orEmpty()
        val key = image("img_url") + image("sub_url")
        if (!key.matches(Regex("[a-zA-Z0-9]{64}"))) throw UserProblem("哔哩哔哩搜索参数无效")
        return key
    }

    private suspend fun visit(allowVerified: Boolean = true, userSession: String = "") = gate.withLock {
        val now = System.nanoTime()
        val session = if (allowVerified && userSession.isNotBlank() &&
            userSession.none { it.isISOControl() || it == ';' || it.isWhitespace() }) userSession else ""
        val cached = visitor?.takeIf { now < it.until && (allowVerified || !it.verified) &&
            (session.isEmpty() || it.cookie.contains("SESSDATA=$session")) }
        cached ?: run {
            val navHeaders = buildMap {
                putAll(headers)
                if (session.isNotEmpty()) put("Cookie", "SESSDATA=$session")
            }
            // buvid3 and the WBI keys are independent: fetch both endpoints concurrently.
            val (spiDoc, navDoc) = coroutineScope {
                val spi = async { JSONObject(read("$api/x/frontend/finger/spi", headers)) }
                val nav = async { JSONObject(read("$api/x/web-interface/nav", navHeaders)) }
                spi.await() to nav.await()
            }
            val spi = spiDoc.optJSONObject("data")
            val code = spi?.text("b_3").orEmpty()
            if (!code.matches(Regex("[a-zA-Z0-9_-]{6,128}"))) throw UserProblem("哔哩哔哩暂未提供访客会话")
            val b4 = spi?.text("b_4").orEmpty().takeIf { it.matches(Regex("[a-zA-Z0-9_=-]{6,160}")) }.orEmpty()
            val baseCookie = if (b4.isNotEmpty()) "buvid3=$code; buvid4=$b4" else "buvid3=$code"
            val cookie = if (session.isNotEmpty()) "SESSDATA=$session; $baseCookie" else baseCookie
            val key = runCatching { parseWbiKey(navDoc) }.getOrElse { fetchWbiKey(cookie, "") }
            currentCoroutineContext().ensureActive()
            Visitor(cookie, key, now + 1_800_000_000_000L, verified = session.isNotEmpty()).also {
                if (allowVerified || visitor?.verified != true) visitor = it
            }
        }
    }

    /** Shared public visitor cookie (buvid3/buvid4) and WBI signing key. */
    internal suspend fun credentials(): Credentials {
        val guest = visit(allowVerified = false)
        return Credentials(
            cookie = guest.cookie,
            buvid3 = cookieValue(guest.cookie, "buvid3").orEmpty(),
            buvid4 = cookieValue(guest.cookie, "buvid4").orEmpty(),
            key = guest.key,
            userAgent = guest.userAgent
        )
    }

    internal suspend fun buvid3(): String = credentials().buvid3

    internal suspend fun wbiKey(): String = credentials().key

    /** Captures cookies from the in-app official Bilibili verification WebView, validates
     * them live against Bilibili's WBI API, and stores them in memory only. */
    suspend fun completeVerification(rawCookie: String, userAgent: String, sampleQuery: String = ""): Boolean {
        val sanitized = cleanCookie(rawCookie)
        if (sanitized.isEmpty()) return false
        val ua = userAgent.trim().take(320).takeIf { it.none(Char::isISOControl) }.orEmpty()
        val hasBuvid = sanitized.contains("buvid3=", ignoreCase = true)
        val effectiveCookie = if (hasBuvid) sanitized else {
            val spi = runCatching { JSONObject(read("$api/x/frontend/finger/spi", headers)).optJSONObject("data") }.getOrNull()
            val b3 = spi?.text("b_3").orEmpty().takeIf { it.matches(Regex("[a-zA-Z0-9_-]{6,128}")) }.orEmpty()
            if (b3.isNotEmpty()) "$sanitized; buvid3=$b3" else sanitized
        }
        val key = try { fetchWbiKey(effectiveCookie, ua) } catch (e: CancellationException) { throw e } catch (_: Exception) { return false }
        val candidate = Visitor(effectiveCookie, key, System.nanoTime() + 1_800_000_000_000L, ua, verified = true)
        val probe = sampleQuery.trim().take(128).ifEmpty { "纪录片" }
        val owner = uploader.matchEntire(probe)?.groupValues?.get(1)
        val path = if (owner != null) "/x/space/wbi/arc/search" else "/x/web-interface/wbi/search/type"
        val args = if (owner != null) mapOf("mid" to owner, "pn" to "1", "ps" to "10")
        else mapOf("search_type" to "video", "keyword" to probe, "page" to "1", "order" to "totalrank", "duration" to "0")
        val ok = try {
            val doc = JSONObject(read("$api$path?" + webQuery(key, args, System.currentTimeMillis() / 1000), headersFor(candidate)))
            val code = doc.optInt("code", -1)
            val voucher = doc.optJSONObject("data")?.text("v_voucher").orEmpty()
            code == 0 && voucher.isEmpty()
        } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
        if (!ok) return false
        gate.withLock { visitor = candidate }
        return true
    }

    private suspend fun lookup(request: CatalogRequest, linked: Boolean, userSession: String = ""): CatalogPage {
        val owner = if (request.op == "category") uploader.matchEntire(request.value)?.groupValues?.get(1) else null
        val page = request.page.toString()
        val path: String
        val query: Map<String,String>
        if (owner != null) {
            path = "/x/space/wbi/arc/search"
            query = mapOf("mid" to owner,"pn" to page,"ps" to "30")
        } else {
            path = "/x/web-interface/wbi/search/type"
            val topic = request.filters["tid"] ?: request.filters["type"] ?: request.filters["tag"]
            val keyword = listOfNotNull(request.value,topic).joinToString(" ").trim().take(128)
            if (keyword.isEmpty()) throw UserProblem("请输入搜索内容")
            query = mapOf("search_type" to "video","keyword" to keyword,"page" to page,
                "order" to (request.filters["order"]?.takeIf { it in orders } ?: "totalrank"),
                "duration" to (request.filters["duration"]?.takeIf { it in setOf("0","1","2","3","4") } ?: "0"))
        }
        val guest = visit(allowVerified = !linked, userSession = if (linked) "" else userSession)
        val doc = JSONObject(read("$api$path?"+webQuery(guest.key,query,System.currentTimeMillis()/1000),
            headersFor(guest)))
        val statusCode = doc.optInt("code")
        if (!doc.optJSONObject("data")?.text("v_voucher").isNullOrEmpty() || statusCode in setOf(-352, -412)) {
            gate.withLock { if (visitor === guest) visitor = null }
            throw UserProblem(verification)
        }
        if (statusCode in setOf(-403,-101,-400)) gate.withLock {
            if (visitor === guest) visitor = null
        }
        val data = BiliClient.data(doc)
        if (owner == null && !data.has("result") && data.optInt("numResults",-1) != 0) throw UserProblem("哔哩哔哩未返回搜索结果，请稍后再试")
        val rows = if (owner == null) data.objects("result") else data.optJSONObject("list")?.objects("vlist").orEmpty()
        val pages = if (owner == null) data.optInt("numPages") else
            ((data.optJSONObject("page")?.optInt("count") ?: 0)+29)/30
        return CatalogPage(films=videos(rows),page=request.page,pages=maxOf(pages,request.page))
    }

    private fun videos(rows: List<JSONObject>): List<Film> = rows.take(120).mapNotNull { row ->
        val id = canonical(row.text("bvid").ifEmpty { row.text("aid") }.ifEmpty { row.text("vod_id") }) ?: return@mapNotNull null
        val title = Jsoup.parseBodyFragment(row.text("title").ifBlank { row.text("vod_name") }.take(1024)).text()
        if (title.isBlank()) return@mapNotNull null
        val picture = BiliClient.image(row.text("pic").ifEmpty { row.text("vod_pic") })
        val actor = row.optJSONObject("owner")?.text("name") ?: row.text("author")
        Film("",id,title,picture,remark=actor.ifEmpty { row.text("vod_remarks") },actor=actor,
            description=row.text("desc").ifBlank { row.text("description") }.take(2048),
            webPage=officialPage(id),publicOnly=true)
    }.distinctBy { it.id }

    private suspend fun channels(site: Site): CatalogPage {
        val objectExt = site.ext as? JSONObject
        val descriptor = objectExt?.opt("json") ?: site.ext
        val doc = when {
            descriptor is JSONObject -> descriptor
            descriptor is String && descriptor.trim().startsWith('{') -> JSONObject(RepositoryInput.normalizeJson(descriptor))
            descriptor is String && Net.isPublicWeb(descriptor) ->
                JSONObject(RepositoryInput.normalizeJson(read(descriptor,emptyMap())))
            else -> JSONObject()
        }
        val classes = doc.objects("class").mapNotNull {
            val id = it.text("type_id")
            val name = it.text("type_name")
            if (id.isBlank() || id.length > 128 || id.equals("peizhi",true) || name.isBlank()) null
            else Category(id,name.take(64))
        }.distinctBy { it.id }.take(180)
        val names = site.categories + objectExt?.text("n").orEmpty().split('#','&').filter { it.isNotBlank() }
        val categories = classes.ifEmpty { names.filter { it.length in 2..80 }.map { Category(it,it) } }.ifEmpty { defaults }
        return CatalogPage(categories,videos(doc.objects("list")), filters=doc.optJSONObject("filters"))
    }

    suspend fun query(site: Site, request: CatalogRequest, linked: Boolean = false, userSession: String = ""): CatalogPage {
        val session = if (linked || site.fromPeer) "" else userSession
        val detailHeaders = if (session.isNotBlank() && session.none { it.isISOControl() || it == ';' || it.isWhitespace() })
            headers + ("Cookie" to "SESSDATA=$session") else headers
        val cacheKey = when {
            request.op == "home" -> "home|${site.hash}|${linked}|${session.hashCode()}"
            request.op == "category" && request.value == popular -> "popular|${site.hash}|${request.page}|${linked}|${session.hashCode()}"
            request.op == "category" && request.value == ranked -> "ranking|${site.hash}|${linked}|${session.hashCode()}"
            request.op == "detail" -> "detail|${site.hash}|${request.value}|${linked}|${session.hashCode()}"
            else -> null
        }
        suspend fun load(): CatalogPage = when (request.op) {
            "home" -> {
                val raw = try { channels(site) }
                catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { CatalogPage(categories=defaults) }
                val list = raw.copy(categories=(feeds+raw.categories).distinctBy { it.id })
                if (list.films.isNotEmpty()) list else {
                    val feed = BiliClient.data(JSONObject(read("$api/x/web-interface/popular?ps=20&pn=1",detailHeaders)))
                    list.copy(films=videos(feed.objects("list")))
                }
            }
            "category","search" -> when {
                request.op == "category" && request.value == popular -> {
                    val feed = BiliClient.data(JSONObject(read("$api/x/web-interface/popular?ps=20&pn=${request.page}",detailHeaders)))
                    val rows = videos(feed.objects("list"))
                    CatalogPage(films=rows,page=request.page,
                        pages=if (feed.optBoolean("no_more") || rows.isEmpty()) request.page else request.page+1)
                }
                request.op == "category" && request.value == ranked -> {
                    val feed = BiliClient.data(JSONObject(read("$api/x/web-interface/ranking/v2?rid=0&type=all",detailHeaders)))
                    CatalogPage(films=videos(feed.objects("list")))
                }
                else -> lookup(request, linked, session)
            }
            "detail" -> {
                val id = canonical(request.value) ?: throw UserProblem("请重新选择哔哩哔哩视频")
                val data = BiliClient.data(JSONObject(read(api + BiliClient.detailPath(id),detailHeaders)))
                if (id.startsWith("BV") && data.text("bvid") != id ||
                    id.startsWith("av") && data.text("aid") != id.drop(2) ||
                    id.startsWith("ss") && data.text("season_id") != id.drop(2))
                    throw UserProblem("网站返回了其他作品，请刷新片单")
                val film = Film(site.hash,request.value,data.text("title"),BiliClient.image(data.text("pic").ifEmpty { data.text("cover") }),
                    webPage=officialPage(id),publicOnly=true)
                CatalogPage(films=listOf(BiliClient.describe(film,data,id.startsWith("ss"))))
            }
            else -> throw UserProblem("不支持此目录操作")
        }
        val result = if (cacheKey == null) load() else cached(cacheKey) { load() }
        return result.copy(films=result.films.map { it.copy(site=site.hash) })
    }

    private suspend fun cached(key: String, load: suspend () -> CatalogPage): CatalogPage {
        val now = System.currentTimeMillis()
        pageCache[key]?.let {
            if (it.expiresAt > now) return it.page
            pageCache.remove(key, it)
        }
        val fresh = load()
        if (pageCache.size >= 128) pageCache.clear()
        pageCache[key] = PageEntry(now + PAGE_CACHE_TTL_MS, fresh)
        return fresh
    }

    companion object {
        const val verification = "哔哩哔哩需要在官方页面验证后搜索"
        private const val PAGE_CACHE_TTL_MS = 90_000L
        private val shared = BiliDirectory()
        internal suspend fun sharedCredentials(): Credentials = shared.credentials()
        internal fun clearShared() = shared.clearSession()
        internal fun cookieValue(raw: String, name: String): String? {
            if (raw.isBlank()) return null
            for (part in raw.split(';')) {
                val trimmed = part.trim()
                val eq = trimmed.indexOf('=')
                if (eq <= 0) continue
                if (trimmed.substring(0, eq).trim().equals(name, ignoreCase = true)) {
                    return trimmed.substring(eq + 1).trim().takeIf { it.isNotEmpty() }
                }
            }
            return null
        }
        private const val popular = "lg-public-popular"
        private const val ranked = "lg-public-ranking"
        private val feeds = listOf(Category(popular,"热门视频"),Category(ranked,"全站排行"))
        fun verificationUrl(query: String): String {
            val owner = uploader.matchEntire(query)?.groupValues?.get(1)
            return if (owner != null) "https://space.bilibili.com/$owner/video"
                else urlParams("https://search.bilibili.com/video","keyword" to query.take(128))
        }

        private const val api = "https://api.bilibili.com"
        private val names = setOf("csp_bili","csp_biliguard","csp_biliamns","csp_biliys","csp_biliysguard","csp_bilicat","csp_bilibili")
        private val defaults = listOf("纪录片","电影解说","动漫","音乐","美食","旅行","科技","知识").map { Category(it,it) }
        private val orders = setOf("totalrank","click","pubdate","dm","stow","scores")
        private val uploader = Regex("""([1-9]\d{0,18})/\{pg\}""")
        private val video = Regex("BV[A-Za-z0-9]{10}|(?:av|ss)[1-9][0-9]{0,18}")
        fun supports(site: Site) = site.type == 3 && site.api.lowercase() in names
        private fun officialPage(id:String) = if (id.startsWith("ss")) "https://www.bilibili.com/bangumi/play/$id"
            else "https://www.bilibili.com/video/$id"
        private fun canonical(raw: String): String? {
            val id = raw.substringBefore('@').let { if (it.toLongOrNull()!=null) "av$it" else it }
            return id.takeIf(video::matches)
        }

        // Same public web query format as BilibiliWebQuery.cs on Windows.
        private val order = intArrayOf(46,47,18,2,53,8,23,32,15,50,10,31,58,3,45,35,27,43,5,49,33,9,42,19,29,28,14,39,12,38,41,13)
        internal fun webQuery(key: String, args: Map<String,String>, seconds: Long): String {
            val mix = order.joinToString("") { key[it].toString() }
            val query = (args + ("wts" to seconds.toString())).toSortedMap().entries.joinToString("&") { (k,v) ->
                val text = v.filterNot { it in "!'()*" }
                k + "=" + URLEncoder.encode(text,"UTF-8").replace("+","%20").replace("%7E","~")
            }
            return query + "&w_rid=" + MessageDigest.getInstance("MD5").digest((query+mix).toByteArray()).hex()
        }
    }
}
