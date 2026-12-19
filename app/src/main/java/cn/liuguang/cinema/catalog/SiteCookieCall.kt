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
    class Target(val url: String, val body: ByteArray? = null, val playback: Boolean = false)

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
        "uid","user_id","nickname","nick_name","username","vip","vipType","vipStatus","vip_type","is_vip","svip",
        "is_svip","member_type","member_level","member_status","member_info","membership","level","type","identity")
    private val media = setOf("list","video_list","video_info","download_url","url","dlink","fid","fs_id","resolution",
        "width","height","bitrate","format","dash","durl","video","audio","baseUrl","base_url","id","codecs",
        "quality","accept_quality","accept_description","duration","frameRate","frame_rate","bandwidth","mimeType","mime_type")

    /** No provider headers, cookies, refresh tokens, user directories or error payloads. */
    fun clean(raw: WebResult, target: Target, cookie: String): WebResult {
        require(raw.code in 200..299 && raw.bytes.size <= 1024 * 1024)
        val secrets = cookie.split(';').map { it.substringAfter('=',"").trim() }.filter { it.length >= 6 }
        var remaining = 3200
        fun copy(value: Any?, depth: Int): Any? {
            if (depth > 9 || --remaining < 0) return null
            return when (value) {
                is JSONObject -> JSONObject().also { out ->
                    for (k in value.keys()) if (k in identity || target.playback && k in media)
                        copy(value.opt(k),depth+1)?.let { out.put(k,it) }
                }
                is JSONArray -> JSONArray().also { out ->
                    for (i in 0 until minOf(96,value.length())) copy(value.opt(i),depth+1)?.let(out::put)
                }
                is Boolean, is Number -> value
                is String -> value.takeIf { it.length <= (if (target.playback) 8192 else 120) &&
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
                              private val player: Boolean, private val episode: String) {
    private var request: Pair<SiteAccounts.Binding,String>? = null
    @Synchronized fun access(key: String, write: Boolean, value: String): String {
        val provider = SiteAccounts.alias(key) ?: return "-"
        val grant = bindings.firstOrNull { it.login == provider } ?: return "-"
        val state = accounts.live(grant)
        if (write && interactive && request == null && value.length <= 4096 && !value.contains("lg_site=") &&
            (value.isBlank() && state == SiteAccess.LINKED || SiteAccounts.valid(provider,value))) request = grant to value
        return if (state == SiteAccess.LINKED) grant.marker else ""
    }

    @Synchronized fun finish() {
        request?.let { (b,value) -> accounts.propose(b,value,android.os.SystemClock.elapsedRealtime()) }
        request = null
    }

    suspend fun exchange(method: String, address: String, marker: String, body: ByteArray?): WebResult {
        val b = bindings.single { it.marker == marker }
        val file = if (player && b.login.provider != null) CloudEpisode.parse(episode,b.login.provider)?.fileId.orEmpty() else ""
        val target = requireNotNull(SiteCookiePolicy.target(b.login,method,address,body,player,file))
        val headers = synchronized(store) {
            check(accounts.live(b) == SiteAccess.LINKED)
            if (b.login == LoginSite.BILI) mapOf("Cookie" to ("SESSDATA="+store.string("bili.session")),
                "User-Agent" to BiliClient.BROWSER_UA,"Referer" to "https://www.bilibili.com/")
            else Servers.mappedHeaders(requireNotNull(CloudCredentials.preferred(store,requireNotNull(b.login.provider))))
        }
        currentCoroutineContext().ensureActive()
        val result = Net.exchange(target.url,method, if (target.body == null) headers
            else headers + ("Content-Type" to "application/json"),target.body,1024*1024,publicOnly=true,follow=false)
        currentCoroutineContext().ensureActive()
        check(accounts.live(b) == SiteAccess.LINKED)
        return SiteCookiePolicy.clean(result,target,headers.getValue("Cookie"))
    }
}
