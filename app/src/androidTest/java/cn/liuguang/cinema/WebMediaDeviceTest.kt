package cn.liuguang.cinema

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.catalog.WebSniffer
import cn.liuguang.cinema.data.SniffRule
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class WebMediaDeviceTest {
    // Never navigate outside the synthetic loopback site. Use data-src only:
    // a detached WebView must find this without any media resource request.
    private fun localPage(body: String, expected: String, cancelWhileLoading: Boolean = false) {
        val release = CountDownLatch(1)
        val requested = CompletableDeferred<Unit>()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "cn.liuguang.cinema.qa.debug")
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (request.path == "/watch") MockResponse().setHeader("Content-Type","text/html; charset=utf-8")
                        .setHeader("Cache-Control","no-store").setBody("<!doctype html><body>$body</body>")
                    else if (request.path in setOf("/frame/hidden","/frame/form","/frame/player","/skip/player")) {
                        val form = if (request.path == "/frame/form") "<form><input type=password></form>" else ""
                        val filename = if (request.path == "/frame/player") "chosen.mp4" else "wrong.mp4"
                        MockResponse().setHeader("Content-Type","text/html; charset=utf-8").setHeader("Cache-Control","no-store")
                            .setBody("<!doctype html><body>$form<video width=160 height=90 data-src='$filename'></video></body>")
                    }
                    else if (request.path == "/slow.js") {
                        requested.complete(Unit)
                        release.await(10, TimeUnit.SECONDS)
                        MockResponse().setHeader("Content-Type","application/javascript").setBody("void 0;")
                    }
                    else MockResponse().setResponseCode(404)
            }
            server.start(InetAddress.getByName("127.0.0.1"),0)
            val base = "http://127.0.0.1:" + server.port
            val page = "$base/watch"
            val rules = listOf(SniffRule(hosts=listOf("127.0.0.1"),exclude=listOf("/skip/")))
            try {
                runBlocking {
                    assertNull(WebSniffer.sniff(context,page,publicOnly=true))
                    assertEquals(0,server.requestCount)
                    val result = async { WebSniffer.sniff(context,page,rules=rules,timeoutMs=7500) }
                    if (cancelWhileLoading) {
                        withTimeout(5000) { requested.await() }
                        withTimeout(1500) { result.cancelAndJoin() }
                        assertTrue(result.isCancelled)
                    } else assertEquals(base+expected,result.await()?.url)
                }
            } finally {
                release.countDown()
            }
        }
    }

    @Test fun mainDocumentErrorsAreDistinctFromAnEmptyPlayer() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "cn.liuguang.cinema.qa.debug")
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse()
                    .setResponseCode(request.path?.removePrefix("/")?.toIntOrNull() ?: 404)
                    .setHeader("Content-Type","text/html").setBody("<body>fixture <video data-src='/error.mp4'></video></body>")
            }
            server.start(InetAddress.getByName("127.0.0.1"),0)
            for (code in listOf(429,500,403)) {
                val failure = assertThrows(cn.liuguang.cinema.data.UserProblem::class.java) {
                    runBlocking { WebSniffer.sniff(context,"http://127.0.0.1:${server.port}/$code",timeoutMs=6500) }
                }
                assertTrue(failure.message.orEmpty().contains("$code"))
                assertFalse(failure.message.orEmpty().contains("fixture"))
            }
        }
    }

    @Test fun doesNotWaitForAnUnrelatedSlowScript() {
        localPage("""<video data-src="/watch/episode.mp4"></video><script src="/slow.js"></script>""", "/watch/episode.mp4")
    }

    @Test fun cancellingDuringNavigationStopsInspectionAndAllowsAnotherPage() {
        localPage("""<video></video><script src="/slow.js"></script>""","",cancelWhileLoading=true)
        localPage("""<video data-src="/new.m3u8"></video>""","/new.m3u8")
    }

    @Test fun allowsARealPlayerToFinishItsDeferredSetup() {
        localPage("""<video id="movie"></video>
            <script>setTimeout(function(){document.getElementById("movie").setAttribute("data-src","/film.m3u8")},2800)</script>""",
            "/film.m3u8")
    }

    @Test fun unrelatedResourceErrorsStillAllowThePlayer() {
        localPage("""<script src="/not-found.js"></script><video data-src="/ok.m3u8"></video>""","/ok.m3u8")
    }

    @Test fun onlyVisibleSameOriginPlayerFramesCanSupplyRelativeMedia() {
        localPage("""<style>iframe{width:220px;height:120px;position:absolute;top:0;left:0}</style>
            <iframe src="/frame/hidden" style="display:none"></iframe><iframe src="/frame/form"></iframe>
            <iframe src="/skip/player"></iframe><iframe src="/frame/player"></iframe>""","/frame/chosen.mp4")
    }

    @Test fun ignoresExcludedFirstCandidateAndFindsDelayedAudio() {
        localPage("""<audio data-src="/skip/no.aac"></audio><audio id="story"></audio>
            <script>setTimeout(function(){document.getElementById("story").setAttribute("data-src","/ok.m4a?x=1&y=2")},300)</script>""",
            "/ok.m4a?x=1&y=2")
    }

    @Test fun ignoredInitialSourceDoesNotHideAPlayableNextTag() {
        localPage("""<video data-src="/skip/preview.m3u8"></video>
            <video data-src="/stream/next.m3u8?a=4&amp;b=5"></video>""","/stream/next.m3u8?a=4&b=5")
    }
}
