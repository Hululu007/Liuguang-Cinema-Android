package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.link.BoundHandles
import cn.liuguang.cinema.link.LinkedPlayback
import cn.liuguang.cinema.link.LinkedPrivacy
import cn.liuguang.cinema.ui.SpiderActionField
import cn.liuguang.cinema.ui.SpiderActionModel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class LinkedPrivacyTest {
    private val privacy = LinkedPrivacy(setOf("qa-private-secret"))
    private val choices = listOf("二倍" to "buffer.2","三倍" to "buffer.3")
    private val view = SpiderActionModel(fields = listOf(
        SpiderActionField("rate","缓冲","buffer.2",choices=choices),
        SpiderActionField("name","自定义名称","影院")
    ))
    private fun rejected(block: () -> Unit) = assertThrows(UserProblem::class.java) { block() }

    @Test fun nativeKeysChoicesAndCommandsStayLocal() {
        val fields = privacy.form(view)
        assertEquals("f0",fields.getJSONObject(0).getString("id"))
        assertEquals("v0",fields.getJSONObject(0).getString("value"))
        assertFalse(fields.toString().contains("buffer."))
        val values = mapOf("f0" to "v1","f1" to "晚间")
        assertEquals(mapOf("rate" to "buffer.3","name" to "晚间"),privacy.submission(view,values))
        for (bad in listOf("v-1","v2","v01","buffer.2","0","v0\n")) rejected {
            privacy.submission(view,values+("f0" to bad))
        }
        rejected { privacy.submission(view,values- "f1") }
        rejected { privacy.submission(view,values+("actionId" to "set")) }
        for (input in listOf("SESSDATA=private","短信码：123456","50% 手机号%253D123","Token%3Dprivate")) {
            rejected { privacy.submission(view,values+("f1" to input)) }
        }
        assertEquals("50% 线路 A",privacy.submission(view,values+("f1" to "50% 线路 A"))["name"])
    }

    @Test fun secretChoicesReservedNamesAndDuplicateFieldsDisableTheWholeSubmission() {
        for (field in listOf(SpiderActionField("accessToken","值","secret"),SpiderActionField("actionId","操作"),
            SpiderActionField("public","设置","qa-private-secret"),
            SpiderActionField("public","设置",choices=listOf("一" to "qa-private-secret")),
            SpiderActionField("name","密码"), SpiderActionField("rate","站点")))
        {
            val blocked = view.copy(fields=view.fields+field)
            val last = privacy.form(blocked).getJSONObject(2)
            assertTrue(last.optBoolean("private"))
            assertFalse(last.has("value") || last.has("choices") || last.has("tip"))
            rejected { privacy.submission(blocked,mapOf("f0" to "v0","f1" to "x","f2" to "")) }
        }
    }

    @Test fun malformedDefaultsAndLargeFormsCannotBecomePartialSubmissions() {
        val large = view.copy(fields=(1..17).map { SpiderActionField("n$it","设置 $it") })
        assertEquals(0,privacy.form(large).length())
        rejected { privacy.submission(large,(0..16).associate { "f$it" to "hello" }) }
        for (field in listOf(SpiderActionField("__kps","值"),SpiderActionField("bili_jct","值"),
                SpiderActionField("name","备注",value="abc\ndef"),SpiderActionField("note","备注",tip="80% BDUSS%3Dsecret"))) {
            val masked = view.copy(fields=listOf(field))
            assertTrue(privacy.form(masked).getJSONObject(0).getBoolean("private"))
            rejected { privacy.submission(masked,mapOf("f0" to "public")) }
        }
    }

    @Test fun nestedMetadataAndEncodedKnownSecretsAreBlocked() {
        val values = listOf("BDUSS=hidden","Authorization: Bearer private","lg_site%253Dabc",
            "https://example.org/a?x=qa-private-secret","x=qa%252Dprivate%252Dsecret","80% / BDUSS%253Dhidden","%%ZZ%20SESSDATA%3Dprivate")
        for (value in values) {
            rejected { privacy.check(JSONObject().put("filters",JSONArray().put(JSONObject().put("name",value)))) }
            assertFalse(privacy.text(value).contains(value))
        }
        assertFalse(privacy.confidential("下载进度 80% / 查询%20模式"))
        privacy.check(JSONObject().put("title","Cookie 管理").put("value","未登录"))
        val film = Film("site","secret-id","菜单",vodTag="action")
        val row = CatalogPage(films=listOf(film)).wire(false,interactionAddress={ "lgc-action:opaque" })
            .getJSONArray("list").getJSONObject(0)
        assertEquals(setOf("vod_id","vod_tag","vod_name"),row.keys().asSequence().toSet())
        assertFalse(row.toString().contains("secret-id"))
    }

    @Test fun staleForeignOversizedAndRacingCommandsAreRejected() {
        var now = 1L
        val handles = BoundHandles<String>(2,10) { now }
        val first = handles.issue("A","one",6)
        rejected { handles.read("B",first,true) }
        assertEquals("one",handles.read("A",first))
        val next = handles.issue("A","two",6)
        rejected { handles.read("A",first) }
        rejected { handles.issue("A","huge",11) }
        val start = CountDownLatch(1)
        val total = AtomicInteger()
        val tasks = List(8) { thread {
            start.await()
            try { handles.read("A",next,true); total.incrementAndGet() } catch (_: UserProblem) {}
        } }
        start.countDown()
        tasks.forEach { it.join() }
        assertEquals(1,total.get())
        val stale = handles.issue("A","old")
        now += LinkedPlayback.LIFETIME
        rejected { handles.read("A",stale) }
    }

    @Test fun sensitiveAddressesAndExactHeadersCanStayOnThePhone() {
        fun response(path: String, headers: Map<String,String> = emptyMap()): Pair<Playback,JSONObject> {
            val film = Film("site","id","节目",lines=listOf(Line("原站",listOf(Episode("1","https://example.org/$path")))))
            val play = Playback(film,headers=headers)
            return play to LinkedPlayback.media(play)
        }
        for (path in listOf("movie.mp4?access_token=demo","movie.mp4?q=qa-private-secret")) {
            val (_,raw) = response(path)
            rejected { privacy.check(raw) }
        }
        val origin = mapOf("Origin" to "https://page.example.org")
        val exact = mapOf("Referer" to "https://page.example.org/watch/123")
        for ((file,headers,expected) in listOf(
            Triple("movie.mp4",origin,true), Triple("movie.mkv",exact,true),
            Triple("movie.mp4",mapOf("Referer" to "https://page.example.org/"),false),
            Triple("live.m3u8",origin,false), Triple("movie.mpd",exact,false)
        )) {
            val (item,visible) = response(file,headers)
            assertEquals(expected,LinkedPlayback.needsPhoneHeaders(item,visible))
        }
        // A forged packet remains subject to the ordinary data checks.
        rejected { privacy.check(JSONObject().put("mediaRange","a".repeat(32)).put("bytes","qa-private-secret")) }
    }

    @Test fun splitTracksRequireNegotiationAndPublicIndependentAddresses() {
        val film = Film("site","id","节目",lines=listOf(Line("自动",listOf(Episode("1","https://example.org/video.m4s")))))
        val play = Playback(film,audioStream="https://example.org/audio.m4s")
        rejected { LinkedPlayback.media(play) }
        val result = LinkedPlayback.media(play,true)
        assertEquals(play.audioStream,result.getString("audio"))
        for (bad in listOf("http://localhost/a.m4s","file:///bad","https://a:b@example.org/a.m4s",
            "https://example.org/a.m4s?lg_site=private","https://example.org/a.m4s#x")) {
            rejected { LinkedPlayback.media(play.copy(audioStream=bad),true) }
        }
    }
}
