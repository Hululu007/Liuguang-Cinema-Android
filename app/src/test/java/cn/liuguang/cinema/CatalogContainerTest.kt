package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.DirectoryHome
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.ui.SpiderActionParser
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CatalogContainerTest {
    private val site = Site("https://example.org","catalog","目录",3,"csp_Test")

    @Test fun encodedSearchAndDetailUseKnownFieldsAndKeepIdentity() {
        val match = JSONObject().put("vod_id","7").put("vod_name","作品")
            .put("vod_content","{\"type\":\"menu\",\"action\":\"wrong\"}")
        val result = JSONObject().put("search_list",JSONArray().put(match).toString()).put("page",2)
        val doc = JSONObject().put("total",18).put("limit",5).put("data",result.toString())
        val raw = doc.toString()
        assertEquals(raw,DirectoryHome.merge(raw) { error("second request") })
        val page = CatalogCodec.parse(raw,site.hash)
        assertEquals(2,page.page)
        assertEquals(4,page.pages)
        assertEquals("7",page.films.single().id)
        assertNull(catalogPresentation(raw))
        val playlist = JSONArray().put(JSONObject().put("from","站内").put("episodes",JSONArray().put("ep-1")))
        val detail = JSONObject().put("result",JSONObject().put("vod",match.toString())
            .put("vod_play_list",playlist.toString()).toString())
        val film = CatalogCodec.parse(detail.toString(),site.hash,fallbackId="other").films.single()
        assertEquals("7",film.id)
        assertEquals("ep-1",film.lines.single().episodes.single().url)
    }

    @Test fun emptyListsDenialsAndBoundsRemainAuthoritative() {
        val extra = JSONObject().put("list",JSONArray().put(JSONObject().put("id","7").put("name","电影")))
        val empty = JSONObject().put("list",JSONArray()).put("data",extra.toString())
        assertTrue(CatalogCodec.parse(empty.toString(),site.hash).films.isEmpty())
        val rejected = JSONObject().put("data",JSONObject(extra.toString()).put("code",403).toString()).toString()
        assertEquals(rejected,DirectoryHome.merge(rejected) { error("denial must not retry") })
        assertThrows(UserProblem::class.java) { CatalogCodec.parse(rejected,site.hash) }
        val overflow = (1..5).fold(extra) { result,_ -> JSONObject().put("result",result.toString()) }
        val big = JSONObject().put("data",extra.put("pad","x".repeat(512*1024)).toString())
        for (raw in listOf(overflow,big,JSONObject().put("data","{}{}"),JSONObject().put("msg",extra.toString())))
            assertThrows(UserProblem::class.java) { CatalogCodec.parse(raw.toString(),site.hash) }
    }

    @Test fun flatFiltersAreBoundToOnlyTheRequestedCategory() {
        val groups = JSONArray("""[{"key":"year","name":"年份","value":[
            {"n":"全部","v":""},{"name":"今年","value":2026},{"n":"自选","v":"{\"k\":\"v\"}"}]}]""")
        val doc = JSONObject().put("data",JSONObject().put("list",JSONArray()).put("filters",groups.toString()))
        val category = "tab:own"
        fun page(request: CatalogRequest) = CatalogCodec.directory(doc.toString(),site,request)
        val answer = page(CatalogRequest("category",category))
        val options = answer.filtersFor(category).single().options
        assertEquals(listOf("","2026","{\"k\":\"v\"}"),options.map { it.value })
        assertTrue(answer.filtersFor("other").isEmpty())
        assertEquals(options,CatalogCodec.parse(doc.toString(),site.hash,category=category)
            .filtersFor(category).single().options)
        for (op in listOf("home","search","detail")) assertNull(page(CatalogRequest(op,category)).filters)
        val data = doc.getJSONObject("data")
        data.put("filters",groups.put(groups.getJSONObject(0)))
        assertNull(page(CatalogRequest("category",category)).filters)
        data.put("filters",JSONArray())
        assertTrue(answer.withCategoryFilters(category,page(CatalogRequest("category",category)))
            .filtersFor(category).isEmpty())
    }

    @Test fun embeddedDialogsDoNotTriggerAdditionalRequests() {
        val views = listOf(
            """{"type":"menu","options":[{"name":"设置","action":"open"}]}""" to "menu",
            """{"type":"input","actionId":"save","fields":[{"id":"mode","name":"模式"}]}""" to "input",
            """{"type":"qr","qrcodeContent":"fixture"}""" to "qrcode")
        for ((view,expected) in views) {
            val doc = JSONObject().put("data",JSONObject().put("result",view).toString()).put("code",200)
            val raw = doc.toString()
            assertEquals(raw,DirectoryHome.merge(raw) { error("unexpected homeVideoContent") })
            val payload = requireNotNull(catalogPresentation(raw))
            assertEquals(expected,SpiderActionParser.parse(payload).type)
            assertFalse(JSONObject(payload).has("code"))
        }
    }

    @Test fun metadataMovieAndStatusCannotBecomeCommands() {
        val form = JSONObject("""{"type":"menu","options":[{"name":"设置","action":"open"}]}""")
        val doc = JSONObject().put("data",form)
        val siblings = JSONObject(doc.toString()).put("result",form)
        val media = JSONObject(doc.toString()).put("vod_name","电影")
        val action = JSONObject().put("actionId","hidden").put("poll","bad")
        val status = JSONObject(action.toString()).put("msg","扫码登录成功")
        for (test in listOf(siblings,media,JSONObject(doc.toString()).put("code",403),
            JSONObject(doc.toString()).put("list",JSONArray()),
            JSONObject().put("data",action),JSONObject().put("data",status),
            JSONObject().put("data",JSONObject(form.toString()).put("vod_id","8")),
            JSONObject().put("data",JSONObject(form.toString()).put("url","/media")),
            JSONObject().put("data",JSONObject(form.toString()).put("code",403))))
            assertNull(catalogPresentation(test.toString()))
        val prompt = JSONObject().put("data",action.put("msg","请先登录")).toString()
        val payload = JSONObject(requireNotNull(catalogPresentation(prompt)))
        assertEquals("msg",payload.getString("type"))
        assertEquals("请先登录",payload.getString("msg"))
        assertEquals(2,payload.length())
    }
}
