package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.SiteCookiePolicy
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.WarmCache
import okhttp3.Headers
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Protocol and privilege boundaries only. All data here is synthetic. */
class SiteMediaAccessTest {
    private val site = Site("local","drive","媒体",3,"csp_Demo","https://test.example/fixture.jar")
    private val raw = """{"provider":"quark","fid":"item","pwd_id":"abcde1234567"}"""
    private val request = Playback(singleFilm("影片",raw,site.hash))
    private val one = "https://media.quark.cn/one.mp4"
    private val two = "https://media.quark.cn/two.m3u8?part=2"
    private val binding = SiteAccounts.Binding(site,LoginSite.QUARK,"a".repeat(32),0,"b".repeat(64),"fixture",0)
    private fun extract(body: String, id: String = raw) = EpisodeAddress.extract(site,
        Playback(singleFilm("影片",id,site.hash)),id,body)

    @Test fun onlyAnExactOfficialSingleFileReplyCanConferAuthority() {
        val url = "https://drive-pc.quark.cn/1/clouddrive/file/download"
        val target = requireNotNull(SiteCookiePolicy.target(LoginSite.QUARK,"POST",url,
            """{"fids":["item"]}""".toByteArray(),true,"item"))
        fun links(text: String, address: String = target.url, file: String = "item", status: Int = 200) =
            SiteCookiePolicy.mediaAddresses(LoginSite.QUARK,target,file,
                WebResult(text.toByteArray(),Headers.Builder().build(),address,status))
        val data = """{"fid":"item","download_url":"$one"}"""
        val good = """{"code":0,"status":200,"data":[$data]}"""
        assertEquals(setOf(one),links(good))
        assertTrue(links(good,target.url+"&other=1").isEmpty())
        assertTrue(links(good,file="wrong").isEmpty())
        assertTrue(links(good,status=302).isEmpty())
        for (bad in listOf(good.replace("item","other"),good.replace("200","403"),
            good.replace(data,"$data,$data"),good.replace(data,"null,$data"),
            good.replace("download_url","url"),good.replace("quark.cn","quark.cn.example"),
            good.replace("https:","http:"),good.replace(one,one+"#clip"),
            good.replace(one,"https://127.0.0.1/a"),good.replace(one,one+"?LG_SITE%3Dvalue")))
            assertTrue(links(bad).isEmpty())
    }

    @Test fun fileAvailabilityIsNotTheApiStatus() {
        val url = "https://drive-pc.quark.cn/1/clouddrive/file/download"
        val target = requireNotNull(SiteCookiePolicy.target(LoginSite.QUARK,"POST",url,
            """{"fids":["item"]}""".toByteArray(),true,"item"))
        fun links(text: String) = SiteCookiePolicy.mediaAddresses(LoginSite.QUARK,target,"item",
            WebResult(text.toByteArray(),Headers.Builder().build(),target.url,200))
        val slot = """{"status":1,"fid":"item","download_url":"$one"}"""
        for (value in listOf("[$slot]",slot)) {
            val body = """{"code":0,"status":200,"data":$value}"""
            assertEquals(setOf(one),links(body))
            assertEquals(one,extract(body).parseUrl)
            val uc = one.replace("quark.cn","uc.cn")
            assertEquals(uc,extract(body.replace(one,uc),raw.replace("quark","uc")).parseUrl)
            for (bad in listOf(body.replace("200","1"),body.replace("item","other"),
                body.replace("quark.cn","uc.cn"),body.replace("\"code\":0,",""),
                body.replace("\"status\":200,",""),
                body.replace("\"fid\":\"item\",",""),body.replace("https:","http:"),
                body.replace("1,","2,"),body.replace("1,","1,\"needPay\":true,"),
                body.replace("1,","1,\"errorCode\":401,"),body.replace("1,","1,\"success\":false,"),
                body.replace("1,","1,\"needAuth\":true,"),body.replace("1,","1,\"parse\":1,"))) {
                assertTrue(links(bad).isEmpty())
                assertTrue(extract(bad).choices.isEmpty())
            }
        }
        assertFalse(DrivePlayerReply.successful(JSONObject(slot)))
    }

    @Test fun mediaCookieRotationStaysWithTheCertifiedFile() {
        val source = "https://drive-pc.quark.cn/1/clouddrive/file/download"
        val original = "base=old; remove=gone; login=yes"
        fun reply(link: String, vararg lines: String, status: Int = 200) = WebResult(
            byteArrayOf(),Headers.Builder().apply { lines.forEach { add("Set-Cookie",it) } }.build(),link,status)
        val wire = reply(source,"base=new; Domain=.quark.cn; Path=/; Secure; HttpOnly",
            "remove=old; Domain=.quark.cn; Max-Age=0; Path=/","host=bad; Path=/",
            "other=bad; Domain=.uc.cn; Path=/","path=bad; Domain=.quark.cn; Path=/api",
            "next=abc=def; Domain=.quark.cn; Path=/; Secure")
        val update = requireNotNull(DriveMediaCookies.read(Provider.QUARK,wire,one))
        assertEquals("base=new; login=yes; next=abc=def",update.merge(one,original))
        assertEquals(original,update.merge(two,original))
        assertEquals(original,update.merge(one+"?changed=1",original))
        assertEquals("",update.merge(one,""))
        assertFalse(update.toString().contains("abc"))
        assertNull(DriveMediaCookies.read(Provider.UC,wire,one))
        assertNull(DriveMediaCookies.read(Provider.QUARK,wire,one+"#fragment"))
        assertNull(DriveMediaCookies.read(Provider.QUARK,reply(source,"base=no; Domain=.quark.cn; Path=/",status=403),one))
        for (bad in listOf(source.replace("https:","http:"),source.replace("quark.cn","quark.cn.example"),
            source.replace("download","search"),source.replace("quark.cn","quark.cn:444"))) {
            assertNull(DriveMediaCookies.read(Provider.QUARK,reply(bad,"base=no; Domain=.quark.cn; Path=/"),one))
        }
    }

    @Test fun mediaGrantStaysOnSelectedEpisodeAndQuality() {
        val resolved = request.copy(stream=one,resolvedIndex=0,
            streams=listOf(StreamChoice("一",one),StreamChoice("二",two)))
        val capture = SiteMediaCapture(request)
        assertNull(capture.attach(resolved).siteMedia)
        capture.record(binding,"another",listOf(one))
        assertNull(capture.attach(resolved).siteMedia)
        capture.record(binding,raw,listOf(one,two))
        val play = capture.attach(resolved)
        val access = requireNotNull(play.siteMedia)
        assertTrue(play.publicOnly)
        assertTrue(play.headers.isEmpty())
        assertFalse(WarmCache.eligible(play))
        assertSame(binding,access.binding(play,one))
        assertSame(binding,access.binding(play.copy(stream=two),two))
        for (address in listOf(two,one+"?x=1",one+"#fragment",one.replace("https:","http:"),
            one.replace("media.","cdn."),one.replace("one.mp4","part.ts"))) assertNull(access.binding(play,address))
        val duplicate = play.film.lines.single()
        val film = play.film.copy(lines=listOf(duplicate,duplicate))
        for (other in listOf(play.copy(film=film,line=1),play.copy(film=play.film.copy(id="other")),
            play.copy(index=1,resolvedIndex=1),play.copy(film=play.film.copy(site="different")),
            play.copy(live=true),play.copy(cacheId="cache"),play.copy(publicOnly=false),resolved))
            assertNull(access.binding(other,one))
        assertNull(capture.attach(resolved.copy(film=film,line=1)).siteMedia)
        assertNull(play.selectEpisode(0,0).siteMedia)
        assertFalse(access.toString().contains(one))
    }

    @Test fun redirectsCannotRedeemTheFirstRequestsAccess() {
        val attempt = SiteMediaAccess.Attempt(one)
        assertTrue(attempt.take("GET",one))
        assertFalse(attempt.take("GET",one))
        assertTrue(SiteMediaAccess.Attempt(one).take("HEAD",one))
        assertFalse(SiteMediaAccess.Attempt(one).take("POST",one))
        val other = SiteMediaAccess.Attempt(one)
        assertFalse(other.take("GET",two))
        assertFalse(other.take("GET",one))
    }

    @Test fun neverEchoAccountReferencesToParsersOrMediaServers() {
        for (marker in listOf(binding.marker,"tag=ok; LG_SITE =value","lg_site%3Dvalue","LG%5fSITE%20%3dvalue")) {
            val headers = mapOf("Cookie" to marker,"X-Key" to marker,"User-Agent" to "test")
            assertEquals(mapOf("User-Agent" to "test"),playbackScopedHeaders(one,one,headers))
            val doc = JSONObject().put("url",one).put("headers",JSONObject(headers))
            assertEquals(mapOf("User-Agent" to "test"),extract(doc.toString()).headers)
        }
        assertTrue(extract("""{"url":"$one?lg_site%3Dvalue"}""").choices.isEmpty())
    }

    @Test fun providerPlayerEnvelopesPreserveQualityAndCannotSelectAnotherFile() {
        val rows = """[{"resolution":"原画","video_info":{"url":"$one","height":1080}},
            {"resolution":"流畅","video_info":{"url":"$two","height":720}}]"""
        val body = """{"code":0,"status":200,"data":{"fid":"item","video_list":$rows}}"""
        for (id in listOf(raw,raw.replace("quark","uc"))) {
            val parsed = extract(body,id)
            assertEquals(listOf(one,two),parsed.choices.map { it.url })
            assertEquals(listOf(1080,720),parsed.choices.map { it.height })
            assertTrue(parsed.headers.isEmpty())
            assertEquals(one,extract("""{"code":0,"data":[{"fid":"item","download_url":"$one"}]}""",id).parseUrl)
        }
        val baidu = "https://d.pcs.baidu.com/file/one.mp4"
        val meta = """{"errno":0,"list":[{"fs_id":123,"dlink":"$baidu"}]}"""
        val share = """{"provider":"baidu","surl":"1${"x".repeat(22)}","fs_id":123}"""
        assertEquals(baidu,extract(meta,share).parseUrl)
        assertTrue(extract(meta,share.replace("x".repeat(22),"test")).choices.isEmpty())
        val ali = "https://media.alipan.com/one.m3u8"
        assertEquals(ali,extract("""{"video_preview_play_info":{"live_transcoding_task_list":[
            {"status":"failed","url":"$two"},{"status":"finished","template_id":"FHD","url":"$ali"}]}}""",
            """{"provider":"ali","share_id":"example","file_id":"item"}""").parseUrl)
        assertTrue(extract(body,"ordinary-episode").choices.isEmpty())
        for (invalid in listOf(body.replace("item","different"),body.replace("200","403"),body.replace("200","405"),
            body.replace("video_list","directory"),"""{"needAuth":true,"data":$body}""",
            """{"fid":"other","data":$body}""","""{"parse":1,"data":$body}""",
            """{"data":[{"fid":"item","download_url":"$one"},{"fid":"other","download_url":"$two"}]}"""))
            assertTrue(extract(invalid).choices.isEmpty())
    }
}
