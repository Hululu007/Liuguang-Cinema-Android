package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.link.LinkedPlayback
import cn.liuguang.cinema.player.ExternalPlayback
import cn.liuguang.cinema.player.MediaNetwork
import cn.liuguang.cinema.player.WarmCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.Executors

class DriveDirectPlaybackTest {
    private val source = "server:selected"
    private val media = "https://files.quark.cn/media/file.mp4?access=test"
    private val file = RemoteFile("one","sample.mp4")
    private val base = "login=original; keep=valid; removed=older"
    private val body = """{"code":0,"status":200,"data":[{"fid":"one","status":1,"download_url":"$media"}]}"""

    private fun reply(endpoint: String, doc: String, vararg cookies: String, code: Int = 200) = WebResult(
        doc.toByteArray(),Headers.Builder().apply { cookies.forEach { add("Set-Cookie",it) } }.build(),endpoint,code)

    private fun direct(provider: Provider = Provider.QUARK, doc: String = body, item: RemoteFile = file) =
        runBlocking {
            DriveFileAddress.resolve(provider,item) { endpoint,_,_ ->
                reply(endpoint,doc,
                    "login=rotated; Domain=." + provider.realm + "; Path=/media; Secure",
                    "removed=x; Domain=." + provider.realm + "; Path=/; Max-Age=0",
                    "next=a=b; Domain=." + provider.realm + "; Path=/; Secure",
                    "foreign=bad; Domain=.example.org; Path=/",
                    "private=bad; Path=/",
                    "other=bad; Domain=." + provider.realm + "; Path=/other")
            }
        }

    private fun play(row: DriveFileAddress, current: () -> Boolean = { true }): Playback {
        val login = DriveFileLogin(row.provider,source,current) { base }
        val headers = mapOf("Referer" to row.provider.web,"User-Agent" to "test-agent")
        val file = Playback(singleFilm("sample.mp4",row.address,source,id=row.file),headers=headers)
        return DriveMediaAccess.attach(file,login,row)
    }

    private fun Playback.authorize(address: String = episode.url, method: String = "GET"): Request {
        val access = requireNotNull(driveMedia)
        val input = Request.Builder().url(address).method(method,null).build()
        return access.request(this,access.start(input))
    }

    @Test fun providerDownloadCredentialsStayLocalAndOnlyAuthorizeOneExactRequest() {
        for (provider in listOf(Provider.UC,Provider.QUARK)) {
            val selected = play(direct(provider,body.replace("quark.cn",provider.realm)))
            val access = requireNotNull(selected.driveMedia)
            val url = selected.episode.url
            assertTrue(selected.publicOnly && access.usable(selected))
            assertNull(selected.siteMedia)
            assertNull(selected.headers["Cookie"])
            assertFalse(access.toString().contains("rotated"))
            assertFalse(selected.film.bookmark().toString().contains("access=test"))
            val expected = "login=rotated; keep=valid; next=a=b"
            for (method in listOf("GET","HEAD")) assertEquals(expected,selected.authorize(method=method).header("Cookie"))
            assertNull(selected.authorize(method="OPTIONS").header("Cookie"))
            val original = Request.Builder().url(url).header("Range","bytes=0-15").build()
            assertNull(access.request(selected,original).header("Cookie"))
            val issued = access.request(selected,access.start(original))
            assertEquals(expected,issued.header("Cookie"))
            assertEquals("bytes=0-15",issued.header("Range"))
            // Returning via another host or to the same exact URL must not reissue.
            for (target in listOf(url,url+"&x=1",url+"#fragment",url.replace("file.mp4","child.m4s"),
                url.replace("files.","cdn."),"https://external.example.org/media/track.vtt")) {
                val redirected = issued.newBuilder().url(target).header("Authorization","discard").build()
                val scoped = access.request(selected,redirected)
                assertNull(scoped.header("Cookie"))
                assertNull(scoped.header("Authorization"))
                assertEquals(provider.web,scoped.header("Referer"))
                if (url != target) assertNull(selected.authorize(target).header("Cookie"))
            }
            val segment = access.start(Request.Builder().url(url+"&part=1").build())
            assertNull(access.request(selected,segment.newBuilder().url(url).build()).header("Cookie"))
        }
    }

    @Test fun independentParallelRangesDoNotConsumeAnotherCallOrSurviveLogout() {
        var active = true
        val selected = play(direct()) { active }
        val access = requireNotNull(selected.driveMedia)
        val executor = Executors.newFixedThreadPool(4)
        try {
            val ranges = (0..11).map { start -> executor.submit<Boolean> {
                val range = "bytes=$start-$start"
                val raw = Request.Builder().url(media).header("Range",range).build()
                val request = access.request(selected,access.start(raw))
                request.header("Cookie") == "login=rotated; keep=valid; next=a=b" && request.header("Range") == range
            } }
            assertTrue(ranges.all { it.get() })
        } finally { executor.shutdownNow() }
        active = false
        assertFalse(access.usable(selected))
        assertThrows(IOException::class.java) { selected.authorize() }
        assertThrows(UserProblem::class.java) { MediaNetwork.driveClient(selected) }
    }

    @Test fun copiedSelectionRetainsTheSeriesAndCannotExportItsLocalGrant() {
        val file = play(direct())
        val series = Film("catalog","series","sample",lines=listOf(Line("selected",
            listOf(Episode("1","one"),Episode("2","two")))))
        val selected = Playback(series,index=1,start=123).withCloudFile(file)
        val access = requireNotNull(selected.driveMedia)
        assertSame(series,selected.film)
        assertEquals(123L,selected.start)
        assertEquals("two",selected.currentLine.episodes[1].url)
        assertEquals(source,selected.cloudSource)
        assertTrue(access.usable(selected))
        assertNotNull(selected.authorize().header("Cookie"))
        assertFalse(access.usable(selected.copy(stream=media+"&alt=1")))
        assertFalse(access.usable(selected.copy(film=series.copy(id="different"))))
        assertFalse(access.usable(selected.copy(cloudSource="server:another")))
        assertFalse(access.usable(selected.copy(live=true)))
        assertFalse(access.usable(selected.copy(publicOnly=false)))
        val next = selected.selectEpisode(0,0)
        assertNull(next.driveMedia)
        assertTrue(next.cloudSource.isEmpty() && next.headers.isEmpty())
        for (item in listOf(file,selected,selected.copy(headers=emptyMap(),driveMedia=null))) {
            assertFalse(WarmCache.eligible(item))
            assertFalse(ExternalPlayback.allowed(item))
            assertThrows(UserProblem::class.java) { LinkedPlayback.media(item) }
        }
        val open = Playback(singleFilm("sample","https://media.example.org/file.mp4","catalog"))
        assertTrue(WarmCache.eligible(open))
        assertEquals(open.episode.url,LinkedPlayback.media(open).getString("url"))
    }

    @Test fun metadataUsesOneFileOnlyAndNeverMergesBaiduCookies() {
        val url = "https://d.baidupcs.com/media/video.mp4"
        val doc = """{"errno":0,"list":[{"fs_id":123,"dlink":"$url"}]}"""
        val item = file.copy(id="123")
        assertEquals(base,play(direct(Provider.BAIDU,doc,item)).authorize().header("Cookie"))
        for (bad in listOf(doc.replace("123","124"),doc.replace("0,","-1,"),
            doc.replace("}]","},{}]"),doc.replace("123,","123,\"needPay\":true,")))
            assertThrows(UserProblem::class.java) { direct(Provider.BAIDU,bad,item) }
        for (id in listOf("123,456","0","1]"," 123","1.0"))
            assertThrows(UserProblem::class.java) { direct(Provider.BAIDU,doc,item.copy(id=id)) }
        assertNull(play(direct(Provider.BAIDU,doc.replace("baidupcs.com","example.org"),item)).authorize().header("Cookie"))
    }

    @Test fun wrongFileDenialAndInvalidEnvelopeNeverBecomePreviewRequests() {
        for (doc in listOf(body.replace("one","other"),body.replace("}]","},{}]"),
            body.replace("200","403"),body.replace("200","1"),body.replace("\"code\":0,",""),
            body.replace("1,","1,\"success\":false,"),body.replace("1,","1,\"needPay\":true,"),
            body.replace("1,","1,\"needLogin\":true,"),body.replace("1,","1,\"fileId\":\"other\","),
            body.replace("quark.cn","uc.cn"),body.replace("https:","http:"),
            body.replace("\"fid\":\"one\",",""),body.replace("file.mp4","file.mp4#x"),"invalid")) {
            var calls = 0
            assertThrows(UserProblem::class.java) {
                runBlocking { DriveFileAddress.resolve(Provider.QUARK,file) { endpoint,_,_ -> calls++; reply(endpoint,doc) } }
            }
            assertEquals(1,calls)
        }
        val external = body.replace("\"status\":1,","").replace("quark.cn","example.org")
        val unknown = body.replace("\"fid\":\"one\",\"status\":1,","")
        for (doc in listOf(external,unknown)) assertNull(play(direct(doc=doc)).authorize().header("Cookie"))
        for (status in listOf(200,302,403)) {
            assertThrows(UserProblem::class.java) {
                runBlocking { DriveFileAddress.resolve(Provider.QUARK,file) { endpoint,_,_ ->
                    reply(if (status == 200) endpoint+"&other=x" else endpoint,body,code=status)
                } }
            }
        }
    }

    @Test fun explicitEmptyDownloadAllowsCleanOfficialPreviewWithItsOwnCookie() {
        val url = media.replace("file.mp4","master.m3u8")
        val preview = """{"code":0,"status":200,"data":{"fid":"one","video_list":[
            {"resolution":"high","video_info":{"url":"$url"}}]}}"""
        val calls = mutableListOf<String>()
        val result = runBlocking {
            DriveFileAddress.resolve(Provider.QUARK,file) { endpoint,query,_ ->
                val input = requireNotNull(query)
                calls.add(endpoint.substringBefore('?').substringAfterLast('/'))
                if (calls.size == 1) {
                    assertEquals("one",input.getJSONArray("fids").getString(0))
                    reply(endpoint,"""{"code":0,"data":[{"fid":"one","download_url":""}]}""",
                        "login=download; Domain=.quark.cn; Path=/")
                } else {
                    assertEquals("one",input.getString("fid"))
                    reply(endpoint,preview,"login=preview; Domain=.quark.cn; Path=/")
                }
            }
        }
        assertEquals(listOf("download","play"),calls)
        val selected = play(result)
        assertTrue(requireNotNull(selected.driveMedia).preview)
        assertEquals("login=preview; keep=valid; removed=older",selected.authorize().header("Cookie"))
        assertNull(selected.authorize(url.replace("master.m3u8","segment.ts")).header("Cookie"))
        assertNull(selected.authorize(url.replace("master.m3u8","key")).header("Cookie"))
    }

    @Test fun cancellationAndTransportFailuresRemainDistinct() {
        for (problem in listOf(CancellationException(),SocketTimeoutException(),UserProblem("denied"))) {
            var calls = 0
            val error = runCatching {
                runBlocking {
                    DriveFileAddress.resolve(Provider.QUARK,file) { _,_,_ -> calls++; throw problem }
                }
            }.exceptionOrNull()
            assertSame(problem,error)
            assertEquals(if (problem is SocketTimeoutException) 2 else 1,calls)
        }
    }
}
