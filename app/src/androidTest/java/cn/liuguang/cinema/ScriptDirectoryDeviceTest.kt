package cn.liuguang.cinema

import android.content.ContextWrapper
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.catalog.*
import cn.liuguang.cinema.data.*
import java.io.File
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Pure fixture scripts. No remote executable, user file, or Internet service is required. */
class ScriptDirectoryDeviceTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = "https://example.org/sub/box.json"
    private suspend fun runScript(source:String,op:String,entry:String="spider.js",extra:String?=null):CatalogPage {
        val site=Site(root,"k","站点",3,"https://example.org/$entry",ext="中文")
        val value=if (op=="detail") "42" else "星空"
        val out=withContext(Dispatchers.IO) {
            withTimeout(15000) { ScriptSandbox.query(app,site,ScriptBundle(source,extra),CatalogRequest(op,value,2)) }
        }
        return CatalogCodec.parse(out,site.hash,2)
    }
    @Test fun legacyAndClassApis() = runBlocking {
        val legacy = """
            function __jsEvalReturn(){ return {
              init: cfg => { if(cfg.skey !== 'k') throw Error('bad key'); },
              home: () => JSON.stringify({class:[{type_name:'剧场',type_id:'m'}]}),
              homeVod: () => ({list:[{vod_id:'a',vod_name:'晨风'}]}),
              search: (s,quick,p) => ({page:p,pagecount:4,list:[{vod_id:'s',vod_name:s}]})
            }}
        """
        val home=runScript(legacy,"home")
        assertEquals("剧场",home.categories.single().name)
        assertEquals("晨风",home.films.single().name)
        val result=runScript(legacy,"search")
        assertEquals(2,result.page)
        assertEquals("星空",result.films.single().name)
        val modern = """
            import { Spider } from "catvod";
            export default class Test extends Spider {
              init(text){this.suffix=text;}
              async detailContent(ids) {
                 return {list:[{vod_id:ids[0],vod_name:'海面'+this.suffix,
                    vod_play_from:'蓝光',vod_play_url:'第一集${'$'}https://example.org/a.mp4#第二集${'$'}https://example.org/b.mp4'}]};
              }
            }
        """
        val film=runScript(modern,"detail").films.single()
        assertEquals("42",film.id)
        assertEquals("海面中文",film.name)
        assertEquals(2,film.lines.single().episodes.size)
    }
    @Test fun declarativeRuleAndSelectors() = runBlocking {
        val rule="""
            var rule={host:"https://example.org",class_name:"电影&剧场",class_url:"1&2",
              一级:"js:const item=pdfa('<ul><li><a href=\"/x\">晨风</a></li></ul>','ul&&li')[0];"+
               "setResult([{title:pdfh(item,'a&&Text'),url:pd(item,'a&&href',HOST)}])",
              二级:"js:VOD={vod_name:'晨风',vod_content:'简介'}"};
        """
        val home=runScript("var framework=1","home",extra=rule)
        assertEquals(2,home.categories.size)
        val film=runScript("var framework=1","category",extra=rule).films.single()
        assertEquals("晨风",film.name)
        assertEquals("https://example.org/x",film.id)
        assertEquals("42",runScript(rule,"detail").films.single().id)
    }
    @Test fun lineFileFromScriptReopensItsOwnWorkAfterBookmarkRestore() = runBlocking {
        val site = Site(root,"film","剧集",3,"https://example.org/script.js")
        val provider = """
            function __jsEvalReturn(){ return {
              search: key => ({list:[{vod_id:'folder',vod_name:key,vod_tag:'folder',vod_year:'2025'}]}),
              category: id => ({list:id==='folder'?[{vod_id:'file:opaque',vod_name:'播放线路',vod_tag:'file'}]:[]}),
              detail: id => ({list:id==='file:opaque'?[{vod_id:'canonical',vod_name:'风声',vod_year:'2025',
                vod_play_from:'剧场',vod_play_url:'正片\x24https://example.org/film.m3u8'}]:[]})
            }}
        """.trimIndent()
        suspend fun page(op: String,id: String,source: String = provider): CatalogPage {
            val raw = ScriptSandbox.query(app,site,ScriptBundle(source,null),CatalogRequest(op,id))
            return CatalogCodec.parse(raw,site.hash)
        }
        val parent = page("search","风声").films.single()
        val file = page("category",parent.id).films.single()
        val selected = DetailIdentity.selectFile(site,parent,file)
        val reply = page("detail",selected.id)
        val film = DetailIdentity.bind(reply,selected.id,selected,site).films.single()
        assertEquals("风声",film.name)
        assertEquals(file.id,film.id)
        assertEquals("https://example.org/film.m3u8",film.lines.single().episodes.single().url)
        val bookmark = requireNotNull(DetailIdentity.bookmark(JSONObject(film.bookmark().toString())))
        val reopened = DetailIdentity.bind(page("detail",bookmark.id),bookmark.id,bookmark,site)
        assertEquals(film,reopened.films.single())
        val changed = page("detail",bookmark.id,provider.replace("canonical","new-work"))
        assertTrue(runCatching { DetailIdentity.bind(changed,bookmark.id,bookmark,site) }.exceptionOrNull() is UserProblem)
    }

    @Test fun ruleFunctionsKeepScopeAndReturnFoldersAndStructuredLines() = runBlocking {
        val script = """
            const lead = "风";
            var rule = {host:"https://example.org",url:"/page/fypage",
              一级:async function() {
                await Promise.resolve();
                setResult([{title:lead+"景",url:"tree",vod_tag:"folder"},
                  {title:lead+"声",url:input,vod_year:"2026",vod_area:"中国",vod_actor:"肖宇",
                   vod_director:"张帆",type_name:"电影",vod_pic_slide:"https://example.org/wide.jpg",
                   vod_play_list:[{from:"直连",urls:[{name:"正片",url:"https://example.org/a.mp4"}]}]}])
              },二级:"*",lazy:async function(id) {
                await Promise.resolve();
                input={parse:0,url:HOST+"/live/"+id+".m3u8"};
              }};
        """
        val items = runScript(script,"category").films
        assertEquals("folder",items.first().vodTag)
        val film = items.last()
        assertEquals("https://example.org/page/2",film.id)
        assertEquals("2026",film.year)
        assertEquals("肖宇",film.actor)
        assertEquals("张帆",film.director)
        assertEquals("电影",film.genre)
        assertEquals("https://example.org/a.mp4",film.lines.single().episodes.single().url)
        val site = Site(root,"key","直播目录",3,"https://example.org/sub/rules.js")
        val response = ScriptSandbox.call(app,site,ScriptBundle(script,null),"player","23","播放",JSONObject())
        assertEquals("https://example.org/live/23.m3u8",JSONObject(response).text("url"))
    }

    @Test fun wildcardWithEmptyLazyUsesExplicitPageAndRequestsParsing() = runBlocking {
        val site = Site(root,"key","直播目录",3,"https://example.org/sub/rules.js")
        val script = ScriptBundle("""var rule={host:'https://example.org',二级:'*',lazy:''};""",null)
        val room = "https://example.org/live/42?room=a%2Bb#part"
        val response = ScriptSandbox.query(app,site,script,CatalogRequest("detail",room))
        val movie = CatalogCodec.parse(response,site.hash,fallbackId=room).films.single()
        assertEquals(room,movie.lines.single().episodes.single().url)
        val raw = ScriptSandbox.call(app,site,script,"player",room,"播放",JSONObject())
        assertEquals(1,JSONObject(raw).getInt("parse"))
        assertEquals(room,JSONObject(raw).text("url"))
        for (id in listOf("42","opaque:42","javascript:alert(1)","file:///private")) {
            val failure = runCatching { ScriptSandbox.query(app,site,script,CatalogRequest("detail",id)) }.exceptionOrNull()
            assertTrue(failure is UserProblem)
        }
    }

    @Test fun wildcardCanUseADeclaredNumericDetailTemplateWithoutInventingRoomPaths() = runBlocking {
        val site = Site(root,"key","直播目录",3,"https://example.org/rule.js")
        suspend fun fetch(id: String, template: String): String {
            val rule = "var rule={host:'https://example.org',二级:'*',lazy:'',detailUrl:" + JSONObject.quote(template) + "};"
            val raw = ScriptSandbox.query(app,site,ScriptBundle(rule,null),CatalogRequest("detail",id))
            return CatalogCodec.parse(raw,site.hash,fallbackId=id).films.single().lines.single().episodes.single().url
        }
        assertEquals("https://example.org/live/0042?lang=zh",fetch("0042","/live/fyid?lang=zh"))
        for ((id,template) in listOf("42" to "/homepage", "42" to "javascript:play(fyid)",
            "../room" to "/live/fyid", "file:///private" to "/live/fyid")) {
            assertTrue(runCatching { fetch(id,template) }.exceptionOrNull() is UserProblem)
        }
    }

    @Test fun filtersDefaultsAndPagingReachTheSameRuleFunction() = runBlocking {
        val site = Site(root,"key","分类",3,"https://example.org/rule.js")
        val bundle = ScriptBundle("""
            var rule={host:'https://example.org',url:'/feed/fyclass?fyfilter&start=((fypage-1)*30)',
                filter_def:{movies:{area:'east',sort:'latest'}},
                filter_url:"area={{fl.area}}&order={{fl.sort}}&year={{fl.year or '2026'}}",
                一级:function(){return [{title:MY_FL.area+'-'+MY_FL.sort,url:input}]}};
        """.trimIndent(),null)
        suspend fun list(page: Int, filters: Map<String,String>) = JSONObject(ScriptSandbox.query(app,site,
            bundle,CatalogRequest("category","movies",page,filters))).getJSONArray("list").getJSONObject(0)
        val defaults = list(1,emptyMap())
        assertEquals("east-latest",defaults.getString("vod_name"))
        assertEquals("https://example.org/feed/movies?area=east&order=latest&year=2026&start=0",defaults.getString("vod_id"))
        val selected = list(3,mapOf("area" to "west", "year" to "2020"))
        assertEquals("west-latest",selected.getString("vod_name"))
        assertEquals("https://example.org/feed/movies?area=west&order=latest&year=2020&start=60",selected.getString("vod_id"))
    }

    @Test fun wildcardDetailKeepsRoomIdentityAndLazyQualityRows() = runBlocking {
        val site = Site(root,"key","直播目录",3,"https://example.org/sub/rules.js")
        val room = "room:42#part\$1"
        val rule = """
            var rule={host:"https://example.org",二级:"*",
              lazy:"js:const part=encodeURIComponent(input); input={parse:0,url:[{name:'高清',url:'https://example.org/a.m3u8?id='+part},{name:'流畅',url:'https://example.org/b.m3u8?id='+part}]};"};
        """
        val response = ScriptSandbox.query(app,site,ScriptBundle(rule,null),CatalogRequest("detail",room))
        val page = CatalogCodec.parse(response,site.hash,fallbackId=room)
        val movie = page.films.single()
        assertEquals(room,movie.id)
        assertEquals(room,movie.lines.single().episodes.single().url)
        val raw = ScriptSandbox.call(app,site,ScriptBundle(rule,null),"player",room,movie.lines.single().name,JSONObject())
        val choices = EpisodeAddress.extract(site,Playback(movie),room,raw).choices
        assertEquals(2,choices.size)
        assertEquals("https://example.org/a.m3u8?id=room%3A42%23part%241",choices.first().url)
        assertEquals("https://example.org/b.m3u8?id=room%3A42%23part%241",choices.last().url)
    }

    @Test fun lazyInputAndExplicitMessagesDoNotFallBackToTheRoomPage() = runBlocking {
        val site = Site(root,"key","直播目录",3,"https://example.org/sub/rules.js")
        suspend fun lazyReply(code: String): JSONObject {
            val src = "var rule={host:'https://example.org',二级:'*',lazy:" + JSONObject.quote("js:$code") + "};"
            return JSONObject(ScriptSandbox.call(app,site,ScriptBundle(src,null),"player",
                "https://example.org/room/42","直播",JSONObject()))
        }
        val assigned = lazyReply("const host=HOST; input=host+'/live.m3u8';")
        assertEquals("https://example.org/live.m3u8",assigned.getString("url"))
        val vod = lazyReply("VOD = {url:HOST+'/vod.m3u8',parse:0};")
        assertEquals("https://example.org/vod.m3u8",vod.getString("url"))
        val denied = lazyReply("input = {type:'msg',msg:'请登录'};")
        assertEquals("请登录",denied.getString("msg"))
        assertFalse(denied.has("url"))
        val unsupported = "var rule={host:'https://example.org',二级:'*'};"
        assertTrue(runCatching {
            ScriptSandbox.query(app,site,ScriptBundle(unsupported,null),CatalogRequest("detail","room:42"))
        }.exceptionOrNull() is UserProblem)
    }

    @Test fun pythonWithPublicSpiderContract() = runBlocking {
        val code="""
            import json, base64, hashlib, uuid, os
            from base.spider import Spider
            class Spider(Spider):
                def init(self,extend=''):
                    assert hashlib.md5(b'abc').hexdigest() == '900150983cd24fb0d6963f7d28e17f72'
                    assert len(uuid.uuid4().hex) == 32
                    assert os.path.basename(__file__) == 'catalog.py'
                    self.note = extend
                def homeContent(self,filter):
                    return {'class':[{'type_name':'专辑','type_id':'p'}]}
                def homeVideoContent(self):
                    name = base64.b64decode(base64.b64encode('天际'.encode('utf-8'))).decode('utf-8')
                    return {'list':[{'vod_id':'42','vod_name':name}]}
                def detailContent(self,ids):
                    return json.dumps({'list':[{'vod_id':ids[0],'vod_name':self.note}]},ensure_ascii=False)
                def searchContent(self,key,quick):
                    return json.loads('{"list":[{"vod_id":"2","vod_name":"'+key+'"}]}')
        """.trimIndent()
        assertEquals("天际",runScript(code,"home","test.py").films.single().name)
        assertEquals("中文",runScript(code,"detail","test.py").films.single().name)
        assertEquals("星空",runScript(code,"search","test.py").films.single().name)
    }
    @Test fun networkIsBoundedAndLocalAccessDenied() = runBlocking {
        for (url in listOf("file:///etc/hosts","http://127.0.0.1/","http://192.168.1.1/","http://[::1]:80/")) {
            val failure=runCatching { runScript("function home(){return req('$url');}","home") }.exceptionOrNull()
            assertEquals("脚本只能读取公开网站的目录",failure?.message)
        }
        val method=runCatching { runScript("function home(){return req('https://example.org/',{method:'DELETE'});}","home") }.exceptionOrNull()
        assertTrue(method?.message.orEmpty().contains("目录以外"))
    }
    @Test fun boundedWaitAndRecovery() = runBlocking {
        val pipe=ParcelFileDescriptor.createReliablePipe()
        val waited = try {
            withTimeoutOrNull(450) { withContext(Dispatchers.IO) { DirectoryIo.receive(pipe[0]) } }
        } finally { pipe.forEach { it.close() } }
        assertNull(waited)
        val stop=withTimeoutOrNull(600) { runScript("function home(){while(true){}}","home") }
        assertNull(stop)
        assertEquals(0,runScript("function home(){return {list:[]}}","home").films.size)
    }

    @Test fun reviewReopenAndReplacement() = runBlocking {
        val scratch=File(app.cacheDir,"script-review-test")
        val context=object : ContextWrapper(app) { override fun getNoBackupFilesDir()=scratch }
        try {
            val catalog=Catalog(context,Vault(context))
            val json="""{"spider":"./global.jar","sites":[{"api":"./list.js","type":3,"key":"x"}]}"""
            val repo=catalog.import(root,json,"测试").entries.single()
            val site=repo.sites.single()
            val old=DirectoryRequest(catalog.pending(),site,false)
            val fresh=DirectoryRequest(catalog.pending(),site,false)
            val code="function home(){return {list:[{vod_id:'8',vod_name:'实际运行'}]}}".toByteArray()
            val hash=catalog.review(site,code,old)
            assertEquals(hash,catalog.review(site,code,fresh))
            old.closed=true
            catalog.discardStaging(old)
            assertFalse(catalog.authorized(site))
            catalog.trust(site,hash)
            catalog.discardStaging(fresh)
            assertEquals("实际运行",catalog.query(site,CatalogRequest("home")).films.single().name)
            val resumed=Catalog(context,Vault(context))
            resumed.load()
            assertTrue(resumed.authorized(resumed.sites().single()))
            val changed=catalog.import(root,json.replace("list.js","next.js")).entries.single()
            assertFalse(catalog.authorized(changed.sites.single()))
            assertFalse(catalog.authorized(site))
            assertFalse(File(scratch,"directories/$hash").isFile)
        } finally { scratch.deleteRecursively() }
    }

    @Test fun scriptOptionsUpgradeOnlyAnExistingGrantAndNeverReviveAfterClear() = runBlocking {
        check(BuildConfig.DEBUG)
        val scratch = java.nio.file.Files.createTempDirectory(app.cacheDir.toPath(),"script-options-").toFile()
        val context = object : ContextWrapper(app) { override fun getNoBackupFilesDir() = scratch }
        try {
            val store = Vault(context)
            val catalog = Catalog(context,store)
            try {
                val source = """{"sites":[{"key":"x","api":"./state.js","type":3}]}"""
                val repo = catalog.import(root,source,"测试").entries.single()
                val site = repo.sites.single()
                val code = """
                    import {load} from "assets://js/lib/cat.js";
                    function home(){
                      const title=load("<p>设置</p>")("p").text();
                      return {list:[{vod_name:title,vod_id:(local.get("quality")||"default")+"-"+!!local.get("token")}]}
                    }
                    function action(cmd){
                      if (cmd==="clear") local.clear(); else local.set("quality",cmd);
                    }
                """.trimIndent().toByteArray()
                val legacy = "script.local." + site.hash
                store.put(legacy,JSONObject().put("""["x","quality"]""","old").put("""["x","token"]""","test-only"))
                val sha = catalog.review(site,code)
                catalog.trust(site,sha)
                suspend fun read() = catalog.query(site,CatalogRequest("home"),reload=true).films.single().id
                // A new grant cannot inherit any legacy state.
                assertEquals("default-false",read())
                // Recreate an installed v1 grant in this disposable store only.
                store.put(DirectoryScriptState.key(site.componentId),null)
                assertEquals("old-false",read())
                val result = catalog.spiderAction(site,"clear")
                assertTrue(result.contains("核对"))
                assertEquals("default-false",read())
                catalog.spiderAction(site,"updated")
                assertEquals("updated-false",read())
                store.put("private",true)
                try {
                    assertEquals("default-false",read())
                    catalog.spiderAction(site,"hidden")
                } finally { store.put("private",null) }
                assertEquals("updated-false",read())
                catalog.revoke(site)
                catalog.trust(site,catalog.review(site,code))
                assertEquals("default-false",read())
            } finally {
                catalog.dispose()
                store.flush()
            }
        } finally { scratch.deleteRecursively() }
    }

    @Test fun binaryProxyReturnsMoreThanOneEvaluationWithoutRunningTheHandlerAgain() = runBlocking {
        val site = Site(root,"proxy","代理",3,"https://example.org/proxy.js")
        val script = ScriptBundle("""
            let calls=0;
            function handleProxy() {
              if (++calls!==1) throw new Error();
              const data=new Uint8Array(2*1024*1024+7);
              for (let i=0;i<data.length;i++) data[i]=(i*17+i%97)&255;
              return [206,"video/mp2t",data,{"X-Test":"proxy"}];
            }
        """.trimIndent(),null)
        var body: ByteArray? = null
        val raw = withTimeout(21000) {
            ScriptSandbox.call(app,site,script,"proxy","","",JSONObject(),payload={
                check(body==null)
                body=it
            })
        }
        val header = JSONObject(raw)
        assertEquals(206,header.getInt("status"))
        assertEquals("",header.getString("body"))
        assertEquals("proxy",header.getJSONObject("headers").getString("X-Test"))
        assertArrayEquals(ByteArray(2*1024*1024+7) { (it*17+it%97).toByte() },body)
    }
}
