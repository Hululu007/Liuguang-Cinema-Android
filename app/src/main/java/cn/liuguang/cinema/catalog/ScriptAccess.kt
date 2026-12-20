package cn.liuguang.cinema.catalog

import cn.liuguang.cinema.data.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Minted only by a local UI entry. DirectoryGesture is also used to carry
 * confirmed remote commands, so on its own it cannot authorize an account. */
internal sealed class ScriptIntent(
    private val site: Site, val revision: Long
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ScriptIntent>
    fun matches(current: Site, access: Long, operation: String, value: String, page: Int,
                gesture: Boolean, remote: Boolean, privateMode: Boolean): Boolean {
        if (site !== current || !current.script || current.fromPeer || remote || privateMode ||
            access != revision) return false
        return when (this) {
            is ScriptSearch -> operation == "search" && keyword == value && number == page &&
                keyword.length in 1..128 && keyword.isNotBlank() && keyword.none(Char::isISOControl) && number in 1..10000
            is ScriptVisit -> op == operation && page == 1 &&
                (op == "home" && value.isEmpty() || gesture && op == "action")
        }
    }
}
internal class ScriptSearch(site: Site, revision: Long, val keyword: String, val number: Int) : ScriptIntent(site,revision)
internal class ScriptVisit(site: Site, revision: Long, val op: String) : ScriptIntent(site,revision)

internal class ScriptSettingsNotSaved : UserProblem("本次读取了账号状态，未保存脚本本地设置。请先核对站点上的操作结果")

/** One verified isolate, one original gesture. None of these objects are
 * serialized into script parameters. An unrelated request stays on the
 * existing anonymous transport, including any script-owned authentication. */
internal class ScriptAccess(
    private val intent: ScriptIntent, private val providers: Set<LoginSite>, private val search: Boolean,
    private val current: () -> Boolean, private val secrets: () -> Set<String>,
    private val allowPublicFallback: Boolean = true,
    private val exchange: suspend (LoginSite,String) -> WebResult
) {
    private val replies = mutableMapOf<Match,WebResult>()
    val used get() = replies.isNotEmpty()

    fun checkActive() {
        if (!current()) throw UserProblem("站点或账号授权已变化，请重新操作")
    }

    private data class Match(val login: LoginSite, val publicSearch: Boolean, val key: String)

    private fun match(url: String, method: String, headers: JSONObject?, body: ByteArray?, buffer: Int): Match? {
        if (method != "GET" || body != null || buffer != 0 || headers == null ||
            url.length > 4096 || !url.web() || url.hasSiteMarker() || headers.length() > 16) return null
        // Inspect original headers, before DirectoryWire removes unsafe ones.
        // Do not replace a component's own Cookie, API key, signature or token.
        for (key in headers.keys()) {
            val value = headers.opt(key) as? String ?: return null
            if (key.lowercase() !in transport || value.length > 1024 || value.any(Char::isISOControl) ||
                value.hasSiteMarker() || ScriptReply.credential.containsMatchIn(value)) return null
        }
        val parsed = url.toHttpUrlOrNull() ?: return null
        val names = parsed.queryParameterNames
        if (names.size != parsed.querySize) return null
        val login = providers.singleOrNull { it.owns(parsed.host) } ?: return null
        if (login == LoginSite.BILI && search && intent is ScriptSearch && names.all { it in searchArgs } &&
            BiliComponentQuery.parse(method,url,body,intent.keyword,intent.number) != null) {
            // 'all' and the three supported public search groups are enough
            // per submitted page. Tracking fields cannot amplify a request.
            val kind = if (parsed.encodedPath.endsWith("/type")) parsed.queryParameter("search_type") ?: "video" else "all"
            if (kind == "all" && names.any { it in setOf("search_type","duration","order") }) return null
            val key = listOf(kind,parsed.queryParameter("order").orEmpty(),parsed.queryParameter("duration").orEmpty()).joinToString("/")
            return Match(login,true,key)
        }
        if (login !in statusProviders || names.any { it !in statusArgs }) return null
        val status = SiteCookiePolicy.target(login,method,url,null,false,"") ?: return null
        if (status.playback || status.search || status.body != null) return null
        return Match(login,false,status.url)
    }

    suspend fun reply(url: String, method: String, headers: JSONObject?, body: ByteArray?, buffer: Int): WebResult? {
        fun fallback(): WebResult? {
            if (!allowPublicFallback) throw UserProblem("此调用不允许其他网络请求")
            return null
        }
        val target = match(url,method,headers,body,buffer) ?: return fallback()
        currentCoroutineContext().ensureActive()
        checkActive()
        replies[target]?.let { return it.copy(url=url) }
        if (target.publicSearch && replies.keys.count { it.publicSearch } >= 4) return fallback()
        val raw = try {
            exchange(target.login,url)
        } finally {
            currentCoroutineContext().ensureActive()
            checkActive()
        }
        val result = ScriptReply.project(target.login,target.publicSearch,raw,url,
            if (target.publicSearch) secrets() else emptySet())
        checkActive()
        replies[target] = result
        return result
    }

    companion object {
        private val transport = setOf("user-agent","accept","accept-language","accept-encoding","origin","referer",
            "content-type","cache-control","pragma","connection","dnt","sec-fetch-dest","sec-fetch-mode","sec-fetch-site")
        private val searchArgs = setOf("keyword","page","search_type","order","duration","page_size","tids",
            "tids_2","platform","from_source","highlight","single_column","source_tag","web_location","__refresh__","_")
        private val statusArgs = setOf("method","pr","fr","platform","uc_param_str","web","app_id","channel","_")
        private val statusProviders = setOf(LoginSite.BILI,LoginSite.QUARK,LoginSite.UC,LoginSite.BAIDU)
    }
}
