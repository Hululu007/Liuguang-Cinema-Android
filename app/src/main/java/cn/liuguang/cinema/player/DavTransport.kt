package cn.liuguang.cinema.player

import cn.liuguang.cinema.data.CloudSettings
import cn.liuguang.cinema.data.Net
import cn.liuguang.cinema.data.Playback
import cn.liuguang.cinema.data.Servers
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.Proxy

/** The DAV directory is selected by the person opening this file. It is not a
 * general exception to the public address checks on other media transports. */
internal object DavTransport {
    fun parallel(item: Playback, config: CloudSettings.Accel): Boolean =
        config.enabled && config.threads > 1 && item.davRoot.isNotEmpty() &&
            !item.publicOnly && item.siteMedia == null && item.cloudSource.isEmpty() &&
            item.cast == null && item.film.site.startsWith("server:") &&
            Servers.allowedDav(item.davRoot, item.episode.url)

    // Reserve complete verified blocks. Leave two or more slots even with the
    // largest configured chunk on small devices. A seek always starts smaller.
    fun blockSize(config: CloudSettings.Accel, multiple: Int): Int =
        minOf(config.limitBytes,
            multiple.coerceIn(1,4) * 512 * 1024,
            CloudRangeProxy.MAX_WINDOW / config.connections)

    // Keep requests short on a throttled origin. The buffer multiplier controls
    // playable reserve, not the time we wait to validate a single response.
    fun nextSize(bytes: Int, elapsedMs: Long, maximum: Int): Int {
        val unit = 64 * 1024
        val desired = bytes.toLong() * 480 / elapsedMs.coerceAtLeast(1)
        val step = ((desired + unit / 2) / unit * unit)
            .coerceIn(3L * unit, 2L * bytes.coerceAtLeast(3 * unit))
        return minOf(maximum.toLong(),step).toInt()
    }

    fun client(base: OkHttpClient, root: String, headers: Map<String,String>): OkHttpClient {
        val address = root.toHttpUrl()
        require(address.username.isEmpty() && address.password.isEmpty() && address.query == null && address.fragment == null)
        fun own(url: HttpUrl) = url.scheme == address.scheme && url.host == address.host && url.port == address.port
        fun allowed(url: HttpUrl) = url.username.isEmpty() && url.password.isEmpty() &&
            (!address.isHttps || url.isHttps) && (own(url) || Net.publicEndpoint(url) && url.host != address.host)
        return base.newBuilder().proxy(Proxy.NO_PROXY)
            .dns(object : Dns {
                override fun lookup(hostname: String) =
                    if (hostname == address.host) Net.fastDns.lookup(hostname) else Net.lookup.lookup(hostname)
            })
            .addInterceptor { chain ->
                val request = chain.request()
                if (!allowed(request.url)) throw IOException("WebDAV 媒体地址超出范围")
                chain.proceed(request)
            }
            .addNetworkInterceptor { chain ->
                val request = chain.request()
                if (!allowed(request.url)) throw IOException("WebDAV 媒体地址超出范围")
                // Object stores use their own signed address. Even a redirect on
                // the original server cannot borrow Basic auth outside the directory.
                val scoped = own(request.url) && Servers.allowedDav(root,
                    request.url.newBuilder().query(null).fragment(null).build().toString())
                val clean = request.newBuilder()
                for ((key,value) in headers) {
                    if (scoped || key.equals("User-Agent",true)) clean.header(key,value)
                    else clean.removeHeader(key)
                }
                val response = chain.proceed(clean.build())
                if (response.isRedirect) {
                    val next = response.header("Location")?.let(request.url::resolve)
                    if (next == null || !allowed(next) || request.url.isHttps && !next.isHttps) {
                        response.close()
                        throw IOException("WebDAV 重定向地址不可用")
                    }
                }
                response
            }.build()
    }
}
