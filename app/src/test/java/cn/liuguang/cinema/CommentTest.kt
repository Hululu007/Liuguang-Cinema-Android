package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.*
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.DeflaterOutputStream
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CommentTest {
    private fun zip(xml: String): ByteArray {
        val out = ByteArrayOutputStream()
        DeflaterOutputStream(out).use { it.write(xml.toByteArray()) }
        return out.toByteArray()
    }
    private val movie = """{"data":{"docinfos":[{"albumDocInfo":{"albumTitle":"<b>夜航</b>","albumId":1234,"releaseDate":"2023-01","videoinfos":[{"tvId":913456,"itemNumber":2,"itemTitle":"风"},{"tvId":54321,"itemNumber":2,"itemTitle":"预告片"}]}}]}}"""
    private val qq = """{"data":{"normalList":{"itemList":[{"doc":{"id":"MainNeed"}},{"doc":{"id":"short"},"videoInfo":{"title":"夜航","videoDoc":{}}}]},"areaBoxList":[{"itemList":[{"doc":{"id":"cid"},"videoInfo":{"title":"夜航","year":"2019","episodeSites":[{"episodeInfoList":[{"title":"1","id":"a"},{"title":"2","id":"promo","isTrailer":true}]}]}}]}]}}"""
    @Test fun searchUsesCardsAndOnlyFillsMissingEpisodes() = runBlocking {
        val api = CommentCatalog(http = CommentHttp { url,headers,body,_ ->
            assertNull(headers["Cookie"])
            when {
                url.contains("search.video.") -> movie
                url.contains("GetPageData") -> {
                    assertEquals("cid",JSONObject(body!!).getJSONObject("page_params").getString("cid"))
                    """{"data":{"module_list_datas":[{"module_datas":[{"item_data_lists":{"item_datas":[{"item_params":{"vid":"b","title":"02"}}]}}]}]}}"""
                }
                else -> {
                    assertTrue(url.contains("MbSearch"))
                    assertEquals("夜航",JSONObject(body!!).getString("query"))
                    qq
                }
            }.toByteArray()
        })
        val results = api.search("夜航",listOf(CommentSource.Iqiyi,CommentSource.Tencent))
        assertEquals(listOf("2023","2019"),results.shows.map { it.year })
        assertEquals("913456",api.episodes(results.shows.first(),2).single().id)
        assertEquals("a",api.episodes(results.shows.last(),1).single().id)
        assertEquals(listOf("b","a"),api.episodes(results.shows.last(),2).map { it.id })
        assertEquals(2,CommentCatalog.number("S01E02 · 月夜"))
        assertEquals(3,CommentCatalog.number("第03集"))
    }

    @Test fun compressedXmlFollowsSeeksAndRejectsExternalReferences() = runBlocking {
        val requests = mutableListOf<String>()
        val api = CommentCatalog(http = CommentHttp { url,_,_,_ ->
            if (url.contains("search.video.")) return@CommentHttp movie.toByteArray()
            requests.add(url)
            val start = (url.substringAfterLast('_').substringBefore('.').toInt()-1)*300+4
            if (start == 1504) return@CommentHttp zip("""<!DOCTYPE root><root/>""")
            zip("""<root><bulletInfo><showTime>$start</showTime><color>00cc88</color><content>风与云</content></bulletInfo>
                <bulletInfo><showTime>$start</showTime><content>剧透</content></bulletInfo>
                <bulletInfo><showTime>$start</showTime><content>跳过22</content></bulletInfo></root>""")
        })
        val result = api.search("夜航",listOf(CommentSource.Iqiyi)).shows.single()
        val window = CommentWindow(api, CommentMatch(result.source,result.embedded.single(),result.title),"剧透","^跳过[0-9]+")
        var cues = emptyList<TimedText.Cue>()
        window.update(2000,1800000) { cues = it }
        assertEquals(4000L,cues.single().start)
        assertEquals(0xff00cc88.toInt(),cues.single().color)
        window.update(244000,1800000) { cues = it }
        assertEquals(listOf(4000L,304000L),cues.map { it.start })
        window.update(903000,1800000) { cues = it }
        assertEquals(904000L,cues.single().start)
        window.update(4000,1800000) { cues = it }
        assertEquals(4000L,cues.first().start)
        assertEquals(listOf(1,2,4).map { "https://cmts.iqiyi.com/bullet/34/56/913456_300_$it.z" },requests)
        try { window.update(1500000,1800000) { fail() }; fail() } catch (_: UserProblem) {}
    }

    @Test fun tencentMillisPathsAndFallback() = runBlocking {
        val calls = mutableListOf<String>()
        val api = CommentCatalog(http = CommentHttp { url,_,_,_ ->
            when {
                url.contains("search.video.") -> throw IOException()
                url.contains("MbSearch") -> qq
                url.endsWith("base/a") -> """{"segment_index":{"0":{"segment_name":"0000.json"},"30000":{"segment_name":"t/v1/30000/60000"},"60000":{"segment_name":"../../other"}}}"""
                else -> {
                    calls.add(url)
                    """{"barrage_list":[{"content":"夜色","time_offset":"31652","content_style":{"color":"#feaac4"}}]}"""
                }
            }.toByteArray()
        })
        val result = api.search("夜航",listOf(CommentSource.Iqiyi,CommentSource.Tencent))
        assertEquals(setOf(CommentSource.Iqiyi),result.unavailable)
        val track = CommentWindow(api,CommentMatch(CommentSource.Tencent,result.shows.single().embedded.single(),"夜航"),"","")
        track.update(32000,100000) {
            assertEquals(31652L,it.single().start)
            assertEquals(0xfffeaac4.toInt(),it.single().color)
        }
        assertEquals(listOf("https://dm.video.qq.com/barrage/segment/a/t/v1/30000/60000"),calls)
    }
    @Test fun signingUsesOnlyLocalSettingsAndPath() = runBlocking {
        var called = 0
        val api = CommentCatalog({ JSONObject().put("app","sample").put("secret","test-only").toString() }, CommentHttp { url,headers,_,_ ->
            called++
            assertFalse(headers.values.contains("test-only"))
            val path = url.removePrefix("https://api.dandanplay.net").substringBefore('?')
            assertEquals(CommentCatalog.signature("sample",headers.getValue("X-Timestamp"),path,"test-only"),headers["X-Signature"])
            if (path.endsWith("/episodes")) """{"animes":[{"animeTitle":"测试","episodes":[{"episodeId":20261,"episodeTitle":"第1集"}]}]}""".toByteArray()
            else """{"comments":[{"p":"1.1,1,16777215,x","m":"风"}]}""".toByteArray()
        })
        val row = api.search("测试",listOf(CommentSource.Dandan)).shows.single()
        val track = CommentWindow(api,CommentMatch(row.source,row.embedded.single(),row.title),"","")
        track.update(0,90000) { assertEquals(1100L,it.single().start) }
        assertEquals(2,called)
    }
    @Test fun cancellationHasNoLateDelivery() = runBlocking {
        val active = CompletableDeferred<Unit>()
        var count = 0
        val api = CommentCatalog(http = CommentHttp { _,_,_,_ ->
            active.complete(Unit)
            withContext(NonCancellable) { delay(50); """<i><d p="2,1,25,16777215">A</d></i>""".toByteArray() }
        })
        val track = CommentWindow(api,CommentMatch(CommentSource.Bili,CommentEpisode("888","上集",1),"测试"),"","")
        val task = launch { track.update(1000,0) { count++ } }
        active.await()
        task.cancelAndJoin()
        assertEquals(0,count)
    }

    @Test fun nonSegmentedCommentFailureDoesNotPermanentlySuppressRetry() = runBlocking {
        var calls = 0
        val api = CommentCatalog(http = CommentHttp { _,_,_,_ ->
            if (++calls == 1) throw IOException("temporary")
            """<i><d p="2,1,25,16777215">A</d></i>""".toByteArray()
        })
        val track = CommentWindow(api,CommentMatch(CommentSource.Bili,CommentEpisode("888","上集",1),"测试"),"","")
        assertEquals(0L,track.slot(1000))
        assertEquals(0L,track.slot(6000))
        try {
            track.update(1000,0) { fail() }
            fail("first fetch must fail")
        } catch (_: IOException) {}
        assertNotEquals("failed slot 0 must not stay permanently deduplicated",
            track.slot(1000),track.slot(6000))
        var cues = emptyList<TimedText.Cue>()
        track.update(6000,0) { cues = it }
        assertEquals(1,cues.size)
        assertEquals(0L,track.slot(1000))
        assertEquals(0L,track.slot(6000))
    }

    @Test fun liveCaptionsSurviveVariantReopenButNotEpisodeOrSourceChanges() {
        val media = singleFilm("夜航","https://example.org/v.mp4","bili")
        val base = Playback(media,stream="https://example.org/v.mp4",audioStream="https://example.org/a.m4s")
        assertFalse(PlaybackService.liveCaptionsReset(base,
            base.copy(stream="https://example.org/hd.mp4",audioStream="https://example.org/hd-a.m4s")))
        assertFalse(PlaybackService.liveCaptionsReset(base,base.copy(stream="https://example.org/other.mp4")))
        assertTrue(PlaybackService.liveCaptionsReset(base,
            base.copy(film=media.copy(id="another"))))
        assertTrue(PlaybackService.liveCaptionsReset(base,base.copy(audio=true)))
        assertTrue(PlaybackService.liveCaptionsReset(base,base.copy(live=true)))
        assertTrue(PlaybackService.liveCaptionsReset(base,base.copy(cacheId="offline")))
        assertTrue(PlaybackService.liveCaptionsReset(null,base))
    }
}
