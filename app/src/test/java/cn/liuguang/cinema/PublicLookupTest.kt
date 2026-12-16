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
