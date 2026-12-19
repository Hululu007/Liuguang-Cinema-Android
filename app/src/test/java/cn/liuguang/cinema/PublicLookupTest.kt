package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import okhttp3.Dns
import org.junit.Assert.*
import org.junit.Test

class PublicLookupTest {
    private val alias = InetAddress.getByName("198.18.5.5")
    private val local = InetAddress.getByName("192.168.16.1")
    private val public = InetAddress.getByName("93.184.216.34")
    private fun dns(block: (String) -> List<InetAddress>) = object : Dns {
        override fun lookup(hostname: String) = block(hostname)
    }
    @Test fun neverFallbackForLocalTargetsOrMixedAnswers() {
        var calls = 0
        val lookup = PublicLookup(dns { when(it) {
            "intranet.example.org" -> listOf(local)
            "mixed.example.org" -> listOf(public,alias)
            "ok.example.org" -> listOf(public)
            else -> listOf(alias)
        } }, { dns { calls++; listOf(public) } })
        assertThrows(UnknownHostException::class.java) { lookup.lookup("foo.example.org") }
        lookup.configure("untrusted")
        assertEquals("system",lookup.provider)
        lookup.configure("ali")
        for (name in listOf("host.local","my.home.arpa","phone.lan","127.0.0.1","::1","test",
                "console","intranet.example.org","mixed.example.org","wrong/domain.com","1234.0","foo.localhost.")) {
            assertThrows(UnknownHostException::class.java) { lookup.lookup(name) }
        }
        assertEquals(listOf(public),lookup.lookup("ok.example.org"))
        assertEquals(0,calls)
        assertEquals(listOf(public),lookup.lookup("www.example.org"))
        assertEquals(1,calls)
    }
    @Test fun configuredResolverCanBootstrapOnlyItsOwnPublicEndpoint() {
        val host = "dns.alidns.com"
        assertEquals(listOf(public),PublicLookup.bootstrap("ali",host,dns { listOf(public) }))
        for (system in listOf(dns { listOf(alias) },dns { throw UnknownHostException() })) {
            val ips = PublicLookup.bootstrap("ali",host,system)
            assertEquals(listOf("223.5.5.5","223.6.6.6"),ips.map { it.hostAddress })
            assertTrue(ips.all(Net::publicAddress))
        }
        for (unsafe in listOf(listOf(local),listOf(alias,public),listOf(local,alias)))
            assertThrows(UnknownHostException::class.java) { PublicLookup.bootstrap("ali",host,dns { unsafe }) }
        for ((provider,target) in listOf("system" to host,"dnspod" to host,"dnspod" to "doh.pub",
            "ali" to "other.com","ali" to "localhost","114" to host))
            assertThrows(UnknownHostException::class.java) { PublicLookup.bootstrap(provider,target,dns { listOf(alias) }) }
    }

    @Test fun builtHttpsResolverRetainsItsRestrictedBootstrap() {
        // Verify the actual OkHttp client created by the DoH builder, without a
        // network request. The builder can replace the provided client's DNS.
        for ((id,host) in listOf("ali" to "dns.alidns.com","dnspod" to "doh.pub")) {
            val calls = mutableListOf<String>()
            val service = PublicLookup.resolver(id,dns { calls += it; listOf(alias) })
                as okhttp3.dnsoverhttps.DnsOverHttps
            assertEquals(host,service.url.host)
            assertTrue(service.url.isHttps)
            val strategy = service.client.dns
            assertNotSame(Dns.SYSTEM,strategy)
            assertThrows(UnknownHostException::class.java) { strategy.lookup("other.example.org") }
            assertTrue(calls.isEmpty())
            if (id=="ali") assertEquals(listOf("223.5.5.5","223.6.6.6"),strategy.lookup(host).map { it.hostAddress })
            else assertThrows(UnknownHostException::class.java) { strategy.lookup(host) }
            assertEquals(listOf(host),calls)
        }
    }

    @Test fun componentClientKeepsPublicAndSystemResolversSeparate() {
        val outside = mutableListOf<String>()
        val inside = mutableListOf<String>()
        val resolver = cn.liuguang.cinema.catalog.DirectoryLookup(
            dns { outside += it; listOf(public) }, dns { inside += it; listOf(local) })
        assertEquals(listOf(public),resolver.lookup("Video.Example.Org."))
        val lan = listOf("intranet","router.local","server.lan","host.home.arpa","127.0.0.1","192.168.1.2","::1")
        lan.forEach { assertEquals(listOf(local),resolver.lookup(it)) }
        assertEquals(listOf("video.example.org"),outside)
        assertEquals(lan,inside)
        val client = okhttp3.OkHttpClient.Builder().dns(resolver).build()
        try {
            com.github.catvod.crawler.Spider.installDirectoryTransport(client)
            assertSame(resolver,com.github.catvod.crawler.Spider.safeDns())
            assertSame(client,com.github.catvod.net.OkHttp.client())
        } finally {
            com.github.catvod.crawler.Spider.installDirectoryTransport(null)
        }
    }

    @Test fun failureAndExpiryNeverCachePrivateData() {
        var now = 0L
        var n = 0
        val lookup = PublicLookup(dns { throw UnknownHostException() }, {
            dns { n++; if (n == 1) listOf(public,local) else listOf(public) }
        }, { now })
        lookup.configure("dnspod")
        assertThrows(UnknownHostException::class.java) { lookup.lookup("www.example.org") }
        assertEquals(listOf(public),lookup.lookup("www.example.org"))
        assertEquals(listOf(public),lookup.lookup("WWW.EXAMPLE.ORG."))
        assertEquals(2,n)
        now = TimeUnit.SECONDS.toNanos(61)
        assertEquals(listOf(public),lookup.lookup("www.example.org"))
        assertEquals(3,n)
        lookup.configure("system")
        assertThrows(UnknownHostException::class.java) { lookup.lookup("www.example.org") }
    }
    @Test fun changingSettingsInvalidatesWorkAndDoesNotJoinOldProvider() = runBlocking {
        val ready = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val calls = AtomicInteger()
        val lookup = PublicLookup(dns { listOf(alias) }, { provider -> dns {
            calls.incrementAndGet()
            if (provider == "ali") {
                ready.countDown()
                check(finish.await(3,TimeUnit.SECONDS))
            }
            listOf(public)
        } })
        lookup.configure("ali")
        val request = async(Dispatchers.IO) { runCatching { lookup.lookup("www.example.org") } }
        assertTrue(ready.await(2,TimeUnit.SECONDS))
        try {
            lookup.configure("dnspod")
            assertEquals(listOf(public),lookup.lookup("www.example.org"))
        } finally { finish.countDown() }
        assertTrue(request.await().exceptionOrNull() is UnknownHostException)
        assertEquals(2,calls.get())
    }
}
