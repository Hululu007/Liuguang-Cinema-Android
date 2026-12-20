package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Local protocol checks only. No network, accounts or decoded playback. */
class BiliLibraryProtocolTest {
    private val protocol = BiliLibraryProtocol
    private val bv = "BV1234567890"
    private val first = Episode("前篇","bili:70:10:0")
    private val second = Episode("后篇","bili:70:20:0")
    private val film = Film("bili",bv,"作品",lines=listOf(Line("哔哩哔哩",listOf(first,second))))

    private fun row() = JSONObject().put("title","作品").put("view_at",1_700_000_000L)
        .put("progress",15).put("duration",80)
        .put("history",JSONObject().put("business","archive").put("bvid",bv).put("oid",70)
            .put("cid",20).put("part","旧标题"))
    private fun doc(vararg rows: JSONObject) = JSONObject().put("list",JSONArray(rows.toList()))
        .put("cursor",JSONObject().put("business","archive").put("max",70).put("view_at",1_700_000_000L))

    @Test fun historyRequiresOneMatchingPartAndPrefersStableIdentifiersToDisplayNames() {
        val invalid = row().also { it.getJSONObject("history").put("business","article") }
        val data = doc(invalid,row().put("progress",-8),row())
        val page = protocol.history(data)
        val record = page.entries.single()
        assertEquals(1_700_000_000_000L,record.at)
        assertEquals(70L,page.next?.max)
        assertEquals(film.identity,record.film.identity)
        assertEquals("后篇",record.forEpisode(film,"")?.episode)
        assertEquals(15_000L,record.forEpisode(film,"后篇")?.position)
        assertNull(record.forEpisode(film,"前篇"))
        assertNull(record.forEpisode(film.copy(site="other"),""))
        assertNull(record.copy(cid=0).forEpisode(film,""))
        assertNull(record.copy(aid=88).forEpisode(film,""))
        val duplicate = film.copy(lines=listOf(Line("主线",listOf(first.copy(name=second.name),second))))
        assertNull(record.forEpisode(duplicate,""))
        val alias = film.copy(id="av70")
        assertEquals("后篇",record.forEpisode(alias,"")?.episode)
        assertEquals(listOf(alias),protocol.merge(listOf(alias),listOf(record)) { 0 })
        val invalidCursor = data.also { it.getJSONObject("cursor").put("business","archive&x=1") }
        assertNull(protocol.history(invalidCursor).next)
        assertNull(protocol.history(doc()).next)
    }

    @Test fun seasonsNeverUseUnderlyingVideoAidAsSeasonAndDoNotGuessOnMissingPart() {
        val record = row().put("progress",-1).put("uri","https://www.bilibili.com/bangumi/play/ss40")
        record.getJSONObject("history").put("business","pgc").put("epid",30)
        val entry = protocol.history(doc(record)).entries.single()
        assertEquals("ss40",entry.film.id)
        val detail = entry.film.copy(lines=listOf(Line("哔哩哔哩",listOf(Episode("正片","bili:70:20:30")))))
        assertTrue(entry.forEpisode(detail,"")?.finished == true)
        assertNull(entry.copy(ep=31).forEpisode(detail,""))
        record.put("uri","https://www.bilibili.com.invalid/bangumi/play/ss40")
        assertEquals("ep30",protocol.history(doc(record)).entries.single().film.id)
        record.getJSONObject("history").remove("epid")
        assertTrue(protocol.history(doc(record)).entries.isEmpty())
        record.put("uri","https://www.bilibili.com/bangumi/play/ss40").put("season_id",44)
        assertTrue(protocol.history(doc(record)).entries.isEmpty())
    }

    @Test fun favoritesAndHistoryMergeWithoutReplacingLocalMetadataOrReorderingNewerProgress() {
        val video = JSONObject().put("bvid",bv).put("type",2).put("id",70).put("title","云端标题").put("fav_time",100)
        val invalid = JSONObject(video.toString()).put("type",12)
        val cloud = protocol.favorites(JSONObject().put("medias",JSONArray().put(video).put(invalid)))
        assertEquals(100_000L,cloud.single().at)
        assertEquals(70L,protocol.favoriteAid(bv,JSONObject().put("aid",70).put("bvid",bv)))
        assertNull(protocol.favoriteAid("av71",JSONObject().put("aid",70)))
        assertNull(protocol.favoriteAid("ss70",JSONObject().put("aid",70)))
        assertNull(protocol.favoriteAid(bv,JSONObject().put("aid",70).put("bvid","BV0987654321")))
        val other = Film("repo",bv,"其他来源")
        val base = listOf(other,film)
        assertEquals(base,protocol.merge(base,cloud) { if (it.site == "repo") 101_000L else 10L })
        assertEquals(listOf(film,other),protocol.merge(base,cloud+cloud) { 99_000L })
        assertEquals("作品",film.name)
        assertThrows(UserProblem::class.java) { protocol.favorites(JSONObject()) }
    }

    @Test fun freshLoginsAreReadOnlyAndCannotInheritAnotherSessionsWriteConsent() {
        val code = "a".repeat(32)
        assertEquals(code,protocol.csrf("other=ignored; bili_jct=$code"))
        for (bad in listOf("wrong=$code","bili_jct=xyz","bili_jct=$code;bili_jct=$code","bili_jct=$code&x=1"))
            assertTrue(protocol.csrf(bad).isEmpty())
        val settings = JSONObject().put("tag","current").put("folder",12).put("history",true)
        val without = protocol.settings(settings,"current",false)
        assertTrue(without.read)
        assertFalse(without.canWrite || without.history || without.folder > 0)
        settings.put("proof",code)
        val current = protocol.settings(settings,"current",false)
        assertTrue(current.read && current.canWrite && current.history)
        assertEquals(12L,current.folder)
        val other = protocol.settings(settings,"different",false)
        assertTrue(other.read && !other.canWrite && !other.history && other.folder == 0L)
        assertEquals(BiliLibraryProtocol.Settings(),protocol.settings(settings,"current",true))
        assertEquals(BiliLibraryProtocol.Settings(),protocol.settings(settings,"",false))
        val disabled = protocol.settings(settings.put("read",false),"current",false)
        assertFalse(disabled.history || disabled.read || disabled.folder>0)
        assertFalse(current.toString().contains(code))
        assertFalse(LoginStep.Bili(BiliClient.Profile(1,"user"),"fixture",code).toString().contains(code))
    }

    @Test fun onlyRealResolvedInternalAccountPlaybackMayCreateAnOutboundCheckpoint() {
        val receipt = BiliAccess(second.url,8,true,true,"")
        val original = Playback(film,index=1,start=5000L,stream="https://example.invalid/video",
            resolvedIndex=1,biliAccess=receipt)
        fun check(item: Playback,pos: Long = 10_000L,complete: Boolean? = null) =
            protocol.progress(item,pos,15_000L,complete,8)
        assertEquals(BiliLibraryProtocol.Report(70,20,10),check(original))
        assertEquals(BiliLibraryProtocol.Report(70,20,-1),check(original,14_999,true))
        assertNull(check(original,5001))
        assertNull(check(original,19_000))
        assertNull(check(original.copy(biliAccess=null)))
        assertNull(check(original.copy(biliAccess=BiliAccess(second.url,7,true,true,""))))
        assertNull(check(original.copy(biliAccess=BiliAccess(second.url,8,true,false,""))))
        assertNull(check(original.copy(biliAccess=BiliAccess(second.url,8,true,true,"",Site("source","k","other",3,"csp_Bili")))))
        assertNull(check(original.copy(index=0,resolvedIndex=0)))
        assertNull(check(original.copy(film=film.copy(site="repo"))))
        assertNull(check(original.copy(film=film.copy(id="av71"))))
        assertNull(check(original.copy(stream="")))
        assertNull(check(original.copy(cacheId="local")))
        assertNull(check(original.copy(live=true)))
        assertNull(check(original.copy(audio=true)))
        assertNull(check(original.copy(film=film.copy(id="ss70"))))
    }

    @Test fun discoveryUsesOfficialRegionsAndPrivateQueriesDoNotCarryCredentials() = runBlocking {
        val calls = mutableListOf<String>()
        val directory = BiliDirectory { url,headers ->
            assertTrue(url.startsWith("https://api.bilibili.com/"))
            assertFalse(headers.containsKey("Cookie"))
            calls.add(url)
            val row = JSONObject().put("title","作品").put("bvid",bv)
            val data = JSONObject().put("list",JSONArray().put(row))
            JSONObject().put("code",0).put("data",data).toString()
        }
        val region = BiliDirectory.discovery.first { it.name == "动画榜" }
        val request = protocol.discoveryRequest(region,"",0,0,false)
        val response = directory.discover(request,true,"synthetic")
        assertTrue(calls.single().contains("ranking/v2?rid=1&type=all"))
        assertEquals("bili",response.films.single().site)
        assertEquals(bv,response.films.single().id)
        assertEquals(1,response.pages)
        assertEquals("detail",protocol.discoveryRequest(region,"ep33",0,0,false).op)
        val search = protocol.discoveryRequest(region,"短片",2,1,true)
        assertEquals("search",search.op)
        assertEquals("pubdate",search.filters["order"])
        assertEquals("1",search.filters["duration"])
        assertEquals("video",search.filters["scope"])
        assertEquals("search",protocol.discoveryRequest(region,"BV1234567890&x=1",0,0,false).op)
    }

    @Test fun episodeLookupNeverSubstitutesAnotherEntryOrATrailer() {
        fun detail(ep: Int,badge: String = "") = JSONObject().put("id",ep).put("aid",70)
            .put("cid",20).put("title","正片").put("badge",badge)
        val rows = JSONArray().put(detail(81)).put(detail(82)).put(detail(83,"预告"))
        val data = JSONObject().put("episodes",rows).put("season_id",90)
        val entry = film.copy(id="ep82")
        val resolved = BiliClient.officialDetail(entry,data)
        assertEquals("bili:70:20:82",resolved.lines.single().episodes.single().url)
        assertThrows(UserProblem::class.java) { BiliClient.officialDetail(film.copy(id="ep83"),data) }
        assertThrows(UserProblem::class.java) { BiliClient.officialDetail(film.copy(id="ss99"),data) }
        assertThrows(UserProblem::class.java) { BiliClient.officialDetail(film,data) }
    }
}
