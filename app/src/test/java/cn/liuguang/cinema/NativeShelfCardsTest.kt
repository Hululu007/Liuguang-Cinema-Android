package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import org.junit.Assert.*
import org.junit.Test

class NativeShelfCardsTest {
    private val site = Site("repo","shelf","推荐",3,"csp_DouDouGuard",jar="https://example.org/lib.jar")
    private val home = CatalogRequest("home")
    private val raw = """{"class":[{"type_id":"movie","type_name":"电影"}],"list":[
        {"vod_name":"星空","vod_pic":"//image.example/poster.jpg","vod_remarks":"新片","vod_year":"2026"},
        {"vod_name":"星空","vod_pic":"//image.example/other.jpg","vod_year":"2008"},
        {"vod_name":"已知作品","vod_id":"vod-2","vod_pic":"https://image.example/p.jpg"}]}"""

    @Test fun nativeHomePreservesItsOwnIdlessRowsOnlyForDisplay() {
        val page = CatalogCodec.directory(raw,site,home)
        assertEquals(3,page.films.size)
        assertEquals(3,page.films.distinctBy { it.identity }.size)
        assertEquals("新片",page.films.first().remark)
        assertEquals("https://image.example/poster.jpg",page.films.first().picture)
        assertEquals(page.films.map { it.identity }, CatalogCodec.directory(
            raw.replace("poster.jpg","changed.jpg"),site,home).films.map { it.identity })
        val shared = page.wire(detail=false,site=site).getJSONArray("list")
        assertEquals(1,shared.length())
        assertEquals("vod-2",shared.getJSONObject(0).getString("vod_id"))
        for (film in page.films.take(2)) {
            assertTrue(film.lines.isEmpty())
            assertTrue(film.publicOnly)
            assertEquals(film.identity, DetailIdentity.bookmark(film.bookmark())?.identity)
        }
    }

    @Test fun noFallbackForPeerSearchGenericMetadataMenuOrMissingPlayableIds() {
        val tc = """{"class":[{"type_id":"1","type_name":"一"}],"list":[
            {"vod_name":"无效","vod_play_url":"01#https://cdn.example/movie.mp4","vod_pic":"https://image.example/p.jpg"},
            {"vod_name":"正在加载","vod_pic":"https://image.example/p.jpg"},
            {"vod_name":"普通目录","vod_tag":"folder","vod_pic":"https://image.example/p.jpg"},
            {"vod_name":"只有文字"},
            {"vod_name":"登录提示","action":"login"}]}"""
        assertTrue(CatalogCodec.directory(tc,site,home).films.single().isCatalogAction)
        for (page in listOf(CatalogCodec.directory(raw,site,home,linked=true),
            CatalogCodec.directory(raw,site.copy(fromPeer=true),home),
            CatalogCodec.directory(raw,site.copy(api="csp_Other"),home),
            CatalogCodec.directory(raw,site,CatalogRequest("search","星空"))))
            assertEquals(listOf("vod-2"),page.films.map { it.id })
    }

    @Test fun noExternalMetadataRequestsForToolsOrFolders() {
        for (tag in listOf("folder","action")) {
            assertFalse(CoverArt.eligible(Film("repo","id","账号配置",vodTag=tag)))
        }
    }
}
