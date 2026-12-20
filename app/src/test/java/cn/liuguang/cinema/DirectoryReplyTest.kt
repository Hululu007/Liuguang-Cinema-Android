package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.DirectoryDetailResult
import cn.liuguang.cinema.catalog.DirectoryGap
import cn.liuguang.cinema.data.EpisodeAddress
import com.github.catvod.crawler.Spider
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DirectoryReplyTest {
    private val base = object : Spider() {}
    private open class Legacy : Spider() {
        var calls = 0
        override fun searchContent(keyword: String, quick: Boolean): String {
            calls++
            return ""
        }
    }
    private class Paged : Spider() {
        override fun searchContent(keyword: String,quick: Boolean,page: String) = ""
        override fun playerContent(flag: String,id: String,vipFlags: MutableList<String>) = ""
    }

    @Test fun missingPlayerNeedsARealSameSiteProxyAndCannotOverrideControls() {
        val spider = object : Spider() {
            override fun proxyLocal(params: MutableMap<String,String>): Array<Any?>? = null
        }
        val encoded = DirectoryGap.encode(spider,"player","",false,"")
        assertEquals(DirectoryGap.PROXY_ONLY,DirectoryGap.identify("player",encoded,false))
        assertEquals(DirectoryGap.GUARDED_PLAYER,DirectoryGap.identify("player",encoded,true))
        assertEquals(DirectoryGap.GUARDED_PLAYER.marker,DirectoryGap.encode(base,"player",encoded,false,""))
        assertTrue(EpisodeAddress.proxyAfterMissing(DirectoryGap.PROXY_ONLY,"proxy://?do=video&id=a%3Db"))
        for (gap in DirectoryGap.entries.filterNot { it == DirectoryGap.PROXY_ONLY })
            assertFalse(EpisodeAddress.proxyAfterMissing(gap,"proxy://do=video"))
        for (bad in listOf("proxy://","proxy://do=play&site=foreign","proxy://do=play&%73ite=x",
            "proxy://range=bytes","proxy://do=video#x","proxy://do=video\n","http://127.0.0.1/proxy"))
            assertFalse(EpisodeAddress.proxyAfterMissing(DirectoryGap.PROXY_ONLY,bad))
    }

    @Test fun neitherInheritedMethodsNorEmptyResponsesManufactureSuccessfulResults() {
        fun code(spider: Spider,op: String,raw: String = "") =
            DirectoryGap.identify(op,DirectoryGap.encode(spider,op,raw,false,""),false)
        val legacy = object : Legacy() {}
        assertEquals(DirectoryGap.MISSING_SEARCH,code(base,"search"))
        assertEquals(DirectoryGap.MISSING_PLAYER,code(base,"player"))
        assertEquals(DirectoryGap.EMPTY_SEARCH,code(legacy,"search",legacy.searchContent("查",false,"1")))
        assertEquals(1,legacy.calls)
        assertEquals(DirectoryGap.EMPTY_SEARCH,code(Paged(),"search"))
        assertEquals(DirectoryGap.EMPTY_PLAYER,code(Paged(),"player"))
        val list = """{"list":[]}"""
        assertEquals(list,DirectoryGap.encode(base,"search",list,false,""))
        assertNull(code(base,"search",list))
        assertNull(DirectoryGap.identify("search",DirectoryGap.MISSING_PLAYER.marker,false))
    }

    @Test fun explicitMessagesClosuresAndDeniedRepliesRemainAuthoritative() {
        val notice = JSONObject(DirectoryGap.encode(base,"player","",false,"请先登录"))
        assertEquals("msg",notice.getString("type"))
        assertEquals("请先登录",notice.getString("msg"))
        assertEquals(DirectoryDetailResult.CLOSED,DirectoryGap.encode(base,"player","",true,""))
        for (raw in listOf("""{"code":403,"msg":"需要会员"}""","""{"type":"qrcode","msg":"请扫码"}""",
            """{"parse":0,"jx":0,"url":""}""","""{"action":"menu"}""")) {
            assertEquals(raw,DirectoryGap.encode(base,"player",raw,false,""))
        }
        assertEquals(DirectoryGap.GUARDED_PLAYER.marker,DirectoryGap.encode(base,"player",DirectoryGap.EMPTY_PLAYER.marker,false,""))
    }

    @Test fun recoveryIsLimitedToTheOriginalPublicDirectMediaId() {
        val url = "https://media.example.org/movie.m3u8?sig=one%2Btwo"
        for (gap in listOf(DirectoryGap.MISSING_PLAYER,DirectoryGap.EMPTY_PLAYER)) {
            assertTrue(EpisodeAddress.directAfterBlank(gap,url))
            assertEquals(DirectoryGap.GUARDED_PLAYER,DirectoryGap.identify("player",gap.marker,true))
            for (id in listOf("opaque","https://media.example.org/video","https://media.example.org/login.mp4",
                "http://127.0.0.1/live.m3u8","rtmp://media.example.org/a","file:///tmp/video.mp4",
                "https://user:pw@media.example.org/video.mp4","https://media.example.org/video.mp4?lg_site%3Dvalue",
                "https://media.example.org:0/movie.mp4",url + "a".repeat(16384),
                "proxy://do=stream","https://media.example.org/a.html")) assertFalse(EpisodeAddress.directAfterBlank(gap,id))
        }
        assertFalse(EpisodeAddress.directAfterBlank(DirectoryGap.GUARDED_PLAYER,url))
        assertFalse(EpisodeAddress.directAfterBlank(DirectoryGap.MISSING_SEARCH,url))
    }
}
