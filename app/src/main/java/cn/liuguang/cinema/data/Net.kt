package cn.liuguang.cinema.data

import java.io.InputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.RequestBody.Companion.toRequestBody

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

data class WebResult(val bytes: ByteArray, val headers: Headers, val url: String) {
    internal fun catalogText(limit: Int = RepositoryInput.LIMIT) =
        RepositoryInput.text(bytes,headers["Content-Type"].orEmpty(),limit)
    fun text() = bytes.toString(Charsets.UTF_8).trimStart('\uFEFF')
}

object Net {
    private val base = OkHttpClient.Builder().connectTimeout(9, TimeUnit.SECONDS)
        .readTimeout(16, TimeUnit.SECONDS).callTimeout(23, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false).build()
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

    private val noRetryPublic by lazy { publicClient.newBuilder().retryOnConnectionFailure(false).build() }
    fun isPublicWeb(url: String) = url.web() && runCatching { publicTarget(url.toHttpUrl()) }.getOrDefault(false)
    fun publicTarget(address: HttpUrl): Boolean {
        val host = address.host.lowercase().trimEnd('.')
        if (address.username.isNotEmpty() || address.password.isNotEmpty() ||
            address.port != HttpUrl.defaultPort(address.scheme) || host.endsWith(".local") || host.endsWith(".localhost")) return false
        if (host.contains(':') || host.all { it in '0'..'9' || it == '.' })
            return runCatching { publicAddress(InetAddress.getByName(host)) }.getOrDefault(false)
        return host.contains('.')
    }

    suspend fun read(url: String, headers: Map<String, String> = emptyMap(), limit: Int = 6 * 1024 * 1024,
                     publicOnly: Boolean = false, method: String = "GET", body: RequestBody? = null, timeoutSeconds: Long = 23, subscription: Boolean = false, follow: Boolean = true, singleAttempt: Boolean = false): WebResult {
        if (!url.web()) throw UserProblem("请填写完整的 http 或 https 地址")
        var target = url.toHttpUrl()
        var scoped = headers
        repeat(5) {
            if (subscription && (!target.isHttps || target.query != null || target.fragment != null)) throw UserProblem("订阅跳转不符合要求")
            if (publicOnly && target.port != HttpUrl.defaultPort(target.scheme)) throw UserProblem("此目录只允许公共网站的标准端口")
            val request = Request.Builder().url(target).apply {
                header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/130.0 Mobile Safari/537.36")
                scoped.forEach { (key, value) -> header(key, value) }
                method(method, body)
            }.build()
            val call = when {
                publicOnly && singleAttempt -> noRetryPublic
                publicOnly -> publicClient
                else -> base
            }.newCall(request)
            call.timeout().timeout(timeoutSeconds.coerceIn(1, 600), TimeUnit.SECONDS)
            val result = call.fetch(limit)
            if (!result.first) return result.second
            if (!follow) throw UserProblem("目标设备返回了意外跳转")
            val next = result.second.headers["Location"]?.let(target::resolve) ?: throw UserProblem("跳转地址无效")
            if (method != "GET" || next.username.isNotEmpty() || next.password.isNotEmpty() || target.isHttps && !next.isHttps)
                throw UserProblem("无法安全地跟随跳转")
            if (next.host != target.host || target.port != next.port || target.scheme != next.scheme)
                scoped = scoped.filterKeys { it.equals("user-agent", true) || it.equals("accept", true) }
            target = next
        }
        throw UserProblem("地址跳转次数过多")
    }

    private suspend fun Call.fetch(limit: Int): Pair<Boolean, WebResult> = suspendCancellableCoroutine { cont ->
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
}
