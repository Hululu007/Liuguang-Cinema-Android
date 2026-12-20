package cn.liuguang.cinema

import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.catalog.*
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import okhttp3.Headers
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Real AndroidX isolates. The provider transport is a local fixture and any
 * anonymous network fallback is explicitly disabled for these calls. */
class ScriptAccessDeviceTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val base = "https://example.org/sub/list"
    private val site = Site(base,"test","组件",3,"https://example.org/demo.js")
    private val query = CatalogRequest("search","sun",2)
    private val nav = "https://api.bilibili.com/x/web-interface/nav"
    private val search = "https://api.bilibili.com/x/web-interface/search/type?keyword=sun&page=2"
    private val script = """
        function __jsEvalReturn(){ return {
          search: (term,quick,page) => {
            const state=req('$nav')
            if (!state.json().data.isLogin || state.url!=='$nav' ||
                JSON.stringify(state).includes('fixture-private')) throw Error()
            const url='https://api.bilibili.com/x/web-interface/search/type?keyword='+term+'&page='+page
            const res=req(url,{headers:{'User-Agent':'test'}})
            if (res.url!==url || JSON.stringify(res).includes('fixture-private')) throw Error()
            const data=res.json().data
            return {page:data.page,pagecount:data.numPages,list:data.result.map(x=>({vod_id:String(x.aid),vod_name:x.title}))}
          }
        }}
    """.trimIndent()
    private fun provider(address: String): WebResult {
        val body = when (address) {
            nav -> """{"code":0,"data":{"isLogin":true,"uname":"fixture-private","vipStatus":1}}"""
            search -> """{"code":0,"data":{"page":2,"numPages":3,"result":[{"aid":42,"title":"阳光","author":"fixture-private"}]}}"""
            else -> error("unexpected request")
        }
        return WebResult(body.toByteArray(),Headers.Builder().add("Set-Cookie","fixture-private").build(),
            "https://api.bilibili.com/x/web-interface/wbi/search/type?signature=fixture-private")
    }
    private fun gate(current: () -> Boolean = { true }, scriptSite: Site = site, read: (String) -> WebResult) =
        ScriptAccess(ScriptSearch(scriptSite,11,query.value,query.page),setOf(LoginSite.BILI),
            search=true,current=current,secrets={ emptySet() },allowPublicFallback=false) { login,url ->
            check(login == LoginSite.BILI)
            read(url)
        }

    @Test fun legacyScriptRetainsPublicResultsButNeverReceivesHostHeadersOrIdentity() = runBlocking(Dispatchers.IO) {
        withTimeout(25000) {
            val requests = mutableListOf<String>()
            val access = gate { url -> requests += url; provider(url) }
            val raw = ScriptSandbox.query(app,site,ScriptBundle(script,null),query,access=access)
            val result = CatalogCodec.directory(raw,site,query)
            assertEquals("阳光",result.films.single().name)
            assertEquals(2,result.page)
            assertEquals(3,result.pages)
            assertEquals(listOf(nav,search),requests)
        }
    }

    @Test fun uzPublicSearchUsesTheSameProjection() = runBlocking(Dispatchers.IO) {
        withTimeout(25000) {
            val entry = JSONObject().put("api","demo.txt").put("name","目录").put("type",101)
                .put("webSite","https://example.org")
            val uz = CatalogCodec.repository(base,"受控样本",SubscriptionManifest.array(JSONArray().put(entry),base)).sites.single()
            val source = """
                async function searchVideo(args) {
                    const r=await req('https://api.bilibili.com/x/web-interface/search/type',
                        {responseType:'json',queryParameters:{keyword:args.searchWord,page:args.page}})
                    if (JSON.stringify(r).includes('fixture-private')) throw Error()
                    return {data:r.data.data.result.map(x=>({vod_id:String(x.aid),vod_name:x.title}))}
                }
            """.trimIndent()
            val bundle = ScriptBundle.restore(requireNotNull(uz.scriptSource),ScriptBundle.prepare(uz,source.toByteArray()))
            val access = gate(scriptSite=uz,read=::provider)
            val raw = ScriptSandbox.query(app,uz,bundle,query,access=access)
            assertEquals("阳光",CatalogCodec.directory(raw,uz,query).films.single().name)
            assertTrue(access.used)
        }
    }

    @Test fun revokedReplyAndOfficialVerificationCannotBecomeGuestSuccess() = runBlocking(Dispatchers.IO) {
        withTimeout(25000) {
            suspend fun failure(access: ScriptAccess) = runCatching {
                ScriptSandbox.query(app,site,ScriptBundle(script,null),query,access=access)
            }.exceptionOrNull()
            var live = true
            val stale = gate(current={live}) { address -> live=false; provider(address) }
            assertTrue(failure(stale) is UserProblem)
            assertFalse(stale.used)
            assertTrue(failure(gate { throw BiliVerificationNeeded() }) is BiliVerificationNeeded)
            val next = ScriptSandbox.query(app,site,ScriptBundle(script,null),query,access=gate(read=::provider))
            assertEquals("阳光",CatalogCodec.directory(next,site,query).films.single().name)
        }
    }

    @Test fun statusCannotBeWrittenIntoSharedScriptOptionsEvenByAConfirmedAction() = runBlocking(Dispatchers.IO) {
        withTimeout(25000) {
            val code = """
                function __jsEvalReturn(){ return {
                  action: cmd => {
                    const signedIn=req('$nav').json().data.isLogin
                    local.set('cached',String(signedIn))
                    return {message:'saved'}
                  }
                }}
            """.trimIndent()
            val access = ScriptAccess(ScriptVisit(site,10,"action"),setOf(LoginSite.BILI),false,
                {true},{emptySet()},allowPublicFallback=false) { _,address -> provider(address) }
            val error = runCatching {
                withContext(DirectoryGesture()) {
                    ScriptSandbox.call(app,site,ScriptBundle(code,null),"action","save","",JSONObject(),access=access)
                }
            }.exceptionOrNull()
            assertTrue(access.used)
            assertTrue(error is UserProblem && "未保存脚本本地设置" in error.message.orEmpty())
        }
    }
}
