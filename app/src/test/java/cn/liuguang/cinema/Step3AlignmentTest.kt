package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.*
import cn.liuguang.cinema.ui.*
import java.net.InetAddress
import java.net.UnknownHostException
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class Step3AlignmentTest {
    private fun dns(block: (String) -> List<InetAddress>) = object : Dns {
        override fun lookup(hostname: String) = block(hostname)
    }

    @Test fun driveClientsCoverOfficialChannelsAndSafeDeepLinks() {
        assertEquals(setOf("tv.danmaku.bili","tv.danmaku.bilibilihd","com.bilibili.app.in"),
            LoginSite.BILI.clients().map { it.id }.toSet())
        assertEquals(setOf("com.baidu.netdisk","com.baidu.netdisk.samsung"),
            LoginSite.BAIDU.clients().map { it.id }.toSet())
        assertEquals(setOf("com.quark.browser","com.quark.clouddrive"),
            LoginSite.QUARK.clients().map { it.id }.toSet())
        assertTrue(LoginSite.ALI.clients().any { it.id == "com.alicloud.databox" })
        assertTrue(LoginSite.UC.clients().any { it.id == "com.UCMobile" })

        val bili = "https://account.bilibili.com/h5/account-h5/auth/scan-web?navhide=1&qrcode_key=abc123"
        val biliLinks = LoginSite.BILI.destinationLinks(bili)
        assertEquals("bilibili://browser?url=" + java.net.URLEncoder.encode(bili, "UTF-8").replace("+", "%20"), biliLinks.first())
        assertTrue(biliLinks.contains(bili))
        val ali = "https://passport.aliyundrive.com/qrcodeCheck.htm?lgToken=abc123&_from=scan&appName=aliyun_drive&fromSite=52"
        val aliLinks = LoginSite.ALI.destinationLinks(ali)
        assertTrue(aliLinks[0].startsWith("smartdrive://"))
        assertTrue(aliLinks[1].startsWith("alipan://"))
        assertTrue(aliLinks.any { it.startsWith("https://www.alipan.com/applink?url=") })
        assertTrue(aliLinks.contains(ali))
        val quark = "https://su.quark.cn/4_eMHBJ?token=abc123&client_id=386"
        val quarkLinks = LoginSite.QUARK.destinationLinks(quark)
        assertTrue(quarkLinks.first().startsWith("https://b.quark.cn/apps/DuJrlezmS/routes/EATJRLSvv?"))
        assertTrue(quarkLinks.contains(quark))
        val uc = "https://su.uc.cn/1_n0ZCv?token=abc123&client_id=381"
        val ucLinks = LoginSite.UC.destinationLinks(uc)
        assertTrue(ucLinks.first().startsWith("https://broccoli.uc.cn/apps/ZY5qIZiK/routes/scan_confirm?"))
        assertTrue(ucLinks.contains(uc))
        assertTrue(LoginCode.matches(LoginSite.ALI, "https://passport.alipan.com/qrcodeCheck.htm?lgToken=abc123&_from=havana", "abc123"))
        assertTrue(LoginCode.matches(LoginSite.QUARK, quarkLinks.first(), "abc123"))
        assertTrue(LoginCode.matches(LoginSite.UC, ucLinks.first(), "abc123"))
        assertEquals(Provider.QUARK, CloudShare.parse("push://https://pan.quark.cn/s/abc12345")?.provider)
        val baidu = "https://wappass.baidu.com/wp/?qrlogin=&sign=abc123"
        val baiduLinks = LoginSite.BAIDU.destinationLinks(baidu)
        assertTrue(baiduLinks[0].startsWith("bdnetdisk://"))
        assertTrue(baiduLinks[1].startsWith("baiduyun://"))
        assertTrue(baiduLinks.contains(baidu))
        for (site in LoginSite.entries) for (link in site.destinationLinks(bili))
            assertFalse("download landing: $link", link.contains("/download") || link.contains("appstore") || link.contains("play.google.com"))
    }

    @Test fun manualCredentialsQrNamingAndBiliValidation() = runBlocking {
        assertEquals("abc", CredentialsInput.normalize(LoginSite.BILI, "SESSDATA=abc; Path=/"))
        assertEquals("token", CredentialsInput.normalize(LoginSite.ALI, "Bearer token"))
        assertEquals("a=b", CredentialsInput.normalize(LoginSite.QUARK, "Cookie: a=b"))
        assertTrue(CredentialsInput.valid(LoginSite.BILI, "abc%2C123"))
        assertTrue(CredentialsInput.valid(LoginSite.QUARK, "a=b; c=d"))
        assertFalse(CredentialsInput.valid(LoginSite.BILI, ""))
        assertFalse(CredentialsInput.valid(LoginSite.ALI, "abc def"))
        assertFalse(CredentialsInput.valid(LoginSite.QUARK, "a=b\r\nX: y"))
        val name = QrAlbum.fileName("阿里云盘/../?", 0L)
        assertTrue(name.startsWith("liuguang-") && name.endsWith(".png") && '/' !in name && ".." !in name)
        val error = runCatching { BiliSessionCheck.verify("bad session;") }.exceptionOrNull()
        assertTrue(error is UserProblem)
    }

    @Test fun cloudAccelerationDefaultsValidationAndBufferPlan() {
        assertEquals(CloudSettings.Accel(true,3,2), CloudSettings.parse(null,null,null))
        assertEquals(CloudSettings.Accel(false,1,8), CloudSettings.parse("false","0","99"))
        assertEquals(6, CloudSettings.parse("true","6","0").threads)
        assertEquals(6, CloudSettings.parse("true","99","1").threads)
        assertTrue(CloudSettings.validPanSooKey("Abcdefghijkl_1-."))
        assertFalse(CloudSettings.validPanSooKey("short"))
        assertFalse(CloudSettings.validPanSooKey("has space value"))
        val base = BufferPlan.plan(2, false, false, false, 256)
        val cloud = CloudPlayback.adjustPlan(base, CloudSettings.Accel(true,3,2), true)
        assertEquals(base.bytes + 6 * 1024 * 1024, cloud.bytes)
        assertEquals(base.ceiling + 6 * 1024 * 1024, cloud.ceiling)
        assertEquals(base, CloudPlayback.adjustPlan(base, CloudSettings.Accel(false,3,2), true))
        assertEquals(base, CloudPlayback.adjustPlan(base, CloudSettings.Accel(true,3,2), false))
    }

    @Test fun dandanRelayParsingFailoverAndConnectionProbe() = runBlocking {
        assertEquals("https://relay.example.org", CommentCatalog.normalizeRelay("https://relay.example.org/"))
        assertEquals("https://relay.example.org/base", CommentCatalog.normalizeRelay("https://relay.example.org/base/"))
        assertNull(CommentCatalog.normalizeRelay("http://relay.example.org"))
        assertNull(CommentCatalog.normalizeRelay("https://127.0.0.1/base"))
        assertNull(CommentCatalog.normalizeRelay("https://user@relay.example.org"))
        assertNull(CommentCatalog.normalizeRelay("https://relay.example.org/?a=1"))
        assertNull(CommentCatalog.normalizeRelay("https://relay.example.org/#frag"))
        assertEquals(listOf("https://relay1.example.org","https://relay2.example.org"),
            CommentCatalog.parseRelays(" https://relay1.example.org , https://relay2.example.org "))
        assertTrue(CommentCatalog.parseRelays("https://relay1.example.org,http://bad.example.org", strict = true).isEmpty())
        assertEquals("https://relay.example.org/base/api/v2/search/episodes?anime=x",
            CommentCatalog.buildRelayUrl("https://relay.example.org/base", "/api/v2/search/episodes?anime=x"))
        assertTrue(CommentCatalog.allowedDelivery("https://cas2.dandanplay.net/api/comment/123?withRelated=true",
            "/api/v2/comment/123"))
        assertFalse(CommentCatalog.allowedDelivery("https://evil.example.org/api/comment/123",
            "/api/v2/comment/123"))

        val calls = mutableListOf<Pair<String, Map<String,String>>>()
        val catalog = CommentCatalog(credentials = { "" }, relay = {
            "https://relay1.example.org,https://relay2.example.org"
        }, http = CommentHttp { url, headers, _, _ ->
            calls += url to headers
            if (url.startsWith("https://relay1.example.org")) throw java.io.IOException("down")
            """{"animes":[{"animeId":1,"animeTitle":"你的名字","episodes":[{"episodeId":2,"episodeTitle":"第1集"}]}]}"""
                .toByteArray()
        })
        val found = catalog.search("你的名字", listOf(CommentSource.Dandan))
        assertEquals("你的名字", found.shows.single().title)
        assertEquals(2, calls.size)
        assertTrue(calls[0].first.startsWith("https://relay1.example.org/api/v2/search/episodes?"))
        assertTrue(calls[0].second.values.any { it.contains("Relay") })
        assertNull(calls[0].second["X-Signature"])
        assertTrue(calls[1].first.startsWith("https://relay2.example.org/api/v2/search/episodes?"))

        val cdnCalls = mutableListOf<String>()
        val comments = CommentCatalog(credentials = { "" }, relay = { "https://relay.example.org" },
            http = CommentHttp { url, headers, _, _ ->
                cdnCalls += url
                if (url.startsWith("https://relay.example.org")) {
                    assertEquals("direct", headers["X-Relay-Delivery"])
                    """{"success":true,"deliveryUrl":"https://cas2.dandanplay.net/api/comment/9?withRelated=true&chConvert=1"}""".toByteArray()
                } else """[{"p":"1,1,16777215,x","m":"风"}]""".toByteArray()
            })
        val bytes = comments.bytes(CommentSource.Dandan,
            "https://api.dandanplay.net/api/v2/comment/9?withRelated=true&chConvert=1")
        assertTrue(String(bytes).contains("风"))
        assertTrue(cdnCalls.any { it.startsWith("https://cas2.dandanplay.net/api/comment/9") })

        val probe = CommentCatalog(credentials = { "" }, relay = { "https://relay.example.org" },
            http = CommentHttp { _, _, _, _ -> """{"animes":[]}""".toByteArray() }).testConnection()
        assertTrue(probe.ok && probe.latencyMs >= 0 && probe.target == "https://relay.example.org")
    }

    @Test fun publicDnsHasSixAlignedProvidersAndNumericAliases() {
        assertEquals(listOf("系统默认","阿里 DoH","腾讯 DoH","114 DNS","360 DNS","百度 DNS"),
            PublicLookup.providers.map { it.second })
        assertEquals(listOf("system","ali","dnspod","114","360","baidu"),
            PublicLookup.providers.map { it.first })
        val public = InetAddress.getByName("93.184.216.34")
        val names = mutableListOf<String>()
        val lookup = PublicLookup(dns { throw UnknownHostException() }, { name ->
            names += name
            dns { listOf(public) }
        })
        for ((raw, expected) in mapOf("0" to "system","1" to "ali","2" to "dnspod","3" to "114",
            "4" to "360","5" to "baidu","untrusted" to "system")) {
            lookup.configure(raw)
            assertEquals(expected, lookup.provider)
        }
        for ((raw, expected) in listOf("1" to "ali","2" to "dnspod","3" to "114","4" to "360","5" to "baidu")) {
            lookup.configure(raw)
            assertEquals(listOf(public), lookup.lookup("www.example.org"))
            assertEquals(expected, names.last())
        }
    }

    @Test fun settingsHelpersRecommendationMetadataAndResetPolicy() {
        assertEquals(8, SearchSettings.parse(null))
        assertEquals(1, SearchSettings.parse("0"))
        assertEquals(36, SearchSettings.parse("99"))
        assertEquals(8, SearchSettings.parse("bad"))
        assertEquals(12, SearchSettings.parse("12"))
        assertTrue(autoCheckAllowed(true, false, true))
        assertFalse(autoCheckAllowed(true, true, true))
        assertFalse(autoCheckAllowed(true, false, false))
        assertFalse(autoCheckAllowed(false, false, true))
        assertEquals(8, SUBTITLE_TARGETS.size)
        assertTrue(SUBTITLE_TARGETS.any { it.second == "Russian" })
        assertTrue(SUBTITLE_TARGETS.any { it.second == "German" })
        assertTrue(LocalMaintenance.preserved("accounts"))
        assertTrue(LocalMaintenance.preserved("repos"))
        assertTrue(LocalMaintenance.preserved("history"))
        assertTrue(LocalMaintenance.preserved("downloads"))
        assertTrue(LocalMaintenance.preserved("cloud.panSoo.apiKey"))
        assertTrue(LocalMaintenance.preserved("comments.dandan.relay"))
        assertTrue(LocalMaintenance.preserved("ai.key"))
        assertFalse(LocalMaintenance.preserved("cloud.accel"))
        assertFalse(LocalMaintenance.preserved("cloud.threads"))
        assertFalse(LocalMaintenance.preserved("cloud.chunkMb"))
        assertFalse(LocalMaintenance.preserved("updates.autoCheck"))
        assertFalse(LocalMaintenance.preserved("douban.enabled"))
        assertFalse(LocalMaintenance.preserved("search.concurrency"))
        assertTrue(LocalMaintenance.resettableKeys.containsAll(listOf("cloud.accel","cloud.threads","cloud.chunkMb",
            "updates.autoCheck","douban.enabled","vod.recommendations","search.concurrency","ui.bilibili.favoriteOrder",
            "ui.bilibili.followStatus")))

        val suggest = JSONArray()
            .put(JSONObject().put("id","11").put("title","星云").put("year","2020"))
            .put(JSONObject().put("id","22").put("title","星云").put("year","2026")
                .put("type","movie").put("img","http://img2.doubanio.com/view/photo/s_ratio_poster/public/p480747492.jpg"))
            .put(JSONObject().put("id","33").put("title","别的片").put("year","2026"))
        assertEquals("22", DoubanMetadata.parseSuggest(suggest.toString(), "星云", "2026"))
        val hit = DoubanMetadata.parseSuggestHit(suggest.toString(), "星云", "2026")
        assertEquals("22", hit?.id)
        assertEquals("https://img2.doubanio.com/view/photo/m_ratio_poster/public/p480747492.jpg", hit?.picture)
        assertNull(DoubanMetadata.parseSuggest(suggest.toString(), "完全不存在", "2026"))
        assertEquals("https://movie.douban.com/", CoverArt.resolveReferer("https://img9.doubanio.com/view/photo/m_ratio_poster/public/p1.jpg"))
        assertEquals("https://www.bilibili.com/", CoverArt.resolveReferer("https://i0.hdslb.com/bfs/archive/a.jpg"))
        val parsed = CoverArt.parse("//img3.doubanio.com/p1.jpg@Referer=https://movie.douban.com/@User-Agent=CustomUA")
        assertEquals("https://img3.doubanio.com/p1.jpg", parsed.url)
        assertEquals("https://movie.douban.com/", parsed.referer)
        assertEquals("CustomUA", parsed.userAgent)
        assertEquals("流浪地球2", CoverArt.cleanTitle("流浪地球2 [HD中字] 更新至第1集"))
        assertTrue(CoverArt.eligible(Film("cms_site", "1", "流浪地球2")))
        assertFalse(CoverArt.eligible(Film("local", "1", "流浪地球2")))
        assertFalse(CoverArt.eligible(Film("bili", "1", "流浪地球2")))
        assertFalse(CoverArt.eligible(Film("server:1", "1", "流浪地球2")))
        assertFalse(CoverArt.eligible(Film("widget", "1", "流浪地球2")))
        val trending = FilmDiscovery.parse("""{"subjects":[{"id":"1292052","title":"肖申克的救赎","rate":"9.7","cover":"https://img2.doubanio.com/view/photo/s_ratio_poster/public/p480747492.jpg","url":"https://movie.douban.com/subject/1292052/"}]}""", false)
        assertEquals("https://img2.doubanio.com/view/photo/m_ratio_poster/public/p480747492.jpg", trending.single().cover)
        val meta = DoubanMetadata.parseSubject(
            """<meta property="og:image" content="https://img.example.org/p.jpg"><strong property="v:average">8.76</strong>""")
        assertEquals("8.8", meta.score)
        assertEquals("https://img.example.org/p.jpg", meta.picture)
        val films = DoubanRecommendations.films(listOf(DiscoveryTitle("星云","2026","8.8","53","https://img2.doubanio.com/p53.jpg")))
        assertEquals("douban", films.single().site)
        assertEquals("douban:53", films.single().id)
        assertEquals("https://img2.doubanio.com/p53.jpg", films.single().picture)
        assertEquals("8.8", films.single().score)
    }
}
