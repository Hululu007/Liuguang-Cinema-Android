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

internal class BiliVerificationNeeded : UserProblem(BiliDirectory.verification)

/** Local Bili directories use the active account only on official HTTPS APIs.
 * Public clients, imported metadata and paired devices always use guest requests. */
internal class BiliDirectory(private val read: suspend (String, Map<String,String>) -> String = { url, headers ->
    val response = if (BiliApi.official(url)) BiliApi.read(url,headers,3*1024*1024,9)
        else {
            require(headers.isEmpty())
            Net.read(url,limit=3*1024*1024,publicOnly=true,timeoutSeconds=9,follow=false)
        }
    response.catalogText(6*1024*1024)
}) {
    private data class Visitor(
        val cookie: String,
        val key: String,
        val until: Long,
        val userAgent: String = "",
        val verified: Boolean = false,
        val proof: Long = 0
    )
    internal class Credentials(
        val cookie: String,
        val buvid3: String,
        val buvid4: String,
        val key: String,
        val userAgent: String = ""
    )
    private data class PageEntry(val expiresAt: Long, val page: CatalogPage)
    private val gate = Mutex()
    // One official query can serve many local repository aliases. Remap the
    // site only when returning the page and keep paired callers in a guest scope.
    private val official = CatalogMemo()
    @Volatile private var visitor: Visitor? = null
    @Volatile private var lastVerified = 0L
    @Volatile private var publicVisitor: Visitor? = null
    private val epoch = java.util.concurrent.atomic.AtomicLong()
    private val pageCache = ConcurrentHashMap<String, PageEntry>()
    private val headers = mapOf("Referer" to "https://www.bilibili.com/","Origin" to "https://www.bilibili.com")

    @Synchronized fun clearSession() {
        epoch.incrementAndGet()
        visitor = null
        official.invalidate()
        pageCache.clear()
    }

    /** Ordinary cache clears keep a live verified visitor proof. Only a real
     * logout, privacy switch or session replacement calls clearSession(). */
    @Synchronized fun clearCache(keepVerification: Boolean = true) {
        if (keepVerification && currentProof() != null) {
            epoch.incrementAndGet()
            official.invalidate()
            pageCache.clear()
        } else clearSession()
        publicVisitor = null
        clearShared()
    }

    /** Reuse a live visitor/buvid ticket already held in memory for this vault. */
    @Synchronized internal fun cachedVisitor(): Credentials? {
        val now = System.nanoTime()
        val active = listOfNotNull(visitor,publicVisitor).firstOrNull {
            now < it.until && cookieValue(it.cookie,"buvid3") != null
        } ?: return null
        return Credentials(active.cookie,cookieValue(active.cookie,"buvid3").orEmpty(),
            cookieValue(active.cookie,"buvid4").orEmpty(),active.key,active.userAgent)
    }

    /** Accept only the official API's visitor/challenge state. A verification page
     * cannot sign into another account, export its profile or replace an app login. */
    private fun cleanCookie(raw: String, session: String): String {
        if (raw.length !in 1..16384 || raw.any(Char::isISOControl)) return ""
        val out = linkedMapOf<String, String>()
        for (part in raw.split(';')) {
            val trimmed = part.trim()
            val eq = trimmed.indexOf('=')
            if (eq <= 0) continue
            val name = trimmed.substring(0, eq).trim()
            val value = trimmed.substring(eq + 1).trim()
            if (name.equals("SESSDATA",true)) {
                if (value.isNotEmpty() && value != session) return ""
                continue
            }
            if (name !in visitorCookies || value.length !in 1..2048 ||
                value.any { it !in '!'..'~' || it == ';' }) continue
            if (out.put(name,value)?.let { it != value } == true) return ""
        }
        if (out.isEmpty()) return ""
        if (session.isNotEmpty()) out["SESSDATA"] = session
        return out.entries.joinToString("; ") { "${it.key}=${it.value}" }.takeIf { it.length <= 8192 }.orEmpty()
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
        return parseWbiKeyDoc(doc)
    }

    private suspend fun visit(allowVerified: Boolean = true, userSession: String = "") = gate.withLock {
        val now = System.nanoTime()
        val session = if (allowVerified && userSession.isNotBlank() &&
            userSession.none { it.isISOControl() || it == ';' || it.isWhitespace() }) userSession else ""
        val version = epoch.get()
        val cached = (if (allowVerified) visitor else publicVisitor)?.takeIf {
            now < it.until && cookieValue(it.cookie,"SESSDATA").orEmpty() == session &&
                (allowVerified || !it.verified)
        } ?: publicVisitor?.takeIf { session.isEmpty() && now < it.until && !it.verified }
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
            if (requiresVerification(spiDoc) || requiresVerification(navDoc)) throw BiliVerificationNeeded()
            val spi = spiDoc.optJSONObject("data")
            val code = spi?.text("b_3").orEmpty()
            if (!code.matches(Regex("[a-zA-Z0-9_-]{6,128}"))) throw UserProblem("哔哩哔哩暂未提供访客会话")
            val b4 = spi?.text("b_4").orEmpty().takeIf { it.matches(Regex("[a-zA-Z0-9_=-]{6,160}")) }.orEmpty()
            val baseCookie = if (b4.isNotEmpty()) "buvid3=$code; buvid4=$b4" else "buvid3=$code"
            val cookie = if (session.isNotEmpty()) "SESSDATA=$session; $baseCookie" else baseCookie
            val key = runCatching { parseWbiKey(navDoc) }.getOrElse { fetchWbiKey(cookie, "") }
            currentCoroutineContext().ensureActive()
            Visitor(cookie, key, now + 1_800_000_000_000L, verified = session.isNotEmpty()).also {
                if (epoch.get() != version) throw UserProblem("账号已变化，请重新打开")
                if (allowVerified) visitor = it
                if (!it.verified) publicVisitor = it
            }
        }
    }

    /** Never expose a validated local visitor to the public guest path, linked
     * devices or components. Callers must already have authorized the account. */
    private fun currentProof(): Visitor? =
        visitor?.takeIf { it.proof != 0L && System.nanoTime() < it.until }
    // A proof can expire without a write. Keep old bindings retired even after 0 → valid → expired.
    internal fun proofRevision() = currentProof()?.proof ?: -lastVerified
    internal fun verifiedCredentials(session: String): Credentials? {
        val active = currentProof()?.takeIf { cookieValue(it.cookie,"SESSDATA").orEmpty() == session } ?: return null
        return Credentials(active.cookie,cookieValue(active.cookie,"buvid3").orEmpty(),
            cookieValue(active.cookie,"buvid4").orEmpty(),active.key,active.userAgent)
    }

    private fun localHeaders(session: String, guest: Boolean): Map<String,String> {
        if (guest) return headers
        val verified = verifiedCredentials(session)
        if (verified != null) return headers + mapOf("Cookie" to verified.cookie,"User-Agent" to verified.userAgent)
        return if (session.isEmpty()) headers else headers + ("Cookie" to "SESSDATA=$session")
    }

    /** Called by the host only after checking a live per-component grant. */
    internal suspend fun componentVisitor(session: String): Credentials {
        require(session.isNotBlank() && session.length <= 4096 && session.none { it !in '!'..'~' || it == ';' })
        val active = visit(userSession=session)
        check(cookieValue(active.cookie,"SESSDATA") == session)
        return Credentials(active.cookie,cookieValue(active.cookie,"buvid3").orEmpty(),
            cookieValue(active.cookie,"buvid4").orEmpty(),active.key,active.userAgent)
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

    /** The active account may differ from the new candidate. Validate the
     * candidate without modifying this directory, even on success. */
    internal suspend fun checkLogin(raw: String, agent: String, session: String, syncProof: String): LoginStep.Bili? {
        if (session.length !in 1..4096 || session.any { it !in '!'..'~' || it == ';' }) return null
        val cookie = cleanCookie(raw,session).takeIf(String::isNotEmpty) ?: return null
        val ua = agent.trim().takeIf { it.length in 1..512 && it.all { c -> c in ' '..'~' } } ?: return null
        val doc = JSONObject(read("$api/x/web-interface/nav",headers + mapOf("Cookie" to cookie,"User-Agent" to ua)))
        if (requiresVerification(doc)) return null
        val data = BiliClient.data(doc)
        if (!data.optBoolean("isLogin") || data.optLong("mid") <= 0) return null
        val profile = BiliClient.parseNavProfile(data)
        val visitor = runCatching {
            Credentials(cookie,cookieValue(cookie,"buvid3").orEmpty(),cookieValue(cookie,"buvid4").orEmpty(),
                parseWbiKey(doc),ua)
        }.getOrNull()?.takeIf { it.buvid3.isNotBlank() }
        return LoginStep.Bili(profile,session,syncProof,visitor)
    }

    /** Install only after the vault has committed the corresponding login. */
    @Synchronized internal fun acceptLogin(result: LoginStep.Bili) {
        val candidate = result.visitor ?: run {
            // Older QR callers may not attach a visitor. Reuse the guest buvid
            // ticket already held in memory so the new session is not challenged.
            val existing = cachedVisitor() ?: return
            loginVisitor(result.session,existing.cookie,
                existing.userAgent.ifBlank { BiliClient.BROWSER_UA },null,existing) ?: return
        }
        if (cookieValue(candidate.cookie,"SESSDATA") != result.session) return
        lastVerified = epoch.incrementAndGet()
        visitor = Visitor(candidate.cookie,candidate.key,System.nanoTime()+1_800_000_000_000L,
            candidate.userAgent,verified=true,proof=lastVerified)
        official.invalidate()
        pageCache.clear()
    }

    /** Captures cookies from the in-app official Bilibili verification WebView, validates
     * them live against Bilibili's WBI API, and stores them in memory only. */
    suspend fun completeVerification(rawCookie: String, userAgent: String, sampleQuery: String = "",
                                     accountSession: String = "", video: String = "",
                                     current: () -> Boolean = { true }): Boolean {
        if (!current() || accountSession.length > 4096 ||
            accountSession.any { it !in '!'..'~' || it == ';' }) return false
        val version = epoch.get()
        val sanitized = cleanCookie(rawCookie,accountSession)
        if (sanitized.isEmpty()) return false
        val ua = userAgent.trim().takeIf { it.length in 1..512 && it.all { c -> c in ' '..'~' } } ?: return false
        val hasBuvid = cookieValue(sanitized,"buvid3") != null
        val effectiveCookie = if (hasBuvid) sanitized else {
            val spi = try { JSONObject(read("$api/x/frontend/finger/spi", headers)).optJSONObject("data") }
                catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { return false }
            val b3 = spi?.text("b_3").orEmpty().takeIf { it.matches(Regex("[a-zA-Z0-9_-]{6,128}")) }.orEmpty()
            if (b3.isNotEmpty()) "$sanitized; buvid3=$b3" else return false
        }
        if (!current()) return false
        val key = try { fetchWbiKey(effectiveCookie, ua) } catch (e: CancellationException) { throw e } catch (_: Exception) { return false }
        val candidate = Visitor(effectiveCookie, key, System.nanoTime() + 1_800_000_000_000L, ua, verified = true)
        val probe = sampleQuery.trim().take(128).ifEmpty { "纪录片" }
        val owner = uploader.matchEntire(probe)?.groupValues?.get(1)
        val path = if (owner != null) "/x/space/wbi/arc/search" else "/x/web-interface/wbi/search/type"
        val args = if (owner != null) mapOf("mid" to owner, "pn" to "1", "ps" to "10")
        else mapOf("search_type" to "video", "keyword" to probe, "page" to "1", "order" to "totalrank", "duration" to "0")
        val ok = try {
            if (!current()) return false
            val id = video.takeIf { it.isNotEmpty() }?.let { canonical(it) ?: return false }
            val url = if (id != null) api + BiliClient.detailPath(id)
                else "$api$path?" + webQuery(key,args,System.currentTimeMillis()/1000)
            val data = BiliClient.data(JSONObject(read(url,headersFor(candidate))))
            when {
                id != null && id.startsWith("av") -> data.text("aid") == id.drop(2)
                id != null && id.startsWith("ss") -> data.text("season_id") == id.drop(2)
                id != null -> data.text("bvid") == id
                owner != null -> data.optJSONObject("list")?.optJSONArray("vlist") != null
                else -> data.optJSONArray("result") != null || data.optInt("numResults",-1) == 0
            }
        } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
        if (!ok) return false
        gate.withLock {
            currentCoroutineContext().ensureActive()
            if (!current()) return false
            synchronized(this) {
                // Do not enter the vault from inside this lock. Account changes
                // advance the epoch while holding the vault, including A → B → A.
                if (version != epoch.get()) return false
                lastVerified = epoch.incrementAndGet()
                visitor = candidate.copy(proof=lastVerified)
                official.invalidate()
                pageCache.clear()
            }
        }
        return true
    }

    private suspend fun lookup(request: CatalogRequest, linked: Boolean, userSession: String,
                               kind: String = "video"): CatalogPage {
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
            query = mapOf("search_type" to kind,"keyword" to keyword,"page" to page,
                "order" to (request.filters["order"]?.takeIf { it in orders } ?: "totalrank"),
                "duration" to (request.filters["duration"]?.takeIf { it in setOf("0","1","2","3","4") } ?: "0"))
        }
        val guest = visit(allowVerified = !linked, userSession = if (linked) "" else userSession)
        val doc = JSONObject(read("$api$path?"+webQuery(guest.key,query,System.currentTimeMillis()/1000),
            headersFor(guest)))
        val statusCode = doc.optInt("code")
        if (requiresVerification(doc)) {
            gate.withLock {
                if (visitor === guest) visitor = null
                if (publicVisitor === guest) publicVisitor = null
            }
            throw BiliVerificationNeeded()
        }
        if (statusCode in setOf(-403,-101,-400)) gate.withLock {
            if (visitor === guest) visitor = null
            if (publicVisitor === guest) publicVisitor = null
        }
        val data = BiliClient.data(doc)
        if (owner == null && !data.has("result") && data.optInt("numResults",-1) != 0) throw UserProblem("哔哩哔哩未返回搜索结果，请稍后再试")
        val rows = if (owner == null) data.objects("result") else data.optJSONObject("list")?.objects("vlist").orEmpty()
        val pages = if (owner == null) data.optInt("numPages") else
            ((data.optJSONObject("page")?.optInt("count") ?: 0)+29)/30
        val items = if (kind == "video") videos(rows) else seasons(rows)
        return CatalogPage(films=items,page=request.page,pages=maxOf(pages,request.page))
    }

    private fun seasons(rows: List<JSONObject>): List<Film> = rows.take(80).mapNotNull { row ->
        val id = canonical("ss" + row.text("season_id")) ?: return@mapNotNull null
        val title = Jsoup.parseBodyFragment(row.text("title").ifBlank { row.text("org_title") }.take(1024)).text()
        if (title.isEmpty()) return@mapNotNull null
        Film("",id,title,BiliClient.image(row.text("cover").ifBlank { row.text("pic") }),
            remark=row.text("index_show").ifBlank { row.text("season_type_name") },
            actor=row.text("cv"),description=row.text("desc").take(2048),
            webPage=officialPage(id),publicOnly=true)
    }.distinctBy { it.id }

    private suspend fun search(request: CatalogRequest, guest: Boolean, session: String,
                               version: Long, includeSeasons: Boolean, reload: Boolean): CatalogPage = coroutineScope {
        val kinds = if (includeSeasons) listOf("media_bangumi","media_ft","video") else listOf("video")
        val scope = "bili|$guest|${session.sha256()}"
        val results = kinds.map { kind -> async {
            try {
                Result.success(official.read(CatalogMemo.Key("$scope|$kind",version,request),reload) {
                    lookup(request,guest,session,kind)
                })
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { Result.failure(e) }
        } }.awaitAll()
        val pages = results.mapNotNull { it.getOrNull() }
        val films = pages.flatMap { it.films }.distinctBy { it.id }
        if (films.isEmpty()) {
            val failures = results.mapNotNull { it.exceptionOrNull() }
            (failures.firstOrNull { it is BiliVerificationNeeded } ?: failures.firstOrNull())?.let { throw it }
        }
        CatalogPage(films=films,page=request.page,pages=pages.maxOfOrNull { it.pages } ?: request.page)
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

    /** This page is built into the player. Reuse the official directory
     * reader, but give results the same identity as personal library items. */
    suspend fun discover(request: CatalogRequest, privateMode: Boolean, userSession: String, reload: Boolean = false): CatalogPage {
        if (request.op == "detail") {
            val id = request.value
            val endpoint = api+BiliClient.detailPath(id)
            val session = userSession.takeIf { !privateMode && it.length in 1..4096 &&
                it.none { c -> c.isISOControl() || c == ';' || c.isWhitespace() } }.orEmpty()
            val official = localHeaders(session,privateMode)
            val data = BiliClient.data(JSONObject(read(endpoint,official)))
            currentCoroutineContext().ensureActive()
            val page = if (id.startsWith("ep")) "https://www.bilibili.com/bangumi/play/$id" else officialPage(id)
            return CatalogPage(films=listOf(BiliClient.officialDetail(Film("bili",id,id,webPage=page),data)))
        }
        val all = request.filters["scope"] != "video"
        val site = Site("builtin","bili","哔哩哔哩",3,if (all) "csp_BiliYs" else "csp_Bili")
        val page = query(site,request,linked=privateMode,userSession=if (privateMode) "" else userSession,reload=reload)
        return page.copy(films=page.films.map { it.copy(site="bili") })
    }

    suspend fun query(site: Site, request: CatalogRequest, linked: Boolean = false, userSession: String = "",
                      reload: Boolean = false): CatalogPage {
        val guestOnly = linked || site.fromPeer
        val session = userSession.takeIf { !guestOnly && it.length in 1..4096 &&
            it.none { c -> c.isISOControl() || c == ';' || c.isWhitespace() } }.orEmpty()
        val detailHeaders = localHeaders(session,guestOnly)
        val version = epoch.get()
        val cacheKey = when {
            request.op == "home" || request.op == "detail" ||
                request.op == "category" && (request.value == popular || request.value in ranks) ->
                "${site.hash}|$guestOnly|${session.sha256()}|${request.op}|${request.page}|${request.value}|$version"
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
                request.op == "category" && request.value in ranks -> {
                    val rid = ranks.getValue(request.value)
                    val feed = BiliClient.data(JSONObject(read("$api/x/web-interface/ranking/v2?rid=$rid&type=all",detailHeaders)))
                    CatalogPage(films=videos(feed.objects("list")))
                }
                request.op == "search" -> search(request,guestOnly,session,version,searchesSeasons(site),reload)
                else -> lookup(request, guestOnly, session)
            }
            "detail" -> {
                val page = BiliWebPage.parse(request.value)
                val id = page?.id ?: canonical(request.value) ?: throw UserProblem("请重新选择哔哩哔哩视频")
                val data = BiliClient.data(JSONObject(read(api + BiliClient.detailPath(id),detailHeaders)))
                if (id.startsWith("BV") && data.text("bvid") != id ||
                    id.startsWith("av") && data.text("aid") != id.drop(2) ||
                    id.startsWith("ss") && data.text("season_id") != id.drop(2))
                    throw UserProblem("网站返回了其他作品，请刷新片单")
                val film = Film(site.hash,request.value,data.text("title"),BiliClient.image(data.text("pic").ifEmpty { data.text("cover") }),
                    webPage=page?.address ?: officialPage(id),publicOnly=true)
                val result = BiliClient.describe(film,data,page?.season ?: id.startsWith("ss"))
                if (page == null) CatalogPage(films=listOf(result)) else {
                    val ref = page.episode(data)
                    val episode = result.lines.singleOrNull()?.episodes?.singleOrNull { it.url == ref }
                        ?: throw UserProblem("哔哩哔哩没有返回此分集的正片")
                    CatalogPage(films=listOf(result.copy(lines=listOf(Line("哔哩哔哩",listOf(episode))))))
                }
            }
            else -> throw UserProblem("不支持此目录操作")
        }
        val result = if (cacheKey == null) load() else cached(cacheKey,reload,version) { load() }
        currentCoroutineContext().ensureActive()
        if (epoch.get() != version) throw UserProblem("哔哩哔哩账号已变化，请重试")
        return result.copy(films=result.films.map { it.copy(site=site.hash) })
    }

    private suspend fun cached(key: String,reload: Boolean,version: Long,load: suspend () -> CatalogPage): CatalogPage {
        val now = System.nanoTime() / 1_000_000
        if (reload) pageCache.remove(key)
        pageCache[key]?.let {
            if (it.expiresAt > now) return it.page
            pageCache.remove(key, it)
        }
        val fresh = load()
        currentCoroutineContext().ensureActive()
        if (version != epoch.get()) throw UserProblem("哔哩哔哩账号已变化，请重试")
        if (pageCache.size >= 128) pageCache.clear()
        val item = PageEntry(now + PAGE_CACHE_TTL_MS, fresh)
        if (reload) pageCache[key] = item else pageCache.putIfAbsent(key,item)
        return fresh
    }

    companion object {
        const val verification = "哔哩哔哩需要在官方页面完成验证"
        private val visitorCookies = setOf("buvid3","buvid4","buvid_fp","buvid_fp_plain","bili_ticket",
            "bili_ticket_expires","b_nut","_uuid","b_lsid","bili_voucher","gaia_vtoken")
        internal fun parseWbiKeyDoc(doc: JSONObject): String {
            if (requiresVerification(doc)) throw BiliVerificationNeeded()
            val data = doc.optJSONObject("data") ?: doc.optJSONObject("result")
            val pair = data?.optJSONObject("wbi_img") ?: throw UserProblem("暂时不能读取哔哩哔哩搜索参数")
            fun image(name: String) = pair.text(name).toHttpUrlOrNull()?.pathSegments?.lastOrNull()?.substringBeforeLast('.').orEmpty()
            val key = image("img_url") + image("sub_url")
            if (!key.matches(Regex("[a-zA-Z0-9]{64}"))) throw UserProblem("哔哩哔哩搜索参数无效")
            return key
        }
        internal fun requiresVerification(doc: JSONObject): Boolean {
            val code = doc.optInt("code",-1)
            if (code == -352 || code == -412) return true
            // Gateways may wrap a challenge with an apparent expired-login code.
            // Only an explicit, non-empty voucher in the envelope is a signal.
            return listOf(doc,doc.optJSONObject("data"),doc.optJSONObject("result"))
                .any { (it?.opt("v_voucher") as? String)?.isNotBlank() == true }
        }
        private const val PAGE_CACHE_TTL_MS = 90_000L
        private val shared = BiliDirectory()
        internal suspend fun sharedCredentials(): Credentials = shared.credentials()
    internal fun clearShared() = shared.clearSession()
    internal fun reusableVisitor(): Credentials? {
        if (CinemaData.ready) {
            runCatching { CinemaData.catalog.biliDirectory().cachedVisitor() }.getOrNull()?.let { return it }
        }
        return runCatching { shared.cachedVisitor() }.getOrNull()
    }

    /** Build the verified visitor for a fresh QR login from the login response's
     * own visitor cookies, reusing an existing buvid/bili_ticket when present.
     * Never copies SESSDATA, csrf or an unrelated cookie into the proof. */
    internal fun loginVisitor(session: String, rawCookie: String, userAgent: String,
                              nav: JSONObject? = null, reuse: Credentials? = null): Credentials? {
        if (session.length !in 1..4096 || session.any { it !in '!'..'~' || it == ';' }) return null
        val agent = userAgent.trim().takeIf { it.length in 1..512 && it.all { c -> c in ' '..'~' } } ?: return null
        val fields = linkedMapOf<String,String>()
        fun collect(raw: String?) {
            if (raw.isNullOrBlank()) return
            for (part in raw.split(';')) {
                val trimmed = part.trim()
                val eq = trimmed.indexOf('=')
                if (eq <= 0) continue
                val name = trimmed.substring(0,eq).trim()
                val value = trimmed.substring(eq + 1).trim()
                if (name !in visitorCookies || value.length !in 1..2048 ||
                    value.any { it !in '!'..'~' || it == ';' }) continue
                fields[name] = value
            }
        }
        collect(reuse?.cookie)
        collect(rawCookie)
        val buvid3 = fields["buvid3"]?.takeIf { it.matches(Regex("[a-zA-Z0-9_-]{6,128}")) } ?: return null
        val buvid4 = fields["buvid4"]?.takeIf { it.matches(Regex("[a-zA-Z0-9_=-]{6,160}")) }.orEmpty()
        val ordered = linkedMapOf<String,String>()
        ordered["SESSDATA"] = session
        fields.forEach { (name,value) -> if (!name.equals("SESSDATA",true)) ordered[name] = value }
        val cookie = ordered.entries.joinToString("; ") { "${it.key}=${it.value}" }
            .takeIf { it.length <= 8192 } ?: return null
        val key = nav?.let { runCatching { parseWbiKeyDoc(it) }.getOrNull() }
            ?: reuse?.key?.takeIf { it.matches(Regex("[a-zA-Z0-9]{64}")) }
            ?: return null
        return Credentials(cookie,buvid3,buvid4,key,agent)
    }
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
        private val regions = mapOf(1 to "动画",3 to "音乐",4 to "游戏",36 to "知识",188 to "科技",160 to "生活")
        private val ranks = regions.keys.associateBy { "$ranked-$it" } + (ranked to 0)
        val discovery = feeds + regions.map { Category("$ranked-${it.key}",it.value+"榜") }
        internal fun verificationVideo(value: String): String =
            canonical(value)?.takeIf { value == it } ?: BiliWebPage.parse(value)?.id?.takeIf { video.matches(it) }.orEmpty()
        fun verificationUrl(query: String, video: String = ""): String {
            if (video.isNotEmpty()) return officialPage(requireNotNull(canonical(video)))
            val owner = uploader.matchEntire(query)?.groupValues?.get(1)
            return if (owner != null) "https://space.bilibili.com/$owner/video"
                else urlParams("https://search.bilibili.com/video","keyword" to query.take(128))
        }

        private const val api = "https://api.bilibili.com"
        private val seasonApis = setOf("csp_biliys","csp_biliysguard","csp_hbbiliyscat","csp_biliysamns")
        private val names = setOf("csp_bili","csp_biliguard","csp_biliamns","csp_bilicat","csp_bilibili") + seasonApis
        private val defaults = listOf("纪录片","电影解说","动漫","音乐","美食","旅行","科技","知识").map { Category(it,it) }
        private val orders = setOf("totalrank","click","pubdate","dm","stow","scores")
        private val uploader = Regex("""([1-9]\d{0,18})/\{pg\}""")
        private val video = Regex("BV[A-Za-z0-9]{10}|(?:av|ss)[1-9][0-9]{0,18}")
        internal fun searchesSeasons(site: Site) = site.type == 3 && site.api.lowercase() in seasonApis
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
