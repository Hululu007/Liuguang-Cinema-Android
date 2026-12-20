package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.*
import cn.liuguang.cinema.ui.*
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.Base64
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class Step3AlignmentTest {
    @Test fun biliSelectsSafeBackupsForBothTracks() {
        val playback = BiliClient.parsePlayback(JSONObject("""{"dash":{
            "video":[{"id":120,"base_url":"https://edge.bilivideo.com:4483/v",
                "backup_url":["https://127.0.0.1/refuse","https://video.example.org/high"]}],
            "audio":[{"id":30280,"baseUrl":"https://host.local/a",
                "backupUrl":["https://other.example.org:4483/reject","https://edge.bilivideo.cn:4483/a"]}]
        }}"""))
        assertEquals("https://video.example.org/high",playback.primaryVideo)
        assertEquals("https://edge.bilivideo.cn:4483/a",playback.primaryAudio)
        assertFalse(BiliClient.permittedMedia("https://bilivideo.com.evil.example:4483/v"))
        assertFalse(BiliClient.permittedMedia("https://u:p@edge.bilivideo.com/v"))
        assertFalse(BiliClient.permittedMedia("https://[::1]/v"))
        assertFalse(BiliClient.permittedMedia("http://edge.bilivideo.com/v"))
    }
    private fun dns(block: (String) -> List<InetAddress>) = object : Dns {
        override fun lookup(hostname: String) = block(hostname)
    }
    private fun jsonReply(url: String, body: String, cookies: List<String> = emptyList()): Pair<Boolean, WebResult> {
        val headers = Headers.Builder().apply {
            add("Content-Type", "application/json")
            cookies.forEach { add("Set-Cookie", it) }
        }.build()
        return false to WebResult(body.toByteArray(Charsets.UTF_8), headers, url)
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
        assertFalse(aliLinks.any { it.startsWith("smartdrive://webview") || it.startsWith("alipan://webview") })
        assertFalse(aliLinks.any { it.contains("/applink") })
        assertEquals("https://passport.alipan.com/qrcodeCheck.htm?lgToken=abc123&_from=scan&appName=aliyun_drive&fromSite=52",
            aliLinks[0])
        assertTrue(aliLinks.contains(ali))
        val aliPan = "https://passport.alipan.com/qrcodeCheck.htm?lgToken=abc123&_from=havana"
        assertEquals(listOf(aliPan), LoginSite.ALI.destinationLinks(aliPan))
        val quark = "https://su.quark.cn/4_eMHBJ?token=abc123&client_id=386"
        val quarkLinks = LoginSite.QUARK.destinationLinks(quark)
        assertTrue(quarkLinks.first().startsWith("https://b.quark.cn/apps/DuJrlezmS/routes/EATJRLSvv?"))
        assertTrue(quarkLinks.contains(quark))
        val uc = "https://su.uc.cn/1_n0ZCv?token=abc123&client_id=381"
        val ucLinks = LoginSite.UC.destinationLinks(uc)
        assertTrue(ucLinks.isEmpty())
        assertTrue(LoginSite.UC.destinationLinks("https://broccoli.uc.cn/apps/ZY5qIZiK/routes/scan_confirm?token=abc123&client_id=381").isEmpty())
        assertTrue(LoginCode.matches(LoginSite.ALI, "https://passport.alipan.com/qrcodeCheck.htm?lgToken=abc123&_from=havana", "abc123"))
        assertTrue(LoginCode.matches(LoginSite.ALI, ali, "abc123"))
        assertTrue(LoginCode.matches(LoginSite.QUARK, quarkLinks.first(), "abc123"))
        assertTrue(LoginCode.matches(LoginSite.UC, uc, "abc123"))
        assertEquals(Provider.QUARK, CloudShare.parse("push://https://pan.quark.cn/s/abc12345")?.provider)
        val baidu = "https://wappass.baidu.com/wp/?qrlogin=&sign=abc123"
        val baiduLinks = LoginSite.BAIDU.destinationLinks(baidu)
        assertTrue(baiduLinks.isEmpty())
        assertTrue(LoginCode.matches(LoginSite.BAIDU,baidu,"abc123"))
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

    @Test fun spiderPresentationDoesNotConfuseCommandsWithPlayerResponses() {
        assertFalse(SpiderActionParser.isPresentation("quark_login"))
        assertFalse(SpiderActionParser.isPresentation("""{"actionId":"quark_login"}"""))
        assertFalse(SpiderActionParser.isPresentation("""{"parse":0,"url":"https://cdn.example.org/v.mp4"}"""))
        assertFalse(SpiderActionParser.isPresentation("https://cdn.example.org/v.mp4"))
        assertTrue(SpiderActionParser.isPresentation("""{"type":"qrcode","msg":"proxy://do=qr"}"""))
        assertTrue(SpiderActionParser.isPresentation("""{"msg":"登录后重试","actionId":"status"}"""))
        assertTrue(SpiderActionParser.isPresentation("""{"options":[{"name":"设置","action":"settings"}]}"""))
    }

    @Test fun spiderQrMsgHandlesImagesAndContentWithoutEncodingImageUrls() {
        val image = SpiderActionParser.parse(
            """{"type":"qrcode","title":"夸克登录","msg":"proxy://do=qr&id=1"}"""
        ) { "http://127.0.0.1:9999/proxy?do=qr&id=1&site=s" }
        assertEquals("qrcode", image.type)
        assertEquals("http://127.0.0.1:9999/proxy?do=qr&id=1&site=s", image.imageUrl)
        assertEquals("", image.qrContent)
        assertEquals("", image.message)
        assertEquals(LoginSite.QUARK, image.suggestedLogin)
        val png = SpiderActionParser.parse("""{"type":"qrcode","msg":"https://img.example.org/login.PNG?sig=1"}""")
        assertEquals("https://img.example.org/login.PNG?sig=1", png.imageUrl)
        assertEquals("", png.qrContent)
        val inline = SpiderActionParser.parse("""{"type":"qrcode","msg":"data:image/png;base64,aGVsbG8="}""")
        assertTrue(inline.imageUrl.startsWith("data:image/png;"))
        assertEquals("", inline.qrContent)
        val content = "https://account.bilibili.com/h5/account-h5/auth/scan-web?qrcode_key=abc"
        val qr = SpiderActionParser.parse(JSONObject().put("type", "qrcode").put("msg", content).toString())
        assertEquals(content, qr.qrContent)
        assertEquals("", qr.imageUrl)
        assertEquals(LoginSite.BILI, qr.suggestedLogin)
        val rawUrl = SpiderActionParser.parse(content)
        assertEquals("", rawUrl.imageUrl) // A URL containing "qr" is not evidence of an image.
        assertEquals(content, rawUrl.qrContent)
        val unsafe = SpiderActionParser.parse("""{"type":"image","image":"file:///private/login.png","msg":"请登录"}""")
        assertEquals("", unsafe.imageUrl)
        assertEquals("", unsafe.qrContent)
    }

    @Test fun spiderMenusFormsAndRefreshKeepOpaqueActionsInTheSpider() {
        val menu = SpiderActionParser.parse("""{"type":"select","msg":[
            {"name":"媒体库","action":{"actionId":"library","folder":"1"}},
            {"name":"媒体库","action":{"actionId":"library","folder":"1"}},
            {"name":"壁纸库","action":"wallpaper"}]}""")
        assertEquals("menu", menu.type)
        assertTrue(menu.fields.isEmpty())
        assertEquals(2, menu.options.size)
        assertEquals("library", JSONObject(menu.options.first().action).getString("actionId"))
        assertEquals("wallpaper", menu.options.last().action)
        val form = SpiderActionParser.parse("""{"type":"input","action":{"actionId":"save","scope":"local"},
            "fields":[{"id":"cookie","name":"Cookie","value":"old","selectData":"默认:=a,备用:=b"}],
            "refresh":{"actionId":"refresh","key":"qr-1"},"poll":{"action":{"actionId":"status","key":"qr-1"},"interval":1}}""")
        assertEquals("input", form.type)
        assertEquals(listOf("默认" to "a", "备用" to "b"), form.fields.single().choices)
        val payload = JSONObject(SpiderActionParser.submitPayload(form, mapOf("cookie" to "new")))
        assertEquals("save", payload.getString("actionId"))
        assertEquals("local", payload.getString("scope"))
        assertEquals("new", payload.getString("cookie"))
        assertEquals("qr-1", JSONObject(form.refreshAction).getString("key"))
        assertEquals("status", JSONObject(form.pollAction).getString("actionId"))
        assertEquals(1500L, form.pollIntervalMs)
        val legacy = SpiderActionParser.parse("""{"actionId":"save","msg":[{"id":"cookie","name":"Cookie"}]}""")
        assertEquals("save", JSONObject(SpiderActionParser.submitPayload(legacy, mapOf("cookie" to "x"))).getString("actionId"))
        val noPoll = SpiderActionParser.parse("""{"actionId":"login","type":"qrcode","msg":"one-use-code"}""")
        assertEquals("", noPoll.pollAction) // No guessed background command.
        val terminal = SpiderActionParser.parse("""{"status":"expired","msg":"二维码失效","poll":"status","interval":999999}""")
        assertTrue(terminal.terminal)
        assertEquals("", terminal.pollAction)
        assertEquals(10000L, terminal.pollIntervalMs)
    }

    @Test fun searchConcurrencyIsDiscoverableAndRejectsOutOfRangeEdits() {
        assertEquals(36, SearchConcurrencyUi.MAX)
        for (term in listOf("", "搜索", "并发", "搜索并发", "并发搜索", "线程", "线程数", "聚合", "换源", "跨站")) assertTrue(SearchConcurrencyUi.matches(term))
        assertFalse(SearchConcurrencyUi.matches("字幕"))
        assertEquals(1, SearchConcurrencyUi.validValue("1"))
        assertEquals(32, SearchConcurrencyUi.validValue("32"))
        assertEquals(36, SearchConcurrencyUi.validValue("36"))
        for (raw in listOf("", "0", "37", "99", "-1", "abc")) assertNull(SearchConcurrencyUi.validValue(raw))
    }

    @Test fun qualityMenuSortsOnlyKnownVideoAndKeepsRecognizableBackupLines() {
        val low = StreamChoice("HD","https://cdn.example.org/low",900_000,720,29.97f)
        val high = StreamChoice("2560×1440 60FPS","https://cdn.example.org/high",9_500_000,1440,60f)
        val backup = high.copy(url="https://cdn.example.org/backup")
        val rows = QualityMenu.rows(listOf(low,high,backup,low),true)
        assertEquals(3,rows.size)
        assertSame(high,rows.first().choice)
        assertSame(backup,rows[1].choice)
        assertEquals("9.5 Mbps · 线路 1",rows[0].detail)
        assertEquals("9.5 Mbps · 线路 2",rows[1].detail)
        assertEquals("720p · 29.97 fps · 900 kbps",rows.last().detail)
        assertSame(low,QualityMenu.rows(listOf(low,high),false).first().choice)
        val unknown = StreamChoice("新线路","https://cdn.example.org/unknown")
        assertSame(low,QualityMenu.rows(listOf(low,high,unknown),true).first().choice)
        assertEquals("",QualityMenu.describe(StreamChoice("4K 60帧 12 Mbps","url",12_000_000,2160,60f)))
    }

    @Test fun qualityMenuDeduplicatesAddressesNotLabelsAndExplainsAnEmptyMenu() {
        val first = StreamChoice("1080P", "https://cdn.example.org/a.mp4")
        val other = StreamChoice("1080P", "https://cdn.example.org/b.mp4")
        val choices = QualityMenu.choices(listOf(first, StreamChoice("重复", first.url),
            StreamChoice("空", " "), other, StreamChoice("相同地址", " ${first.url} ")))
        assertEquals(listOf(first, other), choices)
        assertSame(first, choices.first()) // Service ownership checks still receive the original instance.
        assertTrue(QualityMenu.selected(first, first.url))
        assertFalse(QualityMenu.selected(other, first.url))
        assertFalse(QualityMenu.selected(StreamChoice("空", ""), ""))
        assertTrue(QualityMenu.emptyMessage(true).contains("没有可切换"))
        assertTrue(QualityMenu.emptyMessage(false).contains("正在读取"))
    }

    @Test fun cloudAccelerationDefaultsValidationAndBufferPlan() {
        assertEquals(CloudSettings.Accel(true,3,2), CloudSettings.parse(null,null,null))
        assertEquals(CloudSettings.Accel(false,1,16), CloudSettings.parse("false","0","99"))
        assertEquals(6, CloudSettings.parse("true","6","0").threads)
        assertEquals(12, CloudSettings.parse("true","99","1").threads)
        assertEquals(CloudSettings.Preset.STABLE,CloudSettings.parse(null,null,null).preset)
        for (preset in CloudSettings.Preset.entries) {
            val config = CloudSettings.parse("true",preset.connections.toString(),preset.sizeMb.toString())
            assertEquals(preset,config.preset)
            assertEquals(preset.connections,config.connections)
            assertEquals(preset.sizeMb * 1024 * 1024,config.limitBytes)
        }
        val custom = CloudSettings.Accel(true,12,16)
        assertTrue(custom.preset == null)
        assertTrue(CloudSettings.Accel(true,6,8).preset == null)
        assertEquals(1,custom.copy(enabled=false).connections)
        for ((key,maximum) in mapOf("cloud.threads" to 12,"cloud.chunkMb" to 16)) {
            assertTrue(LinkedChoices.valid(key,maximum.toString()))
            assertFalse(LinkedChoices.valid(key,(maximum+1).toString()))
        }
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
        assertEquals(9, SUBTITLE_TARGETS.map { it.second }.distinct().size)
        assertTrue(SUBTITLE_TARGETS.any { it.second == "Traditional Chinese" })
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

    @Test fun coverBiliThumbnailHttpsUpgradeAndHostBreaker() {
        assertEquals("https://i0.hdslb.com/bfs/archive/a.jpg",
            CoverArt.parse("http://i0.hdslb.com/bfs/archive/a.jpg").url)
        assertEquals("https://img3.doubanio.com/p1.jpg",
            CoverArt.parse("http://img3.doubanio.com/p1.jpg").url)
        assertEquals("https://i0.hdslb.com/bfs/archive/a.jpg@480w_270h_1c.webp",
            CoverArt.optimizeBiliCover("https://i0.hdslb.com/bfs/archive/a.jpg", true))
        assertEquals("https://i0.hdslb.com/bfs/archive/a.jpg@360w_480h_1c.webp",
            CoverArt.optimizeBiliCover("https://i0.hdslb.com/bfs/archive/a.jpg", false))
        assertEquals("https://i0.hdslb.com/a.jpg@100w.jpg",
            CoverArt.optimizeBiliCover("https://i0.hdslb.com/a.jpg@100w.jpg", true))
        assertEquals("https://i0.hdslb.com/a.jpg?x=1",
            CoverArt.optimizeBiliCover("https://i0.hdslb.com/a.jpg?x=1", true))
        assertEquals("https://example.org/a.jpg",
            CoverArt.optimizeBiliCover("https://example.org/a.jpg", true))
        assertEquals("https://i0.hdslb.com/avatar.jpg@128w_128h_1c.webp",
            CoverArt.optimizeBiliAvatar("http://i0.hdslb.com/avatar.jpg"))

        val url = "https://i0.hdslb.com/bfs/archive/fail.jpg"
        CoverArt.clearCache()
        try {
            CoverArt.recordHostFailure(url)
            CoverArt.recordHostFailure(url)
            assertFalse(CoverArt.isHostCircuitOpen(url))
            assertFalse(CoverArt.isKnownFailed(url))
            CoverArt.recordHostFailure(url)
            assertTrue(CoverArt.isHostCircuitOpen(url))
            assertTrue(CoverArt.isKnownFailed(url))
            assertFalse(CoverArt.isHostCircuitOpen("https://i1.hdslb.com/other.jpg"))
            CoverArt.recordHostSuccess(url)
            assertFalse(CoverArt.isHostCircuitOpen(url))

            var clock = 1000L
            val breaker = CoverArt.HostCircuitBreaker(now = { clock })
            repeat(3) { breaker.failure("i2.hdslb.com") }
            assertTrue(breaker.isOpen("i2.hdslb.com"))
            clock += 60_001L
            assertFalse(breaker.isOpen("i2.hdslb.com"))
        } finally {
            CoverArt.clearCache()
        }
    }

    @Test fun biliDashParsesHighQualityVideoAndAudioStreams() {
        val data = JSONObject(
            """{
              "dash": {
                "video": [
                  {"id":80,"base_url":"https://cdn.example.org/80-av1.m4s","codecs":"av01.0.08M.08","bandwidth":3000000},
                  {"id":80,"base_url":"http://cdn.example.org/80-avc.m4s","backup_url":["https://backup.example.org/80.m4s"],"codecs":"avc1.640028","bandwidth":2000000},
                  {"id":127,"base_url":"https://cdn.example.org/127.m4s","codecs":"hev1.2.4.L153.90","bandwidth":20000000},
                  {"id":126,"base_url":"https://cdn.example.org/126.m4s","codecs":"hev1.1.6.L153.90","bandwidth":18000000},
                  {"id":125,"base_url":"https://cdn.example.org/125.m4s","codecs":"hev1.1.6.L150.90","bandwidth":12000000},
                  {"id":120,"baseUrl":"https://cdn.example.org/120-hevc.m4s","codecs":"hev1.1.6.L150.90","bandwidth":8000000},
                  {"id":116,"base_url":"https://cdn.example.org/116.m4s","codecs":"avc1.64002a","bandwidth":5000000},
                  {"id":112,"base_url":"https://cdn.example.org/112.m4s","codecs":"avc1.640028","bandwidth":4000000},
                  {"id":64,"backupUrl":["https://backup.example.org/64.m4s"],"codecs":"avc1.64001f","bandwidth":1500000},
                  {"id":32,"base_url":"https://cdn.example.org/32.m4s","codecs":"avc1.64001e","bandwidth":800000},
                  {"id":16,"base_url":"https://cdn.example.org/16.m4s","codecs":"avc1.64000d","bandwidth":400000}
                ],
                "audio": [
                  {"id":30216,"base_url":"https://cdn.example.org/64.m4a","bandwidth":64000,"mime_type":"audio/mp4"},
                  {"id":30232,"base_url":"https://cdn.example.org/132.m4a","bandwidth":132000,"mime_type":"audio/mp4"},
                  {"id":30280,"base_url":"https://cdn.example.org/192.m4a","bandwidth":192000,"mime_type":"audio/mp4"}
                ],
                "flac": {"audio":{"id":30251,"base_url":"https://cdn.example.org/hires.flac","bandwidth":900000,"mime_type":"audio/flac","codecs":"flac"}},
                "dolby": {"type":1,"audio":[{"id":30250,"base_url":"https://cdn.example.org/atmos.m4a","bandwidth":448000,"mime_type":"audio/mp4","codecs":"ec-3"}]}
              }
            }"""
        )
        val selection = BiliClient.parsePlayback(data, "auto", "auto")
        assertEquals("https://cdn.example.org/127.m4s", selection.primaryVideo)
        assertEquals(listOf(
            "8K 超高清","杜比视界","HDR 真彩","4K 超高清","1080P 60帧",
            "1080P 高码率","1080P 高清","720P 高清","480P 清晰","360P 流畅"
        ), selection.video.map { it.name })
        assertEquals("https://cdn.example.org/80-avc.m4s",
            selection.video.first { it.name == "1080P 高清" }.url)
        assertEquals("https://backup.example.org/64.m4s",
            selection.video.first { it.name == "720P 高清" }.url)
        assertEquals(listOf("Hi-Res无损", "杜比全景声", "192K", "132K", "64K"),
            selection.audio.map { it.name })
        assertEquals("https://cdn.example.org/hires.flac", selection.primaryAudio)

        val preferred = BiliClient.parsePlayback(data, "80", "dolby")
        assertEquals("https://cdn.example.org/80-avc.m4s", preferred.primaryVideo)
        assertEquals("https://cdn.example.org/atmos.m4a", preferred.primaryAudio)
        val hevc = BiliClient.parsePlayback(data, "120", "192")
        assertEquals("https://cdn.example.org/120-hevc.m4s", hevc.primaryVideo)
        assertEquals("https://cdn.example.org/192.m4a", hevc.primaryAudio)

        val durl = BiliClient.parsePlayback(
            JSONObject("""{"durl":[{"url":"http://cdn.example.org/legacy.mp4"}]}"""), "auto", "auto")
        assertEquals("https://cdn.example.org/legacy.mp4", durl.primaryVideo)
        assertTrue(durl.audio.isEmpty())
        assertTrue(durl.fallback.isNotEmpty())
    }

    @Test fun biliProfilePersistsAvatarAndVipAndParsesNav() {
        val nav = JSONObject(
            """{"mid":123,"uname":"测试用户","face":"http://i0.hdslb.com/face.jpg","vipStatus":1,
               "vip":{"label":{"text":"年度大会员"}}}"""
        )
        val parsed = BiliClient.parseNavProfile(nav)
        assertEquals(123L, parsed.id)
        assertEquals("测试用户", parsed.name)
        assertEquals("https://i0.hdslb.com/face.jpg", parsed.avatar)
        assertTrue(parsed.vip)
        assertEquals("年度大会员", parsed.vipLabel)
        assertEquals(parsed, BiliClient.decodeProfile(BiliClient.profileJson(parsed)))

        val legacy = BiliClient.decodeProfile(JSONObject().put("id", 7).put("name", "旧用户"))
        assertEquals(BiliClient.Profile(7, "旧用户"), legacy)
        assertFalse(legacy!!.vip)
        assertEquals("", legacy.avatar)

        val normal = BiliClient.parseNavProfile(
            JSONObject("""{"mid":9,"uname":"普通用户","face":"","vipStatus":0,"vip":{"label":{"text":""}}}""")
        )
        assertFalse(normal.vip)
        assertEquals("", normal.avatar)
    }

    @Test fun mediaHeadersKeepRefererUaAcrossCdnAndStripCredentials() {
        val origin = "https://upos.example.org/video.m4s".toHttpUrl()
        val cdn = "https://audio.example.org/audio.m4s".toHttpUrl()
        val headers = mapOf(
            "Referer" to "https://www.bilibili.com/",
            "User-Agent" to BiliClient.BROWSER_UA,
            "Origin" to "https://www.bilibili.com",
            "Cookie" to "SESSDATA=demo",
            "Authorization" to "Bearer token",
            "X-Emby-Token" to "emby",
            "Accept-Language" to "zh-CN"
        )
        assertEquals(headers, MediaNetwork.scopedHeaders(origin, origin, headers))
        val cross = MediaNetwork.scopedHeaders(origin, cdn, headers)
        assertEquals("https://www.bilibili.com/", cross["Referer"])
        assertEquals(BiliClient.BROWSER_UA, cross["User-Agent"])
        assertEquals("https://www.bilibili.com", cross["Origin"])
        assertEquals("zh-CN", cross["Accept-Language"])
        assertNull(cross["Cookie"])
        assertNull(cross["Authorization"])
        assertNull(cross["X-Emby-Token"])
        assertEquals(BiliClient.BROWSER_UA, MediaNetwork.effectiveUserAgent(headers, "Custom/1.0"))
        assertEquals("Custom/1.0", MediaNetwork.effectiveUserAgent(emptyMap(), "Custom/1.0"))
        assertTrue(MediaNetwork.effectiveUserAgent(emptyMap(), "").startsWith("LiuguangCinema/"))
    }

    @Test fun biliDirectoryCachesPagesAndSharesGuestCredentials() = runBlocking {
        val site = Site("https://example.org/bili.json", "b", "B站", 3, "csp_Bili", ext = JSONObject())
        var popular = 0
        var detail = 0
        val directory = BiliDirectory { url, _ ->
            when {
                "/popular" in url -> {
                    popular++
                    """{"code":0,"data":{"list":[{"aid":8,"title":"作品","pic":"//example.org/a"}]}}"""
                }
                "/view?aid=8" in url -> {
                    detail++
                    """{"code":0,"data":{"aid":8,"title":"作品","pages":[{"part":"正片","cid":1}]}}"""
                }
                "/spi" in url -> """{"code":0,"data":{"b_3":"12345678","b_4":"abcdefgh"}}"""
                "/nav" in url -> """{"data":{"wbi_img":{"img_url":"https://example.com/${"a".repeat(32)}.jpg","sub_url":"https://example.com/${"b".repeat(32)}.jpg"}}}"""
                else -> error("unexpected $url")
            }
        }
        val feed = CatalogRequest("category", "lg-public-popular")
        val first = directory.query(site, feed)
        val second = directory.query(site, feed)
        assertEquals(1, popular)
        assertEquals(first.films.map { it.id }, second.films.map { it.id })
        directory.query(site, CatalogRequest("detail", "av8"))
        directory.query(site, CatalogRequest("detail", "av8"))
        assertEquals(1, detail)

        val credentials = directory.credentials()
        assertEquals("12345678", credentials.buvid3)
        assertEquals("abcdefgh", credentials.buvid4)
        assertEquals("a".repeat(32) + "b".repeat(32), credentials.key)
        assertEquals(credentials.key, directory.wbiKey())

        directory.clearCache()
        directory.query(site, feed)
        assertEquals(2, popular)
    }

    @Test fun selectingEpisodeResetsSeparatedAudioStreams() {
        val film = Film("bili", "BV1xx411c7mD", "测试",
            lines = listOf(Line("哔哩哔哩", listOf(Episode("1", "bili:1:2:0")))))
        val before = Playback(
            film,
            stream = "https://cdn.example.org/v.m4s",
            streams = listOf(StreamChoice("8K 超高清", "https://cdn.example.org/v.m4s")),
            audioStream = "https://cdn.example.org/a.flac",
            audioStreams = listOf(StreamChoice("Hi-Res无损", "https://cdn.example.org/a.flac"))
        )
        val after = before.selectEpisode(0, 0)
        assertEquals("", after.audioStream)
        assertTrue(after.audioStreams.isEmpty())
        assertTrue(after.streams.isEmpty())
        assertEquals("", after.stream)
    }

    @Test fun aliyunLoginPrefersAlipanAndFallsBackWithoutWebviewLinks() = runBlocking {
        val calls = mutableListOf<String>()
        fun generate(host: String) =
            """{"content":{"data":{"t":"t","ck":"ck","codeContent":"https://$host/qrcodeCheck.htm?lgToken=lg12345&_from=havana"}}}"""
        val pds = Base64.getEncoder().encodeToString(
            """{"pds_login_result":{"refreshToken":"refresh-from-pds","userId":"uid-from-pds","nickName":"阿里昵称"}}"""
                .toByteArray(Charsets.UTF_8))
        val transport = LoginTransport { request ->
            val url = request.url.toString()
            calls += url
            when {
                request.url.host == "passport.alipan.com" && request.url.encodedPath.endsWith("/generate.do") ->
                    throw IOException("alipan unavailable")
                request.url.host == "passport.aliyundrive.com" && request.url.encodedPath.endsWith("/generate.do") ->
                    jsonReply(url, generate("passport.aliyundrive.com"))
                request.url.host == "passport.aliyundrive.com" && request.url.encodedPath.endsWith("/query.do") ->
                    jsonReply(url, """{"content":{"data":{"qrCodeStatus":"CONFIRMED","bizExt":"$pds"}}}""")
                request.url.host == "auth.alipan.com" && request.url.encodedPath == "/v2/account/token" ->
                    jsonReply(url, """{"access_token":"ali-access","refresh_token":"ali-refresh","expires_in":3600,"user_id":"uid-from-pds","default_drive_id":"drive-1","nick_name":"阿里昵称"}""")
                else -> throw IOException("unexpected $url")
            }
        }
        val session = LoginSession(LoginSite.ALI, transport, { 1_000_000L })
        val challenge = session.start()
        assertTrue(challenge.content.startsWith("https://passport.aliyundrive.com/qrcodeCheck.htm"))
        assertEquals("passport.alipan.com", calls.first().toHttpUrl().host)
        assertEquals("passport.aliyundrive.com", calls[1].toHttpUrl().host)
        val account = (session.poll() as LoginStep.Drive).account
        assertEquals("drive-1", account.userId)
        assertEquals("阿里昵称", account.name)
        assertEquals("ali-access", account.secret)
        assertEquals("ali-refresh", account.refreshToken)

        val direct = mutableListOf<String>()
        val preferred = LoginSession(LoginSite.ALI, LoginTransport { request ->
            val url = request.url.toString()
            direct += url
            when {
                request.url.host == "passport.alipan.com" && request.url.encodedPath.endsWith("/generate.do") ->
                    jsonReply(url, generate("passport.alipan.com"))
                request.url.host == "passport.alipan.com" && request.url.encodedPath.endsWith("/query.do") ->
                    jsonReply(url, """{"content":{"data":{"qrCodeStatus":"CONFIRMED","bizExt":"$pds"}}}""")
                request.url.host == "auth.alipan.com" && request.url.encodedPath == "/v2/account/token" ->
                    jsonReply(url, """{"access_token":"ali-access","refresh_token":"ali-refresh","expires_in":3600,"default_drive_id":"drive-default"}""")
                else -> throw IOException("unexpected $url")
            }
        }, { 2_000_000L })
        preferred.start()
        val preferredAccount = (preferred.poll() as LoginStep.Drive).account
        assertEquals("passport.alipan.com", direct.first().toHttpUrl().host)
        assertTrue(direct.none { it.contains("passport.aliyundrive.com") })
        assertEquals("drive-default", preferredAccount.userId)
        assertEquals("阿里昵称", preferredAccount.name)
    }

    @Test fun confirmedAliTicketIsNotReplayedWhenTokenServiceIsUnavailable() = runBlocking {
        val inner = JSONObject().put("refresh_token","mock-refresh").put("defaultDriveId","drive").put("userId","user")
        val proof = Base64.getUrlEncoder().withoutPadding().encodeToString(
            JSONObject().put("pds_login_result",inner.toString()).toString().toByteArray())
            .chunked(20).joinToString("\r\n")
        val reply = JSONObject().put("content",JSONObject().put("data",
            JSONObject().put("qrCodeStatus","CONFIRMED").put("bizExt",proof))).toString()
        var polls = 0
        var renewals = 0
        val phases = mutableListOf<AliPhase>()
        val session = LoginSession(LoginSite.ALI,LoginTransport { request ->
            val url = request.url.toString()
            when {
                url.contains("/generate.do") -> jsonReply(url,
                    """{"content":{"data":{"t":"t","ck":"ck","codeContent":"https://passport.aliyundrive.com/qrcodeCheck.htm?lgToken=single"}}}""")
                url.contains("/query.do") -> { polls++; jsonReply(url,reply) }
                request.url.host == "auth.alipan.com" -> throw IOException("network")
                request.url.host == "auth.aliyundrive.com" -> {
                    if (++renewals == 1) throw IOException("network")
                    jsonReply(url,"""{"data":{"accessToken":"new","refreshToken":"rotated","userId":"user"}}""")
                }
                else -> error("unexpected origin")
            }
        }).apply { onAliPhase = { phases += it } }
        session.start()
        assertTrue(runCatching { session.poll() }.exceptionOrNull() is IOException)
        val result = (session.poll() as LoginStep.Drive).account
        assertEquals(1,polls)
        assertEquals("drive",result.userId)
        assertEquals("rotated",result.refreshToken)
        assertEquals("new",result.secret)
        assertEquals(AliPhase.ACCESS,phases.last())
        assertTrue(AliPhase.RENEW_FALLBACK in phases)
        assertTrue(runCatching { session.poll() }.isFailure)
    }

    @Test fun aliScanTransitionDoesNotStopPollingOrCreateAnAccount() = runBlocking {
        val states = ArrayDeque(listOf("NEW","SCANED","SCANNED","WAITING_APPROVAL","CONFIRMED"))
        val phases = mutableListOf<AliPhase>()
        var renewals = 0
        val proof = Base64.getEncoder().encodeToString("""{"pds_login_result":{"refreshToken":"test"}}""".toByteArray())
        val session = LoginSession(LoginSite.ALI,LoginTransport { request ->
            val url = request.url.toString()
            when {
                url.contains("/generate.do") -> jsonReply(url,
                    """{"content":{"data":{"t":"t","ck":"c","codeContent":"https://passport.aliyundrive.com/qrcodeCheck.htm?lgToken=test"}}}""")
                url.contains("/query.do") -> jsonReply(url,
                    """{"content":{"data":{"qrCodeStatus":"${states.removeFirst()}","bizExt":"$proof"}}}""")
                request.url.host == "auth.alipan.com" -> {
                    renewals++
                    jsonReply(url,"""{"access_token":"example","default_drive_id":"drive"}""")
                }
                else -> error("unexpected origin")
            }
        }).apply { onAliPhase = { phases += it } }
        session.start()
        assertEquals(LoginStep.Waiting,session.poll())
        assertEquals(LoginStep.Scanned,session.poll())
        assertEquals(LoginStep.Scanned,session.poll())
        assertEquals(LoginStep.Waiting,session.poll())
        assertTrue(session.checkingAliConfirmation)
        assertEquals(0,renewals)
        assertTrue(session.poll() is LoginStep.Drive)
        assertEquals(1,renewals)
        assertEquals(AliPhase.ACCESS,phases.last())
    }

    @Test fun aliGrantRejectsIncompleteOrUnexpectedProofs() {
        for (bad in listOf("{}",".",".a","INVALID", """{"pds_login_result":{"refreshToken":{"x":"y"}}}""",
            """{"pds_login_result":{"refreshToken":"foo\nbar"}}""")) {
            assertTrue(runCatching { AliGrant.read(bad) }.exceptionOrNull() is UserProblem)
        }
    }

    @Test fun quarkLoginExtractsStableIdentityAndNickname() = runBlocking {
        val transport = LoginTransport { request ->
            val url = request.url.toString()
            when {
                request.url.host == "uop.quark.cn" && request.url.encodedPath.endsWith("/getTokenForQrcodeLogin") ->
                    jsonReply(url, """{"status":"2000000","data":{"members":{"token":"qtoken123"}}}""")
                request.url.host == "uop.quark.cn" && request.url.encodedPath.endsWith("/getServiceTicketByQrcodeToken") ->
                    jsonReply(url, """{"status":"2000000","data":{"members":{"service_ticket":"sticket123"}}}""")
                request.url.host == "pan.quark.cn" && request.url.encodedPath == "/account/info" ->
                    jsonReply(url, """{"success":true,"code":0,"data":{"uid":"quark-uid","nickname":"夸克昵称"}}""",
                        listOf("__pus=qcookie; Domain=.quark.cn; Path=/; Secure"))
                else -> throw IOException("unexpected $url")
            }
        }
        val session = LoginSession(LoginSite.QUARK, transport, { 3_000_000L })
        val code = session.start()
        assertTrue(code.content.startsWith("https://su.quark.cn/4_eMHBJ"))
        val account = (session.poll() as LoginStep.Drive).account
        assertEquals(Provider.QUARK, account.type)
        assertEquals("quark-uid", account.userId)
        assertEquals("夸克昵称", account.name)
        assertTrue(account.secret.contains("qcookie"))

        assertEquals("open-1", accountInfoIdentity(JSONObject("""{"data":{"open_id":"open-1"}}"""), "cookie").userId)
        val mobile = accountInfoIdentity(JSONObject("""{"data":{"mobilekps":"mk-1"}}"""), "cookie")
        assertEquals("mk-1".sha256().take(16), mobile.userId)
        assertEquals(16, mobile.userId.length)
        val first = accountInfoIdentity(JSONObject().put("mobilekps","first"),"c=1; __uid=owner; t=1")
        val next = accountInfoIdentity(JSONObject().put("mobilekps","second"),"t=2;__uid=owner")
        assertEquals(first.userId,next.userId)
        assertTrue(first.userId.startsWith("uid:"))
        assertFalse(first.userId.contains("owner"))
        assertFalse(first.userId == driveOwner("__uid=other"))
        assertEquals("",driveOwner("__uid=1;__uid=2"))
        assertEquals("",driveOwner("__uid=0"))
        assertEquals("",driveOwner("other__uid=owner"))
    }

    @Test fun biliPollStoresAvatarAndVipInProfile() = runBlocking {
        val transport = LoginTransport { request ->
            val url = request.url.toString()
            when {
                request.url.host == "passport.bilibili.com" && request.url.encodedPath.endsWith("/generate") ->
                    jsonReply(url, """{"code":0,"data":{"qrcode_key":"bkey123","url":"https://account.bilibili.com/h5/account-h5/auth/scan-web?navhide=1&qrcode_key=bkey123"}}""")
                request.url.host == "passport.bilibili.com" && request.url.encodedPath.endsWith("/poll") ->
                    jsonReply(url, """{"code":0,"data":{"code":0}}""",
                        listOf("SESSDATA=bsession; Domain=.bilibili.com; Path=/; Secure"))
                request.url.host == "api.bilibili.com" && request.url.encodedPath == "/x/web-interface/nav" ->
                    jsonReply(url, """{"code":0,"data":{"isLogin":true,"mid":123,"uname":"测试用户","face":"http://i0.hdslb.com/face.jpg","vipStatus":1,"vip":{"label":{"text":"年度大会员"}}}}""")
                else -> throw IOException("unexpected $url")
            }
        }
        val session = LoginSession(LoginSite.BILI, transport, { 4_000_000L })
        session.start()
        val profile = (session.poll() as LoginStep.Bili).profile
        assertEquals(123L, profile.id)
        assertEquals("测试用户", profile.name)
        assertEquals("https://i0.hdslb.com/face.jpg", profile.avatar)
        assertTrue(profile.vip)
        assertEquals("年度大会员", profile.vipLabel)
    }

    @Test fun biliQrWithAChallengeRequiresOfficialConfirmationAndCannotPollAgain() = runBlocking {
        val transport = LoginTransport { request ->
            val url = request.url.toString()
            when (request.url.encodedPath.substringAfterLast('/')) {
                "generate" -> jsonReply(url, """{"code":0,"data":{"qrcode_key":"bkey123","url":"https://account.bilibili.com/h5/account-h5/auth/scan-web?navhide=1&qrcode_key=bkey123"}}""")
                "poll" -> jsonReply(url, """{"code":0,"data":{"code":0}}""",
                    listOf("SESSDATA=pending-session; Domain=.bilibili.com; Path=/; Secure"))
                "nav" -> jsonReply(url, """{"code":0,"data":{"v_voucher":"pending","isLogin":true,"mid":99}}""")
                else -> error("unexpected endpoint")
            }
        }
        val session = LoginSession(LoginSite.BILI,transport,{ 4_000_000L })
        session.start()
        val challenge = (session.poll() as LoginStep.BiliChallenge).candidate
        assertTrue(runCatching { session.poll() }.isFailure)
        assertFalse(challenge.toString().contains("pending-session"))
        challenge.cancel()
        assertTrue(runCatching { challenge.await() }.isFailure)
    }

    @Test fun baiduIdentityAndAccountDedupMerging() {
        val info = JSONObject("""{"errno":0,"uk":987654,"netdisk_name":"百度昵称","baidu_name":"备用名"}""")
        val identity = baiduIdentity(info, "BDUSS=abc; STOKEN=x")
        assertEquals("987654", identity.userId)
        assertEquals("百度昵称", identity.name)
        val fallback = baiduIdentity(null, "BDUSS=stable-bduss; STOKEN=x")
        assertEquals("stable-bduss".sha256().take(16), fallback.userId)
        assertEquals(16, fallback.userId.length)

        val quarkOld = Account(Provider.QUARK, "夸克网盘", secret = "cookie-old", userId = "U1", id = "keep-quark")
        val quarkNew = Account(Provider.QUARK, "新昵称", secret = "cookie-new", userId = "u1", id = "new-quark", expiresAt = 99L)
        assertTrue(quarkOld.sameIdentityAs(quarkNew))
        assertEquals(quarkOld.canonicalIdentity(), quarkNew.canonicalIdentity())
        assertFalse(quarkOld.sameIdentityAs(Account(Provider.QUARK, "另一个", secret = "cookie-other", userId = "u2")))

        val list = Account.upsert(listOf(quarkOld,
            Account(Provider.BAIDU, "百度", secret = "bd", userId = "b1", id = "baidu")), quarkNew)
        assertEquals(2, list.size)
        val merged = list.first { it.type == Provider.QUARK }
        assertEquals("keep-quark", merged.id)
        assertEquals("cookie-new", merged.secret)
        assertEquals("新昵称", merged.name)
        assertEquals("u1", merged.userId)
        assertEquals(99L, merged.expiresAt)

        val jellyA = Account(Provider.JELLY, "Jelly", url = "https://media.example.org/", userId = "UserA", login = "a")
        val jellyB = Account(Provider.JELLY, "Jelly", url = "https://media.example.org", userId = "usera", login = "a")
        assertTrue(jellyA.sameIdentityAs(jellyB))
        assertFalse(jellyA.sameIdentityAs(jellyA.copy(url = "https://other.example.org/", id = "other")))
        val davA = Account(Provider.DAV, "DAV", url = "https://dav.example.org/", login = "User", secret = "s1")
        val davB = Account(Provider.DAV, "DAV", url = "https://dav.example.org", login = "user", secret = "s2", id = "dav2")
        assertTrue(davA.sameIdentityAs(davB))
        assertFalse(davA.sameIdentityAs(davB.copy(login = "other", id = "dav3")))

        val legacyA = Account(Provider.UC, "UC 网盘", secret = "legacy-token")
        val legacyB = Account(Provider.UC, "UC 网盘", secret = "different-token", userId = "uc-uid")
        assertFalse("A shared default label cannot establish which account was authorized",legacyA.sameIdentityAs(legacyB))
        assertTrue(legacyA.sameIdentityAs(legacyB.copy(secret = legacyA.secret)))
        assertTrue(Account(Provider.UC, "UC 网盘", secret = "x")
            .sameIdentityAs(Account(Provider.UC, "UC 网盘", secret = "x")))
        assertFalse(Account(Provider.UC, "命名账号", secret = "x")
            .sameIdentityAs(Account(Provider.UC, "另一个命名", secret = "y")))
        val sameId = Account(Provider.QUARK, "x", userId = "1", id = "same")
        val unrelated = Account(Provider.BAIDU,"y",userId = "2",id = "same",secret = "separate")
        assertFalse(sameId.sameIdentityAs(unrelated))
        val isolated = Account.upsert(listOf(sameId),unrelated)
        assertEquals(2,isolated.map { it.id }.distinct().size)
        assertEquals(sameId,isolated.single { it.type == Provider.QUARK })
        assertEquals("separate",isolated.single { it.type == Provider.BAIDU }.secret)
        assertEquals(isolated.map { it.id }.toSet(),Account.dedupe(listOf(sameId,unrelated)).map { it.id }.toSet())
        assertFalse(sameId.sameIdentityAs(sameId.copy(userId="3")))

        val deduped = Account.dedupe(listOf(quarkOld, quarkNew, Account(Provider.QUARK, "x", userId = "u2")))
        assertEquals(2, deduped.size)
        assertEquals("keep-quark", deduped.first().id)
    }
}
