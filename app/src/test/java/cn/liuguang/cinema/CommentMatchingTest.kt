package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class CommentMatchingTest {
    private val film=Film("catalog","id","夜航",year="2023",lines=listOf(
        Line("测试",listOf(Episode("第1集","test.invalid/one"),Episode("第2集","test.invalid/two")))))
    private val movie=Playback(film,index=1)
    private val show=CommentSeries(CommentSource.Bili,"ss10","夜航","2023",emptyList())

    @Test fun preferenceDefaultsToDesktopAutoAndSupportsOrderSwapping() {
        val pref = CommentPreference()
        assertEquals(CommentPreference.AUTO,pref.source)
        val orders = CommentPreference.orders.map { pref.copy(order = it).groups(true) }.distinct()
        assertEquals(6, orders.size)
        for (order in orders) {
            assertEquals(CommentSource.entries.toSet(), order.flatten().toSet())
            assertEquals(3, order.size)
        }
        assertEquals(listOf(listOf(CommentSource.Bili)), pref.copy(aggregate = emptyList()).groups(false))
        assertTrue(pref.copy(source = CommentPreference.ORIGINAL).groups(true).isEmpty())
        assertTrue(pref.copy(source = CommentPreference.DANDAN).groups(false).isEmpty())
        val customAgg = CommentPreference.parseAggregateOrder("renren,iqiyi,tencent")
        assertEquals(listOf(CommentSource.Renren, CommentSource.Iqiyi, CommentSource.Tencent, CommentSource.Aiyifan), customAgg)
        assertEquals("renren,iqiyi,tencent,aiyifan", CommentPreference.encodeAggregateOrder(customAgg))
        assertEquals(listOf(listOf(CommentSource.Renren, CommentSource.Iqiyi)),
            pref.copy(source = CommentPreference.AGGREGATE, aggregate = listOf(CommentSource.Renren, CommentSource.Iqiyi)).groups(true))
    }

    @Test fun desktopParityEligibilityAndTitleCleaning() {
        assertTrue(CommentMatcher.maySend(movie, false, true))
        assertFalse(CommentMatcher.maySend(movie, true, true))
        assertFalse(CommentMatcher.maySend(movie, false, false))
        // Cloud, local, direct, and magnet videos are eligible with cleaned titles.
        for (site in listOf("local", "server:1", "direct", "ephemeral:direct", "ephemeral:magnet", "download")) {
            assertTrue(CommentMatcher.maySend(movie.copy(film = film.copy(site = site, name = "三体.S01E03.1080p.HEVC.mkv")), false, false))
        }
        val cleanedItem = movie.copy(film = film.copy(site = "server:1", name = "[蓝光] 三体.S01E03.2160p.WEB-DL.mkv",
            lines = listOf(Line("原画", listOf(Episode("[蓝光] 三体.S01E03.2160p.WEB-DL.mkv", "https://example.invalid/a.mkv"))))), index = 0)
        assertEquals("三体", CommentMatcher.title(cleanedItem))
        assertEquals(3, CommentMatcher.episodeNumber(cleanedItem))
        for (other in listOf(movie.copy(audio = true), movie.copy(live = true),
            movie.copy(film = film.copy(site = "bili")),
            movie.copy(film = film.copy(name = "https://example.invalid/1")),
            movie.copy(film = film.copy(name = "a\u0001b")))) {
            assertFalse(CommentMatcher.maySend(other, false, true))
        }
    }

    @Test fun remakesAndAmbiguousEpisodesRequireManualChoice() {
        val remake=show.copy(id="ss11",year="1999")
        val exact=show.copy(id="ss12",title="夜 航")
        val extra=show.copy(id="ss13",title="夜航 · 花絮")
        assertTrue(CommentMatcher.choose(listOf(show,remake),"夜航","").isEmpty())
        assertTrue(CommentMatcher.choose(listOf(show,exact),"夜航","2023").isEmpty())
        assertTrue(CommentMatcher.choose(listOf(show,remake),"夜航","2021").isEmpty())
        assertEquals(listOf(show),CommentMatcher.choose(listOf(extra,show,remake),"夜航","2023"))
        val entry=CommentEpisode("1","第1集",1)
        assertNull(CommentMatcher.episode(listOf(entry,entry.copy(id="2")),1,false))
        assertNull(CommentMatcher.episode(listOf(entry),null,false))
        assertNull(CommentMatcher.episode(listOf(entry),2,true))
        assertEquals(entry,CommentMatcher.episode(listOf(entry),null,true))
    }

    @Test fun newerImportSwitchOrReturnToSameEpisodeRejectsLateWork() {
        val queue=CommentLoads()
        val auto=queue.begin(true)!!
        val one=queue.begin(false)!!
        assertNull(queue.begin(true))
        val two=queue.begin(false)!!
        queue.finish(one)
        assertTrue(queue.importing())
        assertFalse(queue.valid(auto,"A","A"))
        assertFalse(queue.valid(one,"A","A"))
        assertFalse(queue.valid(two,"A","B"))
        assertTrue(queue.valid(two,"A","A"))
        queue.invalidate()
        assertFalse(queue.valid(two,"A","A"))
        assertFalse(queue.importing())
        assertNotNull(queue.begin(true))
    }

    @Test fun cancellationStopsOtherProvidersAndSkipsLateResults() = runBlocking {
        val started=CompletableDeferred<Unit>()
        var calls=0
        val api=CommentCatalog(http=CommentHttp { _,_,_,_ ->
            calls++
            started.complete(Unit)
            awaitCancellation()
        })
        var applied=false
        val job=launch {
            CommentMatcher.match(api,movie,listOf(listOf(CommentSource.Bili),listOf(CommentSource.Tencent)),0,600000) {}
            applied=true
        }
        withTimeout(5000) { started.await() }
        job.cancelAndJoin()
        assertEquals(1,calls)
        assertFalse(applied)
    }

    @Test fun fallsThroughFailedSourceAndRetainsLoadedSegment() = runBlocking {
        val visited=mutableListOf<String>()
        val api=CommentCatalog(http=CommentHttp { url,headers,body,_ ->
            assertTrue(!url.contains("test.invalid") && body?.contains("test.invalid")!=true)
            assertNull(headers["Cookie"])
            visited.add(url.substringBefore('?'))
            when {
                "MbSearch" in url -> throw java.io.IOException()
                "search/all" in url -> """{"code":0,"data":{"result":[{"result_type":"media_bangumi","data":[{"season_id":10,"title":"<em>夜航</em>","pubtime":"2023"}]}]}}"""
                "/season?" in url -> """{"result":{"title":"夜航","episodes":[{"title":"1","cid":101},{"title":"2","cid":102}]}}"""
                "list.so?oid=102" in url -> """<i><d p="5,5,25,16777215,0,0">流光</d></i>"""
                else -> error(url)
            }.toByteArray()
        })
        val groups=listOf(CommentSource.Tencent,CommentSource.Bili,CommentSource.Renren).map { listOf(it) }
        val result=CommentMatcher.match(api,movie,groups,500,360000) {}!!
        assertEquals(CommentSource.Bili,result.window.match.source)
        assertEquals(2,result.window.match.episode.number)
        assertEquals("流光",result.cues.single().text)
        assertEquals(TimedText.Cue.TOP,result.cues.single().mode)
        result.window.update(8000,360000) { fail("No repeat delivery") }
        assertEquals(4,visited.size)
    }

    @Test fun oldListsCanBeEditedAndBrokenListsCannotSilentlyDisableFiltering() = runBlocking {
        assertTrue(CommentRules.restore("broken",true,"","").unreadable)
        assertTrue(runCatching { CommentRules.restore("broken",true,"","").apply(emptyList()) }.isFailure)
        assertEquals(3,CommentRules.restore("",true,"甲 乙、丙","").entries().size)
        val old=CommentRules.restore("",true,(1..68).joinToString("\n") { "词$it" },"")
        val smaller=CommentRules.from(old.entries().dropLast(1))
        assertEquals(67,CommentRules.restore(smaller.encode(),true,"","").entries().size)
        assertEquals(2,CommentRules.normalize(listOf(BlockRule("\\s",true),BlockRule("\\S",true))).entries().size)
    }

    @Test fun additionalPublicCatalogsParseOnlyEpisodeComments() = runBlocking {
        val api=CommentCatalog(http=CommentHttp { url,headers,_,_ ->
            assertNull(headers["Cookie"])
            assertNull(headers["Authorization"])
            assertNull(headers["X-AppId"])
            when {
                url=="https://www.iyf.tv/" -> """{"pConfig":{"publicKey":"test","privateKey":["sample"]}}"""
                "briefsearch" in url -> """{"data":{"info":{"result":[{"contxt":"seriesX","title":"夜航","postTime":"2023-01-01"}]}}}"""
                "languagesplaylist" in url -> """{"data":{"info":[{"playList":{"keyX":{"id":2,"name":"第2集"}}}]}}"""
                "/video/play" in url -> """{"data":{"info":[{"uniqueKey":"replyX"}]}}"""
                "getBarrage" in url -> """{"data":{"info":[{"second":2.5,"color":"#FF3355","position":2,"contxt":"窗外"},{"second":-1,"contxt":"不要"}]}}"""
                "/qwtv/search" in url -> """{"data":[{"id":"rrtest","title":"夜航","year":2023}]}"""
                "/qwtv/drama/details" in url -> """{"data":{"episodeList":[{"sid":"entryX","title":"第2集","episodeNo":2}]}}"""
                "/EPISODE/entryX" in url -> """[{"p":"3.5,1,25,65280,0,0,0","d":"月亮"},{"p":"NaN,1,25,0,0,0,0","d":"不要"}]"""
                else -> error("Unexpected endpoint")
            }.toByteArray()
        })
        val a=CommentMatcher.match(api,movie,listOf(listOf(CommentSource.Aiyifan)),0,60000) {}!!
        assertEquals(TimedText.Cue.BOTTOM,a.cues.single().mode)
        assertEquals(2500L,a.cues.single().start)
        assertEquals(0xffff3355.toInt(),a.cues.single().color)
        val b=CommentMatcher.match(api,movie,listOf(listOf(CommentSource.Renren)),0,60000) {}!!
        assertEquals("月亮",b.cues.single().text)
        assertEquals(3500L,b.cues.single().start)
        assertEquals(0xff00ff00.toInt(),b.cues.single().color)
    }
}
