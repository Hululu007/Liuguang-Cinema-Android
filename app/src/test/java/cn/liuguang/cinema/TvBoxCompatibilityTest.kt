package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.*
import cn.liuguang.cinema.data.*
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.UnknownHostException
import java.net.URL
import java.nio.charset.Charset
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TvBoxCompatibilityTest {
    @Test fun repositoryParsesTvBoxSectionsAndSafeHeaders() {
        val doc = JSONObject("""{
            "sites":[{"key":"xbpq","name":"规则站","type":3,"api":"csp_XBPQ",
                "header":{"Referer":"https://example.org/","Cookie":"id=1","Authorization":"Bearer x",
                    "Content-Type":"application/json","X-Api-Key":"ok","Bad Name":"drop","X-Bad":"a\r\nB: c"},
                "playerType":2,"click":"a.play","timeout":15}],
            "parses":[{"name":"解析一","type":1,"url":"./parse","ext":{"header":{"X-Parse":"1"}}}],
            "flags":["youku","qq","iqiyi"],
            "rules":[{"hosts":["example.org"],"regex":["player"],"exclude":["ad\\."],"script":"custom.js"}],
            "ads":["ad1.example.org","ad2.example.org"]
        }""")
        val repo = CatalogCodec.repository("https://example.org/box/config.json", "测试", doc)
        assertEquals(1, repo.sites.size)
        val site = repo.sites.single()
        assertTrue(site.xbpq && site.builtIn && !site.requiresDirectory)
        assertEquals(2, site.playerType)
        assertEquals("a.play", site.click)
        assertEquals(15, site.timeout)
        assertEquals(setOf("Referer","Cookie","Authorization","Content-Type","X-Api-Key"), site.headers.keys)
        assertEquals("Bearer x", site.headers["Authorization"])
        assertEquals(1, repo.parses.size)
        assertEquals("解析一", repo.parses.single().name)
        assertEquals("https://example.org/box/parse", repo.parses.single().url)
        assertEquals(listOf("youku","qq","iqiyi"), repo.flags)
        assertEquals(listOf("example.org"), repo.rules.single().hosts)
        assertEquals(listOf("player"), repo.rules.single().regex)
        assertEquals("custom.js", repo.rules.single().script)
        assertEquals(listOf("ad1.example.org","ad2.example.org"), repo.ads)
    }

    @Test fun directoryWirePreservesStatusHeadersAndFiltersUnsafeValues() {
        val headers = okhttp3.Headers.Builder()
            .add("Content-Type","application/json")
            .add("Set-Cookie","a=1")
            .add("Set-Cookie","b=2")
            .add("Location","https://example.org/next")
            .build()
        val encoded = DirectoryWire.encode(302, "Found", "https://example.org/old", headers, "hello".toByteArray())
        val decoded = DirectoryWire.decode(encoded)!!
        assertEquals(302, decoded.code)
        assertEquals("https://example.org/next", decoded.headers().get("Location"))
        assertEquals(listOf("a=1","b=2"), decoded.headers().values("Set-Cookie"))
        assertEquals("hello", String(decoded.body))
        val safe = DirectoryWire.safeHeaders(JSONObject("""{"Cookie":"a=1","X-Test":"yes","Bad Name":"x",
            "X-Newline":"a\r\nInjected: 1"}"""))
        assertEquals(mapOf("Cookie" to "a=1","X-Test" to "yes"), safe)
    }

    @Test fun fastDnsCachesForFiveMinutesAndNeverCachesFailures() {
        val public = InetAddress.getByName("93.184.216.34")
        var now = 0L
        var calls = 0
        val dns = FastDns(object : okhttp3.Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                calls++
                if (hostname == "bad.example.org") throw UnknownHostException("bad")
                return listOf(public)
            }
        }, { now })
        assertEquals(listOf(public), dns.lookup("example.org"))
        assertEquals(1, calls)
        assertEquals(listOf(public), dns.lookup("EXAMPLE.ORG."))
        assertEquals(1, calls)
        now += TimeUnit.MINUTES.toNanos(5) - 1
        dns.lookup("example.org")
        assertEquals(1, calls)
        now += 1
        dns.lookup("example.org")
        assertEquals(2, calls)
        assertThrows(UnknownHostException::class.java) { dns.lookup("bad.example.org") }
        assertThrows(UnknownHostException::class.java) { dns.lookup("bad.example.org") }
        assertEquals(4, calls)
    }

    @Test fun catalogMemoCachesHomeAndCategoryForTwoMinutes() = runBlocking {
        var tick = 0L
        val memo = CatalogMemo { tick }
        var calls = 0
        val page = CatalogPage(
            categories = listOf(Category("1", "电影")),
            films = listOf(Film("a", "42", "灯塔")),
            filters = JSONObject("""{"1":[{"key":"year","name":"年代","value":[{"n":"2026","v":"2026"}]}]}""")
        )
        val home = CatalogMemo.Key("a", 1, CatalogRequest("home"))
        assertEquals(page, memo.read(home) { calls++; page })
        assertEquals(page, memo.read(home) { error("cached home") })
        tick += 119_000L
        memo.read(home) { error("still cached home") }
        tick += 2_000L
        val fresh = page.copy(page = 2)
        assertEquals(fresh, memo.read(home) { calls++; fresh })
        val category = CatalogMemo.Key("a", 1, CatalogRequest("category", "1"))
        assertEquals(page, memo.read(category) { calls++; page })
        assertEquals(page, memo.read(category) { error("cached category") })
        assertEquals(3, calls)
    }

    @Test fun netExchangeUsesRequestMethodBodyStatusAndHeaders() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setResponseCode(201).setHeader("Content-Type","text/plain")
                .setHeader("Set-Cookie","sid=1; Path=/").setHeader("X-Reply","ok").setBody("created"))
            val result = Net.exchange(server.url("/submit").toString(), "POST",
                mapOf("X-Custom" to "value","Content-Type" to "text/plain"), "payload".toByteArray(), 1024, false, 5)
            assertEquals(201, result.code)
            assertEquals("ok", result.headers["X-Reply"])
            assertEquals("sid=1; Path=/", result.headers["Set-Cookie"])
            assertEquals("created", String(result.bytes))
            val request = server.takeRequest()
            assertEquals("POST", request.method)
            assertEquals("value", request.getHeader("X-Custom"))
            assertEquals("payload", request.body.readUtf8())
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location","/next"))
            val redirect = Net.exchange(server.url("/start").toString(), follow = false)
            assertEquals(302, redirect.code)
            assertEquals("/next", redirect.headers["Location"])
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location","/next"))
            server.enqueue(MockResponse().setBody("final"))
            val followed = Net.exchange(server.url("/start").toString(), follow = true)
            assertEquals(200, followed.code)
            assertEquals("final", String(followed.bytes))
            assertTrue(followed.url.endsWith("/next"))
        }
    }

    @Test fun spiderProxyServesMediaAndRewritesM3u8() {
        val server = SpiderProxyServer { params, _ ->
            if (params["do"] != "test") null else ProxyReply(200, "application/vnd.apple.mpegurl", body = (
                "#EXTM3U\n" +
                "#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\"\n" +
                "seg1.ts\n" +
                "https://cdn.example.org/seg2.ts\n" +
                "proxy://do=seg3\n").toByteArray())
        }
        try {
            val port = server.start()
            val owned = SpiderProxyServer.bound("proxy://do=seg3&site=b",port,"a")
            assertTrue(server.owns(owned.toHttpUrl(),"a"))
            assertFalse(server.owns(owned.toHttpUrl(),"b"))
            assertFalse(server.owns(("$owned&%73ite=b").toHttpUrl(),"a"))
            assertFalse(server.owns(owned.replace("/proxy","/other").toHttpUrl(),"a"))
            assertFalse(server.owns(owned.replace("127.0.0.1","localhost").toHttpUrl(),"a"))
            val mapped = SpiderProxyServer.map("proxy://do=test&url=https://origin.example/vod/index.m3u8", port)
            assertEquals("http://127.0.0.1:$port/proxy?do=test&url=https://origin.example/vod/index.m3u8", mapped)
            val connection = URL(mapped).openConnection() as HttpURLConnection
            connection.connectTimeout = 3000
            connection.readTimeout = 3000
            connection.requestMethod = "GET"
            val text = connection.inputStream.bufferedReader().use { it.readText() }
            assertEquals("application/vnd.apple.mpegurl", connection.contentType)
            assertTrue(text.contains("https://origin.example/vod/seg1.ts"))
            assertTrue(text.contains("URI=\"https://origin.example/vod/key.bin\""))
            assertTrue(text.contains("https://cdn.example.org/seg2.ts"))
            assertTrue(text.contains("http://127.0.0.1:$port/proxy?do=seg3"))
            val missing = URL("http://127.0.0.1:$port/unknown").openConnection() as HttpURLConnection
            assertEquals(404, missing.responseCode)
        } finally {
            server.close()
        }
    }

    @Test fun declaredPlayerFlagsAreForwardedEvenWhenEmpty() {
        val raw = JSONObject().put("flags",JSONArray())
        val repo = Repository("test","test",raw,emptyList(),emptyList())
        assertEquals(0,repo.playerArguments("A","id").getJSONArray("vip").length())
        assertEquals("A",repo.copy(flags=listOf("A")).playerArguments("A","id").getJSONArray("vip").getString(0))
        assertTrue((null as Repository?).playerArguments("A","id").getJSONArray("vip").length() > 0)
    }

    @Test fun xbpqEngineCoversListDetailLinesSearchPostGbkAndPlayer() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val base = server.url("/").toString().trimEnd('/')
            val listHtml = """<div class="item"><a class="title" title="星云" href="/detail/1">
                <img data-src="/poster.jpg"><span class="note">HD</span></a></div>"""
            val detailHtml = """
                <html><body>
                <h1 class="title" title="星云">星云</h1><div class="intro">银河简介</div><img data-src="/poster.jpg">
                <div class="tab"><span class="name">线路一</span></div>
                <div class="tab"><span class="name">线路二</span></div>
                <div class="plays"><a class="ep" href="/play/1-1"><span>第1集</span></a>
                    <a class="ep" href="/play/1-2"><span>第2集</span></a></div>
                <div class="plays"><a class="ep" href="/play/2-1"><span>第1集</span></a></div>
                </body></html>"""
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty().substringBefore('?')
                    return when {
                        path == "/home" -> MockResponse().setBody(listHtml)
                        path == "/list/1/1.html" -> MockResponse().setBody(listHtml)
                        path == "/list/1/2.html" -> {
                            val gbk = """<div class="item"><a class="title" title="国语片" href="/detail/2"><img data-src="/p2.jpg"><span class="note">全</span></a></div>"""
                            MockResponse().setHeader("Content-Type", "text/html; charset=gbk")
                                .setBody(Buffer().write(gbk.toByteArray(Charset.forName("GB18030"))))
                        }
                        path == "/detail/1" -> MockResponse().setBody(detailHtml)
                        path == "/play/1-1" -> MockResponse().setBody(
                            """<html><script>var player_aaaa={"flag":"play","encrypt":0,"url":"https:\/\/cdn.example.org\/v\/1.m3u8"};</script></html>""")
                        path == "/search" -> {
                            val body = request.body.readUtf8()
                            val ok = request.method == "POST" && java.net.URLDecoder.decode(body, "UTF-8").contains("wd=三体")
                            if (!ok) MockResponse().setResponseCode(400) else MockResponse().setBody(
                                """<div class="item"><a class="title" title="三体结果" href="/detail/3"><img data-src="/p3.jpg"><span class="note">全</span></a></div>""")
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            val rule = JSONObject()
                .put("homeUrl", "$base/home")
                .put("class", JSONArray().put(JSONObject().put("type_id","1").put("type_name","电影")))
                .put("分类url", "$base/list/{cateId}/{catePg}.html")
                .put("数组", "<div class=\"item\">&&</div>")
                .put("标题", "title=\"&&\"")
                .put("图片", "data-src=\"&&\"")
                .put("副标题", "class=\"note\">&&</span>")
                .put("链接", "href=\"&&\"")
                .put("搜索url", "$base/search")
                .put("post", JSONObject().put("wd", "**").put("pg", "{pg}"))
                .put("搜索数组", "<div class=\"item\">&&</div>")
                .put("搜索标题", "title=\"&&\"")
                .put("搜索图片", "data-src=\"&&\"")
                .put("搜索副标题", "class=\"note\">&&</span>")
                .put("搜索链接", "href=\"&&\"")
                .put("线路数组", "class=\"tab\">&&</div>")
                .put("线路标题", "<span class=\"name\">&&</span>")
                .put("播放数组", "class=\"plays\">&&</div>")
                .put("播放列表", "css:a.ep")
                .put("播放标题", "<span>&&</span>")
                .put("播放链接", "href=\"&&\"")
                .put("简介", "class=\"intro\">&&</div>")
                .put("跳转播放链接", "player_aaaa=&&</script>")
            val site = Site("https://example.org/box.json","xbpq","规则站",3,"csp_XBPQ",ext=rule)
            val home = XbpqEngine.query(site, CatalogRequest("home"))
            assertEquals("电影", home.categories.single().name)
            assertEquals("星云", home.films.single().name)
            assertEquals("$base/detail/1", home.films.single().id)
            val category = XbpqEngine.query(site, CatalogRequest("category","1",2))
            assertEquals("国语片", category.films.single().name)
            val search = XbpqEngine.query(site, CatalogRequest("search","三体",1))
            assertEquals("三体结果", search.films.single().name)
            val detail = XbpqEngine.query(site, CatalogRequest("detail","$base/detail/1")).films.single()
            assertEquals("星云", detail.name)
            assertEquals("银河简介", detail.description)
            assertEquals(listOf("线路一","线路二"), detail.lines.map { it.name })
            assertEquals(listOf("第1集","第2集"), detail.lines.first().episodes.map { it.name })
            assertEquals("$base/play/1-1", detail.lines.first().episodes.first().url)
            val player = JSONObject(XbpqEngine.playerContent(site, "线路一", "$base/play/1-1"))
            assertEquals(0, player.optInt("parse"))
            assertEquals("https://cdn.example.org/v/1.m3u8", player.optString("url"))
        }
    }

    @Test fun appYsFallbackUsesCmsCompatibleJson() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val base = server.url("/api").toString()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return if (path.startsWith("/api") && path.contains("ac=class"))
                        MockResponse().setBody("""{"class":[{"type_id":"1","type_name":"电影"}],
                            "list":[{"vod_id":"1","vod_name":"应用片","vod_pic":"https://example.org/p.jpg"}]}""")
                    else MockResponse().setResponseCode(404)
                }
            }
            val site = Site("https://example.org/box.json","app","应用站",3,"csp_AppYsV2",
                ext = JSONObject().put("url", base))
            val page = XbpqEngine.query(site, CatalogRequest("home"))
            assertEquals("电影", page.categories.single().name)
            assertEquals("应用片", page.films.single().name)
        }
    }

    @Test fun episodeExtractParsesMultipleQualitiesHeadersDanmakuAndSubs() {
        val site = Site("https://example.org/box.json","test","站点",3,"csp_Test")
        val request = Playback(singleFilm("片名", "id", site.hash))
        val extracted = EpisodeAddress.extract(site, request, "https://origin.example/detail",
            """{"parse":1,"url":["高清","/media/a.m3u8","低清","/media/b.mp4"],
                "header":{"Referer":"https://origin.example/","Cookie":"c=1","X-Play":"1"},
                "danmaku":"https://origin.example/d.xml","subtitle":"https://origin.example/s.vtt"}""")
        assertTrue(extracted.parse)
        assertEquals(2, extracted.choices.size)
        assertEquals("https://origin.example/media/a.m3u8", extracted.parseUrl)
        assertEquals("高清", extracted.choices.first().name)
        assertEquals("https://origin.example/", extracted.headers["Referer"])
        assertEquals("c=1", extracted.headers["Cookie"])
        assertEquals("1", extracted.headers["X-Play"])
        assertEquals("https://origin.example/d.xml", extracted.danmaku)
        assertEquals("https://origin.example/s.vtt", extracted.subtitle)
    }

    @Test fun episodeExtractSupportsFongMiValuesAndKeepsEachQualityHeader() {
        val site = Site("https://example.org/box.json", "test", "站点", 4, "https://origin.example/api")
        val request = Playback(singleFilm("片名", "id", site.hash))
        val parsed = EpisodeAddress.extract(site, request, "https://origin.example/api",
            """{"result":{"data":{"url":{"values":[
                {"n":"原画","v":"/original.m3u8","header":{"X-Quality":"original"}},
                {"n":"高清","v":"/hd.mp4","headers":"{\"X-Quality\":\"hd\"}"},
                {"n":"重复","v":"/original.m3u8","header":{"X-Quality":"wrong"}},
                {"n":"非法","v":"file:///local.mp4"}],"position":1},
                "header":{"User-Agent":"Player/1","X-Quality":"common"}}}}""")
        assertEquals(listOf("高清", "原画"), parsed.choices.map { it.name })
        assertEquals("https://origin.example/hd.mp4", parsed.parseUrl)
        assertEquals("hd", parsed.choiceHeaders[parsed.parseUrl]?.get("X-Quality"))
        assertEquals("original", parsed.choiceHeaders["https://origin.example/original.m3u8"]?.get("X-Quality"))
        assertTrue(parsed.choiceHeaders.values.all { it["User-Agent"] == "Player/1" })
        val result = EpisodeAddress.result(site, request, "https://origin.example/api",
            """{"url":{"values":[{"n":"HD","v":"/hd.mp4","header":{"Cookie":"quality=hd"}}]}}""")
        assertEquals("quality=hd", result.headers["Cookie"])
    }

    @Test fun episodeExtractSupportsQualityMapsAliasesAndRowParseIsolation() {
        val site = Site("https://origin.example/box.json", "test", "站点", 4, "https://origin.example/api", fromPeer = true)
        val request = Playback(singleFilm("片名", "id", site.hash))
        val parsed = EpisodeAddress.extract(site, request, "https://origin.example/api",
            """{"data":{"urls":{"蓝光":{"playUrl":"/a.m3u8","header":{"X-Track":"a"}},
                "高清":"/b.mp4","重复":"/b.mp4","过滤":"http://127.0.0.1/private.mp4"}}}""")
        assertEquals(2, parsed.choices.size)
        assertTrue(parsed.choices.any { it.name == "蓝光" && it.url == "https://origin.example/a.m3u8" })
        assertEquals("a", parsed.choiceHeaders["https://origin.example/a.m3u8"]?.get("X-Track"))
        val rowParse = EpisodeAddress.extract(site, request, "https://origin.example/api",
            """{"urls":[{"name":"需解析","url":"/parse-page","parse":1},{"name":"直连","url":"/ok.mp4"}]}""")
        assertEquals("直连", rowParse.choices.single().name)
        val onlyParse = EpisodeAddress.extract(site, request, "https://origin.example/api",
            """{"parse":1,"urls":[{"name":"需解析","url":"/parse-page","parse":1}]}""")
        assertTrue(onlyParse.choices.isEmpty())
        assertEquals("https://origin.example/parse-page", onlyParse.parseUrl)
        val htmlTarget = EpisodeAddress.extract(site, request, "https://origin.example/api",
            """{"parse":1,"url":"https://video.example/play/1.html"}""")
        assertEquals("https://video.example/play/1.html", htmlTarget.parseUrl)
        assertTrue(htmlTarget.parse)
    }

    @Test fun episodeExtractAppliesPlayerPrefixAndBoundsQualityCount() {
        val site = Site("https://origin.example/box.json", "test", "站点", 4, "https://origin.example/api")
        val request = Playback(singleFilm("片名", "id", site.hash))
        val prefix = EpisodeAddress.extract(site, request, "https://origin.example/api",
            """{"parse":1,"playUrl":"https://parse.example/?url=","url":["高清","https://video.example/a"]}""")
        assertEquals("https://parse.example/?url=https://video.example/a", prefix.parseUrl)
        val rows = JSONArray()
        repeat(80) { rows.put(JSONObject().put("n", "档位$it").put("v", "https://cdn.example/$it.mp4")) }
        val bounded = EpisodeAddress.extract(site, request, "https://origin.example/api",
            JSONObject().put("url", JSONObject().put("values", rows).put("position", -1)).toString())
        assertEquals(32, bounded.choices.size)
        assertEquals("档位0", bounded.choices.first().name)
    }

    @Test fun episodeResultDoesNotInheritCredentialsAcrossOrigins() {
        val origin = "https://origin.example/api"
        val site = Site("https://repo.example/box.json", "test", "站点", 4, origin,
            header = JSONObject().put("Cookie", "site=secret").put("Authorization", "Bearer site")
                .put("X-Api-Key", "site-key").put("User-Agent", "Player/1"))
        val request = Playback(singleFilm("片名", "id", site.hash))
        val foreign = EpisodeAddress.result(site, request, origin,
            """{"url":"https://foreign.example/video.mp4","header":{"Cookie":"reply=secret","Authorization":"Bearer reply","X-Api-Key":"reply-key"}}""")
        assertEquals(mapOf("User-Agent" to "Player/1"), foreign.headers)
        val same = EpisodeAddress.result(site, request, origin,
            """{"url":"/video.mp4","header":{"cookie":"reply=secret"}}""")
        assertEquals("reply=secret", same.headers.entries.single { it.key.equals("Cookie", true) }.value)
        assertEquals("Bearer site", same.headers["Authorization"])
        assertEquals(1, same.headers.keys.count { it.equals("Cookie", true) })
        val mixed = EpisodeAddress.result(site, request, origin,
            """{"url":["原画","/a.mp4","备用","https://foreign.example/b.mp4"],"header":{"Cookie":"reply=secret"}}""")
        assertEquals(2, mixed.streams.size)
        assertTrue(mixed.headers.keys.none { it.equals("Cookie", true) || it.equals("Authorization", true) || it.equals("X-Api-Key", true) })
    }

    @Test fun episodeResultNeverTreatsLoginPagesImagesOrMetadataLinksAsMedia() {
        val site = Site("https://origin.example/box.json", "test", "站点", 4, "https://origin.example/api")
        val request = Playback(singleFilm("片名", "id", site.hash))
        for (raw in listOf(
            """{"url":"https://origin.example/login"}""",
            """{"url":"https://origin.example/oauth/authorize"}""",
            """{"url":"https://origin.example/qr.png"}""",
            """{"data":{"link":"https://origin.example/login","image":"https://origin.example/qr.png"}}""",
            """<html><input type="password"><video src="/ad.mp4"></video></html>"""
        )) assertThrows(UserProblem::class.java) { EpisodeAddress.result(site, request, "https://origin.example/api", raw) }
        assertEquals("https://origin.example/stream?id=1", EpisodeAddress.result(site, request,
            "https://origin.example/api", """{"url":"https://origin.example/stream?id=1"}""").stream)
    }

    @Test fun parserTemplatesOnlyFillTheUrlFieldAndPreserveOtherOptions() {
        val media = "https://video.example/v?q=亮+星&n=5#part"
        for (template in listOf("https://host.test/p?url=&tag=a%2Bb#ignore",
            "https://host.test/p?URL=stale&tag=a%2Bb&url=bad",
            "https://host.test/p?url={URL}&tag=a%2Bb",
            "https://host.test/p?tag=a%2Bb&url=%7Burl%7D",
            "https://host.test/p?tag=a%2Bb")) {
            val parsed = requireNotNull(parserTarget(template,media)).toHttpUrl()
            assertEquals(listOf(media),parsed.queryParameterValues("url"))
            assertEquals("a+b",parsed.queryParameter("tag"))
            assertEquals(setOf("url","tag"),parsed.queryParameterNames)
            assertNull(parsed.fragment)
        }
        assertNull(parserTarget("https://{url}.example/p",media))
        assertNull(parserTarget("https://host.test/p","file:///video.m3u8"))
        assertNull(parserTarget("file:///bad",media))
    }

    @Test fun webSnifferRulesAndMediaExtractionAreControlled() {
        val rules = listOf(SniffRule(hosts = listOf("example.org"), regex = listOf("player"), exclude = listOf("ads/")))
        assertTrue(WebSniffer.shouldSniff("https://example.org/player/1", rules))
        assertFalse(WebSniffer.shouldSniff("https://other.org/player/1", rules))
        assertTrue(WebSniffer.shouldSniff("https://other.org/player/1",rules,explicit=true))
        assertFalse(WebSniffer.shouldSniff("https://example.org/ads/player",rules,explicit=true))
        assertFalse(WebSniffer.shouldSniff("file:///player",rules,explicit=true))
        assertFalse(WebSniffer.shouldSniff("https://example.org/ads/player", rules))
        assertTrue(WebSniffer.shouldSniff("https://example.org/player", emptyList()))
        assertEquals("https://origin.example/video/1.m3u8",
            WebSniffer.extractMedia("""<video src="/video/1.m3u8"></video>""", "https://origin.example/play/page"))
        assertTrue(WebSniffer.isMediaUrl("https://cdn.example.org/a/b.mp4?token=1"))
        assertFalse(WebSniffer.isMediaUrl("https://cdn.example.org/a/poster.jpg"))
        for (address in listOf("https://example.org/view?url=https://cdn.example.org/v.m3u8",
            "https://example.org/ad.html#film.mp4", "https://example.org/audio.mp4.html")) {
            assertFalse(WebSniffer.isMediaUrl(address))
            assertFalse(address.mediaUrl())
        }
        assertTrue(WebSniffer.isMediaUrl("https://cdn.example.org/a/video.mp4?cover=x.jpg"))
    }
}
