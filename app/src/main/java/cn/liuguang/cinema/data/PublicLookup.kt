package cn.liuguang.cinema.data

import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.dnsoverhttps.DnsOverHttps

/**
 * Only Net.publicClient uses this resolver. LAN, casting, link discovery and local servers
 * keep the system route. A private/mixed DNS response cannot authorize a connection or
 * redirect an intranet name to an external resolver.
 */
internal class PublicLookup(private val system: Dns = Dns.SYSTEM, private val remote: (String) -> Dns = { resolver(it) },
                            private val now: () -> Long = System::nanoTime) : Dns {
    private data class Policy(val name: String, val service: Dns?)
    private data class Cached(val created: Long, val addresses: List<InetAddress>)
    private class State(val policy: Policy) {
        val cache = LinkedHashMap<String,Cached>(32,.75f,true)
        val active = ConcurrentHashMap<String,FutureTask<List<InetAddress>>>()
    }
    @Volatile private var state = State(Policy("system",null))
    val provider get() = state.policy.name

    @Synchronized fun configure(value: String) {
        val name = value.takeIf { it in services } ?: "system"
        if (name == provider) return
        state = State(Policy(name,if (name in services) remote(name) else null))
    }

    override fun lookup(hostname: String): List<InetAddress> {
        val name = hostname.lowercase().trimEnd('.')
        if (name.contains(':') || name.all { it.isDigit() || it == '.' }) {
            if (name.isBlank() || '%' in name || !name.all { it in '0'..'9' || it in 'a'..'f' || it in ":." })
                throw UnknownHostException("地址格式不支持")
            val address = InetAddress.getByName(name)
            if (!Net.publicAddress(address)) throw UnknownHostException("非公网地址")
            return listOf(address)
        }
        if (!allowedName(name)) throw UnknownHostException("仅支持公网域名")
        val session = state
        val local = try { system.lookup(name) } catch (_: UnknownHostException) { emptyList() }
        if (local.isNotEmpty() && local.all(Net::publicAddress)) return local
        if (local.any { !synthetic(it) }) throw UnknownHostException("解析包含非公网地址")
        val service = session.policy.service ?: throw UnknownHostException("无法取得公网地址")
        synchronized(session.cache) {
            session.cache[name]?.takeIf { now()-it.created in 0..TimeUnit.SECONDS.toNanos(60) }?.let { return it.addresses }
        }
        val work = FutureTask {
            val result = service.lookup(name).distinct()
            if (result.isEmpty() || !result.all(Net::publicAddress)) throw UnknownHostException("未取得有效公网地址")
            val addresses = result.take(12)
            synchronized(session.cache) {
                session.cache[name] = Cached(now(),addresses)
                if (session.cache.size > 96) session.cache.remove(session.cache.keys.first())
            }
            addresses
        }
        val task = session.active.putIfAbsent(name,work) ?: work
        try {
            if (task === work) task.run()
            val result = task.get()
            if (state !== session) throw UnknownHostException("网络设置已更改")
            return result
        } catch (ex: ExecutionException) {
            throw UnknownHostException("备用解析未成功").apply { initCause(ex.cause) }
        } catch (ex: InterruptedException) {
            Thread.currentThread().interrupt()
            throw UnknownHostException("已取消域名解析")
        } finally { if (task === work) session.active.remove(name,work) }
    }

    companion object {
        const val KEY = "network.fallback"
        private val services = mapOf("ali" to "https://dns.alidns.com/dns-query", "dnspod" to "https://doh.pub/dns-query")
        private val labels = Regex("[a-z0-9][a-z0-9-]{0,62}")
        private fun allowedName(host: String): Boolean {
            if (host.length !in 3..253 || '.' !in host || host.substringAfterLast('.').none { it in 'a'..'z' } ||
                !host.split('.').all { labels.matches(it) && !it.endsWith('-') }) return false
            return host.substringAfterLast('.') !in setOf("lan","local","localhost","internal","intranet","invalid","localdomain",
                "home","corp","test","arpa","onion","alt","example")
        }
        // Some system routes use the benchmarking block as synthetic answers. Never connect to it.
        private fun synthetic(ip: InetAddress) = ip.address.let {
            it.size == 4 && (it[0].toInt() and 255) == 198 && (it[1].toInt() and 255) in 18..19
        }
        private fun resolver(name: String): Dns {
            val url = services.getValue(name).toHttpUrl()
            val transport = OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
                .connectTimeout(2200,TimeUnit.MILLISECONDS).callTimeout(3600,TimeUnit.MILLISECONDS)
                .followRedirects(false).followSslRedirects(false)
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        val ips = Dns.SYSTEM.lookup(hostname)
                        if (hostname != url.host || ips.isEmpty() || !ips.all(Net::publicAddress))
                            throw UnknownHostException("备用解析服务器不可用")
                        return ips
                    }
                }).build()
            return DnsOverHttps.Builder().client(transport).url(url).includeIPv6(false).post(true)
                .resolvePrivateAddresses(false).build()
        }
    }
}
