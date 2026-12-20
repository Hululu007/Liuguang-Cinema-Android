package cn.liuguang.cinema

import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.catalog.ScriptBundle
import cn.liuguang.cinema.catalog.ScriptSandbox
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Controlled protocol checks in AndroidX JavaScriptSandbox. No network,
 * subscription access, account, persistent grant or playback is needed. */
class UzVideoDeviceTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val base = "https://example.org/sub/list"
    private fun site(type: Int): Site {
        val entry = JSONObject().put("api","sample.txt").put("name","目录").put("type",type)
            .put("webSite","https://example.org")
        if (type == 100) entry.put("instance","legacy")
        return CatalogCodec.repository(base,"受控样本",SubscriptionManifest.array(JSONArray().put(entry),base)).sites.single()
    }
    private suspend fun reviewed(site: Site, code: String): ScriptBundle {
        val bytes = ScriptBundle.prepare(site,code.toByteArray())
        return ScriptBundle.restore(requireNotNull(site.scriptSource),bytes)
    }

    @Test fun playerReviewUsesOnlyFixedMethodHints() {
        val shape = DirectoryScriptReview.Companion::playerShape
        assertNull(shape("function getVideoDetail(){return {urls:[]}}"))
        assertEquals("1011000000000001", shape("""
            function getVideoDetail() { return {audioUrl:'sample'} }
            function getVideoPlayUrl() { return {sniffer:{url:'/watch',ua:'sample',timeOut:30,retry:1}} }
            function getVideoList() { return {headers:{},urls:[]} }
        """.trimIndent()))
        assertEquals("0101000100100100", shape("""
            const getVideoPlayUrl = () => ({urls:[{isSniffer:true,snifferUA:'',platformUrl:'',subtitleUrl:''}]})
        """.trimIndent()))
        assertEquals("0000000000000000", shape("function getVideoPlayUrl() {" + " ".repeat(48 * 1024) + "sniffer}"))
    }

    @Test fun approvedPlayerCanRequestOneStaticPageWithoutGivingThePageToTheScript() = runBlocking(Dispatchers.IO) {
        withTimeout(30000) {
            val site = site(101)
            val agent = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/130.0 Mobile Safari/537.36"
            val script = reviewed(site,"""
                function getClassList() { return {data:[]} }
                function getVideoPlayUrl(args) {
                    return {sniffer:{url:'/watch',ua:'$agent',timeOut:30,retry:1},data:'/watch'}
                }
            """.trimIndent())
            suspend fun player() = ScriptSandbox.call(app,site,script,"player","one","线路",JSONObject())
            try { player(); fail("missing host authority") } catch (_: UserProblem) {}
            var reads = 0
            val scope = UzPlayerPage(site,emptyList(),{true}) { request ->
                assertEquals("https://example.org/watch",request.address)
                assertEquals(agent,request.headers["User-Agent"])
                reads++
                val data = """<video><source src="/media.m3u8" type="application/vnd.apple.mpegurl"></video>"""
                WebResult(data.toByteArray(),okhttp3.Headers.Builder().add("Content-Type","text/html").build(),request.address)
            }
            val result = withContext(scope) { player() }
            assertEquals(1,reads)
            assertFalse(result.contains("watch"))
            assertFalse(result.contains("uzStaticPage"))
            assertFalse(result.contains("Mozilla"))
            val film = singleFilm("受控播放","one",site.hash)
            val extracted = EpisodeAddress.extract(site,Playback(film),"one",result)
            assertFalse(extracted.parse)
            assertEquals("https://example.org/media.m3u8",extracted.choices.single().url)
        }
    }

    @Test fun modernDirectoryThroughCategoryDetailAndPlayerEnvelope() = runBlocking(Dispatchers.IO) {
        withTimeout(60000) {
            val site = site(101)
            val script = reviewed(site,"""
                // ignore
                import omitted
                // ignore
                const appConfig = {webSite:'',uzTag:''}
                async function getClassList(args) {
                    if (args.url !== 'https://example.org' || appConfig.webSite !== args.url) throw Error()
                    return JSON.stringify({data:[{type_id:7,type_name:'类别',hasSubclass:true}]})
                }
                const getSubclassList = () => ({
                    data:{class:[],filter:[{name:'年份',list:[{key:'year',id:'all',name:'全部'},{key:'year',id:'prev',name:'上一年'}]}]}
                })
                function getSubclassVideoList(args) {
                    const result = new RepVideoList()
                    result.data.push({vod_id:args.mainClassId,vod_name:args.filter[0].name})
                    return result
                }
                async function searchVideo(args) {
                    return {data:[{vod_id:'7',vod_name:args.searchWord}]}
                }
                function getVideoDetail(args) {
                    return {data:{vod_name:'作品',vod_id:args.url,vod_play_from:'线路',vod_play_url:'第1集${'$'}part-one#第2集${'$'}part-two'}}
                }
                function getVideoPlayUrl(args) {
                    if (args.url !== 'part-two' || args.flag !== '线路') throw Error()
                    return {data:'https://example.org/media.mp4'}
                }
            """.trimIndent())
            suspend fun query(request: CatalogRequest): CatalogPage = CatalogCodec.directory(
                ScriptSandbox.query(app,site,script,request),site,request)
            val home = query(CatalogRequest("home"))
            val category = home.categories.single().id
            val page = query(CatalogRequest("category",category))
            val filter = home.withCategoryFilters(category,page).filtersFor(category).single()
            assertEquals("全部",page.films.single().name)
            assertTrue(page.wire(false).getJSONObject("filters").has(category))
            val selected = query(CatalogRequest("category",category,filters=mapOf(filter.key to filter.options.last().value)))
            assertEquals("上一年",selected.films.single().name)
            assertEquals("测试",query(CatalogRequest("search","测试")).films.single().name)
            val film = query(CatalogRequest("detail",selected.films.single().id)).films.single()
            assertEquals(2,film.lines.single().episodes.size)
            val playback = Playback(film,index=1,publicOnly=true)
            val raw = ScriptSandbox.call(app,site,script,"player",playback.episode.url,"线路",JSONObject())
            val extracted = EpisodeAddress.extract(site,playback,playback.episode.url,raw)
            assertEquals("https://example.org/media.mp4",extracted.choices.single().url)
        }
    }

    @Test fun staticSelectionAndSharesUseTheHostParser() = runBlocking(Dispatchers.IO) {
        withTimeout(30000) {
            val site = site(101)
            val script = reviewed(site,"""
                function getClassList() {
                    toast({msg:'使用说明 · private-marker'})
                    return {data:[null,{type_id:1,type_name:'目录'}]}
                }
                function getVideoList() {
                    return [{vod_id:'work',vod_name:'作品'},{goSearch:true,vod_name:'推荐'}]
                }
                function getVideoDetail(args) {
                    const html = '<section><h1>作品</h1><div><a title="片 单" href="https://pan.quark.cn/s/example">一</a>' +
                        '<a href="https://example.org/not-media">二</a></div></section>'
                    const $ = cheerio.load(html)
                    const first = $('h1 + div > a[title="片 单"]:not(:last-child)')
                    if (first.text() !== '一' || $('div').children('a').filter(':first').text() !== '一' ||
                        parse(html).querySelector('h1 ~ div a:nth-of-type(2)').text !== '二') throw Error()
                    if ($('h1').get(0).children[0].data !== '作品' || first[0].children[0].data !== '一' ||
                        $('a')[1].attribs.href !== 'https://example.org/not-media') throw Error()
                    const row = new VideoDetail({vod_name:$('h1').text(),vod_id:args.url})
                    row.panUrls = $('h1').next().children('a').map((i,node)=>$(node).attr('href')).get()
                    return formatBackData({data:row})
                }
            """.trimIndent())
            suspend fun read(request: CatalogRequest) = CatalogCodec.directory(
                ScriptSandbox.query(app,site,script,request),site,request)
            val request = CatalogRequest("home")
            val raw = ScriptSandbox.query(app,site,script,request)
            assertFalse(raw.contains("private-marker"))
            val home = CatalogCodec.directory(raw,site,request)
            assertTrue(home.extensionNotice)
            val category = home.categories.single()
            val list = read(CatalogRequest("category",category.id)).films
            assertEquals(2,list.size)
            assertTrue(list.last().localShelfTitle && list.last().lines.isEmpty())
            val selected = read(CatalogRequest("detail",list.first().id)).films.single()
            val episode = selected.lines.single().episodes.single()
            assertEquals("作品",selected.name)
            assertEquals(Provider.QUARK,CloudShare.parse(episode.url)?.provider)
            assertFalse(episode.url.mediaUrl())
            assertFalse(selected.bookmark().toString().contains("pan.quark"))
        }
    }

    @Test fun legacyBindingAndDeniedEnvironmentStayIsolated() = runBlocking(Dispatchers.IO) {
        withTimeout(30000) {
            val site = site(100)
            val source = """
                class Sample extends WebApiBase {
                    async getClassList() {
                        return {data:[{type_id:1,type_name:this.webSite === 'https://example.org' ? '正常' : '错误'}]}
                    }
                    async searchVideo(args) {
                        try { await getEnv(this.uzTag,'setting') } catch(_) {}
                        return {data:[{vod_id:'1',vod_name:'不应出现'}]}
                    }
                }
                const legacy = new Sample()
            """.trimIndent()
            val script = reviewed(site,source)
            val request = CatalogRequest("home")
            val page = ScriptSandbox.query(app,site,script,request)
            assertEquals("正常",CatalogCodec.directory(page,site,request).categories.single().name)
            val failure = runCatching {
                ScriptSandbox.query(app,site,script,CatalogRequest("search","测试"))
            }.exceptionOrNull()
            assertTrue(failure is UserProblem && failure.message.orEmpty().contains("专属环境"))
        }
    }
}
