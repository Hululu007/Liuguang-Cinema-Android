package cn.liuguang.cinema.data

import cn.liuguang.cinema.data.Net.fetch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal fun interface LoginTransport {
    suspend fun exchange(request: Request): Pair<Boolean,WebResult>
}

private val client by lazy { Net.publicClient.newBuilder().retryOnConnectionFailure(false).build() }
internal val officialLogin = LoginTransport { request ->
    if (request.method == "GET" && request.url.toString() == BiliClient.api + "/x/web-interface/nav")
        return@LoginTransport false to BiliApi.read(request.url.toString(),request.headers.toMap(),768*1024,18)
    val call = client.newCall(request)
    call.timeout().timeout(if (request.url.encodedPath == "/channel/unicast") 12 else 18, TimeUnit.SECONDS)
    call.fetch(768 * 1024)
}

/** Isolated, short-lived first-party cookies. No WebView, account, repository or shared CookieJar. */
internal class LoginHttp(private val site: LoginSite, private val transport: LoginTransport) {
    private val cookies = mutableListOf<Cookie>()
    private val baiduNav = setOf("pan.baidu.com","passport.baidu.com","wappass.baidu.com")

    private fun checkOrigin(url: HttpUrl) {
        if (!url.isHttps || !Net.publicTarget(url) || url.fragment != null || !site.owns(url.host))
            throw UserProblem("登录服务地址无效")
    }

    fun header(url: String): String {
        val target = url.toHttpUrl()
        checkOrigin(target)
        val now = System.currentTimeMillis()
        return cookies.filter { it.expiresAt > now && it.matches(target) }
            .sortedByDescending { it.path.length }.joinToString("; ") { "${it.name}=${it.value}" }
    }

    private fun receive(url: HttpUrl, values: Headers) {
        Cookie.parseAll(url, values).forEach { next ->
            cookies.removeAll { it.name == next.name && it.domain == next.domain && it.path == next.path }
            if (next.expiresAt > System.currentTimeMillis() && next.name.length + next.value.length <= 8192)
                cookies += next
        }
        if (cookies.size > 120) throw UserProblem("登录服务响应异常")
    }

    fun clear() = cookies.clear()

    fun acceptBaiduSession(json: JSONObject?) {
        require(site == LoginSite.BAIDU)
        if (json == null) return
        for (name in listOf("bduss","stoken","ptoken")) {
            val text = (json.opt(name) as? String)?.takeIf { it.length in 1..8192 &&
                it.all { c -> c in '!'..'~' && c !in "\";,\\ " } } ?: continue
            val target = "https://passport.baidu.com/".toHttpUrl()
            receive(target, Headers.Builder().add("Set-Cookie","${name.uppercase()}=$text; Domain=.baidu.com; Path=/; Secure").build())
        }
    }

    suspend fun load(address: String, body: RequestBody? = null, referer: String = "", landing: Boolean = false): WebResult {
        var url = address.toHttpUrl()
        repeat(if (landing) 8 else 1) {
            currentCoroutineContext().ensureActive()
            checkOrigin(url)
            val req = Request.Builder().url(url).header("Cache-Control","no-store")
                .header("User-Agent","Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36")
            header(url.toString()).takeIf(String::isNotEmpty)?.let { req.header("Cookie",it) }
            if (body != null) req.post(body)
            if (referer.isNotEmpty()) {
                req.header("Referer",referer)
                if (body != null) req.header("Origin",referer.trimEnd('/'))
            }
            val (redirect, result) = transport.exchange(req.build())
            currentCoroutineContext().ensureActive()
            receive(url,result.headers)
            if (!redirect) {
                if (landing && url.host != "pan.baidu.com") throw UserProblem("请在百度网盘完成安全验证后重试")
                return result
            }
            val next = result.headers["Location"]?.let(url::resolve)
            if (!landing || site != LoginSite.BAIDU || body != null || next == null || next.host !in baiduNav)
                throw UserProblem("登录服务返回了意外跳转")
            url = next
        }
        throw UserProblem("登录页面跳转次数过多")
    }

    suspend fun json(address: String, body: RequestBody? = null, referer: String = "") =
        parseLoginJson(load(address,body,referer).text())
}

internal fun loginError(): Nothing = throw UserProblem("未收到有效的登录信息，请刷新二维码")
internal fun parseLoginJson(raw: String): JSONObject {
    val text = raw.trim().trimStart('\uFEFF')
    val payload = if (text.startsWith('{')) text else {
        val before = text.substringBefore('(').trim()
        if (!before.matches(Regex("[A-Za-z0-9_.$]{0,90}")) || ')' !in text) loginError()
        text.substringAfter('(').substringBeforeLast(')')
    }
    return try { JSONObject(payload) } catch (_: org.json.JSONException) { loginError() }
}
internal fun JSONObject.requireLogin(key: String, max: Int = 4096): String =
    text(key).takeIf { it.length in 1..max && it.none(Char::isISOControl) } ?: loginError()
internal fun loginForm(fields: Map<String,String>): FormBody =
    FormBody.Builder().apply { fields.forEach { (k,v) -> add(k,v) } }.build()
