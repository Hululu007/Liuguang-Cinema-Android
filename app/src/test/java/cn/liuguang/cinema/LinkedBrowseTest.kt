package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.link.LinkedBrowse
import cn.liuguang.cinema.link.LinkedPlayback
import cn.liuguang.cinema.link.SyncRow
import cn.liuguang.cinema.link.linkedCards
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LinkedBrowseTest {
    private val site = Site("repo","key","目录",3,"csp_Reader",jar="https://example.org/reader.jar")
    private val shelf = site.copy(api="csp_DouDouGuard")
    private val home = LinkedBrowse.Selection(CatalogRequest("home"))
    private fun JSONObject.rows() = getJSONArray("list").objects()
    private fun rejected(block: () -> Unit) {
        try { block(); fail("Unexpected card selection") } catch (_: UserProblem) { }
    }

    @Test fun shelfIsDisplayOnlyAndDoesNotShareTheLocalId() {
        val raw = """{"list":[{"vod_name":"星空","vod_year":"2026","vod_content":"本机备注"},
            {"vod_name":"星空","vod_year":"2008"},{"vod_name":"正在加载","vod_year":"2021"}]}"""
        val page = CatalogCodec.directory(raw,shelf,home.request)
        assertTrue(page.wire(false,shelf).rows().isEmpty())
        val reader = LinkedBrowse()
        val response = reader.project(shelf,home,page,null,null)
        val rows = response.rows()
        assertEquals(2,rows.size)
        assertTrue(rows.all { it.text("vod_tag") == "title" && !it.has("vod_play_url") && !it.has("lgc_card") })
        val id = rows.first().text("vod_id")
        assertTrue(id.startsWith(LinkedBrowse.TITLE))
        assertNotEquals(id,rows.last().text("vod_id"))
        assertFalse(SyncRow.portableId(id))
        assertFalse(response.toString().contains(LOCAL_SHELF))
        assertFalse(response.toString().contains("本机备注"))
        rejected { reader.select(shelf,"detail",id,1,emptyMap(),null) }
        assertNotEquals(id,LinkedBrowse().project(shelf,home,page,null,null).rows().first().text("vod_id"))
    }

    @Test fun foldersKeepTheOriginAndFiltersWithoutGivingWriteAccessOrDisclosingPaths() {
        var time = 100L
        val reader = LinkedBrowse { time }
        val filter = mapOf("year" to "2026")
        val start = LinkedBrowse.Selection(CatalogRequest("category","movies",1,filter))
        val parent = Film(site.hash,"/private/path","星空",year="2026",vodTag="folder")
        val command = Film(site.hash,"secret-action","菜单",vodTag="action")
        val root = CatalogPage(films=listOf(parent,command))
        val folder = reader.project(site,start,root,null,null).rows().single()
        assertEquals("folder",folder.text("vod_tag"))
        assertFalse(folder.toString().contains("private"))
        val key = folder.text("vod_id").removePrefix(LinkedBrowse.FOLDER)
        val next = reader.select(site,"folder",key,2,emptyMap(),null)
        assertEquals(CatalogRequest("category",parent.id,2,filter),next.request)
        assertEquals(1,next.depth)
        rejected { reader.select(site,"action",key,1,emptyMap(),key) }
        rejected { reader.select(site,"folder",key,1,filter,null) }
        rejected { reader.select(site.copy(),"folder",key,1,emptyMap(),null) }
        rejected { reader.select(site.copy(key="other"),"folder",key,1,emptyMap(),null) }
        rejected { LinkedBrowse().select(site,"folder",key,1,emptyMap(),null) }
        val file = Film(site.hash,"/private/opaque","全部播放线路",vodTag="file")
        val pathLabel = file.copy(id="plain",name="位置：/private/path")
        val alien = file.copy(vodTag="unsupported")
        val contents = CatalogPage(listOf(Category("/private/path","路径")),listOf(file,command,pathLabel,alien),
            page=2,pages=4,filters=JSONObject().put("private","hidden"))
        val reply = reader.project(site,next,contents,null,null)
        assertEquals(4,reply.getInt("pagecount"))
        assertEquals(0,reply.getJSONArray("class").length())
        assertFalse(reply.toString().contains("private"))
        val row = reply.rows().single()
        assertEquals(row.text("lgc_node"),reader.project(site,next,contents,null,null).rows().single().text("lgc_node"))
        val id = row.text("vod_id")
        val handle = row.text("lgc_card")
        assertEquals(LinkedBrowse.ENTRY + handle,id)
        assertFalse(SyncRow.portableId(id))
        rejected { reader.select(site,"detail",id,1,emptyMap(),null) }
        rejected { reader.select(site,"detail","another-id",1,emptyMap(),handle) }
        rejected { reader.select(site,"detail",id,1,emptyMap(),key) }
        val picked = reader.select(site,"detail",id,1,emptyMap(),handle)
        assertEquals(file.id,picked.request.value)
        assertEquals(parent.name,picked.listing?.name)
        assertEquals("",picked.listing?.folderDetailKey)
        val work = Film(site.hash,"canonical","星空",year="2026",lines=listOf(Line("A",listOf(Episode("1","private-address")))))
        val response = DetailIdentity.bind(CatalogPage(films=listOf(work)),file.id,picked.listing,site)
        val handles = LinkedPlayback()
        val detail = reader.project(site,picked,response,{ film,l,e -> handles.remember(site,film,l,e) },null)
        assertFalse(detail.toString().contains("private"))
        val sent = detail.rows().single()
        assertEquals(id,sent.text("vod_id"))
        assertEquals(handle,sent.text("lgc_card"))
        val episode = sent.text("vod_play_url").substringAfter(LinkedPlayback.MARKER)
        assertEquals(file.id,handles.request(site,episode).film.id)
        time += LinkedPlayback.LIFETIME
        rejected { reader.select(site,"folder",key,1,emptyMap(),null) }
        rejected { reader.select(site,"detail",id,1,emptyMap(),handle) }
    }

    @Test fun selectedCardUsesPhoneEvidenceAndRejectsAnUnrelatedDetail() {
        val reader = LinkedBrowse()
        val card = Film(site.hash,"catalog|1234@hd","星空",year="2026")
        val selection = LinkedBrowse.Selection(CatalogRequest("search","星空"))
        val row = reader.project(site,selection,CatalogPage(films=listOf(card)),null,null).rows().single()
        val request = reader.select(site,"detail",card.id,1,emptyMap(),row.text("lgc_card"))
        val actual = card.copy(id="1234",lines=listOf(Line("A",listOf(Episode("1","opaque")))))
        val source = CatalogPage(films=listOf(actual))
        rejected { DetailIdentity.bind(source,card.id,null,site) }
        assertEquals(card.id,DetailIdentity.bind(source,card.id,request.listing,site).films.single().id)
        rejected { DetailIdentity.bind(CatalogPage(films=listOf(actual.copy(year="2025"))),card.id,request.listing,site) }
        rejected { reader.select(site,"home",card.id,1,emptyMap(),row.text("lgc_card")) }
        rejected { reader.select(site,"detail",card.id,1,mapOf("name" to card.name),row.text("lgc_card")) }
    }

    @Test fun shelfUsesTheSelectedCardOnlyAndOrdinaryMediaRetainsItsProviderIdentity() {
        val reader = LinkedBrowse()
        val film = Film(shelf.hash,"work","星空",year="2026")
        val page = CatalogPage(films=listOf(film))
        val entry = reader.project(shelf,home,page,null,null).rows().single()
        val selected = reader.select(shelf,"detail",film.id,1,emptyMap(),entry.text("lgc_card"))
        val title = reader.project(shelf,selected,page,null,null).rows().single()
        assertEquals("title",title.text("vod_tag"))
        assertEquals(entry.text("lgc_card"),title.text("lgc_card"))
        val bare = reader.select(shelf,"detail",film.id,1,emptyMap(),null)
        assertFalse(reader.project(shelf,bare,page,null,null).rows().single().has("vod_tag"))
        val cms = site.copy(type=1,api="https://example.org/api",jar="")
        val regular = CatalogPage(films=listOf(film.copy(site=cms.hash)))
        assertEquals(regular.wire(false,cms).rows().single().toString(),
            reader.project(cms,home,regular,null,null).rows().single().toString())
    }

    @Test fun untaggedFormsAndQrNeverBecomeMediaOrPlainIdsInEitherWireFormat() {
        val reader = LinkedBrowse()
        val form = Film(site.hash,"""{"type":"input","fields":[{"id":"password","value":"local-only"}]}""","表单")
        val qr = Film(site.hash,"""{"type":"qrcode","qr":"local-only-qr"}""","扫码",vodTag="folder")
        val regular = Film(site.hash,"""{"season":2,"number":7}""","正片")
        val controls = CatalogPage(films=listOf(form,qr))
        assertFalse(form.isCatalogAction)
        rejected { reader.project(site,home,controls,null,null) }
        rejected { controls.linkedCards(site,false).wire(false,site) }
        val page = controls.copy(films=controls.films + regular)
        for (legacy in listOf(true,false)) {
            fun project(action: ((Film) -> String?)?) = if (legacy)
                page.linkedCards(site,action != null).wire(false,site,interactionAddress=action)
                else reader.project(site,home,page,null,action)
            assertEquals(regular.id,project(null).rows().single().text("vod_id"))
            val all = project { film -> if (film.isCatalogAction) "lgc-action:opaque" else null }
            assertFalse(all.toString().contains("local-only"))
            assertEquals(3,all.rows().size)
            assertTrue(all.rows().take(2).all { it.text("vod_tag") == "action" &&
                it.text("vod_id") == "lgc-action:opaque" && !it.has("lgc_card") })
            assertEquals(regular.id,all.rows().last().text("vod_id"))
        }
    }

    @Test fun settingsFoldersRemainOnTheSeparateAuthorizedMenuPath() {
        val reader = LinkedBrowse()
        val settings = site.copy(api="csp_Config")
        val page = CatalogPage(films=listOf(Film(settings.hash,"login","扫码",vodTag="folder")))
        rejected { reader.project(settings,home,page,null,null) }
        val commands = CatalogPage(films=listOf(Film(site.hash,"opaque","站点菜单",vodTag="action")))
        rejected { reader.project(site,home,commands,null,null) }
        val row = reader.project(settings,home,page,null) { "lgc-action:opaque" }.rows().single()
        assertEquals("action",row.text("vod_tag"))
        assertFalse(row.has("lgc_card"))
        rejected { reader.select(settings,"folder","opaque",1,emptyMap(),null) }
    }
}
