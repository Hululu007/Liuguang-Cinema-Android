package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class BiliWebPageTest {
    private val site = Site("https://example.org/root","r","综合",3,"csp_Site",jar="https://example.org/a.jar")
    private val episode = "https://www.bilibili.com/bangumi/play/ep23"
    private val bv = "BV123456789A"
    private val video = "https://www.bilibili.com/video/$bv"
    private val season = """{"code":0,"result":{"season_id":5,"title":"风声","episodes":[
        {"id":22,"title":"1","aid":18,"cid":7},{"id":23,"title":"2","aid":19,"cid":9},
        {"id":24,"title":"预告","badge":"预告","aid":20,"cid":10}]}}"""
    private val clip = """{"code":0,"data":{"bvid":"$bv","aid":18,"title":"星河","pages":[
        {"page":1,"part":"片头","cid":7},{"page":2,"part":"正片","cid":9}]}}"""

    private suspend fun resolve(directory: BiliDirectory, raw: String, peer: Boolean = false,
                                guest: Boolean = false, session: String = "fixture"): String {
        val page = requireNotNull(BiliWebPage.parse(raw))
        return directory.query(site.copy(fromPeer=peer),CatalogRequest("detail",page.address),guest,session)
            .films.single().lines.single().episodes.single().url
    }

    @Test fun matchesOnlyOfficialPartsAndDropsExtraneousQueryFields() {
        assertEquals("$video?p=2&cid=9",BiliWebPage.parse(
            "https://m.bilibili.com/video/$bv/?share=fixture&p=2&cid=9#123")?.address)
        assertEquals(episode,BiliWebPage.parse(episode.replace("https","http")+"?share=other")?.address)
        for (bad in listOf("$video/track","$episode.json","https://bilibili.com.example.net/video/$bv",
            "https://user@www.bilibili.com/video/$bv","https://www.bilibili.com:8443/video/$bv",
            "https://b23.tv/code","https://example.net/?next=$video","file:///video/$bv",
            "https://test.bilibili.com/video/$bv","$video\n","https://www.bilibili.com/video/av0")) {
            assertNull(bad,BiliWebPage.parse(bad))
        }
        for (invalid in listOf("$video?p=1&p=2","$video?p=0","$video?p=2147483648","$video?cid=-3",
            "$video?cid=9&%63id=9","$episode?p=2")) {
            assertTrue(invalid,runCatching { BiliWebPage.parse(invalid) }.exceptionOrNull() is UserProblem)
        }
    }

    @Test fun officialApiOnlyUsesSessionForLocalAuthorizedViewing() = runBlocking {
        val calls = mutableListOf<Pair<String,String?>>()
        val dir = BiliDirectory { url,headers ->
            calls += url to headers["Cookie"]
            season
        }
        val input = "$episode?token=discard&from=mock"
        assertEquals("bili:19:9:23",resolve(dir,input))
        assertEquals("bili:19:9:23",resolve(dir,input,peer=true))
        assertEquals("bili:19:9:23",resolve(dir,input,session="other"))
        dir.clearSession()
        assertEquals("bili:19:9:23",resolve(dir,input,guest=true))
        assertEquals(listOf("SESSDATA=fixture",null,"SESSDATA=other",null),calls.map { it.second })
        assertTrue(calls.all { it.first=="https://api.bilibili.com/pgc/view/web/season?ep_id=23" })
    }

    @Test fun twoPartsNeedExactPartAndCidAndRejectMissingAmbiguousAndPreviewRows() = runBlocking {
        val videos = BiliDirectory { _,_ -> clip }
        assertEquals("bili:18:7:0",resolve(videos,video))
        assertEquals("bili:18:9:0",resolve(videos,"$video?p=2"))
        assertEquals("bili:18:9:0",resolve(videos,"$video?cid=9"))
        assertEquals("bili:18:9:0",resolve(videos,video.replace(bv,"av18")+"?p=2&cid=9"))
        for (bad in listOf("$video?p=3","$video?p=1&cid=9",video.replace(bv,"av19"),video.replace("9A","9B"))) {
            assertTrue(runCatching { resolve(videos,bad) }.exceptionOrNull() is UserProblem)
        }
        val seasons = BiliDirectory { _,_ -> season }
        for (id in listOf("ep25","ep24","ss5","ep23?cid=7","ss9?cid=9")) {
            assertTrue(runCatching { resolve(seasons,episode.replace("ep23",id)) }.exceptionOrNull() is UserProblem)
        }
        assertEquals("bili:19:9:23",resolve(seasons,episode.replace("ep23","ss5?cid=9")))
    }

    @Test fun revocationDropsAnInFlightEpisodeBeforePublication() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val ready = CompletableDeferred<Unit>()
        val directory = BiliDirectory { _,_ -> entered.complete(Unit); ready.await(); season }
        val work = async { runCatching { resolve(directory,episode) } }
        withTimeout(2000) { entered.await() }
        directory.clearSession()
        ready.complete(Unit)
        assertTrue(work.await().exceptionOrNull() is UserProblem)
    }
}
