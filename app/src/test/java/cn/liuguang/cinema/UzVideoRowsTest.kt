package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.link.LinkedBrowse
import cn.liuguang.cinema.link.LinkedPlayback
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class UzVideoRowsTest {
    private val site = Site("repo","uz","测试",3,UzVideoSource.API,ext=JSONObject()
        .put("uzType",101).put("script","https://example.org/provider.js").put("webSite","https://example.org"))
    private val category = CatalogRequest("category","uz.c:0")
    private val detail = CatalogRequest("detail","work")
    private val title = """{"list":[{"uzGoSearch":true,"vod_name":"星空"}]}"""
    private fun page(vararg values: String): String {
        val row = JSONObject().put("vod_id","work").put("vod_name","作品").put("uzPanUrls",JSONArray(values.toList()))
        return JSONObject().put("list",JSONArray().put(row)).toString()
    }
    private fun rejected(call: () -> Unit) {
        try { call(); fail("Unexpected UZ row") } catch (_: UserProblem) { }
    }

    @Test fun advisoryStaysOnLocalSuccessfulPagesAndNeverCarriesScriptText() {
        val response = """{"uzNotice":true,"class":[{"type_id":"uz.c:0","type_name":"电影"}],"list":[]}"""
        val home = CatalogRequest("home")
        val checked = CatalogCodec.directory(response,site,home)
        assertTrue(checked.extensionNotice)
        assertFalse(checked.wire(false,site).has("uzNotice"))
        assertFalse(CatalogCodec.directory(response,site,home,linked=true).extensionNotice)
        assertFalse(CatalogCodec.directory(response,site.copy(fromPeer=true),home).extensionNotice)
        assertFalse(CatalogCodec.directory(response,site.copy(api="csp_Sample"),home).extensionNotice)
        assertFalse(CatalogCodec.directory(response.replace("true","\"private\""),site,home).extensionNotice)
        assertFalse(CatalogCodec.directory("""{"uzNotice":true,"list":[]}""",site,home).extensionNotice)
    }

    @Test fun onlyLocalUzCanSupplyExplicitTitleRows() {
        val shelf = CatalogCodec.directory(title,site,category)
        val film = shelf.films.single()
        assertTrue(film.localShelfTitle && film.lines.isEmpty() && film.publicOnly)
        assertEquals(CatalogTarget.Title,film.target(site))
        assertEquals("星空",DetailIdentity.metadata(site,film.id,film)?.name)
        val browser = LinkedBrowse()
        val card = browser.project(site,LinkedBrowse.Selection(category),shelf,null,null)
            .objects("list").single()
        assertEquals("title",card.text("vod_tag"))
        assertFalse(card.toString().contains(film.id))
        rejected { CatalogCodec.directory(title,site,category,linked=true) }
        rejected { CatalogCodec.directory(title,site.copy(fromPeer=true),category) }
        rejected { CatalogCodec.directory(title,site.copy(api="csp_Sample"),category) }
        rejected { CatalogCodec.directory(title.replace("星空","请先登录"),site,category) }
        rejected { CatalogCodec.directory(title.replace("星空","https://example.org"),site,category) }
    }

    @Test fun titleReturnedAtDetailUsesTheOriginallySelectedWork() {
        val browser = LinkedBrowse()
        val page = CatalogPage(films=listOf(Film(site.hash,"work","星空")))
        val row = browser.project(site,LinkedBrowse.Selection(category),page,null,null).objects("list").single()
        val selector = browser.select(site,"detail","work",1,emptyMap(),row.text("lgc_card"))
        val response = CatalogCodec.directory(title,site,detail)
        assertEquals("work",response.films.single().id)
        val card = browser.project(site,selector,response,null,null).objects("list").single()
        assertEquals("title",card.text("vod_tag"))
        assertEquals("work",card.text("vod_id"))
        assertEquals(row.text("lgc_card"),card.text("lgc_card"))
        assertFalse(card.has("vod_play_url"))
    }

    @Test fun sharesUseOfficialHostsWithoutExportingAddressesOrCodes() {
        val raw = page("https://pan.quark.cn/s/sample?pwd=abc&unused=drop",
            "https://pan.quark.cn/s/sample?pwd=abc",
            "https://drive.uc.cn/s/sample", "https://example.org/invalid",
            "https://pan.baidu.com/s/1test?pwd=xyz","https://www.alipan.com/s/abc/folder/part")
        val output = CatalogCodec.directory(raw,site,detail)
        val film = output.films.single()
        assertTrue(film.publicOnly)
        assertEquals(4,film.lines.size)
        assertTrue(film.lines.all { it.episodes.size == 1 })
        val share = film.lines.first().episodes.single()
        assertEquals("https://pan.quark.cn/s/sample?pwd=abc",share.url)
        assertEquals(Provider.QUARK,CloudShare.parse(share.url)?.provider)
        assertFalse(film.bookmark().toString().contains("pwd"))
        val handles = LinkedPlayback()
        val sent = output.wire(true,site,episodeAddress={ f,l,e -> handles.remember(site,f,l,e) })
        assertFalse(sent.toString().contains("pwd"))
        assertFalse(sent.toString().contains("pan.quark"))
        assertTrue(sent.toString().contains(LinkedPlayback.MARKER))
        assertTrue(CatalogCodec.directory(raw,site,category).films.single().lines.isEmpty())
        assertTrue(CatalogCodec.directory(raw,site.copy(fromPeer=true),detail).films.single().lines.isEmpty())
        assertTrue(CatalogCodec.directory(raw,site,detail,linked=true).films.single().lines.isEmpty())
        assertTrue(CatalogCodec.parse(raw,site.hash).films.single().lines.isEmpty())
    }

    @Test fun invalidOrAmbiguousSharesCannotBecomeStreams() {
        for (url in listOf("http://127.0.0.1/s/id", "https://pan.quark.cn.example.org/s/other",
            "https://pan.quark.cn/s/one https://pan.quark.cn/s/two", "https://example.org/a.mp4",
            "https://pan.quark.cn/s/id?lg_site=bad","file:///private")) {
            rejected { CatalogCodec.directory(page(url),site,detail) }
        }
        val raw = page("https://example.org/a.mp4").replace("\"work\"","\"work\",\"vod_play_url\":\"正片\$native\"")
        val film = CatalogCodec.directory(raw,site,detail).films.single()
        assertEquals("native",film.lines.single().episodes.single().url)
    }
}
