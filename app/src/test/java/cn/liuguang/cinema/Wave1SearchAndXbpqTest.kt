package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.DirectoryGap
import cn.liuguang.cinema.catalog.DirectoryGapProblem
import cn.liuguang.cinema.catalog.XbpqEngine
import cn.liuguang.cinema.data.*
import java.net.URLDecoder
import java.nio.charset.Charset
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class Wave1SearchAndXbpqTest {
    private fun row(site: Site, id: String, title: String = "风起") =
        Film(site.hash, id, title, year = "2025", genre = "电影")

    @Test fun emptySearchMarkerIsNotAnAlertFailure() = runBlocking {
        val site = Site("repo E", "e", "戊", 1, "https://e.example.org/api")
        var state = SearchState("风起")
        val batch = SearchBatch(this, state, listOf(site), mutableMapOf(), 1,
            query = { _, _, _ -> throw DirectoryGapProblem(DirectoryGap.EMPTY_SEARCH) },
            publish = { state = it }, clock = { 1L })
        try {
            batch.start(false, emptyMap())
            withTimeout(2000) { while (state.loading) yield() }
            assertEquals(SearchPhase.Complete, state.sites[site.hash]?.phase)
            assertEquals(0, state.errors)
            assertNotEquals("未能连接所选站点，请检查仓库和网络", state.problem)
        } finally {
            batch.cancel()
        }
    }

    @Test fun firstTimeoutDefaultsToEighteenSeconds() {
        val batch = SearchBatch(CoroutineScope(Dispatchers.Unconfined), SearchState("x"),
            emptyList(), mutableMapOf(), 1, query = { _, _, _ -> CatalogPage() }, publish = {}, clock = { 0L })
        try {
            val field = SearchBatch::class.java.getDeclaredField("firstTimeoutMs")
            field.isAccessible = true
            assertEquals(18_000L, field.getLong(batch))
        } finally {
            batch.cancel()
        }
    }

    @Test fun localSharedComponentRunsThreeQueriesConcurrently() = runBlocking {
        val script = "https://example.org/search.js"
        val sites = listOf("a", "b", "c").map {
            Site("https://repo.example.org/box.json", it, it.uppercase(), 3, script)
        }
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val entered = AtomicInteger()
        val release = CompletableDeferred<Unit>()
        var state = SearchState("风起")
        val batch = SearchBatch(this, state, sites, mutableMapOf(), 6,
            query = { site, _, _ ->
                val count = active.incrementAndGet()
                peak.updateAndGet { maxOf(it, count) }
                entered.incrementAndGet()
                try { release.await() } finally { active.decrementAndGet() }
                CatalogPage(films = listOf(row(site, "id-${site.key}")))
            }, publish = { state = it }, clock = { 1L })
        try {
            batch.start(false, emptyMap())
            withTimeout(3000) { while (entered.get() < 3) yield() }
            assertEquals(3, peak.get())
            release.complete(Unit)
            withTimeout(3000) { while (state.loading) yield() }
            assertEquals(3, state.results.size)
        } finally {
            release.complete(Unit)
            batch.cancel()
        }
    }

    @Test fun expandedSearchKeepsResultsWithLowOriginalKeywordScore() = runBlocking {
        val site = Site("repo A", "a", "甲", 1, "https://a.example.org/api")
        var state = SearchState("风起 高清")
        var secondary = 0
        val batch = SearchBatch(this, state, listOf(site), mutableMapOf(), 2,
            query = { _, _, _ -> CatalogPage(films = emptyList()) },
            publish = { state = it }, clock = { 1L },
            secondary = { _, _, _, _ ->
                secondary++
                CatalogPage(films = listOf(row(site, "id", "风起")))
            })
        try {
            batch.start(false, emptyMap())
            withTimeout(3000) { while (state.loading) yield() }
            assertEquals(1, secondary)
            assertEquals(listOf("风起"), state.results.map { it.name })
            assertEquals(SearchPhase.Complete, state.sites[site.hash]?.phase)
        } finally {
            batch.cancel()
        }
    }

    @Test fun emptySearchPagesAreNeverCached() = runBlocking {
        val memo = CatalogMemo()
        val key = CatalogMemo.Key("a", 1, CatalogRequest("search", "x"))
        var calls = 0
        assertTrue(memo.read(key) { calls++; CatalogPage() }.films.isEmpty())
        val result = memo.read(key) { calls++; CatalogPage(films = listOf(Film("a", "1", "结果"))) }
        assertEquals(1, result.films.size)
        assertEquals(2, calls)
        assertEquals(1, memo.read(key) { error("cached search page") }.films.size)
    }

    @Test fun xbpqRecognizesSearchDataAndPostDataAndUsesGb18030() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val base = server.url("/").toString().trimEnd('/')
            val gbk = Charset.forName("GB18030")
            val listHtml = """<div class="item"><a class="title" title="国语片" href="/detail/2">
                <img data-src="/p2.jpg"><span class="note">全</span></a></div>"""
            var searchMethod = ""
            var searchBody = ""
            var categoryMethod = ""
            var categoryBody = ""
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty().substringBefore('?')
                    return when (path) {
                        "/search" -> {
                            searchMethod = request.method.orEmpty()
                            searchBody = String(request.body.readByteArray(), Charsets.US_ASCII)
                            MockResponse().setHeader("Content-Type", "text/html")
                                .setBody(Buffer().write(listHtml.toByteArray(gbk)))
                        }
                        "/list" -> {
                            categoryMethod = request.method.orEmpty()
                            categoryBody = String(request.body.readByteArray(), Charsets.US_ASCII)
                            MockResponse().setHeader("Content-Type", "text/html")
                                .setBody(Buffer().write(listHtml.toByteArray(gbk)))
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            val rule = JSONObject()
                .put("homeUrl", base)
                .put("class", JSONArray().put(JSONObject().put("type_id", "1").put("type_name", "电影")))
                .put("搜索url", "$base/search")
                .put("searchData", "wd=**&page=fypage")
                .put("分类url", "$base/list")
                .put("postData", "cid={cateId}&pg={catePg}")
                .put("charset", "gbk")
                .put("搜索数组", "<div class=\"item\">&&</div>")
                .put("搜索标题", "title=\"&&\"")
                .put("搜索图片", "data-src=\"&&\"")
                .put("搜索副标题", "class=\"note\">&&</span>")
                .put("搜索链接", "href=\"&&\"")
                .put("数组", "<div class=\"item\">&&</div>")
                .put("标题", "title=\"&&\"")
                .put("图片", "data-src=\"&&\"")
                .put("副标题", "class=\"note\">&&</span>")
                .put("链接", "href=\"&&\"")
            val site = Site("https://example.org/box.json", "xbpq", "规则站", 3, "csp_XBPQ", ext = rule)
            val search = XbpqEngine.query(site, CatalogRequest("search", "三体", 1))
            assertEquals("POST", searchMethod)
            assertTrue(searchBody.contains("%C8%FD%CC%E5"))
            assertEquals("wd=三体&page=1", URLDecoder.decode(searchBody, "GB18030"))
            assertEquals("国语片", search.films.single().name)
            val category = XbpqEngine.query(site, CatalogRequest("category", "1", 2))
            assertEquals("POST", categoryMethod)
            assertEquals("cid=1&pg=2", URLDecoder.decode(categoryBody, "GB18030"))
            assertEquals("国语片", category.films.single().name)
        }
    }
}
