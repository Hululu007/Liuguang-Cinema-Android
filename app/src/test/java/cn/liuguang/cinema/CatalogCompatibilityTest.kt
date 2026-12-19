package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import org.junit.Assert.*
import org.junit.Test

class CatalogCompatibilityTest {
    private val host="https://example.org/vod/"
    private val site=Site(host,"test","片库",4,host,fromPeer=true)
    private val play=Playback(singleFilm("片名","key",site.hash))
    private fun catalog(input:String)=CatalogCodec.parse(input,site.hash,base=host)
    private fun media(input:String)=EpisodeAddress.result(site,play,host,input)

    @Test fun wrappersKeepPagingAndCategoriesAcrossLevels() {
        val page=catalog("""jQuery12345_12({"code":200,"type_list":[{"name":"电影","id":"m"}],
            "total_count":33,"page_size":10,"data":{"search_list":[{"id":"3","name":"海上"}],"current_page":2}});""")
        assertEquals("电影",page.categories.single().name)
        assertEquals("3",page.films.single().id)
        assertEquals(2,page.page)
        assertEquals(4,page.pages)
        val videos=catalog("""{"result":{"videos":[{"vod_name":"星空","vod_id":44}],"page_count":3}}""")
        assertEquals(3,videos.pages)
        assertEquals("44",videos.films.single().id)
    }

    @Test fun nestedResultArraysKeepEnclosingMetadataAndFailures() {
        val page = catalog("""{"page_size":2,"data":{"total":5,"class":[{"type_id":"own","type_name":"片单"}],
            "result":{"page":2,"result":[{"vod_id":"original","vod_name":"原站作品"}]}}}""")
        assertEquals("original",page.films.single().id)
        assertEquals("own",page.categories.single().id)
        assertEquals(2,page.page)
        assertEquals(3,page.pages)
        assertThrows(UserProblem::class.java) {
            catalog("""{"data":{"code":403,"result":{"list":[]}}}""")
        }
    }

    @Test fun specialCategoriesAndActionIdsAreNeverRewrittenAsMovieIds() {
        val page = catalog("""{"class":[{"type_id":"{\"actionId\":\"refresh\"}","type_name":"刷新片单"},
            {"type_id":"自选/2026","type_name":"自选"}],"list":[
            {"vod_id":{"actionId":"scan","value":"quark"},"vod_name":"扫码配置","vod_tag":"action"},
            {"vod_id":"folder:own","vod_name":"原站片单","vod_tag":"folder"}]}""")
        assertEquals("{\"actionId\":\"refresh\"}",page.categories.first().id)
        assertEquals("自选/2026",page.categories.last().id)
        assertEquals("scan",org.json.JSONObject(page.films.first().id).getString("actionId"))
        assertEquals(listOf("action","folder"),page.films.map { it.vodTag })
        assertTrue(page.films.all { it.lines.isEmpty() })
    }

    @Test fun readOnlyDetailAndSingleOuterPlaylistKeepExplicitIdentity() {
        val detail = CatalogCodec.parse("""{"result":{"id":"original","name":"原站片单详情"}}""",
            site.hash,fallbackId="requested")
        assertEquals("original",detail.films.single().id)
        assertTrue(detail.films.single().lines.isEmpty())
        val page = CatalogCodec.parse("""{"list":[{"id":"original","name":"原站作品"}],
            "vod_play_list":[{"from":"原线路","urls":[{"name":"第2集","url":"episode-2"}]}]}""",
            site.hash,fallbackId="requested")
        assertEquals("original",page.films.single().id)
        assertEquals("episode-2",page.films.single().lines.single().episodes.single().url)
        assertThrows(UserProblem::class.java) {
            CatalogCodec.parse("""{"list":[{"name":"广告"},{"name":"推荐"}]}""",site.hash,fallbackId="requested")
        }
    }

    @Test fun nestedDetailAndEpisodesKeepSourceAndMovieIdentity() {
        val film=catalog("""{"data":{"vod":{"vod_id":"4","vod_name":"星云"},"vod_play_list":[
            {"player_info":{"show":"路线一"},"urls":[{"name":"上","url":"../a.mp4"},{"title":"下","play_url":"./b.mp4"}]},
            {"from":"备用","episodes":["正片$/clip.m3u8"]}]}}""").films.single()
        assertEquals("4",film.id)
        assertEquals(listOf("路线一","备用"),film.lines.map { it.name })
        assertEquals("https://example.org/a.mp4",film.lines.first().episodes.first().url)
        assertEquals("https://example.org/vod/b.mp4",film.lines.first().episodes.last().url)
        assertEquals("正片",film.lines.last().episodes.single().name)
    }

    @Test fun arraysKeepEmptyGroupPositionsAndFlatEpisodes() {
        val film=catalog("""{"vod_id":"4","vod_name":"星云","vod_play_from":["甲","乙","丙"],
            "vod_play_url":["正片$/a.mp4","",["上$/b.mp4","下$/c.mp4"]]}""").films.single()
        assertEquals(listOf("甲","丙"),film.lines.map { it.name })
        assertEquals(2,film.lines.last().episodes.size)
        val direct=catalog("""{"id":8,"name":"每日","vod_play_url":[{"url":"ep1","title":"上"},{"url":"ep2","name":"下"}]}""")
        assertEquals(listOf("ep1","ep2"),direct.films.single().lines.single().episodes.map { it.url })
    }

    @Test fun failedResponseDoesNotLookLikeAnEmptyPage() {
        for (raw in listOf("""{"code":403,"list":[]}""","""{"success":false,"list":[]}""",
            """{"data":{"code":500,"list":[]}}""","""{"list":[{"ad":"banner"}]}""")) {
            assertThrows(UserProblem::class.java) { catalog(raw) }
        }
        assertTrue(catalog("""{"code":1,"list":[]}""").films.isEmpty())
    }

    @Test fun alternateStreamsStayUnderOriginalEpisodeAndNoPrivateNetworkOrAuthorizationIsInherited() {
        val answer=media("""{"parse":0,"url":["高清","./abc.mp4","低清","/def.m3u8","过滤","http://127.0.0.1/a",
            "重复","/def.m3u8"],"header":{"Cookie":"test","User-Agent":"test"}}""")
        assertTrue(answer.publicOnly)
        assertEquals("https://example.org/vod/abc.mp4",answer.episode.url)
        assertEquals(listOf("高清","低清"),answer.streams.map { it.name })
        assertEquals(mapOf("Cookie" to "test", "User-Agent" to "test"),answer.headers)
        assertEquals("key",answer.selectEpisode(0,0).episode.url)
        assertTrue(answer.selectEpisode(0,0).streams.isEmpty())
        val values=media("""{"data":{"urls":[{"quality":"蓝光","url":"/a.m3u8"},{"name":"直连","play_url":"/b.mp4"},
            {"parse":1,"url":"/need-parser"},{"url":"file:///x"}]}}""")
        assertEquals(listOf("蓝光","直连"),values.streams.map { it.name })
        assertThrows(UserProblem::class.java) { media("""{"jx":1,"url":["高清","/media.mp4"]}""") }
        assertEquals(mapOf("Referer" to "https://example.org/", "Cookie" to "test", "Authorization" to "test"),
            site.copy(header="""{"Referer":"https://example.org/","Cookie":"test","Authorization":"test"}""").headers)
    }
}
