package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.DirectoryTransport
import com.github.catvod.Init
import com.github.catvod.crawler.Spider
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class DirectoryTransportTest {
    private val base = OkHttpClient()
    private val request = Request.Builder().url("https://catalog.example.invalid/test").build()
    private fun answer(chain: Interceptor.Chain, message: String) = Response.Builder().request(chain.request())
        .protocol(Protocol.HTTP_1_1).code(200).message("OK").body(message.toResponseBody()).build()
    private fun reply(value: String) = Interceptor { answer(it,value) }
    private fun fetch(client: OkHttpClient = Spider.client()) =
        client.newCall(request).execute().use { it.body!!.string() }

    @Test fun cachedClientRoutesNewCallsOnlyToTheCurrentSiteAndRuntime() {
        val directory = DirectoryTransport()
        val cached: OkHttpClient
        val oldCall: Call
        val stale: Runnable
        directory.open("one",base,reply("first")).use {
            cached = Spider.client().newBuilder().followRedirects(false).build()
            assertSame(base.connectionPool,cached.connectionPool)
            assertNotSame(base.dispatcher,cached.dispatcher)
            assertEquals("first",fetch(cached))
            oldCall = cached.newCall(request)
            stale = DirectoryTransport.bind { fail("expired callback ran") }
        }
        assertThrows(DirectoryTransport.Expired::class.java) { Spider.client() }
        directory.open("one",base,reply("second")).use {
            assertEquals("second",fetch(cached))
            assertThrows(IOException::class.java) { oldCall.execute().close() }
            stale.run()
            assertEquals("second",fetch())
        }
        directory.open("two",base,reply("other")).use {
            assertThrows(DirectoryTransport.Expired::class.java) { cached.newCall(request) }
            assertEquals("other",fetch())
        }
        DirectoryTransport().open("one",base,reply("rebuilt")).use {
            assertThrows(DirectoryTransport.Expired::class.java) { cached.newCall(request) }
            assertEquals("rebuilt",fetch())
        }
    }

    @Test fun explicitCallbackAndAlreadyCreatedCallKeepTheirOriginAcrossThreads() {
        val pool = Executors.newSingleThreadExecutor()
        try {
            DirectoryTransport().open("first",base,reply("bound")).use {
                val callback = DirectoryTransport.bind { assertEquals("bound",fetch()) }
                val prepared = Spider.client().newCall(request)
                pool.submit {
                    assertThrows(DirectoryTransport.Expired::class.java) { Spider.client() }
                    assertEquals("bound",prepared.execute().use { it.body!!.string() })
                    DirectoryTransport().open("second",base,reply("restored")).use {
                        callback.run()
                        assertEquals("restored",fetch())
                    }
                    assertThrows(DirectoryTransport.Expired::class.java) { Spider.client() }
                }.get(3,TimeUnit.SECONDS)
                val async = CompletableFuture<String>()
                Spider.client().newCall(request).enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) { async.completeExceptionally(e) }
                    override fun onResponse(call: Call, response: Response) {
                        response.use { async.complete(it.body!!.string()) }
                    }
                })
                assertEquals("bound",async.get(3,TimeUnit.SECONDS))
                val future = CompletableFuture<String>()
                Init.execute {
                    try { future.complete(fetch()) } catch (e: Throwable) { future.completeExceptionally(e) }
                }
                assertEquals("bound",future.get(3,TimeUnit.SECONDS))
            }
        } finally { pool.shutdownNow() }
    }

    @Test fun onlyArchiveBootstrapMayCacheANeutralClientAndNoSiteStateTravelsWithIt() {
        val directory = DirectoryTransport()
        val delegate = OkHttpClient.Builder().addInterceptor { chain ->
            assertNull(chain.request().header("Cookie"))
            assertNull(chain.request().header("X-Private"))
            assertEquals("video/*",chain.request().header("Accept"))
            answer(chain,"second")
        }.build()
        var inherited = 0
        val jar = object : CookieJar {
            override fun loadForRequest(url: HttpUrl): List<Cookie> {
                inherited++
                return listOf(Cookie.Builder().domain(url.host).name("fixture").value("old").build())
            }
            override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) { inherited++ }
        }
        lateinit var sdk: OkHttpClient
        lateinit var changedInSecond: OkHttpClient
        lateinit var previous: Call
        val local = directory.open("first",base,reply("first")).use {
            directory.bootstrap {
                sdk = Spider.client().newBuilder().cookieJar(jar).addInterceptor { chain ->
                    inherited++
                    chain.proceed(chain.request().newBuilder().header("X-Private","first").build())
                }.build()
                previous = sdk.newCall(request)
            }
            Spider.client()
        }
        directory.open("second",delegate).use {
            assertThrows(DirectoryTransport.Expired::class.java) { local.newCall(request) }
            assertThrows(IOException::class.java) { previous.execute().close() }
            val clean = request.newBuilder().header("Accept","video/*").build()
            sdk.newCall(clean).execute().use { assertEquals("second",it.body!!.string()) }
            changedInSecond = sdk.newBuilder().addInterceptor { chain ->
                inherited++
                chain.proceed(chain.request().newBuilder().header("Cookie","second").build())
            }.build()
            for (name in listOf("Authorization","Cookie","X-Private","Proxy-Authorization","X-Api-Key")) {
                val changed = clean.newBuilder().header(name,"fixture").build()
                assertThrows(IOException::class.java) { sdk.newCall(changed) }
            }
            val late = sdk.newBuilder().apply {
                interceptors().add(0,Interceptor { chain ->
                    chain.proceed(chain.request().newBuilder().header("X-Private","late").build())
                })
            }.build()
            assertThrows(IOException::class.java) { late.newCall(clean).execute().close() }
            assertEquals(0,inherited)
        }
        directory.open("first",delegate).use {
            val clean = request.newBuilder().header("Accept","video/*").build()
            changedInSecond.newCall(clean).execute().use { assertEquals("second",it.body!!.string()) }
            assertEquals(0,inherited)
        }
        directory.open("second",base,reply("current bridge")).use {
            assertEquals("current bridge",fetch(sdk))
            val marker = request.newBuilder().header("Cookie","lg_site="+"a".repeat(32)).build()
            assertThrows(IOException::class.java) { sdk.newCall(marker).execute().close() }
        }
        directory.open("second",base,reply("current bridge"),mapped=true).use {
            val marker = request.newBuilder().header("Cookie","lg_site="+"a".repeat(32)).build()
            sdk.newCall(marker).execute().use { assertEquals("current bridge",it.body!!.string()) }
            val mixed = marker.newBuilder().addHeader("Cookie","private").build()
            assertThrows(IOException::class.java) { sdk.newCall(mixed).execute().close() }
        }
        DirectoryTransport().open("first",base,reply("unrelated")).use {
            assertThrows(DirectoryTransport.Expired::class.java) { sdk.newCall(request) }
        }
    }

    @Test fun failedBootstrapCannotPromoteTheFollowingSiteOrItsCallbacks() {
        val directory = DirectoryTransport()
        val local = directory.open("one",base,reply("one")).use {
            assertThrows(IllegalArgumentException::class.java) {
                directory.bootstrap { throw IllegalArgumentException() }
            }
            Spider.client()
        }
        directory.open("two",base,reply("two")).use {
            assertThrows(DirectoryTransport.Expired::class.java) { local.newCall(request) }
        }
    }

    @Test fun sameArchiveTemplateCancellationCannotReachAnotherSitesQueue() {
        val directory = DirectoryTransport()
        lateinit var sdk: OkHttpClient
        directory.open("init",base,reply("init")).use { directory.bootstrap { sdk = Spider.client() } }
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        lateinit var firstCall: Call
        lateinit var cancelFirst: Runnable
        try {
            val first = pool.submit<Boolean> {
                directory.open("one",base,Interceptor { chain ->
                    started.countDown()
                    check(release.await(4,TimeUnit.SECONDS))
                    answer(chain,"late")
                }).use {
                    firstCall = sdk.newCall(request.newBuilder().tag("same").build())
                    cancelFirst = DirectoryTransport.bind { com.github.catvod.net.OkHttp.cancel(sdk,"same") }
                    try { firstCall.execute().close(); false } catch (_: IOException) { true }
                }
            }
            assertTrue(started.await(3,TimeUnit.SECONDS))
            directory.open("two",base,reply("second")).use {
                com.github.catvod.net.OkHttp.cancel(sdk,"same")
                com.github.catvod.net.OkHttp.cancelAll(sdk)
                assertFalse(firstCall.isCanceled())
                assertEquals("second",fetch(sdk))
                cancelFirst.run()
                assertTrue(firstCall.isCanceled())
                assertEquals("second",fetch(sdk))
            }
            release.countDown()
            assertTrue(first.get(3,TimeUnit.SECONDS))
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun implicitCancellationIncludesTheSameSitesCachedClient() {
        val directory = DirectoryTransport()
        val cached = directory.open("one",base).use { Spider.client() }
        for (all in listOf(false,true)) {
            directory.open("one",base,Interceptor { chain ->
                com.github.catvod.net.OkHttp.cancel("another")
                assertFalse(chain.call().isCanceled())
                if (all) com.github.catvod.net.OkHttp.cancelAll()
                else com.github.catvod.net.OkHttp.cancel("same")
                assertTrue(chain.call().isCanceled())
                answer(chain,"late")
            }).use {
                val call = cached.newCall(request.newBuilder().tag("same").build())
                assertThrows(IOException::class.java) { call.execute().close() }
                assertTrue(call.isCanceled())
            }
        }
    }

    @Test fun concurrentRevocationStopsOnlyTheOwningCall() {
        val directory = DirectoryTransport()
        val started = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        try {
            directory.open("first",base,Interceptor { chain ->
                started.countDown()
                check(resume.await(4,TimeUnit.SECONDS))
                answer(chain,"late")
            }).use { scope ->
                val prepared = Spider.client().newCall(request)
                val first = pool.submit<Boolean> {
                    try { prepared.execute().close(); false } catch (_: IOException) { true }
                }
                assertTrue(started.await(3,TimeUnit.SECONDS))
                val other = CompletableFuture<String>()
                val second = Thread {
                    directory.open("second",base,reply("independent")).use {
                        scope.revoke().forEach(Call::cancel)
                        other.complete(fetch())
                    }
                }
                second.start()
                assertEquals("independent",other.get(3,TimeUnit.SECONDS))
                second.join(2000)
                assertFalse(second.isAlive)
                assertThrows(DirectoryTransport.Expired::class.java) { Spider.client() }
                resume.countDown()
                assertTrue(first.get(3,TimeUnit.SECONDS))
            }
        } finally {
            resume.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun cachedReaderStillHonorsTheCurrentActionsSingleTransmissionRule() {
        val directory = DirectoryTransport()
        val cached = directory.open("same",base,reply("init")).use { Spider.client() }
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(307).addHeader("Location","/never"))
            server.enqueue(MockResponse().setBody("unexpected"))
            val task = Request.Builder().url(server.url("/save")).post(FormBody.Builder().add("mode","3").build()).build()
            directory.open("same",base,singleAttempt=true).use {
                cached.newCall(task).execute().use { assertEquals(307,it.code) }
            }
            assertEquals(1,server.requestCount)
            assertEquals("/save",server.takeRequest().path)
        }
    }

    @Test fun revocationRetainsControlOfAStrictResponseUntilItsBodyCloses() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("delayed").setBodyDelay(2,TimeUnit.SECONDS))
            DirectoryTransport().open("one",base,singleAttempt=true).use { scope ->
                val task = request.newBuilder().url(server.url("/reply")).build()
                Spider.client().newCall(task).execute().use { response ->
                    val live = scope.revoke()
                    assertTrue(live.isNotEmpty())
                    live.forEach(Call::cancel)
                    assertThrows(IOException::class.java) { response.body!!.string() }
                }
            }
        }
    }
}
