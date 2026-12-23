package cn.liuguang.cinema.data

import java.io.InputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink

/** A disabled connection retry alone does not prevent an HTTP follow-up
 * (for example 503 with Retry-After: 0). Mark bodies one-shot so OkHttp can
 * return the original response. Also guard bodyless actions at the wire.
 * The counter belongs to each call, never to a client or reusable Request. */
private class Transmission {
    val started = AtomicBoolean()
}

internal fun OkHttpClient.Builder.singleTransmission(): OkHttpClient.Builder =
    retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false)
        .addInterceptor { chain ->
            val input = chain.request()
            val request = input.newBuilder().tag(Transmission::class.java,Transmission())
            val body = input.body
            if (body != null && !body.isOneShot()) request.method(input.method,object : RequestBody() {
                override fun contentType() = body.contentType()
                override fun contentLength() = body.contentLength()
                override fun writeTo(sink: BufferedSink) = body.writeTo(sink)
                override fun isDuplex() = body.isDuplex()
                override fun isOneShot() = true
            })
            chain.proceed(request.build())
        }.addNetworkInterceptor { chain ->
            val request = chain.request()
            if (request.tag(Transmission::class.java)?.started?.compareAndSet(false,true) != true)
                throw ProtocolException("已停止重复提交，请核对原站状态")
            chain.proceed(request)
        }

fun InputStream.bounded(limit: Int): ByteArray {
    val buffer = ByteArray(32 * 1024)
    val output = ByteArrayOutputStream()
    while (true) {
        val n = read(buffer)
        if (n < 0) break
        if (output.size() + n > limit) throw UserProblem("内容过大，请使用较小的文件或缩小范围")
        output.write(buffer, 0, n)
    }
    return output.toByteArray()
}

data class WebResult(val bytes: ByteArray, val headers: Headers, val url: String, val code: Int = 200) {
    internal fun catalogText(limit: Int = RepositoryInput.LIMIT) =
        RepositoryInput.text(bytes,headers["Content-Type"].orEmpty(),limit)
    override fun toString() = "WebResult(${bytes.size} bytes)"
    fun text() = bytes.toString(Charsets.UTF_8).trimStart('\uFEFF')
}

object Net {
    // OkHttp starts its asynchronous call timeout after dispatcher admission. Blocking
    // DNS and multiple redirects must not hold the catalog or a search slot indefinitely.
    internal suspend fun <T : Any> withinBudget(millis: Long, exchange: suspend () -> T): T =
        withTimeoutOrNull(millis) { exchange() } ?: throw SocketTimeoutException("请求超时")

    internal val fastDns = FastDns()
    private val base = OkHttpClient.Builder().connectTimeout(9, TimeUnit.SECONDS)
        .readTimeout(16, TimeUnit.SECONDS).callTimeout(23, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false)
        .dns(fastDns)
        .dispatcher(Dispatcher().apply { maxRequests = 128; maxRequestsPerHost = 24 })
        .connectionPool(ConnectionPool(48, 5, TimeUnit.MINUTES))
        .build()
    fun publicAddress(ip: InetAddress): Boolean {
        if (ip.isLoopbackAddress || ip.isLinkLocalAddress || ip.isSiteLocalAddress ||
            ip.isMulticastAddress || ip.isAnyLocalAddress) return false
        val b = ip.address.map { it.toInt() and 255 }
        if (b.size == 16) return b[0] in 32..63 && !(b[0] == 32 && (b[1] == 2 ||
            b[1] == 1 && (b[2] < 2 || b[2] == 13 && b[3] == 184)))
        return b[0] in 1..223 && !(b[0] == 100 && b[1] in 64..127) &&
            !(b[0] == 198 && b[1] in 18..19) &&
            !(b[0] == 192 && b[1] == 0 && b[2] in setOf(0, 2)) &&
            !(b[0] == 198 && b[1] == 51 && b[2] == 100) &&
            !(b[0] == 203 && b[1] == 0 && b[2] == 113)
    }
    internal val lookup = PublicLookup()
    val publicClient = base.newBuilder().proxy(java.net.Proxy.NO_PROXY)
        .addInterceptor { chain ->
            val address = chain.request().url
            // Numeric addresses can bypass OkHttp's DNS callback. Check before creating the socket.
            if (!publicTarget(address)) throw IOException("目标不是公开服务")
            chain.proceed(chain.request())
        }.dns(lookup).build()
    val publicEndpointClient = base.newBuilder().proxy(java.net.Proxy.NO_PROXY)
        .addInterceptor { chain ->
            val address = chain.request().url
            if (!publicEndpoint(address)) throw IOException("目标不是公开服务")
            chain.proceed(chain.request())
        }.dns(lookup).build()

    /** Only for a declared data file on this user’s subscription or its final URL. No proxy,
     * redirects, cookies, executable origin escalation, or ambient access from scripts. */
    internal fun sameRepositoryFile(site: Site, address: String): Boolean {
        if (site.fromPeer || !address.web() || !site.source.web()) return false
        return runCatching {
            val path = address.toHttpUrl()
            path.username.isEmpty() && path.password.isEmpty() && path.port in 1..65535 &&
                listOf(site.source,site.repositoryBase).filter(String::web).any {
                    val root = it.toHttpUrl()
                    path.scheme == root.scheme && path.host == root.host && path.port == root.port
                }
        }.getOrDefault(false)
    }
    private val fileTransport = base.newBuilder().proxy(java.net.Proxy.NO_PROXY).dns(fastDns)
        .retryOnConnectionFailure(false).build()

    internal suspend fun repositoryFile(site: Site, address: String, limit: Int, seconds: Long = 10): WebResult {
        if (!site.fromPeer && LocalRepositoryStorage.isManagedForSite(site, address)) {
            return WebResult(LocalRepositoryStorage.readBytes(address, limit), Headers.Builder().build(), address, 200)
        }
        val headers = mapOf("User-Agent" to "okhttp/4.12.0")
        if (isPublicEndpoint(address)) return read(address,headers,limit,publicOnly=true,timeoutSeconds=seconds,allowAnyPort=true)
        if (!sameRepositoryFile(site,address)) throw UserProblem("请使用仓库同源文件或公开网站地址")
        val call = fileTransport.newCall(Request.Builder().url(address).header("User-Agent",headers.getValue("User-Agent")).build())
        call.timeout().timeout(seconds,TimeUnit.SECONDS)
        val (redirect,response) = call.fetch(limit)
        if (redirect) throw UserProblem("仓库文件地址已变更，请重新导入")
        return response
    }

    private val noRetry by lazy { base.newBuilder().singleTransmission().build() }
    private val noRetryPublic by lazy { publicClient.newBuilder().singleTransmission().build() }
    private val noRetryPublicEndpoint by lazy { publicEndpointClient.newBuilder().singleTransmission().build() }
    fun isPublicWeb(url: String) = url.web() && runCatching { publicTarget(url.toHttpUrl()) }.getOrDefault(false)
    fun isPublicEndpoint(url: String) = url.web() && runCatching { publicEndpoint(url.toHttpUrl()) }.getOrDefault(false)
    fun publicEndpoint(address: HttpUrl): Boolean {
        val host = address.host.lowercase().trimEnd('.')
        if (address.username.isNotEmpty() || address.password.isNotEmpty() ||
            address.port !in 1..65535 || host.endsWith(".local") || host.endsWith(".localhost") ||
            host.endsWith(".lan") || host.endsWith(".internal") || host.endsWith(".home.arpa")) return false
        if (host.contains(':') || host.all { it in '0'..'9' || it == '.' })
            return runCatching { publicAddress(InetAddress.getByName(host)) }.getOrDefault(false)
        return host.contains('.')
    }
    fun publicTarget(address: HttpUrl): Boolean {
        if (address.port != HttpUrl.defaultPort(address.scheme)) return false
        return publicEndpoint(address)
    }

    suspend fun read(url: String, headers: Map<String, String> = emptyMap(), limit: Int = 6 * 1024 * 1024,
                     publicOnly: Boolean = false, method: String = "GET", body: RequestBody? = null, timeoutSeconds: Long = 23, subscription: Boolean = false, follow: Boolean = true, singleAttempt: Boolean = false, allowAnyPort: Boolean = false): WebResult =
        withinBudget(timeoutSeconds.coerceIn(1, 600) * 1000) {
        if (!url.web()) throw UserProblem("请填写完整的 http 或 https 地址")
        var target = url.toHttpUrl()
        var scoped = headers
        repeat(10) {
            if (subscription && (!target.isHttps || target.query != null || target.fragment != null)) throw UserProblem("订阅跳转不符合要求")
            if (publicOnly && !allowAnyPort && target.port != HttpUrl.defaultPort(target.scheme)) throw UserProblem("此目录只允许公共网站的标准端口")
            if (publicOnly && allowAnyPort && !publicEndpoint(target)) throw UserProblem("目标不是公开服务")
            val request = Request.Builder().url(target).apply {
                header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/130.0 Mobile Safari/537.36")
                scoped.forEach { (key, value) -> header(key, value) }
                method(method, body)
            }.build()
            val call = when {
                publicOnly && allowAnyPort && singleAttempt -> noRetryPublicEndpoint
                publicOnly && allowAnyPort -> publicEndpointClient
                publicOnly && singleAttempt -> noRetryPublic
                publicOnly -> publicClient
                else -> base
            }.newCall(request)
            call.timeout().timeout(timeoutSeconds.coerceIn(1, 600), TimeUnit.SECONDS)
            val result = call.fetch(limit)
            if (!result.first) return@withinBudget result.second
            if (!follow) throw UserProblem("目标设备返回了意外跳转")
            val next = result.second.headers["Location"]?.let(target::resolve) ?: throw UserProblem("跳转地址无效")
            val relaxedRedirect = !subscription && !publicOnly
            if (method != "GET" || next.username.isNotEmpty() || next.password.isNotEmpty() ||
                (target.isHttps && !next.isHttps && !relaxedRedirect))
                throw UserProblem("无法安全地跟随跳转")
            if (next.host != target.host || target.port != next.port || target.scheme != next.scheme)
                scoped = scoped.filterKeys {
                    it.equals("user-agent", true) || it.equals("accept", true) ||
                        relaxedRedirect && it.equals("referer", true)
                }
            target = next
        }
        throw UserProblem("地址跳转次数过多")
    }

    /** Raw HTTP exchange used by the isolated directory bridge and JS/Python sandboxes.
     * Returns the real status code and headers instead of collapsing every response to 200. */
    suspend fun exchange(url: String, method: String = "GET", headers: Map<String, String> = emptyMap(),
                         body: ByteArray? = null, limit: Int = 2 * 1024 * 1024, publicOnly: Boolean = false,
                         timeoutSeconds: Long = 12, follow: Boolean = true, allowAnyPort: Boolean = false,
                         singleAttempt: Boolean = false): WebResult =
        withinBudget(timeoutSeconds.coerceIn(1, 30) * 1000) {
        if (!url.web()) throw UserProblem("请填写完整的 http 或 https 地址")
        val verb = method.uppercase().let { if (it in setOf("GET", "POST", "PUT", "HEAD", "PATCH", "DELETE")) it else throw UserProblem("不支持的请求方式") }
        val once = singleAttempt || verb !in setOf("GET","HEAD")
        var target = url.toHttpUrl()
        var scoped = headers
        var currentMethod = verb
        var currentBody = body
        repeat(10) {
            if (publicOnly && !allowAnyPort && target.port != HttpUrl.defaultPort(target.scheme))
                throw UserProblem("此目录只允许公共网站的标准端口")
            if (publicOnly && !(if (allowAnyPort) publicEndpoint(target) else publicTarget(target))) throw UserProblem("目标不是公开服务")
            val payload = when {
                currentMethod == "HEAD" -> null
                currentBody != null -> currentBody.toRequestBody(null)
                currentMethod in setOf("POST", "PUT", "PATCH") -> ByteArray(0).toRequestBody(null)
                else -> null
            }
            val request = Request.Builder().url(target).apply {
                header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/130.0 Mobile Safari/537.36")
                scoped.forEach { (key, value) -> header(key, value) }
                if (currentMethod == "HEAD") head() else method(currentMethod, payload)
            }.build()
            val call = (when {
                publicOnly && allowAnyPort && once -> noRetryPublicEndpoint
                publicOnly && once -> noRetryPublic
                publicOnly && allowAnyPort -> publicEndpointClient
                publicOnly -> publicClient
                once -> noRetry
                else -> base
            }).newCall(request)
            call.timeout().timeout(timeoutSeconds.coerceIn(1, 30), TimeUnit.SECONDS)
            val result = call.fetchRaw(if (currentMethod == "HEAD") 0 else limit)
            val redirect = result.code in setOf(301, 302, 303, 307, 308) && result.headers["Location"] != null
            if (!redirect || !follow) return@withinBudget result
            val next = result.headers["Location"]!!.let { target.resolve(it) } ?: throw UserProblem("跳转地址无效")
            val sameOrigin = next.host == target.host && next.port == target.port && next.scheme == target.scheme
            // 307/308 repeat the original request, including any form data.
            // Never resubmit a one-shot operation or forward its body cross-origin.
            if (result.code in setOf(307,308) && currentMethod !in setOf("GET","HEAD")) return@withinBudget result
            val relaxedRedirect = !publicOnly
            if (next.username.isNotEmpty() || next.password.isNotEmpty() ||
                (target.isHttps && !next.isHttps && !relaxedRedirect))
                throw UserProblem("无法安全地跟随跳转")
            if (!next.toString().web()) throw UserProblem("跳转地址无效")
            if (result.code in setOf(301, 302, 303) && currentMethod != "GET" && currentMethod != "HEAD") {
                currentMethod = "GET"
                currentBody = null
            }
            if (!sameOrigin)
                scoped = scoped.filterKeys { it.equals("user-agent", true) || it.equals("accept", true) || it.equals("referer", true) }
            target = next
        }
        throw UserProblem("地址跳转次数过多")
    }

    internal suspend fun Call.fetch(limit: Int): Pair<Boolean, WebResult> = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { if (cont.isActive) cont.resumeWithException(e) }
            override fun onResponse(call: Call, response: Response) {
                try {
                    val result = response.use {
                        if (it.isRedirect) return@use true to WebResult(ByteArray(0), it.headers, it.request.url.toString())
                        if (!it.isSuccessful) throw UserProblem(when (it.code) {
                            401, 403 -> "来源需要登录、验证或重新授权"
                            404 -> "资源已移除或地址失效"
                            429 -> "访问过于频繁，请稍后重试"
                            else -> "服务暂时不可用（HTTP ${it.code}）"
                        })
                        val stream = it.body ?: throw UserProblem("站点没有返回内容")
                        if (stream.contentLength() > limit) throw UserProblem("单次响应过大")
                        false to WebResult(stream.byteStream().bounded(limit), it.headers, it.request.url.toString())
                    }
                    if (cont.isActive) cont.resume(result)
                } catch (ex: Exception) { if (cont.isActive) cont.resumeWithException(ex) }
            }
        })
    }

    private suspend fun Call.fetchRaw(limit: Int): WebResult = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { if (cont.isActive) cont.resumeWithException(e) }
            override fun onResponse(call: Call, response: Response) {
                try {
                    val result = response.use {
                        val stream = it.body
                        val bytes = if (stream == null || limit <= 0) ByteArray(0) else {
                            if (stream.contentLength() > limit) throw IOException("单次响应过大")
                            stream.byteStream().bounded(limit)
                        }
                        WebResult(bytes, it.headers, it.request.url.toString(), it.code)
                    }
                    if (cont.isActive) cont.resume(result)
                } catch (ex: Exception) { if (cont.isActive) cont.resumeWithException(ex) }
            }
        })
    }
}
