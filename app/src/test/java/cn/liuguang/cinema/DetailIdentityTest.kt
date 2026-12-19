package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import org.junit.Assert.*
import org.junit.Test

class DetailIdentityTest {
    private val card = Film("a","vod|1234@hd","三体",year="2023",director="甲")
    private val detail = card.copy(id="1234",lines=listOf(Line("A",listOf(Episode("第一集","id")))))
    private fun page(vararg entries: Film) = CatalogPage(films=entries.toList())

    @Test fun aCompleteComponentMayReferToTheSameLocalWork() {
        val web = detail.copy(id="https://catalog.example.org/movie/videocode.html")
        val local = card.copy(id="videocode")
        assertEquals(local.id,DetailIdentity.bind(page(web),local.id,local).films.single().id)
        for (id in listOf(card.id,"https://example.org/play/1234.html","https://example.org/page?vod_id=1234")) {
            val result = DetailIdentity.bind(page(detail),id,card.copy(id=id)).films.single()
            assertEquals(id,result.id)
            assertEquals(detail.lines,result.lines)
        }
    }

    @Test fun relativePathsMustMatchFromTheRoot() {
        val web = detail.copy(id="https://vod.example.org/detail/1357.html")
        for (path in listOf("/detail/1357.html","detail/1357.html","./detail/1357.html")) {
            val original = card.copy(id=path)
            assertEquals(path,DetailIdentity.bind(page(web),path,original).films.single().id)
        }
        for (path in listOf("/tail/1357.html","/detail/1357","/show/../detail/1357.html","//detail/1357.html")) {
            assertThrows(UserProblem::class.java) { DetailIdentity.bind(page(web),path,card.copy(id=path)) }
        }
    }

    @Test fun rejectAmbiguityAndChangedWorks() {
        fun rejects(page: CatalogPage,ref: Film?=card) {
            assertThrows(UserProblem::class.java) { DetailIdentity.bind(page,ref?.id ?: card.id,ref) }
        }
        rejects(page(detail),null)
        rejects(page(detail),card.copy(id="vod|12345"))
        rejects(page(detail),card.copy(id="https://1234.example.org/?poster=1234"))
        rejects(page(detail),card.copy(id="https://example.org/video?id=1234&id=2222"))
        rejects(page(detail),card.copy(id="1234|1234"))
        rejects(page(detail.copy(site="b")))
        rejects(page(detail.copy(name="三体2")))
        rejects(page(detail.copy(year="2024")))
        rejects(page(detail.copy(director="乙")))
        rejects(page(detail.copy(vodTag="action")))
        rejects(page(detail.copy(lines=emptyList())))
        rejects(page(detail,detail.copy(id="other")))
        rejects(page())
        assertEquals(card.id,DetailIdentity.bind(page(detail,card),card.id).films.last().id)
    }

    @Test fun aLineFileIsBoundToTheParentAndReopensOnlyTheConfirmedDetail() {
        val site = Site("https://example.org/repo","dir","电影",3,"csp_Directory",jar="https://example.org/lib.jar")
        val parent = card.copy(site=site.hash,id="folder-key",vodTag="folder")
        val file = Film(site.hash,"opaque-key","全部线路",vodTag="file")
        val selected = DetailIdentity.selectFile(site,parent,file)
        assertEquals(parent.name,selected.name)
        assertEquals(file.id,selected.id)
        val real = detail.copy(site=site.hash,id="detail-key")
        fun bind(movie: Film,part: Film=selected) =
            DetailIdentity.bind(page(movie),part.id,part,site).films.single()
        val bound = bind(real)
        assertEquals(real.lines,bound.lines)
        assertEquals(file.id,bound.id)
        val saved = bound.bookmark()
        assertFalse(saved.toString().contains("detail-key"))
        assertFalse(bound.wire(true).has("folderDetailKey"))
        assertNull(CatalogCodec.film(saved,site.hash)?.folderDetailKey)
        val reopened = requireNotNull(DetailIdentity.bookmark(saved))
        assertEquals(bound,bind(real,reopened))
        assertThrows(UserProblem::class.java) { bind(real.copy(id="different"),reopened) }
        assertThrows(UserProblem::class.java) { bind(real.copy(id=file.id),reopened) }
        for (bad in listOf(real.copy(site="elsewhere"),real.copy(year="2024"),real.copy(name="三体2"),
            real.copy(vodTag="action"),real.copy(director="乙"),real.copy(lines=emptyList()))) {
            assertThrows(UserProblem::class.java) { bind(bad) }
        }
        assertThrows(UserProblem::class.java) { DetailIdentity.bind(page(real,real),file.id,selected,site) }
        assertThrows(UserProblem::class.java) { DetailIdentity.bind(page(real),file.id,selected,null) }
        assertThrows(UserProblem::class.java) { bind(real,file) }
        for (origin in listOf(null,parent.copy(site="other"),parent.copy(vodTag="action"),parent.copy(id=file.id)))
            assertSame(file,DetailIdentity.selectFile(site,origin,file))
        for (other in listOf(file.copy(vodTag="action"),file.copy(name="注销"),file.copy(id="{action}"),
            file.copy(vodTag="folder"),file.copy(site="another")))
            assertSame(other,DetailIdentity.selectFile(site,parent,other))
        assertSame(file,DetailIdentity.selectFile(site.copy(fromPeer=true),parent,file))
    }

    @Test fun nativeShelfCanKeepOnlyItsOwnMetadataWhenADetailIsExplicitlyEmpty() {
        val site = Site("https://example.invalid/repo","db","片单",3,"csp_DoubanCAT",jar="https://example.invalid/lib.jar")
        val original = card.copy(site=site.hash,score="9.1",description="来自片单",webPage="https://other.invalid")
        val kept = DetailIdentity.bind(page(),original.id,original,site).films.single()
        assertEquals(original.id,kept.id)
        assertEquals(original.description,kept.description)
        assertEquals(original.score,kept.score)
        assertTrue(kept.lines.isEmpty())
        assertTrue(kept.publicOnly)
        assertEquals("",kept.webPage)
        for (unrelated in listOf(site.copy(api="csp_Other"),site.copy(fromPeer=true),site.copy(key="another"))) {
            assertThrows(UserProblem::class.java) { DetailIdentity.bind(page(),original.id,original,unrelated) }
        }
        for (other in listOf(original.copy(vodTag="action"),original.copy(vodTag="folder"),
            original.copy(id="other"),original.copy(lines=detail.lines),original.copy(name=""))) {
            assertNull(DetailIdentity.metadata(site,original.id,other))
        }
        assertThrows(UserProblem::class.java) { DetailIdentity.bind(page(detail),original.id,original,site) }
        val playable = original.copy(lines=detail.lines)
        assertEquals(playable,DetailIdentity.bind(page(playable),original.id,original,site).films.single())
    }
}
