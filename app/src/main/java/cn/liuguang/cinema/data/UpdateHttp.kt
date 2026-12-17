package cn.liuguang.cinema.data

import cn.liuguang.cinema.BuildConfig
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** No cookies, playback headers, user-supplied URLs or private hosts on this client. */
internal class UpdateHttp(base: OkHttpClient = Net.publicClient) {
    private val client = base.newBuilder()
        .followRedirects(false).followSslRedirects(false)
        .connectTimeout(8,TimeUnit.SECONDS).readTimeout(15,TimeUnit.SECONDS)
        .callTimeout(0,TimeUnit.MILLISECONDS).build()

    suspend fun metadata(url: String, accept: String, max: Int = 2 * 1024 * 1024): String =
        withTimeoutOrNull(12_000) {
            get(url,accept = accept) { r ->
                if (r.code != 200) throw IOException("GitHub HTTP ${r.code}")
                r.body!!.byteStream().bounded(max).toString(Charsets.UTF_8).trimStart('\uFEFF')
            }
        } ?: throw java.net.SocketTimeoutException()

    /** Close the active call on cancellation, and join the reader before returning.
     * A cancelled pause must never leave another thread writing to a reused file. */
    suspend fun <T> get(url: String, range: LongRange? = null,
                        accept: String = "application/octet-stream", read: (Response) -> T): T =
        withContext(Dispatchers.IO) {
            val origin = url.toHttpUrl()
            var next = origin
            repeat(5) {
                ensureActive()
                if (!allowed(origin,next)) throw UserProblem("更新线路跳转到未经验证的地址")
                val call = client.newCall(Request.Builder().url(next)
                    .header("Accept",accept).header("Accept-Encoding","identity")
                    .header("User-Agent","Liuguang-Cinema-Android/${BuildConfig.VERSION_NAME}")
                    .apply { if (range != null) header("Range","bytes=${range.first}-${range.last}") }.build())
                val guard = launch(Dispatchers.Default,start=CoroutineStart.UNDISPATCHED) {
                    try { awaitCancellation() } finally { call.cancel() }
                }
                try {
                    call.execute().use { response ->
                        ensureActive()
                        if (!response.isRedirect) {
                            if (!(response.header("Content-Encoding") ?: "identity").equals("identity",true))
                                throw IOException("Unexpected transfer encoding")
                            return@withContext read(response)
                        }
                        next = response.header("Location")?.let(next::resolve) ?: throw IOException("Missing Location")
                    }
                } finally { guard.cancel() }
            }
            throw UserProblem("更新线路跳转次数过多")
        }

    companion object {
        private val cdn = setOf("release-assets.githubusercontent.com","objects.githubusercontent.com")
        private fun safe(u: HttpUrl) = u.isHttps && u.port == 443 && u.username.isEmpty() &&
            u.password.isEmpty() && u.fragment == null

        fun allowed(origin: HttpUrl, next: HttpUrl): Boolean {
            if (!safe(origin) || !safe(next) || origin.query != null) return false
            val path = "/${ReleaseSource.REPO}/releases/"
            if (origin.host == "api.github.com") return origin.encodedPath == "/repos${path}latest" && origin == next
            if (origin.host == "github.com") {
                if (!origin.encodedPath.startsWith(path)) return false
                val file = origin.encodedPath.startsWith(path + "download/")
                if (file && next.host in cdn) return true
                return next.host == origin.host && (next.encodedPath == origin.encodedPath ||
                    origin.encodedPath == path+"latest" && next.encodedPath.startsWith(path+"tag/"))
            }
            if (origin.host !in ReleaseSource.mirrors || !origin.encodedPath.startsWith("/https://github.com${path}download/")) return false
            return next.host == origin.host || next.host in cdn ||
                next.host == "github.com" && next.encodedPath == origin.encodedPath.removePrefix("/https://github.com")
        }
    }
}
