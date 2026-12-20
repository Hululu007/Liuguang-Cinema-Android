package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.CloudRangeProxy
import cn.liuguang.cinema.player.DavTransport
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import okhttp3.*
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class DavReadAheadTest {
    private val listener = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"),0) }
    private val root = "http://127.0.0.1:" + listener.port + "/dav"
    private val url = root + "/folder/movie.mp4"
    private val sample = Random(3508).nextBytes(2 * 1024 * 1024 + 29)
    private val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).retryOnConnectionFailure(false)
        .callTimeout(6,TimeUnit.SECONDS).build()
    private val proxy = CloudRangeProxy()
    private val config = CloudSettings.Accel(true,3,2)
    private val token = Credentials.basic("fixture","local")
    private val headers = mapOf("Authorization" to token)
    private val requests = CopyOnWriteArrayList<RecordedRequest>()

    @After fun close() {
        proxy.stop()
        client.connectionPool.evictAll()
        listener.shutdown()
    }

    private fun route(fetch: (RecordedRequest) -> MockResponse): String {
        listener.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests.add(request)
                return fetch(request)
            }
        }
        return proxy.register(url,headers,config,"movie.mp4",DavTransport.blockSize(config,1),root)
    }

    private fun get(path: String, range: String? = null) = client.newCall(Request.Builder().url(path)
        .apply { if (range != null) header("Range",range) }.build()).execute()

    private fun slice(request: RecordedRequest, version: String? = "one"): MockResponse {
        val spec = request.getHeader("Range")?.substringAfter('=') ?: return full()
        val first = spec.substringBefore('-').toInt()
        val last = (spec.substringAfter('-').toIntOrNull() ?: sample.lastIndex).coerceAtMost(sample.lastIndex)
        return MockResponse().setResponseCode(206)
            .apply { if (version != null) setHeader("ETag","\"$version\"") }
            .setHeader("Content-Range","bytes $first-$last/"+sample.size)
            .setBody(Buffer().write(sample,first,last-first+1))
    }
    private fun full() = MockResponse().setBody(Buffer().write(sample))

    @Test fun onlyVerifiedDavFilesUseTheBoundedWindowAndEpisodeSwitchDropsIt() {
        val source = Playback(singleFilm("movie",url,"server:qa"),headers=headers,davRoot=root)
        assertTrue(DavTransport.parallel(source,config))
        for (play in listOf(source.copy(publicOnly=true),source.copy(davRoot=""),source.copy(davRoot=root+"/other"),
            source.copy(cloudSource="server:other"),source.copy(film=singleFilm("movie",url,"another-site")),
            source.copy(stream=root+"/%2Fprivate",resolvedIndex=0),source.selectEpisode(0,0)))
            assertFalse(DavTransport.parallel(play,config))
        assertTrue(source.selectEpisode(0,0).headers.isEmpty())
        assertFalse(DavTransport.parallel(source,config.copy(enabled=false)))
        assertFalse(DavTransport.parallel(source,config.copy(threads=1)))
        assertEquals(listOf(512,1024,1536,2048),(1..4).map { DavTransport.blockSize(config,it)/1024 })
        assertEquals(1024*1024,DavTransport.blockSize(config.copy(chunkMb=1),4))
        assertTrue(DavTransport.blockSize(config.copy(chunkMb=8,threads=6),4)*6 <= CloudRangeProxy.MAX_WINDOW)
    }

    @Test fun higherLimitsPreserveTheSharedMemoryBudgetAndShrinkSlowChunks() {
        val kb = 1024
        val max = 2048 * kb
        for (connections in 1..12) {
            val settings = config.copy(threads=connections,chunkMb=16)
            assertTrue(DavTransport.blockSize(settings,4)*connections <= CloudRangeProxy.MAX_WINDOW)
        }
        assertEquals(192*kb,DavTransport.nextSize(192*kb,1200,max))
        assertEquals(384*kb,DavTransport.nextSize(192*kb,1,max))
        assertEquals(320*kb,DavTransport.nextSize(2048*kb,3000,max))
        assertEquals(max,DavTransport.nextSize(2048*kb,0,max))
        assertEquals(144*kb,DavTransport.nextSize(512*kb,180,144*kb))
    }

    @Test fun malformedDateDoesNotEnableVersionedParallelReads() {
        val route = route { slice(it,null).setHeader("Last-Modified","yesterday") }
        get(route,"bytes=2048-").use { assertArrayEquals(sample.copyOfRange(2048,sample.size),it.body!!.bytes()) }
        assertEquals("顺序读取",proxy.davReadAhead())
        assertTrue(requests.all { it.getHeader("If-Range") == null })
    }

    @Test fun openingRangeIsPlayableAndSubsequentBlocksAreContiguousAndConcurrent() {
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val route = route { request ->
            peak.accumulateAndGet(active.incrementAndGet(),::maxOf)
            try { Thread.sleep(55); slice(request) } finally { active.decrementAndGet() }
        }
        get(route,"bytes=101-").use {
            assertEquals(206,it.code)
            assertArrayEquals(sample.copyOfRange(101,sample.size),it.body!!.bytes())
        }
        assertEquals("bytes=101-65636",requests.first().getHeader("Range"))
        assertTrue(peak.get() in 2..3)
        assertTrue(proxy.davReadAhead().contains("并行"))
        val ranges = requests.map { request ->
            assertEquals(token,request.getHeader("Authorization"))
            val spec = request.getHeader("Range")!!.substringAfter('=')
            spec.substringBefore('-').toInt()..spec.substringAfter('-').toInt()
        }.sortedBy { it.first }
        assertTrue(ranges.zipWithNext().all { (a,b) -> a.last+1 == b.first })
        assertTrue(requests.drop(1).all { it.getHeader("If-Range") == "\"one\"" })
        get(route,"bytes=57412-89532").use {
            assertArrayEquals(sample.copyOfRange(57412,89533),it.body!!.bytes())
        }
        proxy.clearRoutes()
        assertEquals("",proxy.davReadAhead())
        get(route).use { assertEquals(404,it.code) }
    }

    @Test fun ignoredRangeReusesTheOriginalResponseAndSkipsExactlyOnce() {
        val route = route { full() }
        get(route,"bytes=51019-291573").use {
            assertEquals(206,it.code)
            assertArrayEquals(sample.copyOfRange(51019,291574),it.body!!.bytes())
        }
        assertEquals(1,requests.size)
        assertEquals("顺序读取",proxy.davReadAhead())
    }

    @Test fun singleSmallResponseAndUnversionedFilesAvoidSplicing() {
        val route = route { slice(it,null) }
        get(route,"bytes=110-229").use {
            assertArrayEquals(sample.copyOfRange(110,230),it.body!!.bytes())
        }
        assertEquals(1,requests.size)
        get(route).use { assertArrayEquals(sample,it.body!!.bytes()) }
        assertEquals(2,requests.size)
        assertNull(requests.last().getHeader("Range"))
        assertEquals("顺序读取",proxy.davReadAhead())
    }

    @Test fun changedObjectCannotCompleteThePartiallyWrittenResponse() {
        val route = route { slice(it,if (it.getHeader("If-Range") == null) "one" else "two") }
        get(route).use { response ->
            assertEquals(200,response.code)
            assertTrue(runCatching { response.body!!.bytes() }.exceptionOrNull() is IOException)
        }
        assertTrue(requests.size >= 2)
    }

    @Test fun sameHostRedirectOutsideDirectoryLosesBasicAndLocalPortSwitchIsRejected() {
        val path = route {
            if (it.path == "/asset") full()
            else MockResponse().setResponseCode(302).setHeader("Location","/asset")
        }
        get(path).use { assertArrayEquals(sample,it.body!!.bytes()) }
        assertEquals(token,requests[0].getHeader("Authorization"))
        assertNull(requests[1].getHeader("Authorization"))
        val other = MockWebServer()
        other.start(InetAddress.getByName("127.0.0.1"),0)
        try {
            val blocked = route { MockResponse().setResponseCode(302)
                .setHeader("Location","http://127.0.0.1:"+other.port+"/dav/asset") }
            get(blocked).use { assertEquals(502,it.code) }
            assertEquals(0,other.requestCount)
        } finally { other.shutdown() }
    }
}
