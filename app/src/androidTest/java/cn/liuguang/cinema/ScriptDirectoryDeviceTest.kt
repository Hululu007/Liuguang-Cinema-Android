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
}
