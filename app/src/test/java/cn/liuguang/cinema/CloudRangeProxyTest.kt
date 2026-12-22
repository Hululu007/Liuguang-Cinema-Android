package cn.liuguang.cinema

import cn.liuguang.cinema.data.CloudSettings
import cn.liuguang.cinema.player.CloudByteRange
import cn.liuguang.cinema.player.CloudRangeProxy
import cn.liuguang.cinema.player.readCloudChunk
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.net.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** Real HTTP in both directions. Offsets must not repeat the same 256-byte pattern. */
class CloudRangeProxyTest {
    private val block = 16 * 1024
    private val data = Random(7421).nextBytes(block * 5 + 137)
    private val upstream = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"),0) }
    private val proxy = CloudRangeProxy()
    private val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).retryOnConnectionFailure(false)
        .callTimeout(6,TimeUnit.SECONDS).build()

    @After fun close() {
        proxy.stop()
        upstream.shutdown()
        client.connectionPool.evictAll()
    }

    private fun route(threads: Int = 3,headers: Map<String,String> = emptyMap(), reply: (RecordedRequest) -> MockResponse): String {
        upstream.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = reply(request)
        }
        return proxy.register("http://127.0.0.1:${upstream.port}/media.bin",headers,
            CloudSettings.Accel(true,threads,1),chunkBytesOverride = block)
    }

    private fun full() = MockResponse().setBody(Buffer().write(data))
    private fun slice(first: Int,last: Int,total: Int = data.size) = MockResponse().setResponseCode(206)
        .setHeader("Content-Range","bytes $first-$last/$total")
        .setBody(Buffer().write(data,first,last-first+1))

    private fun get(url: String,range: String? = null) = client.newCall(Request.Builder().url(url)
        .apply { if (range != null) header("Range",range) }.build()).execute()

    @Test fun shortStartupAndSeekRangesGrowInPlaceWithoutLosingBytes() {
        val original = Random(492).nextBytes(7 * 1024 * 1024 + 34)
        val seen = CopyOnWriteArrayList<IntRange>()
        upstream.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = requireNotNull(request.getHeader("Range")).removePrefix("bytes=")
                val first = range.substringBefore('-').toInt()
                val last = range.substringAfter('-').toInt()
                seen += first..last
                return MockResponse().setResponseCode(206)
                    .setHeader("Content-Range","bytes $first-$last/${original.size}")
                    .setHeader("ETag","\"same\"")
                    .setBody(Buffer().write(original,first,last-first+1))
            }
        }
        val route = proxy.register(upstream.url("/movie.mkv").toString(),emptyMap(),CloudSettings.Accel(true,3,2))
        for (first in listOf(0,1234567,original.size - 2_200_007)) {
            seen.clear()
            get(route,"bytes=$first-").use { r ->
                assertEquals(206,r.code)
                assertArrayEquals(original.copyOfRange(first,original.size),r.body!!.bytes())
            }
            val parts = seen.filter { it.last != 0 }.sortedBy { it.first }
            assertEquals(first until first+192*1024,parts.first())
            assertTrue(parts.zipWithNext().all { (a,b) -> b.first == a.last+1 })
            assertEquals(original.lastIndex,parts.last().last)
            assertTrue(parts.any { it.last-it.first > 500*1024 })
        }
    }

    @Test fun ignoredRangeAfterSuccessfulProbeDoesNotReplayTheFilePrefix() {
        val url = route { if (it.getHeader("Range") == "bytes=0-0") slice(0,0) else full() }
        val offset = 2*block+19
        val last = offset+block+36
        get(url,"bytes=$offset-$last").use { response ->
            assertEquals(206,response.code)
            assertEquals("bytes $offset-$last/${data.size}",response.header("Content-Range"))
            val actual = response.body!!.bytes()
            assertFalse("Wrong data: received the start of the file for a nonzero range",
                actual.contentEquals(data.copyOf(actual.size)))
            assertArrayEquals(data.copyOfRange(offset,last+1),actual)
        }
    }

    private fun valid(request: RecordedRequest): MockResponse {
        val range = request.getHeader("Range") ?: return full()
        val spec = range.substringAfter('=')
        val first = spec.substringBefore('-').toInt()
        val last = spec.substringAfter('-').toIntOrNull() ?: data.lastIndex
        return slice(first,last)
    }

    @Test fun probeMustActuallyReturnByteZeroAndOneByteOnly() {
        val probes = listOf<() -> MockResponse>(
            { full().addHeader("Accept-Ranges","bytes") },
            { slice(1,1) },
            { slice(0,3) },
            { slice(0,0).removeHeader("Content-Range") },
            { slice(0,0).setChunkedBody("ab",1) },
            { slice(0,0).setHeader("Content-Range","items 0-0/50000") },
            { MockResponse().setResponseCode(503) }
        )
        for (probe in probes) {
            val ranges = CopyOnWriteArrayList<String?>()
            val url = route { request ->
                ranges += request.getHeader("Range")
                if (request.getHeader("Range") == "bytes=0-0") probe() else valid(request)
            }
            get(url,"bytes=123-45678").use { response ->
                assertEquals(206,response.code)
                assertArrayEquals(data.copyOfRange(123,45679),response.body!!.bytes())
            }
            assertEquals(listOf("bytes=0-0","bytes=123-45678"),ranges)
        }
    }

    @Test fun malformedUpstreamRangeNeverGetsSuccessHeadersOrUnboundedRetries() {
        val total = data.size
        val headers = listOf("bytes 0-99/$total","bytes 51-149/$total","bytes 50-150/$total",
            "bytes 50-149/*","bytes 50-149/149","bytes 50-149/0","bytes 50-149/999999",
            "bytes 50-149/9999999999999999999999","bytes 149-50/$total",
            "bytes 50-149/$total,bytes 0-1/$total","units 50-149/$total","bytes 50-149/$total invalid")
        for (bad in headers) {
            val calls = AtomicInteger()
            val url = route { request ->
                if (request.getHeader("Range") == "bytes=0-0") slice(0,0)
                else {
                    calls.incrementAndGet()
                    slice(50,149).setHeader("Content-Range",bad)
                }
            }
            get(url,"bytes=50-149").use {
                assertEquals(bad,502,it.code)
                assertEquals(0,it.body!!.bytes().size)
            }
            assertEquals(bad,2,calls.get())
        }
    }

    @Test fun mismatchedLengthMissingOrDuplicateHeaderAndEncodingFailClosedOnSingleAndParallelPaths() {
        val wrong = listOf<() -> MockResponse>(
            { slice(99,122).removeHeader("Content-Range") },
            { slice(99,122).addHeader("Content-Range","bytes 99-122/${data.size}") },
            { slice(99,122).setHeader("Content-Encoding","gzip") },
            { slice(99,122).setHeader("Content-Type","multipart/byteranges; boundary=bad") },
            { slice(99,122).setBody("short") },
            { slice(99,122).setHeader("Content-Length",Long.MAX_VALUE) },
            { slice(99,122).setChunkedBody("a".repeat(25),5) },
            { slice(99,122).setChunkedBody("b".repeat(23),5) },
            { MockResponse().setBody("x".repeat(24)) },
            { full().setHeader("Content-Range","bytes 99-122/${data.size}") }
        )
        for (threads in listOf(1,3)) for ((i,bad) in wrong.withIndex()) {
            val url = route(threads) { request ->
                if (request.getHeader("Range") == "bytes=0-0") slice(0,0) else bad()
            }
            get(url,"bytes=99-122").use {
                assertEquals("case=$i threads=$threads",502,it.code)
                assertEquals(0,it.body!!.bytes().size)
            }
        }
    }

    @Test fun rangeMetadataFromSourceDoesNotOverrideOffsetsOrEnableCompression() {
        val ranges = CopyOnWriteArrayList<Pair<String?,String?>>()
        val url = route(headers = mapOf("RANGE" to "bytes=0-7","If-Range" to "old","Accept-Encoding" to "gzip")) {
            ranges += it.getHeader("Range") to it.getHeader("Accept-Encoding")
            valid(it)
        }
        get(url,"bytes=150-222").use { assertArrayEquals(data.copyOfRange(150,223),it.body!!.bytes()) }
        assertEquals(listOf("bytes=0-0" to "identity","bytes=150-222" to "identity"),ranges)
    }

    @Test fun recoveringOnlyTheUnsentTailDoesNotDuplicateThePrefixOrInsertASecondResponse() {
        val ranges = CopyOnWriteArrayList<String?>()
        val url = route(threads=2) { request ->
            val range = request.getHeader("Range")
            ranges += range
            if (range == "bytes=$block-${2*block-1}") full() else valid(request)
        }
        get(url).use { response ->
            assertEquals(200,response.code)
            assertArrayEquals(data,response.body!!.bytes())
        }
        assertEquals(1,ranges.count { it == "bytes=$block-${data.lastIndex}" })
        ranges.clear()
        get(url,"bytes=63-45000").use { assertArrayEquals(data.copyOfRange(63,45001),it.body!!.bytes()) }
        assertEquals(listOf("bytes=63-45000"),ranges)
    }

    @Test fun versionChangeWhileStreamingLeavesAShortReadAndNeverSplicesDifferentObjects() {
        val conditions = CopyOnWriteArrayList<String?>()
        val url = route(threads=2) { request ->
            val spec = request.getHeader("Range").orEmpty()
            if (spec != "bytes=0-0") conditions += request.getHeader("If-Range")
            if (spec.startsWith("bytes=0-")) valid(request).setHeader("ETag","\"v1\"")
            else full().setHeader("ETag","\"v2\"")
        }
        get(url).use { response ->
            assertEquals(200,response.code)
            val input = response.body!!.byteStream()
            val out = java.io.ByteArrayOutputStream()
            assertThrows(IOException::class.java) { input.copyTo(out) }
            assertArrayEquals(data.copyOf(block),out.toByteArray())
        }
        assertTrue(conditions.isNotEmpty() && conditions.all { it == "\"v1\"" })
    }

    @Test fun clientRangeGrammarSuffixAndOverflowAreHandledBeforeFetchingChunks() {
        val url = route { valid(it) }
        get(url,"bytes=-121").use { response ->
            assertEquals(206,response.code)
            assertArrayEquals(data.takeLast(121).toByteArray(),response.body!!.bytes())
        }
        get(url,"BYTES=77777-9223372036854775807").use { response ->
            assertArrayEquals(data.copyOfRange(77777,data.size),response.body!!.bytes())
        }
        get(url,"bytes=20001-").use { assertArrayEquals(data.copyOfRange(20001,data.size),it.body!!.bytes()) }
        val before = upstream.requestCount
        for (spec in listOf("bytes=-","bytes=-0","bytes=4-2","items=0-2","bytes=0-2,3-4","bytes=${data.size}-",
            "bytes=9223372036854775808-","bytes=+10-22","bytes=1--1")) {
            get(url,spec).use { response ->
                assertEquals(spec,416,response.code)
                assertEquals("bytes */${data.size}",response.header("Content-Range"))
            }
        }
        assertEquals(before,upstream.requestCount)
        val tail = CloudByteRange(Long.MAX_VALUE-5,Long.MAX_VALUE-1,Long.MAX_VALUE)
        assertEquals(tail,tail.chunk(tail.first,block))
    }

    @Test fun unknownLengthReadIsLimitedToRequestedSizePlusOneByte() {
        var read = 0
        val huge = object : java.io.InputStream() {
            override fun read(): Int { read++; return 1 }
            override fun read(dst: ByteArray,offset: Int,len: Int): Int {
                assertTrue(len <= block && dst.size <= block)
                read += len
                return len
            }
        }
        assertThrows(IOException::class.java) { huge.readCloudChunk(block) }
        assertEquals(block+1,read)
    }

    /** A server which never writes an upstream body. EOF here proves Call.cancel
     * closed the real socket, not just the Future waiting for it. */
    private fun cancelBlocked(cancel: String,blockProbe: Boolean = false,threads: Int = 3) {
        val origin = ServerSocket(0,8,InetAddress.getByName("127.0.0.1"))
        val pool = Executors.newCachedThreadPool()
        val expected = if (blockProbe) 1 else threads
        val opened = CountDownLatch(expected)
        val left = CountDownLatch(expected)
        val unexpected = CountDownLatch(1)
        val count = AtomicInteger()
        try {
            pool.execute {
                while (!origin.isClosed) {
                    val socket = try { origin.accept() } catch (_: IOException) { break }
                    pool.execute {
                        socket.use { channel ->
                            channel.soTimeout = 5000
                            val input = channel.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                            var probe = false
                            while (true) {
                                val line = input.readLine() ?: return@use
                                if (line.isEmpty()) break
                                if (line.equals("Range: bytes=0-0",true)) probe = true
                            }
                            if (probe && !blockProbe) {
                                val reply = "HTTP/1.1 206 Partial Content\r\nContent-Length: 1\r\n"+
                                    "Content-Range: bytes 0-0/${data.size}\r\nConnection: close\r\n\r\na"
                                channel.getOutputStream().write(reply.toByteArray())
                            } else {
                                if (count.incrementAndGet() > expected) unexpected.countDown()
                                opened.countDown()
                                try {
                                    if (input.read() < 0) left.countDown()
                                } catch (_: SocketException) { left.countDown() }
                            }
                        }
                    }
                }
            }
            val url = proxy.register("http://127.0.0.1:${origin.localPort}/blocked",emptyMap(),
                CloudSettings.Accel(true,threads,1),chunkBytesOverride=block)
            val request = client.newCall(Request.Builder().url(url).build())
            val result = pool.submit<Boolean> {
                try { request.execute().use { it.body!!.bytes() }; false } catch (_: IOException) { true }
            }
            assertTrue("upstream did not start",opened.await(3,TimeUnit.SECONDS))
            when (cancel) {
                "seek" -> request.cancel()
                "clear" -> proxy.clearRoutes()
                "stop" -> proxy.stop()
            }
            assertTrue("blocked sockets survived $cancel",left.await(2,TimeUnit.SECONDS))
            assertTrue(result.get(2,TimeUnit.SECONDS))
            assertFalse("cancelled work entered fallback",unexpected.await(180,TimeUnit.MILLISECONDS))
            if (cancel != "seek") assertFalse(proxy.isOwnUrl(url))
            val next = route { valid(it) }
            get(next,"bytes=4-21").use { assertArrayEquals(data.copyOfRange(4,22),it.body!!.bytes()) }
        } finally {
            origin.close()
            pool.shutdownNow()
            pool.awaitTermination(3,TimeUnit.SECONDS)
        }
    }

    @Test fun seekClosesEachBlockedChunkBeforeAnyHeadersAreCommitted() = cancelBlocked("seek")
    @Test fun clearAbortsTheProbeAndDoesNotPinStaleState() = cancelBlocked("clear",blockProbe=true)
    @Test fun stopClosesAnInFlightPassThroughAndCanRestart() = cancelBlocked("stop",threads=1)

    @Test fun validChunkedRangesPreserveOrderAcrossReusedBuffersAndShortLastPart() {
        val ranges = CopyOnWriteArrayList<String>()
        val url = route(threads=2) { request ->
            val item = request.getHeader("Range")!!
            ranges += item
            val first = item.substringAfter('=').substringBefore('-').toInt()
            val last = item.substringAfter('-').toInt()
            val bytes = Buffer().write(data,first,last-first+1)
            slice(first,last).setChunkedBody(bytes,997)
                .also { if (first == 41) it.setBodyDelay(80,TimeUnit.MILLISECONDS) }
        }
        get(url,"bytes=41-").use {
            assertEquals(206,it.code)
            assertArrayEquals(data.copyOfRange(41,data.size),it.body!!.bytes())
        }
        assertEquals(7,ranges.size)
        assertEquals(7,ranges.distinct().size)
    }

    @Test fun ignoredRangeWithChunkedTransferRequiresAStableObjectBeforeUsingTheProbeSize() {
        val strong = "\"fixture-v1\""
        val start = block+11
        val end = 3*block+37
        for (threads in listOf(1,3)) {
            val url = route(threads) { request ->
                if (request.getHeader("Range") == "bytes=0-0") slice(0,0).addHeader("ETag",strong)
                else MockResponse().setChunkedBody(Buffer().write(data),701).addHeader("ETag",strong)
            }
            get(url,"bytes=$start-$end").use { response ->
                assertEquals(206,response.code)
                assertEquals("bytes $start-$end/${data.size}",response.header("Content-Range"))
                assertArrayEquals(data.copyOfRange(start,end+1),response.body!!.bytes())
            }
            get(url,"bytes=-87").use { response ->
                assertEquals(206,response.code)
                assertArrayEquals(data.takeLast(87).toByteArray(),response.body!!.bytes())
            }
        }
        for (etag in listOf(null,"W/\"weak\"")) {
            val unstable = route { request ->
                (if (request.getHeader("Range") == "bytes=0-0") slice(0,0)
                else MockResponse().setChunkedBody(Buffer().write(data),321)).apply {
                    if (etag != null) addHeader("ETag",etag)
                }
            }
            get(unstable,"bytes=$start-$end").use { assertEquals(502,it.code) }
        }
    }

    @Test fun smallIgnoredRangeDoesNotCommitAShortOrOversizedFinalSlice() {
        for (length in listOf(data.size-1,data.size+1)) {
            val url = route(threads=1) { request ->
                (if (request.getHeader("Range") == "bytes=0-0") slice(0,0)
                 else MockResponse().setChunkedBody(Buffer().write(data.copyOf(length)),19))
                    .addHeader("ETag","\"same\"")
            }
            get(url,"bytes=-300").use { response ->
                assertEquals(502,response.code)
                assertEquals(0,response.body!!.bytes().size)
            }
        }
    }

    @Test fun conflictingRepresentationHeadersAreRejectedRatherThanUsingTheLastValue() {
        for (name in listOf("ETag","Last-Modified","Content-Type")) {
            val url = route { request ->
                if (request.getHeader("Range") == "bytes=0-0") slice(0,0)
                else valid(request).addHeader(name,"other").addHeader(name,"expected")
            }
            get(url,"bytes=50-199").use { assertEquals(name,502,it.code) }
        }
    }

    @Test fun knownSizeIsNotLostWhenFullResponseHasNoContentLength() {
        val url = route(threads=1) { request ->
            if (request.getHeader("Range") == "bytes=0-0") slice(0,0)
            else MockResponse().setChunkedBody(Buffer().write(data,0,block+17),2000)
        }
        get(url).use { response ->
            assertEquals(200,response.code)
            assertEquals(data.size.toLong(),response.body!!.contentLength())
            assertThrows(IOException::class.java) { response.body!!.bytes() }
        }
    }

    @Test fun cancelledWindowsKeepTheirByteBudgetWhileAWorkerIsStillUnwinding() {
        val budget = java.util.concurrent.Semaphore(block)
        val pool = Executors.newFixedThreadPool(1) as java.util.concurrent.ThreadPoolExecutor
        val entered = CountDownLatch(1)
        val exit = CountDownLatch(1)
        try {
            val window = requireNotNull(cn.liuguang.cinema.player.CloudChunkWindow.reserve(budget,block))
            window.use {
                val task = window.submit(pool) {
                    entered.countDown()
                    while (exit.count > 0) {
                        try { exit.await() } catch (_: InterruptedException) { /* simulate slow cleanup */ }
                    }
                }
                assertTrue(entered.await(2,TimeUnit.SECONDS))
                val queued = window.submit(pool) { fail("queued task ran after cancellation") }
                assertTrue(queued.cancel(true))
                assertTrue(task.cancel(true))
            }
            assertNull(cn.liuguang.cinema.player.CloudChunkWindow.reserve(budget,1))
            exit.countDown()
            pool.submit {}.get(2,TimeUnit.SECONDS)
            assertEquals(block,budget.availablePermits())
            pool.shutdown()
            requireNotNull(cn.liuguang.cinema.player.CloudChunkWindow.reserve(budget,block)).use { rejected ->
                assertThrows(java.util.concurrent.RejectedExecutionException::class.java) { rejected.submit(pool) {} }
            }
            assertEquals(block,budget.availablePermits())
        } finally {
            exit.countDown()
            pool.shutdownNow()
            pool.awaitTermination(3,TimeUnit.SECONDS)
        }
    }

    @Test fun crossPortRedirectKeepsTheByteRangeButDropsPrivateHeaders() {
        val cdn = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"),0) }
        try {
            cdn.enqueue(slice(0,0))
            cdn.enqueue(slice(128,594))
            val url = route(headers=mapOf("Cookie" to "test=value","Authorization" to "test",
                "X-Api-Key" to "test","User-Agent" to "CinemaTest")) {
                MockResponse().setResponseCode(302).setHeader("Location","http://127.0.0.1:${cdn.port}/file")
            }
            get(url,"bytes=128-594").use { assertArrayEquals(data.copyOfRange(128,595),it.body!!.bytes()) }
            for (range in listOf("bytes=0-0","bytes=128-594")) {
                val direct = requireNotNull(upstream.takeRequest(2,TimeUnit.SECONDS))
                val redirected = requireNotNull(cdn.takeRequest(2,TimeUnit.SECONDS))
                assertEquals(range,redirected.getHeader("Range"))
                assertEquals("CinemaTest",redirected.getHeader("User-Agent"))
                for (key in listOf("Cookie","Authorization","X-Api-Key")) {
                    assertNotNull(direct.getHeader(key))
                    assertNull(redirected.getHeader(key))
                }
            }
        } finally { cdn.shutdown() }
    }

    @Test fun acceleratedBufferPlanIsCappedAndSessionResetRevokesTheOriginalUrl() {
        val base = cn.liuguang.cinema.player.BufferPlan.plan(2,false,false,false,256)
        val plan = cn.liuguang.cinema.player.CloudPlayback.adjustPlan(base,CloudSettings.Accel(true,6,8),true)
        assertTrue(plan.bytes - base.bytes <= 16*1024*1024)
        assertTrue(plan.ceiling - base.ceiling <= 16*1024*1024)
        assertTrue(plan.start > base.start && plan.resume > plan.start && plan.resume <= plan.min)
        val weak = cn.liuguang.cinema.player.BufferPlan.plan(2,false,true,false,256)
        val low = cn.liuguang.cinema.player.CloudPlayback.adjustPlan(weak,CloudSettings.Accel(true,3,2),true)
        assertTrue(low.start >= plan.start && low.resume >= weak.resume)
        assertEquals(base.start,cn.liuguang.cinema.player.CloudPlayback.adjustPlan(base,CloudSettings.Accel(true,1,1),true).start)
        val old = route { valid(it) }
        proxy.clearRoutes()
        val fresh = route { valid(it) }
        get(old).use { assertEquals(404,it.code) }
        assertEquals(0,upstream.requestCount)
        get(fresh,"bytes=150-222").use { assertArrayEquals(data.copyOfRange(150,223),it.body!!.bytes()) }
    }

    @Test fun sourceWithoutRangeStreamsFullIdentityAndIsMarkedNonSeekable() {
        val ranges = CopyOnWriteArrayList<String?>()
        val url = route { request ->
            ranges += request.getHeader("Range")
            full()
        }
        val offset = 2*block + 19
        val last = offset + block + 36
        get(url,"bytes=$offset-$last").use { response ->
            assertEquals(200,response.code)
            assertNull(response.header("Content-Range"))
            assertNull(response.header("Accept-Ranges"))
            assertArrayEquals(data,response.body!!.bytes())
        }
        assertFalse(proxy.supportsRandomAccess(url))
        ranges.clear()
        get(url,"bytes=$offset-$last").use { response ->
            assertEquals(200,response.code)
            assertArrayEquals(data,response.body!!.bytes())
        }
        assertTrue("subsequent requests must not send Range to a non-range origin",
            ranges.all { it == null })
    }
}
