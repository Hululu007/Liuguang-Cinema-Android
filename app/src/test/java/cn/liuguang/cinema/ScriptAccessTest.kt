package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.*
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import okhttp3.Headers
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ScriptAccessTest {
    private val site = Site("https://repo.example.org","test","脚本",3,"https://repo.example.org/a.js")
    private val intent = ScriptSearch(site,17,"月光",2)
    private val search = "https://api.bilibili.com/x/web-interface/search/type?keyword=%E6%9C%88%E5%85%89&page=2"
    private val nav = "https://api.bilibili.com/x/web-interface/nav"
    private val quark = "https://pan.quark.cn/account/info"
    private val uc = "https://pc-api.uc.cn/1/clouddrive/member?pr=UCBrowser&fr=pc"
    private val baidu = "https://pan.baidu.com/rest/2.0/xpan/nas?method=uinfo"
    private val ok = """{"code":0,"data":{"isLogin":true,"mid":345671234,"uname":"private-name","vipStatus":1}}"""
    private fun raw(doc: String) = WebResult(doc.toByteArray(),Headers.Builder()
        .add("Set-Cookie","session=private-cookie").add("Location","https://private.example.org").build(),
        "https://api.bilibili.com/x/web-interface/wbi/search/type?proof=private-query")
    private fun access(permit: ScriptIntent = intent, logins: Set<LoginSite> = setOf(LoginSite.BILI), search: Boolean = true,
                       valid: () -> Boolean = { true }, request: suspend (LoginSite,String) -> WebResult = { _,_ -> raw(ok) }) =
        ScriptAccess(permit,logins,search,valid,{ setOf("known-secret") },exchange=request)
    private suspend fun ScriptAccess.get(url: String) = reply(url,"GET",JSONObject(),null,0)

    @Test fun onlyTheLocalGestureAndExactOriginalSessionCanDelegate() {
        fun matches(selected: Site = site, revision: Long = 17, op: String = "search",
                    value: String = "月光", page: Int = 2, privateMode: Boolean = false, linked: Boolean = false) =
            intent.matches(selected,revision,op,value,page,false,linked,privateMode)
        assertTrue(matches())
        assertFalse(matches(site.copy()))
        assertFalse(matches(revision=18))
        assertFalse(matches(value="月"))
        assertFalse(matches(page=1))
        assertFalse(matches(op="category"))
        assertFalse(matches(privateMode=true))
        assertFalse(matches(linked=true))
        val peer = site.copy(fromPeer=true)
        assertFalse(ScriptSearch(peer,17,"月光",2).matches(peer,17,"search","月光",2,false,false,false))
        val home = ScriptVisit(site,17,"home")
        assertTrue(home.matches(site,17,"home","",1,false,false,false))
        assertFalse(home.matches(site,17,"home","",1,true,true,false))
        assertFalse(home.matches(site,17,"home","",2,false,false,false))
        val action = ScriptVisit(site,17,"action")
        assertTrue(action.matches(site,17,"action","command",1,true,false,false))
        assertFalse(action.matches(site,17,"action","command",1,false,false,false))
        assertFalse(action.matches(site,17,"action","command",1,true,true,false))
        assertFalse(action.matches(site,17,"player","command",1,true,false,false))
    }

    @Test fun ownAuthenticationOtherServicesPlayerWritesAndLookalikesRemainGuest() = runBlocking {
        val gate = access { _,_ -> error("unexpected delegation") }
        for (url in listOf(quark,uc,baidu,search.replace("page=2","page=1"),search+"&page=2",
            search.replace("%89","%88"),search+"&csrf=own",search+"&access_token=own",search+"&w_rid=own",
            search+"&order=other",search+"&search_type=bili_user",nav+"?cookie=own",nav+"#fragment",
            nav.replace("https:","http:"),nav.replace(".com/",".com:8443/"),nav.replace(".com/",".com.example.org/"),
            "https://api.bilibili.com/x/player/playurl?cid=12","https://api.bilibili.com/x/web-interface/history/cursor")) {
            assertNull(gate.get(url))
        }
        for (key in listOf("cOOkie","Authorization","X-Private-Token","Proxy-Authorization","user-agent\rCookie")) {
            assertNull(gate.reply(search,"GET",JSONObject().put(key,"own"),null,0))
        }
        assertNull(gate.reply(nav,"GET",JSONObject().put("Referer","https://example.org/?token=own"),null,0))
        assertNull(gate.reply(nav,"GET",null,null,0))
        assertNull(gate.reply(search,"GET",JSONObject(),byteArrayOf(1),0))
        assertNull(gate.reply(search,"GET",JSONObject(),null,1))
        assertNull(gate.reply(search,"POST",JSONObject(),null,0))
        assertNull(gate.reply(search,"HEAD",JSONObject(),null,0))
        assertFalse(gate.used)
        assertNull(access(search=false).get(search))
        assertNull(access(ScriptVisit(site,17,"home")).get(search))
        assertNull(access(logins=emptySet()).get(nav))
    }

    @Test fun fourServicesExposeStatusOnlyAndReuseOneReplyForARepeatedEndpoint() = runBlocking {
        var calls = 0
        val gate = access(logins=setOf(LoginSite.BILI,LoginSite.QUARK,LoginSite.UC,LoginSite.BAIDU)) { login,_ ->
            calls++
            raw(when(login) {
                LoginSite.BILI -> ok
                LoginSite.QUARK -> """{"code":0,"data":{"uid":"private-number","member_type":1}}"""
                LoginSite.UC -> """{"status":200,"result":{"user_id":345671234,"member_level":2,"nickname":"private-name"}}"""
                LoginSite.BAIDU -> """{"errno":0,"data":{"uk":345671234,"name":"private-name"}}"""
                else -> error("wrong login")
            })
        }
        for (url in listOf(nav,nav+"?_=100",quark,uc,baidu)) {
            val reply = requireNotNull(gate.get(url))
            assertEquals(url,reply.url)
            assertEquals(setOf("Content-Type"),reply.headers.names())
            val doc = JSONObject(reply.text())
            assertEquals(2,doc.length())
            assertEquals(1,doc.getJSONObject("data").length())
            assertEquals(true,doc.getJSONObject("data").getBoolean("isLogin"))
            assertFalse("private" in reply.text())
            assertFalse("345671234" in reply.text())
        }
        assertEquals(4,calls)
        assertTrue(gate.used)
    }

    @Test fun missingOrRejectedProfileIsNeverAConfirmedLogin() {
        for (doc in listOf("""{"status":200,"data":{"member_type":1}}""",
            """{"status":200,"code":"wrong","data":{"uid":"private"}}""",
            """{"status":200,"data":{"uid":"-1"}}""",
            """{"status":200,"data":{"uid":"private","isLogin":false}}""")) {
            val response = ScriptReply.project(LoginSite.UC,false,raw(doc),uc,emptySet())
            assertFalse(JSONObject(response.text()).getJSONObject("data").getBoolean("isLogin"))
        }
        for (doc in listOf("""{"code":-101,"data":{"isLogin":true}}""","""{"code":0,"data":{"mid":42}}""",
            """{"code":0,"data":{"isLogin":"true"}}""","""{"data":{"isLogin":true}}""")) {
            val response = ScriptReply.project(LoginSite.BILI,false,raw(doc),nav,emptySet())
            assertFalse(JSONObject(response.text()).getJSONObject("data").getBoolean("isLogin"))
        }
        val denied = ScriptReply.project(LoginSite.BILI,true,raw("""{"code":-403,"data":{"result":[{"aid":1,"title":"private"}]}}"""),search,emptySet())
        assertEquals(-403,JSONObject(denied.text()).getInt("code"))
        assertFalse("data" in denied.text())
    }

    @Test fun searchProjectsOnlyPublicFilmRowsWithoutIdentityHeadersOrSignedTargets() = runBlocking {
        val gate = access { _,_ -> raw("""
            {"code":0,"message":"private","data":{"page":2,"numPages":8,"mid":99,"result":[
              {"result_type":"bili_user","data":[{"aid":23,"title":"private-name"}]},
              {"result_type":"video","data":[
                {"type":"video","title":"月光","aid":65,"bvid":"BV1234567890","author":"private-name",
                 "pic":"//i0.hdslb.com/bfs/cover.jpg","cover":"https://i1.hdslb.com/a?token=private",
                 "description":"private-name","duration":"02:15","url":"https://private.example.org/play","mid":99},
                {"aid":12,"title":"known-secret"},
                {"aid":13,"title":"lg_site=private"},
                {"aid":14,"title":"SESSDATA=private"},
                {"type":"bili_user","aid":15,"title":"private-name"},
                {"aid":16,"title":"https://private.example.org/"},
                {"title":"private-name"}
              ]}
            ]}}
        """) }
        val reply = requireNotNull(gate.get(search))
        assertEquals(search,reply.url)
        assertEquals(setOf("Content-Type"),reply.headers.names())
        val data = JSONObject(reply.text()).getJSONObject("data")
        assertEquals(2,data.getInt("page"))
        assertEquals(8,data.getInt("numPages"))
        val group = data.objects("result").single()
        val item = group.objects("data").single()
        assertEquals(65,item.getInt("aid"))
        assertEquals("月光",item.text("title"))
        assertEquals("//i0.hdslb.com/bfs/cover.jpg",item.text("pic"))
        for (forbidden in listOf("private","known-secret","mid","cookie","lg_site","SESSDATA","token","author"))
            assertFalse(forbidden in reply.text())
    }

    @Test fun changedAuthorizationCancelsNewCachedInFlightAndChallengeReplies() = runBlocking {
        var live = true
        var count = 0
        val gate = access(valid={live}) { _,_ -> count++; raw(ok) }
        requireNotNull(gate.get(nav))
        live = false
        assertTrue(runCatching { gate.get(nav) }.exceptionOrNull() is UserProblem)
        assertTrue(runCatching { gate.get(search) }.exceptionOrNull() is UserProblem)
        assertEquals(1,count)
        for (challenge in listOf(false,true)) {
            live = true
            val delayed = access(valid={live}) { _,_ ->
                live = false
                if (challenge) throw BiliVerificationNeeded()
                raw(ok)
            }
            val expired = runCatching { delayed.get(nav) }.exceptionOrNull()
            assertTrue(expired is UserProblem && expired !is BiliVerificationNeeded)
            assertFalse(delayed.used)
        }
        val current = access { _,_ -> throw BiliVerificationNeeded() }
        assertTrue(runCatching { current.get(nav) }.exceptionOrNull() is BiliVerificationNeeded)
    }

    @Test fun publicPageSizeAndExposureAreBounded() = runBlocking {
        var count = 0
        val entries = JSONArray()
        repeat(120) { entries.put(JSONObject().put("aid",it+1).put("title","月光")) }
        val gate = access { _,_ ->
            count++
            raw(JSONObject().put("code",0).put("data",JSONObject().put("result",entries)).toString())
        }
        val reply = requireNotNull(gate.get(search))
        assertEquals(96,JSONObject(reply.text()).getJSONObject("data").getJSONArray("result").length())
        for (i in 1..25) assertNotNull(gate.get(search+"&_=$i"))
        assertEquals(1,count)
        for (i in 1..4) gate.get(search+"&duration=$i")
        assertEquals(4,count)
    }

    @Test fun aggregateSearchCannotAskForOtherKindsAndAnonymousFallbackCanBeDisabled() = runBlocking {
        val all = search.replace("/search/type","/wbi/search/all/v2")
        val gate = access()
        assertNotNull(gate.get(all))
        assertNull(gate.get(all+"&search_type=bili_user"))
        val restricted = ScriptAccess(intent,setOf(LoginSite.BILI),true,{true},{emptySet()},
            allowPublicFallback=false) { _,_ -> error("unexpected official call") }
        assertTrue(runCatching { restricted.get("https://example.org/") }.exceptionOrNull() is UserProblem)
        assertFalse(restricted.used)
    }
}
