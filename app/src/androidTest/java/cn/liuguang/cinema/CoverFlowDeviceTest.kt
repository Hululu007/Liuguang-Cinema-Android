package cn.liuguang.cinema

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.CoverArt
import coil3.SingletonImageLoader
import coil3.decode.DataSource
import coil3.request.SuccessResult
import kotlinx.coroutines.*
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Executed only in the isolated guest build. This creates no external traffic. */
class CoverFlowDeviceTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val app = runner.targetContext
    private fun log(summary: String) =
        runner.sendStatus(0,Bundle().apply { putString("stream","\nQA artwork $summary\n") })

    @Test fun visibleCoversAndReuse() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("coverQA")=="1")
        check(BuildConfig.BUILD_TYPE=="debug" && BuildConfig.APPLICATION_ID==app.packageName &&
            app.packageName=="cn.liuguang.cinema.inventoryqa.debug")
        val payload = ByteArrayOutputStream().apply {
            val b = Bitmap.createBitmap(480,720, Bitmap.Config.ARGB_8888)
            try {
                b.eraseColor(Color.rgb(40,130,205))
                check(b.compress(Bitmap.CompressFormat.PNG,100,this))
            } finally { b.recycle() }
        }.toByteArray()
        val received = CountDownLatch(5)
        val counts = ConcurrentHashMap<String,AtomicInteger>()
        val hits = { key:String -> counts[key]?.get() ?: 0 }
        val host = InetAddress.getByName("127.0.0.1")
        var other = ""
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    counts.getOrPut(path) { AtomicInteger() }.incrementAndGet()
                    if (path.startsWith("/leaving")) received.countDown()
                    if (path=="/move") return MockResponse().setResponseCode(302).setHeader("Location",other)
                    if (path=="/custom" && (request.getHeader("Referer")!="https://example.org/grid/" ||
                        request.getHeader("User-Agent")!="Poster/3")) return MockResponse().setResponseCode(403)
                    return MockResponse().setHeader("Cache-Control","public,max-age=86400")
                        .setHeader("Content-Type","image/png").setBody(Buffer().write(payload))
                        .setHeadersDelay(if (path.startsWith("/leaving")) 1200 else 85,TimeUnit.MILLISECONDS)
                }
            }
            server.start(host,0)
            val root = "http://127.0.0.1:${server.port}"
            CoverArt.installImageLoader(app)
            val loader = SingletonImageLoader.get(app)
            fun request(path:String) = checkNotNull(CoverArt.request(app,root+path,false)).newBuilder()
                .size(240,360).build()
            runBlocking(Dispatchers.IO) {
                val tick = { SystemClock.elapsedRealtime() }
                val first = tick()
                val result = loader.execute(request("/first"))
                val loaded = tick()
                assertTrue(result is SuccessResult)
                val seen = loader.execute(request("/first")) as SuccessResult
                log("firstMs=${loaded-first} repeatMs=${tick()-loaded} source=${seen.dataSource} http=${hits("/first")}")
                assertEquals(DataSource.MEMORY_CACHE,seen.dataSource)
                assertEquals(1,hits("/first"))
                val start = tick()
                val tiles = (0 until 16).map { i -> async {
                    val tile = loader.execute(request("/tile${i%8}"))
                    check(tile is SuccessResult)
                    tick()-start
                } }.awaitAll().sorted()
                val requests = (0 until 8).sumOf { hits("/tile$it") }
                log("grid=16 unique=8 requests=$requests firstMs=${tiles.first()} p95Ms=${tiles[14]} lastMs=${tiles.last()}")
                assertTrue(loader.execute(request("/custom@Referer=https://example.org/grid/@User-Agent=Poster/3")) is SuccessResult)
                MockWebServer().use { redirect ->
                    redirect.enqueue(MockResponse().setHeader("Content-Type","image/png").setBody(Buffer().write(payload)))
                    redirect.start(host,0)
                    other = "http://127.0.0.1:${redirect.port}/other"
                    val redirected = loader.execute(request("/move@Referer=https://example.org/grid/@User-Agent=Poster/3"))
                    assertTrue(redirected is SuccessResult)
                    val incoming = checkNotNull(redirect.takeRequest(2,TimeUnit.SECONDS))
                    assertNotEquals("Poster/3",incoming.getHeader("User-Agent"))
                    assertNotEquals("https://example.org/grid/",incoming.getHeader("Referer"))
                }
                val cancelled = (0 until 5).map { i -> launch { loader.execute(request("/leaving$i")) } }
                check(received.await(4,TimeUnit.SECONDS))
                cancelled.forEach { it.cancel() }
                cancelled.joinAll()
                delay(120)
                val blocked = CoverArt.isHostCircuitOpen(root)
                val recovered = loader.execute(request("/return")) is SuccessResult
                log("canceled=5 hostBlocked=$blocked recovered=$recovered")
                assertFalse(blocked)
                assertTrue(recovered)
                assertEquals(8,requests)
            }
        }
    }
}
