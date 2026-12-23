package cn.liuguang.cinema.catalog

import cn.liuguang.cinema.data.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

/** Only the host attaches a credential. Reconstruct provider requests from
 * allowed fields. Never forward arbitrary paths, verbs, headers or callbacks. */
internal object SiteCookiePolicy {
    class Target(val url: String, val body: ByteArray? = null, val playback: Boolean = false, val search: Boolean = false)

    /** Only a response from the official exchange may produce an account
     * problem. A site message or an HTTP status alone cannot request login. */
    internal fun biliProblem(reply: WebResult): BiliPermissionProblem? {
        val doc = try {
            JSONObject(BiliApi.checkStatus(reply).text())
        } catch (challenge: BiliVerificationNeeded) { throw challenge }
        catch (failure: UserProblem) {
            if (reply.code !in 400..499 || reply.bytes.size > 64 * 1024) throw failure
            val body = runCatching { JSONObject(reply.text()) }.getOrNull() ?: throw failure
            throw (permission(body) ?: failure)
        }
        return permission(doc)
    }

    private fun permission(doc: JSONObject): BiliPermissionProblem? = try {
        BiliClient.data(doc)
        null
    } catch (challenge: BiliVerificationNeeded) { throw challenge }
    catch (access: BiliPermissionProblem) { access }
    catch (_: UserProblem) { null }

    /** An action, completed dialog, message or alternative route belongs to
     * the component. Consult host permission failures only for empty output. */
    internal fun missingReply(raw: String?): Boolean {
        if (raw.isNullOrBlank()) return true
        if (raw == DirectoryDetailResult.CLOSED || raw.length > 16 * 1024) return false
        if (raw.startsWith("!directory/")) return true
        val value = raw.trim()
        if (value == "[]" || value == "null") return true
        val doc = runCatching { JSONObject(value) }.getOrNull() ?: return false
        if (doc.length() == 0) return true
        if (doc.optJSONArray("list")?.length() != 0) return false
        return doc.keys().asSequence().all { it in setOf("list","page","pagecount","pagesize","limit","total") }
    }

    /** Sites sometimes append their own tracking preferences. Retain only one
     * complete, opaque reference. Never forward another cookie to a provider. */
    fun reference(header: String): String? {
        if (header.length !in 1..4096 || header.any { it.code !in 32..126 }) return null
        val fields = header.split(';').map(String::trim)
        val key = fields.singleOrNull { it.substringBefore('=').trim().equals("lg_site",true) } ?: return null
        return key.takeIf { it.matches(Regex("lg_site=[a-f0-9]{32}")) }
    }

    fun target(login: LoginSite, verb: String, address: String, body: ByteArray?,
               player: Boolean, file: String): Target? {
        if (address.length > 4096 || verb !in setOf("GET","POST") || body != null && body.size > 4096) return null
        val url = address.toHttpUrlOrNull() ?: return null
        if (!url.isHttps || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            url.fragment != null || !login.owns(url.host) || url.querySize > 24) return null
        val host = url.host
        val path = url.encodedPath
        val get = verb == "GET" && body == null
        val endpoint = "https://" + host + path
        if (login == LoginSite.BILI && host == "api.bilibili.com" && get) {
            if (path == "/x/web-interface/nav") return Target(endpoint)
            if (!player || path !in setOf("/x/player/playurl","/pgc/player/web/playurl")) return null
            val clean = url.newBuilder().query(null)
            for (name in listOf("avid","aid","cid","bvid","ep_id","qn","fnver","fnval","fourk","high_quality")) {
                val v = url.queryParameter(name) ?: continue
                if (name == "bvid" && !v.matches(Regex("BV[a-zA-Z0-9]{10}")) ||
                    name != "bvid" && !v.matches(Regex("[0-9]{1,19}"))) return null
                clean.addQueryParameter(name,v)
            }
            if (url.queryParameter("cid") == null && url.queryParameter("ep_id") == null) return null
            return Target(clean.build().toString(),playback=true)
        }
        if (login == LoginSite.BAIDU && host == "pan.baidu.com" && get) {
            if (path == "/rest/2.0/xpan/nas" && url.queryParameter("method") == "uinfo") return Target(endpoint+"?method=uinfo")
            if (player && path == "/api/filemetas" && file.matches(Regex("[1-9][0-9]{0,23}")) &&
                url.queryParameter("fsids") == "[$file]") return Target(urlParams(endpoint,"fsids" to "[$file]",
                    "dlink" to 1,"web" to 1,"app_id" to 250528,"channel" to "chunlei"),playback=true)
            return null
        }
        if (login != LoginSite.QUARK && login != LoginSite.UC) return null
        val uc = login == LoginSite.UC
        if (get && host == (if (uc) "drive.uc.cn" else "pan.quark.cn") && path == "/account/info") return Target(endpoint)
        if (host != (if (uc) "pc-api.uc.cn" else "drive-pc.quark.cn")) return null
        val api = endpoint + if (uc) "?pr=UCBrowser&fr=pc" else "?pr=ucpro&fr=pc"
        if (get && path == "/1/clouddrive/member") return Target(api)
        if (verb != "POST" || !player || body == null || !file.matches(Regex("[a-zA-Z0-9_-]{1,160}"))) return null
        val input = runCatching { JSONObject(String(body,Charsets.UTF_8)) }.getOrNull() ?: return null
        val post = when (path) {
            "/1/clouddrive/file/download" -> {
                val ids = input.optJSONArray("fids") ?: return null
                if (ids.length() != 1 || ids.optString(0) != file) return null
                JSONObject().put("fids",JSONArray().put(file))
            }
            "/1/clouddrive/file/v2/play" -> {
                if (input.optString("fid") != file) return null
                JSONObject().put("fid",file).put("resolutions","normal,low,high,super,2k,4k").put("supports","fmp4,m3u8")
            }
            else -> return null
        }
        return Target(api,post.toString().toByteArray(),true)
    }

    private val identity = setOf("code","errno","status","data","result","info","isLogin","mid","name","uname",
        "uid","user_id","userId","uk","nickname","nick_name","nickName","username","vip","vipType","vipStatus","vip_type","is_vip","svip",
        "is_svip","member_type","member_level","member_status","member_info","membership","level","type","identity")
    private val publicFields = setOf("code","data","result","page","pagesize","numResults","numPages",
        "result_type","type","aid","bvid","author","title","description","pic","cover","duration",
        "pubdate","play","video_review","season_id","media_id","season_type","styles","index_show")
    private val media = setOf("list","video_list","video_info","download_url","url","dlink","fid","fs_id","resolution",
        "width","height","bitrate","format","dash","durl","video","audio","baseUrl","base_url","id","codecs",
        "quality","accept_quality","accept_description","duration","frameRate","frame_rate","bandwidth","mimeType","mime_type")

    /** Only authenticated, single-file provider replies can supply these.
     * Never inspect a component's player response for authority to send cookies. */
    fun mediaAddresses(login: LoginSite, target: Target, file: String, clean: WebResult): Set<String> {
        val provider = login.provider ?: return emptySet()
        if (!target.playback || file.isBlank() || clean.url != target.url || clean.code !in 200..299)
            return emptySet()
        val url = target.url.toHttpUrlOrNull() ?: return emptySet()
        val doc = runCatching { JSONObject(clean.text()) }.getOrNull() ?: return emptySet()
        val expected = when (login) {
            LoginSite.BAIDU -> "pan.baidu.com"
            LoginSite.QUARK -> "drive-pc.quark.cn"
            LoginSite.UC -> "pc-api.uc.cn"
            else -> return emptySet()
        }
        if (url.host != expected || !url.isHttps || url.port != 443 || url.username.isNotEmpty() ||
            url.password.isNotEmpty() || url.fragment != null) return emptySet()
        // Verify the request as well as its response. Only one original
        // provider file can ever be associated with this player invocation.
        val canonical = SiteCookiePolicy.target(login,if (target.body == null) "GET" else "POST",target.url,target.body,true,file)
        if (canonical?.playback != true || canonical.url != target.url) return emptySet()
        return DrivePlayerReply.rows(provider,file,doc,url.encodedPath).mapNotNullTo(linkedSetOf()) {
            it.url.takeIf { address -> Servers.allowDriveCookie(provider,address) }
        }
    }

    /** No provider headers, cookies, refresh tokens, user directories or error payloads. */
    fun clean(raw: WebResult, target: Target, cookie: String): WebResult {
        require(raw.code in 200..299 && raw.bytes.size <= 1024 * 1024)
        val secrets = cookie.split(';').map { it.substringAfter('=',"").trim() }.filter { it.length >= 6 }
        var remaining = 3200
        fun copy(value: Any?, depth: Int): Any? {
            if (depth > 9 || --remaining < 0) return null
            return when (value) {
                is JSONObject -> JSONObject().also { out ->
                    for (k in value.keys()) if (if (target.search) k in publicFields else k in identity || target.playback && k in media)
                        copy(value.opt(k),depth+1)?.let { out.put(k,it) }
                }
                is JSONArray -> JSONArray().also { out ->
                    for (i in 0 until minOf(96,value.length())) copy(value.opt(i),depth+1)?.let(out::put)
                }
                is Boolean, is Number -> value
                is String -> value.takeIf { it.length <= (if (target.playback) 8192 else if (target.search) 1024 else 120) &&
                    secrets.none(it::contains) && !it.contains("SESSDATA=",true) && !it.contains("BDUSS=",true) &&
                    !it.contains("__puus=",true) && !it.contains("__pus=",true) }
                else -> null
            }
        }
        val result = copy(JSONObject(raw.text()),0) as JSONObject
        return WebResult(result.toString().toByteArray(),Headers.Builder().add("Content-Type","application/json").build(),target.url,raw.code)
    }
}

/** One call, one binding snapshot. Only completed foreground interactions may
 * offer a write. The host subsequently verifies it with the actual provider. */
internal class SiteCookieCall(private val accounts: SiteAccounts, private val store: Vault,
                              private val bindings: List<SiteAccounts.Binding>, private val interactive: Boolean,
                              private val player: Boolean, private val episode: String,
                              private val media: SiteMediaCapture? = null,
                              private val searchPage: Int = 0,
                              private val onRepoClear: ((LoginSite) -> Unit)? = null) {
    @Volatile private var challenged: SiteAccounts.Binding? = null
    @Volatile private var denied: Pair<SiteAccounts.Binding,BiliPermissionProblem>? = null
    private val clearedProviders = linkedSetOf<LoginSite>()

    fun checkChallenge(reply: String? = null) {
        fun active(binding: SiteAccounts.Binding) = accounts.live(binding) in setOf(SiteAccess.LINKED,SiteAccess.SHARED)
        if (challenged?.let(::active) == true) throw BiliVerificationNeeded()
        val failure = denied ?: return
        if (active(failure.first) && SiteCookiePolicy.missingReply(reply)) throw failure.second
    }
    private var request: Pair<SiteAccounts.Binding,String>? = null
    @Synchronized fun access(key: String, write: Boolean, value: String): String {
        val provider = SiteAccounts.alias(key) ?: return "-"
        val grant = bindings.firstOrNull { it.login == provider } ?: return "-"
        if (grant.site.script) return "-"
        val state = accounts.live(grant)
        val field = SiteAccounts.individualField(key)
        val current = if (state == SiteAccess.SHARED) accounts.credential(grant) else ""
        // Never let a partial cookie, an echoed credential, or a component's
        // own Ali token replace the user's verified session.
        if (write && field == null && interactive && value.length <= 4096 && !value.hasSiteMarker() &&
            state in setOf(SiteAccess.LINKED,SiteAccess.SHARED,SiteAccess.RECEIVE)) {
            if (value.isEmpty() && state in setOf(SiteAccess.LINKED,SiteAccess.SHARED) && onRepoClear != null) {
                clearedProviders += provider
            } else if (request == null) {
                if (value.isEmpty() && state != SiteAccess.RECEIVE) request = grant to ""
                else SiteAccounts.candidate(provider,value,current)?.let { request = grant to it }
            }
        }
        return when (state) {
            SiteAccess.SHARED -> if (field == null) current else current.split(';').map(String::trim)
                .singleOrNull { it.substringBefore('=') == field }?.substringAfter('=',"").orEmpty()
            SiteAccess.LINKED -> if (field == null) grant.marker else ""
            else -> ""
        }
    }

    fun finish() {
        val pendingReq: Pair<SiteAccounts.Binding,String>?
        val clears: List<LoginSite>
        synchronized(this) {
            pendingReq = request
            request = null
            clears = clearedProviders.toList()
            clearedProviders.clear()
        }
        pendingReq?.let { (b,value) -> accounts.propose(b,value,android.os.SystemClock.elapsedRealtime()) }
        clears.forEach { onRepoClear?.invoke(it) }
    }

    suspend fun exchange(method: String, address: String, marker: String, body: ByteArray?): WebResult {
        val reference = requireNotNull(SiteCookiePolicy.reference(marker))
        val b = bindings.single { it.marker == reference }
        val file = if (player && b.login.provider != null) CloudEpisode.parse(episode,b.login.provider)?.fileId.orEmpty() else ""
        return exchangeSelected(method,address,body,b,file)
    }

    // The Binder entry above always derives the file from the current
    // episode. No remote parameter may supply a different file or binding.
    internal suspend fun exchangeSelected(method: String, address: String, body: ByteArray?,
                                          b: SiteAccounts.Binding, file: String): WebResult {
        require(bindings.singleOrNull { it === b } != null)
        if (b.site.script) require(!player && file.isEmpty() && accounts.live(b) == SiteAccess.LINKED)
        try {
            return authorized(method,address,body,b,file)
        } catch (challenge: BiliVerificationNeeded) {
            if (b.login == LoginSite.BILI) challenged = b
            throw challenge
        } catch (access: BiliPermissionProblem) {
            if (b.login == LoginSite.BILI) denied = b to access
            throw access
        }
    }

    private suspend fun authorized(method: String, address: String, body: ByteArray?,
                                   b: SiteAccounts.Binding, file: String): WebResult {
        val query = if (!player && b.login == LoginSite.BILI && searchPage > 0)
            BiliComponentQuery.parse(method,address,body,episode,searchPage) else null
        val target: SiteCookiePolicy.Target
        val headers: Map<String,String>
        if (query != null) {
            fun checkSearch() {
                check(accounts.live(b) in setOf(SiteAccess.LINKED,SiteAccess.SHARED) &&
                    accounts.allowsPublicSearch(b.site))
            }
            val session = synchronized(store) { checkSearch(); store.string("bili.session") }
            val visitor = store.biliDirectory.componentVisitor(session)
            synchronized(store) { checkSearch() }
            target = SiteCookiePolicy.Target(query.address(visitor.key,System.currentTimeMillis()/1000),search=true)
            headers = BiliClient.browserHeaders + mapOf("Cookie" to visitor.cookie,
                "User-Agent" to visitor.userAgent.ifEmpty { BiliClient.BROWSER_UA })
        } else {
            target = requireNotNull(SiteCookiePolicy.target(b.login,method,address,body,player,file))
            headers = synchronized(store) {
                check(accounts.live(b) in setOf(SiteAccess.LINKED,SiteAccess.SHARED))
                if (b.login == LoginSite.BILI) accounts.biliRequestHeaders(b)
                else Servers.mappedHeaders(requireNotNull(CloudCredentials.preferred(store,requireNotNull(b.login.provider))))
            }
        }
        currentCoroutineContext().ensureActive()
        val result = Net.exchange(target.url,method, if (target.body == null) headers
            else headers + ("Content-Type" to "application/json"),target.body,1024*1024,
            publicOnly=true,follow=false,singleAttempt=true)
        currentCoroutineContext().ensureActive()
        check(accounts.live(b) in setOf(SiteAccess.LINKED,SiteAccess.SHARED))
        if (b.login == LoginSite.BILI) {
            // Preserve a normal 2xx provider envelope for the site's own
            // logged-out branch. Reclassify only if that branch yields nothing.
            SiteCookiePolicy.biliProblem(result)?.let { denied = b to it }
        }
        val cleaned = SiteCookiePolicy.clean(result,target,headers.getValue("Cookie"))
        if (media != null && player && target.playback && accounts.live(b) == SiteAccess.LINKED)
            media.record(b,episode,SiteCookiePolicy.mediaAddresses(b.login,target,file,result)
                .intersect(SiteCookiePolicy.mediaAddresses(b.login,target,file,cleaned))) { address ->
                    accounts.mediaTicket(b,address,result)
                }
        return cleaned
    }
}
