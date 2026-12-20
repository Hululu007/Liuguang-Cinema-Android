package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Protocol shapes, no adapter or network required. */
class PlayerEnvelopeTest {
    private val origin = "https://catalog.example/api"
    private val site = Site("https://catalog.example/box", "id", "测试", 3, "csp_Media",fromPeer=true)
    private val play = Playback(singleFilm("测试", "id", site.hash))
    private fun read(doc: JSONObject) = EpisodeAddress.extract(site,play,origin,doc.toString())

    @Test fun qualityRowsRecognizeUnitsDimensionsAndFractionalRatesWithoutSharingMetadata() {
        val doc = JSONObject("""{"url":[
          {"name":"影院","url":"https://v.example/a","resolution":"2560×1440","frame_rate":"120000/1001","bit_rate":"12.75 Mbps"},
          {"name":"第二路","url":"https://v.example/b","resolution":"1920 x 1080","frameRate":"59.94 fps","bitrate":"985 kbps"},
          {"name":"备用","url":"https://v.example/c","height":"720p","fps":60,"average_bandwidth":2800000},
          {"name":"未知","url":"https://v.example/d"}]}""")
        val rows = read(doc).choices
        assertEquals(listOf(1440,1080,720,0), rows.map { it.height })
        assertEquals(listOf(12_750_000L,985_000L,2_800_000L,0L), rows.map { it.bps })
        assertEquals(119.88012f,rows[0].fps,0.001f)
        assertEquals(59.94f,rows[1].fps,0.001f)
        assertEquals(60f, rows[2].fps,0f)
        assertEquals(0f, rows[3].fps,0f)
    }

    @Test fun singleAddressGetsOnlyItsOwnMetadataAndCannotTurnAParserIntoMedia() {
        val row = JSONObject("""{"height":360,"data":{"play_url":"https://v.example/a","resolution":"3840X2160","frameRate":"24000/1001","bandwidth":12800000,"quality":"电影原画"}}""")
        val choice = read(row).choices.single()
        assertEquals(2160,choice.height)
        assertEquals("电影原画",choice.name)
        assertEquals(12_800_000L,choice.bps)
        assertEquals(23.976f,choice.fps,0.001f)
        val hidden = read(JSONObject("""{"parse":1,"url":"https://v.example/page","height":1080}"""))
        assertTrue(hidden.parse)
        assertEquals("https://v.example/page",hidden.parseUrl)
        assertTrue(hidden.choices.isEmpty())
    }

    @Test fun malformedMetricsDoNotInventFormatsOrPolluteSiblingUrls() {
        val rows = read(JSONObject("""{"height":1440,"fps":144,"urls":[
            {"url":"https://v.example/a","height":0,"resolution":"0x2160","fps":"30000/0","bitrate":"18 MB/s?"},
            {"url":"https://v.example/b","height":999999,"fps":"999/1","bandwidth":"Infinity"},
            {"url":"https://v.example/c","resolution":"2026新片","frameRate":"-12/-2","bitrate":"15360"},
            {"url":"https://v.example/d","frameRate":"NaN","bitrate":"-1"}]}""")).choices
        assertEquals(4,rows.size)
        assertTrue(rows.all { it.height==0 && it.bps==0L && it.fps==0f })
    }

    @Test fun stringifiedObjectsAndArraysKeepTheSelectedQualityAndHeaders() {
        val rows = JSONArray().put(JSONObject().put("n","流畅").put("v","/lo.mp4"))
            .put(JSONObject().put("n","原画").put("v","/hi.mp4").put("height",1440)
                .put("header",JSONObject().put("X-Quality","hi")))
        val values = JSONObject().put("values",rows).put("position",1)
        val data = JSONObject().put("url",values.toString()).put("header",JSONObject().put("Referer",origin))
        val result = read(JSONObject().put("data",data.toString()))
        assertEquals(listOf("原画","流畅"),result.choices.map { it.name })
        assertEquals(1440,result.choices.first().height)
        assertEquals("hi",result.choiceHeaders[result.parseUrl]?.get("X-Quality"))
        assertEquals(origin,result.headers["Referer"])
        assertEquals(2,read(JSONObject().put("urls",rows.toString())).choices.size)
        assertEquals(2,read(JSONObject().put("result",rows)).choices.size)
        assertEquals(2,read(JSONObject().put("data",rows.toString())).choices.size)
        val simple = JSONArray().put("蓝光").put("/hls/1.m3u8").put("高清").put("/hls/2.m3u8")
        assertEquals(listOf("蓝光","高清"),read(JSONObject().put("url",simple.toString())).choices.map { it.name })
    }

    @Test fun nestedSingleTargetCanRequestParsingWithoutBecomingADirectQuality() {
        val inner = JSONObject().put("url","/watch.html").put("parse",1)
            .put("headers",JSONObject().put("User-Agent","player"))
        for (value in listOf(inner,inner.toString(),JSONArray().put(inner))) {
            val result=read(JSONObject().put("url",value))
            assertTrue(result.parse)
            assertFalse(result.jx)
            assertEquals("https://catalog.example/watch.html",result.parseUrl)
            assertEquals("player",result.choiceHeaders[result.parseUrl]?.get("User-Agent"))
            assertTrue(result.choices.isEmpty())
        }
        val mixed = read(JSONObject().put("urls",JSONArray().put(inner)
            .put(JSONObject().put("url","/direct.mp4").put("title","直连"))))
        assertFalse(mixed.parse)
        assertFalse(mixed.jx)
        assertEquals("直连",mixed.choices.single().name)
        assertNull(mixed.choiceHeaders[mixed.parseUrl]?.get("User-Agent"))
        val parser = read(JSONObject().put("urls",JSONArray().put(JSONObject().put("jx",1).put("url","/page"))))
        assertTrue(parser.jx)
        assertTrue(parser.choices.isEmpty())
    }

    @Test fun pairedEmptyUrlAndQualityRowsRemainInTheSameSuccessfulEnvelope() {
        val rows = JSONArray().put(JSONArray().put("蓝光").put("/hi.mp4"))
            .put(JSONObject().put("title","流畅").put("url","/lo.m3u8")
                .put("headers",JSONObject().put("X-Row","lo")))
            .put(JSONArray().put("内网").put("http://127.0.0.1/video.mp4"))
            .put(JSONArray().put("含糊").put("/no.mp4").put("extra"))
        for (empty in listOf(JSONObject(),JSONArray(),"[]","{}")) {
            val doc = JSONObject().put("url",empty).put("urls",rows.toString())
            val result = read(doc)
            assertEquals(listOf("蓝光","流畅"),result.choices.map { it.name })
            assertFalse(result.emptyAddress)
            assertNull(result.choiceHeaders[result.parseUrl]?.get("X-Row"))
            assertEquals("lo",result.choiceHeaders[result.choices.last().url]?.get("X-Row"))
            for ((key,value) in listOf("code" to 403,"permission" to false,"msg" to "需要验证","success" to false))
                assertTrue(read(JSONObject(doc.toString()).put(key,value)).choices.isEmpty())
            assertTrue(read(JSONObject().put("code",403).put("result",doc)).choices.isEmpty())
            assertTrue(read(JSONObject().put("urls",rows).put("data",JSONObject().put("url",empty))).choices.isEmpty())
        }
        for (unusable in listOf("http://127.0.0.1/a.mp4","/login","file:///tmp/movie.mp4","/oauth/login"))
            assertTrue(read(JSONObject().put("url",unusable).put("urls",rows)).choices.isEmpty())
    }

    @Test fun playerWrappersKeepSelectionAliasesAndParserIntent() {
        for (key in listOf("v","url","play_url","playUrl")) {
            val values = JSONObject().put("position",1).put("values",JSONArray()
                .put(JSONObject().put("n","流畅").put(key,"/lo.mp4"))
                .put(JSONObject().put("n","高清").put(key,"/hi.mp4")))
            val doc = JSONObject().put("url",values)
            assertEquals("高清",read(doc).choices.first().name)
            val marked = JSONObject().put("url",values.put("jx",1))
            assertTrue(read(marked).jx)
            assertThrows(UserProblem::class.java) { EpisodeAddress.result(site,play,origin,marked.toString()) }
        }
        val prefix = read(JSONObject().put("url","").put("playUrl","https://parse.example/?url="))
        assertTrue(prefix.choices.isEmpty())
        assertFalse(prefix.emptyAddress)
    }

    @Test fun metadataMenusAndDeniedRowsCannotBecomeQualities() {
        val dictionary = JSONObject().put("message","/hint.mp4").put("poster","/thumb.mp4")
            .put("subtitle","/track.mp4").put("header",JSONObject().put("url","/header.mp4"))
            .put("高清","/movie.mp4")
        assertEquals("高清",read(JSONObject().put("url",dictionary)).choices.single().name)
        val blocked = JSONArray().put(JSONObject().put("type","menu").put("url","/a.mp4"))
            .put(JSONObject().put("action","open").put("url","/b.mp4"))
            .put(JSONObject().put("code",403).put("url","/c.mp4"))
        assertTrue(read(JSONObject().put("urls",blocked)).choices.isEmpty())
    }

    @Test fun onlyHtmlParserResponsesMaySupplyEmbeddedMedia() {
        fun fallback(input: String) = parserPageMedia(input,origin,emptyList(),true)
        val link = "https://media.example/movie.m3u8"
        for (name in listOf("msg","header","subtitle","image","error","description"))
            assertNull(fallback(JSONObject().put(name,link).toString()))
        assertNull(fallback(JSONArray().put(JSONObject().put("image",link)).toString()))
        assertNull(fallback("<input type='password'><video src='$link'>"))
        assertNull(fallback("<video src='http://127.0.0.1/private.m3u8'>"))
        assertNull(fallback("<video src='$link?lg_site=test'>"))
        assertEquals(link,fallback(" \n<video src='$link'></video>"))
    }

    @Test fun unwrappingCannotElevateLocalUrlsOrMisreadArbitraryTextAsVideo() {
        val links = listOf("http://127.0.0.1:9978/other","http://192.168.1.1/a.mp4","file:///test",
            "/oauth/login","/wrong.html","/poster.png","javascript:bad")
        for (url in links) {
            val row = JSONObject().put("url",url)
            val result = read(JSONObject().put("data",JSONObject().put("url",row.toString()).toString()))
            assertTrue(url,result.choices.isEmpty())
            assertEquals("",result.parseUrl)
        }
        assertTrue(read(JSONObject().put("data",JSONObject().put("image","/not-video").toString())).choices.isEmpty())
        assertTrue(read(JSONObject().put("url","[not media")).choices.isEmpty())
        val direct = "https://cdn.example/direct.mp4"
        assertEquals(direct,read(JSONObject().put("url",direct).put("data","{]oops}")).parseUrl)
        val deep=(1..10).fold(JSONObject().put("url","/not-reachable.mp4")) { child,_ -> JSONObject().put("result",child) }
        assertTrue(read(deep).choices.isEmpty())
    }

    @Test fun localPlaylistEnvelopeUsesOnlyThePublicTargetAndRebindsHeaders() {
        val native = site.copy(fromPeer=false)
        val target = "https://video.example/track.m3u8?sign=a+b%2Fc%3D&part=1"
        val headers = JSONObject().put("Referer",origin).put("User-Agent","Cinema")
            .put("Cookie","private").put("Authorization","private").put("X-Key","private")
        for ((host,encoded) in listOf(
            "127.0.0.1" to java.net.URLEncoder.encode(target,"UTF-8"),
            "localhost" to java.util.Base64.getEncoder().encodeToString(target.toByteArray()),
            "127.0.0.1" to java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(target.toByteArray()))) {
            val row=JSONObject().put("url","http://$host:9997/m3u8?url=$encoded").put("header",headers)
            val result = EpisodeAddress.result(native,play,"catalog-id",row.toString())
            assertEquals(target,result.stream)
            assertTrue(result.publicOnly)
            assertEquals(mapOf("Referer" to origin,"User-Agent" to "Cinema"),result.headers)
        }
        val signed="https://cdn.example/index.m3u8?signature=a+b%2Fc%3D"
        val raw=JSONObject().put("url","http://localhost:9997/m3u8?url=$signed")
        assertEquals(signed,EpisodeAddress.extract(native,play,"catalog-id",raw.toString()).parseUrl)
    }

    @Test fun loopbackIsNeverOpenedOrUsedAsAGenericRedirect() {
        val native = site.copy(fromPeer=false)
        val prefix="http://127.0.0.1:9997/m3u8?url="
        val target="https://cdn.example/file.m3u8"
        for (url in listOf(prefix+"http://127.0.0.1/admin",prefix+"http://10.0.0.2/home",prefix+"http://[::1]/",
            prefix+"https://name@cdn.example/file",prefix+"https://cdn.example/login",prefix+"file:///a",prefix+"bad",
            prefix+"http://router.lan./private",prefix+"http://router.internal/private",prefix+"http://node.home.arpa/private",
            prefix+target+"#fragment",prefix+target+"&url="+target,prefix+target+"&extra=y",
            prefix.replace("9997","9998")+target,prefix.replace("m3u8","action")+target,
            prefix+java.util.Base64.getEncoder().encodeToString("http://localhost/".toByteArray()))) {
            val row=JSONObject().put("url",url)
            assertTrue(url,EpisodeAddress.extract(native,play,"catalog-id",row.toString()).choices.isEmpty())
        }
        val wrapped=JSONObject().put("url",prefix+target)
        assertTrue(read(wrapped).choices.isEmpty())
        assertTrue(EpisodeAddress.extract(native,play,"catalog-id",wrapped.put("jx",1).toString()).parseUrl.isEmpty())
    }

    @Test fun emptyPlayerFailureReportsOnlyActionableCategoriesNeverRawSecrets() {
        val local = site.copy(fromPeer=false)
        for ((msg,hint) in listOf("播放验证失败" to "验证","播放地址过期" to "过期",
            "请开通会员后观看" to "会员","请使用客户端播放" to "客户端","播放受限" to "限制")) {
            val body = JSONObject().put("parse",0).put("jx",0).put("list",JSONArray())
                .put("msg","$msg https://private.example/account?key=fixture")
            val wrapped = JSONObject().put("data",body).toString()
            val refusal = assertThrows(UserProblem::class.java) { EpisodeAddress.result(local,play,origin,wrapped) }
            assertTrue(msg,refusal.message.orEmpty().contains(hint))
            assertFalse(refusal.message.orEmpty().contains("private.example"))
            assertFalse(refusal.message.orEmpty().contains("fixture"))
            assertFalse(EpisodeAddress.extract(local,play,origin,wrapped).emptyAddress)
        }
        val ok = JSONObject().put("url","https://cdn.example/a.mp4").put("msg","验证成功")
        assertEquals("https://cdn.example/a.mp4",EpisodeAddress.result(local,play,origin,ok.toString()).episode.url)
    }

    @Test fun onlyExplicitlyEmptyPlayerListsCanTriggerSameEpisodeRecovery() {
        val result = JSONObject().put("parse",0).put("jx",0).put("list",JSONArray()).put("msg","解析失败")
        assertTrue(read(result).emptyAddress)
        assertFalse(read(JSONObject().put("list",JSONArray())).emptyAddress)
        assertFalse(read(JSONObject(result.toString()).put("permission",false)).emptyAddress)
        assertFalse(read(JSONObject(result.toString()).put("code",403)).emptyAddress)
        assertFalse(read(JSONObject(result.toString()).put("msg","需先验证")).emptyAddress)
        assertFalse(read(JSONObject(result.toString()).put("jx",1)).emptyAddress)
        assertFalse(read(JSONObject(result.toString()).put("parse","")).emptyAddress)
        val rows = JSONArray().put(JSONObject().put("vod_id","one").put("url","https://media.example/1.mp4"))
        for (response in listOf(result.put("list",rows),JSONObject(result.toString()).put("url",""))) {
            assertFalse(read(response).emptyAddress)
            assertTrue(read(response).choices.isEmpty())
        }
    }

    @Test fun emptyDetailAndNestedPlayerCanRequestLoginWithoutAnAction() {
        val local = site.copy(fromPeer=false)
        for (name in listOf("message","msg")) {
            val prompt = JSONObject().put(name,"请先登录夸克网盘后重试").put("parse",0).put("jx",0)
            assertTrue(sitePresentation(prompt.toString()))
            val raw = JSONObject().put("data",prompt).put("code",403).toString()
            val login = assertThrows(SitePlaybackInteractionException::class.java) {
                EpisodeAddress.extract(local,play,origin,raw)
            }
            assertFalse(login.dispatchAction)
            assertEquals("请先登录夸克网盘后重试",JSONObject(login.payload).text("msg"))
            assertThrows(UserProblem::class.java) { EpisodeAddress.extract(site,play,origin,raw) }
        }
        for (field in listOf("qrUrl","qrcodeUrl","qrcodeContent"))
            assertTrue(sitePresentation(JSONObject().put(field,"https://auth.example/code").toString()))
        val denial = JSONObject().put("list",JSONArray()).put("msg","请在网盘配置中登录").put("code","403")
        val prompt = JSONObject(requireNotNull(catalogPresentation(denial.toString())))
        assertFalse(prompt.has("code"))
        assertEquals("msg",prompt.getString("type"))
        assertFalse(sitePresentation(denial.put("list",JSONArray().put(JSONObject().put("vod_id","a"))).toString()))
        val cookie = JSONObject().put("msg","请配置夸克网盘 cookie").put("url","")
        assertThrows(SitePlaybackInteractionException::class.java) {
            EpisodeAddress.extract(local,play,origin,cookie.toString())
        }
    }

    @Test fun noticesNeverReplaceARealCatalogOrUsableAddress() {
        val status = cn.liuguang.cinema.ui.SpiderActionParser.parse(
            """{"type":"msg","message":"请登录夸克再播放","code":"403"}""")
        assertEquals("请登录夸克再播放",status.message)
        assertEquals("",status.qrContent)
        assertEquals(LoginSite.QUARK,status.suggestedLogin)
        val msg = "登录后可使用更多功能"
        for (body in listOf(JSONObject().put("list",JSONArray()),JSONObject().put("vod_id","id"),
            JSONObject().put("vod_play_url","https://cdn.example/v.mp4"),JSONObject().put("data",JSONArray()),
            JSONObject().put("url","https://cdn.example/v.mp4")))
            assertFalse(sitePresentation(body.put("msg",msg).toString()))
        for (reason in listOf("播放失败","夸克资源已失效","网盘解析失败","链接已过期","成功"))
            assertFalse(sitePresentation(JSONObject().put("msg",reason).toString()))
        assertEquals(1,read(JSONObject().put("message",msg).put("url","https://cdn.example/v.mp4")).choices.size)
    }

    @Test fun nestedInteractionDoesNotBecomeAPlayableUrl() {
        val siteLocal=site.copy(fromPeer=false)
        val action=JSONObject().put("type","qrcode").put("msg","需要授权").put("url","https://catalog.example/login")
        for (kind in listOf("url","data","result")) {
            val err = assertThrows(SitePlaybackInteractionException::class.java) {
                EpisodeAddress.extract(siteLocal,play,origin,JSONObject().put(kind,action.toString()).toString())
            }
            assertFalse(err.dispatchAction)
            assertThrows(UserProblem::class.java) { read(JSONObject().put(kind,action.toString())) }
        }
    }
}
