package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.BiliComponentQuery
import cn.liuguang.cinema.catalog.SiteCookiePolicy
import cn.liuguang.cinema.data.*
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BiliDelegationTest {
    private val base = BiliClient.api + "/x/web-interface/wbi/search/type"
    private val url = "$base?keyword=%E6%B5%8B%E8%AF%95&page=2"
    private fun response(code: Int, body: String, endpoint: String = url) =
        WebResult(body.toByteArray(),Headers.Builder().build(),endpoint,code)

    @Test fun searchUsesTheChosenQueryOnly() {
        val raw = url + "&wts=1&w_rid=unsigned&callback=third&csrf=sent&order=click&duration=1"
        val query = BiliComponentQuery.parse("GET",raw,null,"测试",2)!!
        val signed = query.address("a".repeat(64),77).toHttpUrl()
        assertEquals("api.bilibili.com",signed.host)
        assertEquals("/x/web-interface/wbi/search/type",signed.encodedPath)
        assertEquals("77",signed.queryParameter("wts"))
        assertEquals("测试",signed.queryParameter("keyword"))
        assertEquals("click",signed.queryParameter("order"))
        assertEquals("video",signed.queryParameter("search_type"))
        assertNull(signed.queryParameter("callback"))
        assertNull(signed.queryParameter("csrf"))
        assertNotEquals("unsigned",signed.queryParameter("w_rid"))
        assertNotNull(BiliComponentQuery.parse("GET",url.replace("/wbi/search/type","/search/all/v2"),null,"测试",2))
    }

    @Test fun mismatchedRequestsCannotBorrowLogin() {
        val rejected = listOf(url.replace("https","http"),url.replace("com/","com:8443/"),url.replace("com/","com.other/"),
            url.replace("api.","user@api."),url.replace("api.","passport."),url.replace("/search/type","/history"),
            "$url&page=3","$url&keyword=again","$url#fragment","$url&search_type=private","$url&duration=-1")
        for (value in rejected) assertNull(BiliComponentQuery.parse("GET",value,null,"测试",2))
        assertNull(BiliComponentQuery.parse("GET",url,null,"其他",2))
        assertNull(BiliComponentQuery.parse("GET",url,null,"测试",1))
        assertNull(BiliComponentQuery.parse("GET",url,null,"测试",0))
        assertNull(BiliComponentQuery.parse("POST",url,null,"测试",2))
        assertNull(BiliComponentQuery.parse("GET",url,byteArrayOf(1),"测试",2))
    }

    @Test fun publicReplyIsNotAnAccountOrPrivateLibraryDump() {
        val payload = """{"code":0,"data":{"numPages":3,"result":[{"title":"演示","bvid":"BV1234567890","uid":"private","isLogin":true,"history":"private","description":"fakeVisitor","token":"private","url":"https://example.org"}],"user":{"name":"private"}}}"""
        val doc = SiteCookiePolicy.clean(response(200,payload),SiteCookiePolicy.Target(url,search=true),"buvid3=fakeVisitor")
        assertFalse(doc.text().contains("private"))
        assertFalse(doc.text().contains("Visitor"))
        assertFalse(doc.text().contains("https"))
        assertFalse(doc.text().contains("isLogin"))
        val data = JSONObject(doc.text()).getJSONObject("data")
        assertEquals(3,data.getInt("numPages"))
        assertEquals("演示",data.getJSONArray("result").getJSONObject(0).getString("title"))
    }

    @Test fun challengeWinsOverExpiredLoginButOrdinaryContentIsNotAChallenge() {
        val doc = """{"code":-101,"data":{"v_voucher":"required"}}"""
        assertThrows(BiliVerificationNeeded::class.java) { BiliClient.data(JSONObject(doc)) }
        assertThrows(BiliVerificationNeeded::class.java) { BiliApi.checkStatus(response(429,doc)) }
        for (status in listOf(200,403,429)) {
            val html = response(status,"\uFEFF  <html><head><title>安全验证 - 哔哩哔哩</title></head></html>")
            assertThrows(BiliVerificationNeeded::class.java) {
                BiliApi.checkStatus(html.copy(headers=Headers.Builder().add("Content-Type","application/json").build()))
            }
        }
        val plain = response(200,"<html><title>视频</title><script src='geetest.js'></script>captcha</html>")
        assertSame(plain,BiliApi.checkStatus(plain))
        assertFalse(BiliDirectory.requiresVerification(JSONObject("""{"code":-101,"v_voucher":null}""")))
        val valid = response(200,"""{"code":0,"data":{"title":"<title>人机验证</title>"}}""")
        assertSame(valid,BiliApi.checkStatus(valid))
    }

    @Test fun onlyOfficialChallengesOfferHumanVerification() {
        assertThrows(BiliVerificationNeeded::class.java) { BiliApi.checkStatus(response(412,"")) }
        assertThrows(BiliVerificationNeeded::class.java) { BiliApi.checkStatus(response(403,"""{"code":-352}""")) }
        assertThrows(BiliVerificationNeeded::class.java) {
            BiliApi.checkStatus(response(403,"""{"code":0,"result":{"v_voucher":"opaque"}}"""))
        }
        for (value in listOf(response(403,"forbidden"), response(403,"""{"code":-403}"""),
                response(302,""),response(503,"upstream"))) {
            assertFalse(assertThrows(UserProblem::class.java) { BiliApi.checkStatus(value) } is BiliVerificationNeeded)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BiliApi.checkStatus(response(412,"","https://api.bilibili.com.example.org/x"))
        }
    }
}
