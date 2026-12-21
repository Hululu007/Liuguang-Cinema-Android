package cn.liuguang.cinema.data

import java.net.InetAddress
import java.net.Proxy
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.UnknownHostException
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.dnsoverhttps.DnsOverHttps

/**
 * Process-wide short-lived DNS cache with a five-minute TTL for the general (non
 * public-only) client. Entries are bounded and never cache failed lookups.
 */
internal class FastDns(
    private val system: Dns = Dns.SYSTEM,
    private val now: () -> Long = System::nanoTime,
    private val ttlNanos: Long = TimeUnit.MINUTES.toNanos(5)
) : Dns {
    private data class Cached(val created: Long, val addresses: List<InetAddress>)
    private val cache = LinkedHashMap<String, Cached>(32, 0.75f, true)

    override fun lookup(hostname: String): List<InetAddress> {
        val key = hostname.lowercase().trimEnd('.')
        synchronized(cache) {
            val hit = cache[key]
            if (hit != null) {
                if (now() - hit.created in 0 until ttlNanos) return hit.addresses
                cache.remove(key)
            }
        }
        val addresses = system.lookup(hostname)
        if (addresses.isNotEmpty()) synchronized(cache) {
            cache[key] = Cached(now(), addresses.toList())
            while (cache.size > 128) cache.remove(cache.keys.first())
        }
        return addresses
    }

    fun clear() { synchronized(cache) { cache.clear() } }
}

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
        val name = canonical(value)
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
        internal val providers = listOf(
            "system" to "系统默认", "ali" to "阿里 DoH", "dnspod" to "腾讯 DoH",
            "114" to "114 DNS", "360" to "360 DNS", "baidu" to "百度 DNS")
        private val services = mapOf(
            "ali" to "https://dns.alidns.com/dns-query",
            "dnspod" to "https://doh.pub/dns-query",
            "114" to "114", "360" to "360", "baidu" to "baidu")
        private val udp = mapOf(
            "114" to listOf("114.114.114.114","114.114.115.115"),
            "360" to listOf("101.198.198.198","101.198.199.200"),
            "baidu" to listOf("180.76.76.76"))
        internal fun canonical(value: String): String = when (value.trim().lowercase()) {
            "1" -> "ali"; "2" -> "dnspod"; "3" -> "114"; "4" -> "360"; "5" -> "baidu"
            "ali","alidns","dns.alidns.com" -> "ali"
            "dnspod","tencent","doh.pub" -> "dnspod"
            "114","114dns","dns114" -> "114"
            "360","360dns","dns360" -> "360"
            "baidu","baidudns","dnsbaidu" -> "baidu"
            else -> if (value.trim().lowercase() in setOf("0","system","")) "system" else "system"
        }
        private val labels = Regex("[a-z0-9][a-z0-9-]{0,62}")
        internal fun allowedName(host: String): Boolean {
            if (host.length !in 3..253 || '.' !in host || host.substringAfterLast('.').none { it in 'a'..'z' } ||
                !host.split('.').all { labels.matches(it) && !it.endsWith('-') }) return false
            return host.substringAfterLast('.') !in setOf("lan","local","localhost","internal","intranet","invalid","localdomain",
                "home","corp","test","arpa","onion","alt","example")
        }
        // Some system routes use the benchmarking block as synthetic answers. Never connect to it.
        private fun synthetic(ip: InetAddress) = ip.address.let {
            it.size == 4 && (it[0].toInt() and 255) == 198 && (it[1].toInt() and 255) in 18..19
        }
        // Bootstrap only the explicitly selected DoH service, never the media host.
        // Keep the URL, TLS SNI and hostname verification on dns.alidns.com.
        internal fun bootstrap(name: String, hostname: String, system: Dns): List<InetAddress> {
            val service = services[name]?.takeIf { it.startsWith("https://") }?.toHttpUrl()
            if (service == null || service.host != hostname) throw UnknownHostException("备用解析服务器不匹配")
            val ips = try { system.lookup(hostname) } catch (_: UnknownHostException) { emptyList() }
            if (ips.isNotEmpty() && ips.all(Net::publicAddress)) return ips
            if (name == "ali" && ips.all(::synthetic)) {
                return listOf("223.5.5.5","223.6.6.6").map(InetAddress::getByName)
            }
            throw UnknownHostException("备用解析服务器不可用")
        }
        private val dohBase: OkHttpClient by lazy {
            OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
                .connectTimeout(2200,TimeUnit.MILLISECONDS).callTimeout(3600,TimeUnit.MILLISECONDS)
                .followRedirects(false).followSslRedirects(false).build()
        }
        internal fun resolver(name: String, system: Dns = Dns.SYSTEM): Dns {
            val servers = udp[name]
            if (servers != null) return udpResolver(servers)
            val url = services.getValue(name).toHttpUrl()
            val transport = dohBase.newBuilder().build()
            // DnsOverHttps builds a new client and replaces transport.dns with
            // its own systemDns. Restrict the actual resolver used for bootstrap.
            val serviceDns = object : Dns {
                override fun lookup(hostname: String) = bootstrap(name,hostname,system)
            }
            return DnsOverHttps.Builder().client(transport).systemDns(serviceDns).url(url).includeIPv6(false).post(true)
                .resolvePrivateAddresses(false).build()
        }
        private fun udpResolver(addresses: List<String>): Dns {
            return object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    var failure: UnknownHostException? = null
                    for (server in addresses) {
                        try { return queryUdp(server, hostname) }
                        catch (ex: UnknownHostException) { failure = ex }
                        catch (_: Exception) { }
                    }
                    throw failure ?: UnknownHostException("UDP 解析未成功")
                }
            }
        }
        private fun queryUdp(server: String, host: String): List<InetAddress> {
            val random = SecureRandom()
            val id = random.nextInt(65536)
            val out = java.io.ByteArrayOutputStream()
            fun u16(v: Int) { out.write((v ushr 8) and 255); out.write(v and 255) }
            u16(id); u16(0x0100); u16(1); u16(0); u16(0); u16(0)
            for (label in host.trimEnd('.').split('.')) {
                val bytes = label.toByteArray(Charsets.US_ASCII)
                if (bytes.isEmpty() || bytes.size > 63) throw UnknownHostException("域名格式不支持")
                out.write(bytes.size); out.write(bytes)
            }
            out.write(0); u16(1); u16(1)
            val request = out.toByteArray()
            val response = ByteArray(4096)
            DatagramSocket().use { socket ->
                socket.soTimeout = 2200
                socket.send(DatagramPacket(request, request.size, InetAddress.getByName(server), 53))
                val packet = DatagramPacket(response, response.size)
                socket.receive(packet)
                return parseUdp(packet.data, packet.length, id, host)
            }
        }
        private fun skipName(data: ByteArray, start: Int, end: Int): Int {
            var at = start
            var guard = 0
            while (at < end && guard++ < 128) {
                val len = data[at].toInt() and 255
                if (len == 0) return at + 1
                if (len and 0xc0 == 0xc0) return at + 2
                if (len > 63 || at + 1 + len > end) throw UnknownHostException("DNS 响应格式异常")
                at += 1 + len
            }
            throw UnknownHostException("DNS 响应格式异常")
        }
        private fun parseUdp(data: ByteArray, length: Int, id: Int, host: String): List<InetAddress> {
            if (length < 12) throw UnknownHostException("DNS 响应过短")
            fun u16(at: Int) = ((data[at].toInt() and 255) shl 8) or (data[at + 1].toInt() and 255)
            if (u16(0) != id || (u16(2) and 0x8000) == 0 || (u16(2) and 0x000f) != 0)
                throw UnknownHostException("DNS 未返回有效答案")
            val questions = u16(4)
            val answers = u16(6)
            var at = 12
            repeat(questions) {
                at = skipName(data, at, length)
                if (at + 4 > length) throw UnknownHostException("DNS 响应不完整")
                at += 4
            }
            val found = LinkedHashSet<InetAddress>()
            var parsed = 0
            while (parsed < answers && at + 10 <= length) {
                at = skipName(data, at, length)
                if (at + 10 > length) break
                val type = u16(at); val klass = u16(at + 2); val rdlength = u16(at + 8)
                at += 10
                if (at + rdlength > length) break
                if (type == 1 && klass == 1 && rdlength == 4)
                    found.add(InetAddress.getByAddress(data.copyOfRange(at, at + 4)))
                at += rdlength
                parsed++
            }
            if (found.isEmpty()) throw UnknownHostException("DNS 未返回 IPv4 地址")
            return found.toList()
        }
    }
}
