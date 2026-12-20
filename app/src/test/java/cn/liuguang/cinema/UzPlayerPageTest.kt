package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.MediaDocument.PageIssue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class UzPlayerPageTest {
    private val home = "https://example.org/base/"
    private val page = home + "watch?id=5"
    private val html = """<html><video controls><source type="application/vnd.apple.mpegurl" src="video/part.m3u8"></video></html>"""
    private val site = Site(home,"video","样本",3,UzVideoSource.API,ext=JSONObject()
        .put("script",home+"source.js").put("uzType",101).put("webSite",home))

    private fun marker(url: String = page) = JSONObject().put("uzStaticPage",url).toString()
    private fun reply(body: String = html, address: String = page, status: Int = 200,
                      headers: Headers = Headers.Builder().add("Content-Type","text/html").build()) =
        WebResult(body.toByteArray(),headers,address,status)

    private fun denied(block: suspend () -> Unit) {
        val problem = assertThrows(UzPlayerPage.Failure::class.java) { runBlocking { block() } }
        assertFalse(problem.message.orEmpty().contains("example.org"))
        assertFalse(problem.message.orEmpty().contains("private-marker"))
    }

    @Test fun staticPageDiagnosticsComeOnlyFromTheHostAndHideVerbatimData() {
        for ((response,reason) in listOf(
            reply(status=302) to PageIssue.PAGEREDIRECT,
            reply(status=401) to PageIssue.PAGELOGIN,
            reply(status=403) to PageIssue.PAGERIGHTS,
            reply(status=410) to PageIssue.PAGEEXPIRED,
            reply(status=500) to PageIssue.PAGEHTTP,
            reply(body="") to PageIssue.PAGEBODY,
            reply(body="{}") to PageIssue.PAGETYPE,
            reply(body="<html><form></form>$html</html>") to PageIssue.PAGEFORM,
            reply(body="<html><iframe></iframe></html>") to PageIssue.PAGEFRAME,
            reply(body="<html><script>private-marker</script></html>") to PageIssue.PAGESCRIPT,
            reply(body="<html><p>private-marker</p></html>") to PageIssue.PAGENOPLAYER,
            reply(body="<video></video><audio></audio>") to PageIssue.PAGEPLAYERS,
            reply(body="<video></video>") to PageIssue.PAGENOSOURCE,
            reply(body="""<video src="a.mp4"><source src="b.mp4"></video>""") to PageIssue.PAGESOURCES,
            reply(body="""<video src="private-marker"></video>""") to PageIssue.PAGEMEDIA,
            reply(body="""<video src="https://other.example.org/a.mp4"></video>""") to PageIssue.PAGEORIGIN,
            reply(body="<html>链接已失效</html>") to PageIssue.PAGEEXPIRED
        )) {
            val scope = UzPlayerPage(site,emptyList(),{true}) { response }
            val failure = assertThrows(UzPlayerPage.Failure::class.java) {
                runBlocking { scope.resolve(site,home,marker()) }
            }
            assertEquals(UzPlayerPage.Failure(reason,response.code).message,failure.message)
        }
        for (kind in PageIssue.entries) {
            val debug = requireNotNull(UzPlayerPage.Failure(kind,600,debug=true).message)
            assertTrue(debug.startsWith("UZD ${kind.name} H0 "))
            assertTrue(Regex("""[\u4e00-\u9fff A-Za-z0-9，。·（）]{1,80}""").matches(debug))
            assertEquals(kind.notice,UzPlayerPage.Failure(kind,200,debug=false).message)
        }
    }

    @Test fun singleSourceIsResolvedWithNoSuppliedHeadersOrExecutableMarkup() {
        for ((body,media) in listOf(
            html to "video/part.m3u8",
            """<video><source type="video/mp4; codecs=avc1" src="clip.mp4"></video>""" to "clip.mp4",
            """<audio src="track.m4a"></audio>""" to "track.m4a"
        )) {
            var calls = 0
            val scope = UzPlayerPage(site,emptyList(),{true}) {
                assertEquals(page,it.address)
                assertEquals(setOf("Accept"),it.headers.keys)
                calls++
                reply(body)
            }
            val answer = JSONObject(runBlocking { scope.resolve(site,home,marker()) })
            assertEquals(0,answer.getInt("parse"))
            assertEquals(home+media,answer.getString("url"))
            assertEquals(2,answer.length())
            denied { scope.resolve(site,home,marker()) }
            assertEquals(1,calls)
        }
    }

    @Test fun onlyBrowserAgentsGoToOneSameOriginPageAndNeverIntoTheResult() {
        val chromium = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        fun custom(ua: Any, url: String = page, withExtra: Boolean = false): String {
            val options = JSONObject().put("url",url).put("ua",ua)
            if (withExtra) options.put("headers",JSONObject())
            return JSONObject().put("uzStaticPage",options).toString()
        }
        for (agent in listOf(
            chromium, chromium+" Edg/130.0.1.1",
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/130.0 Mobile Safari/537.36",
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36",
            "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1",
            "Mozilla/5.0 (X11; Linux x86_64; rv:128.0) Gecko/20100101 Firefox/128.0"
        )) {
            var count = 0
            val scope = UzPlayerPage(site,emptyList(),{true}) { request ->
                count++
                assertEquals(page,request.address)
                assertEquals(setOf("Accept","User-Agent"),request.headers.keys)
                assertEquals(agent,request.headers["User-Agent"])
                reply()
            }
            val result = runBlocking { scope.resolve(site,home,custom(agent)) }
            assertFalse("Mozilla" in result || "headers" in result || "watch" in result)
            assertEquals(home+"video/part.m3u8",JSONObject(result).getString("url"))
            denied { scope.resolve(site,home,custom(agent)) }
            assertEquals(1,count)
        }
        var calls = 0
        fun blocked() = UzPlayerPage(site,emptyList(),{true}) { calls++; reply() }
        for (agent in listOf("",false,JSONObject(),"private-marker",chromium + "\r\nCookie: private-marker",
            "$chromium Authorization: Bearer private-marker",chromium + "; token=private-marker",
            "$chromium private-marker/1.0",chromium + "\n",chromium + " ".repeat(257),
            chromium.replace("Win64","example.org"),chromium.replace("x64","lg_site%3Dprivate-marker"),
            chromium.replace("10.0","10.0; secret"),chromium.replace("Chrome","Сhrome"))) {
            denied { blocked().resolve(site,home,custom(agent)) }
        }
        denied { blocked().resolve(site,home,custom(chromium,"https://other.example.org/page")) }
        denied { blocked().resolve(site,home,custom(chromium,withExtra=true)) }
        assertEquals(0,calls)
        val redirect = UzPlayerPage(site,emptyList(),{true}) {
            calls++
            reply(status=302,headers=Headers.Builder().add("Location",home+"next").build())
        }
        denied { redirect.resolve(site,home,custom(chromium)) }
        assertEquals(1,calls)
    }

    @Test fun noPageReadFromUnapprovedSiteOriginOrForgedMetadata() {
        var calls = 0
        fun scope(owner: Site = site) = UzPlayerPage(owner,emptyList(),{true}) { calls++; reply() }
        val original = scope()
        for (other in listOf(site.copy(),site.copy(fromPeer=true),site.copy(api="other.js")))
            denied { original.resolve(other,home,marker()) }
        for (other in listOf(site.copy(fromPeer=true),site.copy(header=JSONObject().put("Cookie","test")),
            site.copy(api="other.js"),site.copy(playUrl=home))) denied { scope(other).resolve(other,home,marker()) }
        denied { scope().resolve(site,"https://different.example.org/",marker()) }
        for (url in listOf("https://different.example.org/watch","https://127.0.0.1/watch",
            "http://example.org/watch","https://example.org:8443/watch","https://a:b@example.org/watch",
            page+"#url",home+"login",home+"verify/next",home+"%61uth",page+"&lg_site%3D1",page+"&token=private-marker",
            page+"&%63ookie=test",home+"clip.mp4",home+"clip.m3u8","file:///watch")) {
            denied { scope().resolve(site,home,marker(url)) }
        }
        for (key in listOf("headers","id","digest","parse","url","script","code","error")) {
            val result = JSONObject(marker()).put(key,"private-marker").toString()
            denied { scope().resolve(site,home,result) }
        }
        val direct = JSONObject().put("url",home+"clip.mp4").put("parse",0).toString()
        assertEquals(direct,runBlocking { scope().resolve(site,home,direct) })
        assertEquals(0,calls)
    }

    @Test fun blockedPagesNeedAPublicExplicitSingleMediaElement() {
        for (document in listOf(
            """<html><script>const media="clip.mp4"</script></html>""",
            """<html><video src="one.mp4"></video><video src="two.mp4"></video></html>""",
            """<video><source src="one.mp4"><source src="two.mp4"></video>""",
            """<video><source type="text/html" src="one.mp4"></video>""",
            """<video src="https://other.example.org/one.mp4"></video>""",
            """<video src="watch"></video>""",
            """<video src="login/one.mp4"></video>""",
            """<video src="one.mp4?token=private-marker"></video>""",
            """<html>会员专享$html</html>""",
            """<html><form></form>$html</html>""",
            """<html><iframe src="player"></iframe>$html</html>""",
            """<html><meta http-equiv="refresh" content="0">$html</html>""",
            html+" ".repeat(96*1024)
        )) {
            val scope = UzPlayerPage(site,emptyList(),{true}) { reply(document) }
            denied { scope.resolve(site,home,marker()) }
        }
    }

    @Test fun statusRedirectFramingAndRuleExclusionsAreNotNewPlayerRequests() {
        val headers = Headers.Builder().add("Content-Type","text/html")
        val responses = listOf(206,302,401,403,404,410,451,500).map { reply(status=it) } +
            listOf(reply(address=home+"other"),reply(headers=headers.add("Content-Range","bytes 0-1/3").build()),
                reply(headers=Headers.Builder().add("Content-Length","1").build()),
                reply(headers=Headers.Builder().add("Location",page).build()),
                reply(headers=Headers.Builder().add("Content-Type","application/json").build()))
        for (response in responses) {
            val scope = UzPlayerPage(site,emptyList(),{true}) { response }
            denied { scope.resolve(site,home,marker()) }
        }
        for (pattern in listOf("watch","part")) {
            var count = 0
            val scope = UzPlayerPage(site,listOf(SniffRule(exclude=listOf(pattern))),{true}) { count++; reply() }
            denied { scope.resolve(site,home,marker()) }
            assertEquals(if (pattern=="watch") 0 else 1,count)
        }
    }

    @Test fun revocationAndCancellationCannotPublishOrRepeatTheRead() {
        var active = false
        var calls = 0
        val scope = UzPlayerPage(site,emptyList(),{active}) { calls++; active=false; reply() }
        denied { scope.resolve(site,home,marker()) }
        assertEquals(0,calls)
        active = true
        denied { scope.resolve(site,home,marker()) }
        active = true
        denied { scope.resolve(site,home,marker()) }
        assertEquals(1,calls)
        val cancelled = UzPlayerPage(site,emptyList(),{true}) { throw CancellationException() }
        assertThrows(CancellationException::class.java) { runBlocking { cancelled.resolve(site,home,marker()) } }
        denied { cancelled.resolve(site,home,marker()) }
    }
}
