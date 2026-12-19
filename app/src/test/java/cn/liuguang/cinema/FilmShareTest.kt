package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.platform.FilmShare
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class FilmShareTest {
    private fun film(raw: String, web: String = "") = Film("demo","id","海风",picture="https://example.org/art.jpg",
        year="2026",webPage=web,director="甲",actor="乙",description="夜色 https://example.com?token=hidden",
        lines=listOf(Line("普通",listOf(Episode("第 3 集",raw)))))

    @Test fun sharedTextIsExactlyTheChosenCombination() {
        val source = film("https://example.org/watch?v=9&utm_campaign=abc")
        val detail = FilmShare.details(source,"第 3 集")
        val link = FilmShare.link(source,0,0)
        assertEquals("https://example.org/watch?v=9",link)
        assertTrue("夜色" in detail && "第 3 集" in detail && "导演  甲" in detail)
        assertFalse("http" in detail || "hidden" in detail)
        assertEquals(detail,FilmShare.text(detail,null,null))
        assertEquals(link,FilmShare.text(null,link,null))
        assertEquals("看到 01:01",FilmShare.text(null,null,61000))
        assertEquals("$detail\n看到 01:01\n$link",FilmShare.text(detail,link,61000))
        assertTrue(FilmShare.text(null,null,null).isEmpty())
    }
    @Test fun signedUrlsPrivateSourcesAndProviderSharesDoNotLeaveTheDevice() {
        for (source in listOf("https://example.org/a.mp4?token=secret","https://example.org/a.m3u8?sig=z",
            "https://user:pass@example.org/movie/2","http://localhost/play/2","http://[::1]/video/2",
            "https://192.168.3.5/a.mp4","https://example.org/api/play/2","https://example.org/%74oken/a.mp4",
            "https://example.org/signed.mp4?download=yes","https://pan.quark.cn/s/secret",
            "https://example.org/play?id=7&%61uth=secret","content://private/movie.mp4","file:///private/movie.mp4")) {
            assertNull(FilmShare.link(film(source,source),0,0))
        }
        val safe = film("https://example.org/a.m3u8")
        assertEquals("https://example.org/a.m3u8",FilmShare.link(safe,0,0))
        assertNull(FilmShare.link(safe.copy(site="server:test"),0,0))
        assertEquals("https://example.org/video/1",FilmShare.link(
            film("https://example.org/a.mp4?token=bad","https://example.org/video/1"),0,0))
    }

    @Test fun originalBiliPartSurvivesFilteringAndSeasonEpisodesHaveTheirOwnUrl() {
        val source=film("unused","https://www.bilibili.com/video/BV1234567890?spm=x")
        val details=BiliClient.describe(source,JSONObject("""{"aid":7,"pages":[
            {"part":"预告","badge":"预告","page":1,"cid":90},{"part":"剧情","page":2,"cid":91}
        ]}"""),false)
        assertEquals("https://www.bilibili.com/video/BV1234567890?p=2",FilmShare.link(details,0,0))
        assertEquals("https://www.bilibili.com/bangumi/play/ep39",FilmShare.link(film("bili:42:12:39"),0,0))
        assertEquals("https://www.bilibili.com/video/av122?p=5",FilmShare.link(
            film("https://m.bilibili.com/video/av122?p=5&share_session_id=private"),0,0))
    }
}
