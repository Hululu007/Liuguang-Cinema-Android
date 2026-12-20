package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.ScriptBundle
import cn.liuguang.cinema.catalog.directoryGroups
import cn.liuguang.cinema.catalog.requiresDirectory
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.ui.DirectoryReviewRow
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class UzVideoSourceTest {
    private val root = "https://example.org/sub/manifest.json"
    private fun row(type: Int = 101) = JSONObject().put("type",type).put("name","目录")
        .put("api","./source.txt").put("webSite","https://example.org/").put("version","1.2")
    private fun document(vararg rows: JSONObject) = RepositoryInput.document(JSONArray(rows.toList()).toString(),root)
    private fun repository(vararg rows: JSONObject) = CatalogCodec.repository(root,"样本",document(*rows))
    private fun site(row: JSONObject = row()) = repository(row).sites.single()

    @Test fun linkedDescriptorMatchesTheWindowsIdentityAfterRedirect() {
        val source = "https://repo.example.invalid/list"
        val base = "https://media.example.invalid/catalog/index"
        val raw = """{"spider":[{"n":"default","v":"./default.jar;md5;000"}],
            "sites":[{"key":"legacy","type":100,"api":"./video.js","webSite":"https://video.example.invalid",
            "version":"1.0","instance":"videoInstance"}]}"""
        val repo = CatalogCodec.repository(source,"测试",RepositoryInput.document(raw,base),address=base)
        val site = repo.sites.single()
        assertEquals("uz-1b5ae924d5df29b1ac922185",site.key)
        assertEquals("ae7807d0ee8b347cf385cd282f2370f18e8630cc348f08298c694d669ef6db4b",site.digest(source))
    }

    @Test fun candidatesRequireIndividualReviewAndSeparateIdentity() {
        val repo = repository(row(),row(0).put("api","./list"),row(10).put("api","./tv.m3u"),row(200))
        val restored = Repository.restore(repo.json())
        assertEquals(1,restored.lives.size)
        assertEquals(2,restored.uzModules.size)
        assertEquals(2,restored.sites.size)
        assertEquals("https://example.org/sub/list",restored.sites.first().directApi)
        val candidate = restored.sites.last()
        val script = requireNotNull(candidate.scriptSource)
        assertEquals("https://example.org/sub/source.txt",script.entry)
        assertTrue(script.uz && candidate.publicOnly && candidate.requiresDirectory && candidate.filterable)
        assertTrue(candidate.offersSearch)
        assertFalse(candidate.builtIn || LocalDirectoryPolicy.needsAuto(candidate) || SiteAccounts.canShare(candidate))
        assertTrue(SiteAccounts.canDelegateScript(candidate,LoginSite.BILI))
        assertFalse(SiteAccounts.canDelegateScript(candidate,LoginSite.ALI))
        assertFalse(SiteAccounts.eligible(candidate.copy(fromPeer=true)))
        assertFalse(LocalDirectoryPolicy.needsAuto(candidate.copy(fromPeer=true)))
        assertTrue(LocalDirectoryPolicy.needsAuto(candidate.copy(api="https://example.org/ordinary.js",ext=null)))
        assertEquals(repo.sites.last().directoryId,candidate.directoryId)
        assertNotEquals(candidate.directoryId,site(row().put("version","2")).directoryId)
        assertNotEquals(candidate.directoryId,site(row().put("webSite","https://example.org/next")).directoryId)
        assertNotEquals(candidate.directoryId,candidate.copy(api=script.entry.replace(".txt",".js"),ext=null).directoryId)
    }

    @Test fun choosingFilesToFetchNeverGrantsTrustAndGroupsStayBoundToTheirRepo() {
        val first = repository(row(),row().put("api","other.js"))
        val script = first.sites.first()
        val anotherSite = script.copy(key="another",name="同一脚本的另一入口")
        val ordinary = script.copy(api="https://example.org/ordinary.js",ext=null,key="ordinary")
        val together = first.copy(sites=first.sites + listOf(anotherSite,ordinary))
        val second = CatalogCodec.repository("https://example.org/second","第二仓",first.raw)
        val groups = directoryGroups(listOf(together,second)) { false }
        assertEquals(listOf(2,1,1,1,1),groups.map { it.count })
        assertEquals(groups.size,groups.distinctBy { it.id }.size)
        assertEquals(listOf(ordinary),groups.filter { DirectoryReviewRow.initial(it) }.map { it.first })
        val digest = "a".repeat(64)
        val selected = groups.take(2).map { DirectoryReviewRow().toggle(it) }
        assertTrue(selected.all { it.queued && !it.grant })
        assertFalse(selected.first().toggle(groups.first()).queued)
        val ready = groups.take(2).map { DirectoryReviewRow.reviewed(it,digest,local=false) }
        assertTrue(ready.all { !it.queued && !it.grant })
        assertTrue(ready.first().toggle(groups.first()).grant)
        assertFalse(DirectoryReviewRow.reviewed(groups.first(),digest,local=true).grant)
        assertTrue(DirectoryReviewRow.reviewed(groups[2],digest,local=false).grant)
        assertFalse(DirectoryReviewRow(selected=true).grant)
        assertFalse(DirectoryReviewRow(loading=true).toggle(groups.first()).queued)
        val remaining = directoryGroups(listOf(together,second)) { it.directoryId == script.directoryId }
        assertEquals(4,remaining.size)
        assertEquals(2,remaining.count { it.owner === second })
    }

    @Test fun blockedRecordsDoNotStoreEnvironmentOrCreateAnExecutableFallback() {
        for (key in listOf("codeID","verifyLink","sid","env","encrypted","cookie","token","environment",
            "code_id","Verify-Link","api_key","Authorization","refresh_token","Set-Cookie")) {
            val protected = row().put(key,"private-value")
            fun wrapper(field: String) = RepositoryInput.document(JSONObject().put(field,JSONArray().put(row()))
                .put(key,"private-value").toString(),root)
            val nested = RepositoryInput.document(JSONObject().put("data",JSONObject().put("sites",JSONArray().put(row())))
                .put(key,"private-value").toString(),root)
            for (doc in listOf(document(protected),document(protected,row()),document(row(),protected),
                wrapper("sites"),wrapper("data"),wrapper("list"),nested)) {
                assertEquals(0,doc.getJSONArray("sites").length())
                assertFalse(doc.toString().contains("private-value"))
                assertTrue(doc.objects("uzExtensions").single().text("status") in setOf("protected","environment"))
            }
        }
        for (marker in listOf("0","false","[]","{}")) assertEquals(0,repository(row().put("codeID",marker)).sites.size)
        val keyed = row().put("key","private-key").put("env","private-value")
            .put("api","https://EXAMPLE.org:443/sub/source.txt")
        val conflicting = document(row(),keyed)
        assertEquals(0,conflicting.getJSONArray("sites").length())
        assertFalse(conflicting.toString().contains("private-"))
        assertTrue(repository(row().put("deprecated",true)).sites.isEmpty())
        assertTrue(site(row().put("env",JSONArray())).script)
        assertTrue(site(row().put("encrypted",false)).script)
        for (home in listOf("http://localhost/","http://127.0.0.1/","https://example.org/?ticket=v","file:///x"))
            assertEquals(0,repository(row().put("webSite",home)).sites.size)
        for (name in listOf("","obj.child","var a=1","secret()","__proto__","globalThis")) {
            val doc = document(row(100).put("instance",name))
            assertEquals(0,doc.getJSONArray("sites").length())
            assertEquals("instance",doc.objects("uzExtensions").single().text("status"))
        }
    }

    @Test fun declaredInstanceMustBelongToTheReviewedBytes() {
        val original = row(100).put("instance","legacyInstance")
        val desc = repository(original)
        assertFalse(desc.json().toString().contains("legacyInstance"))
        val old = Repository.restore(desc.json()).sites.single()
        assertNotEquals(old.directoryId,site(row(100).put("instance","other")).directoryId)
        val source = requireNotNull(old.scriptSource)
        val text = "class Sample extends WebApiBase {getClassList(){return {data:[]}}}\nconst legacyInstance = new Sample();"
        assertEquals("legacyInstance",ScriptBundle.restore(source,text.toByteArray()).uzBinding)
        assertTrue(runCatching {
            ScriptBundle.restore(source,text.replace("legacyInstance","other").toByteArray())
        }.exceptionOrNull() is UserProblem)
    }

    @Test fun stripOnlyPairedDevelopmentBlocksAfterReviewingProtectionDeclarations() = runBlocking {
        val modern = site(row().put("webSite",""))
        val source = requireNotNull(modern.scriptSource)
        val text = "//@webSite:https://example.org/\n// ignore\nimport placeholder\n// ignore\nconst getClassList = () => ({data:[]})"
        val bytes = text.toByteArray()
        assertArrayEquals(bytes,ScriptBundle.prepare(modern,bytes))
        val bundle = ScriptBundle.restore(source,bytes)
        assertEquals("https://example.org/",bundle.uzHome)
        assertFalse(bundle.entry.contains("placeholder"))
        assertTrue(bundle.entry.contains("getClassList"))
        for (marker in listOf("// @codeID: value","//@env: value","//@verifyLink：value","//@deprecated: 1","// ignore")) {
            val input = text.replace("import placeholder",marker).toByteArray()
            assertTrue(runCatching { ScriptBundle.prepare(modern,input) }.exceptionOrNull() is UserProblem)
            assertTrue(runCatching { ScriptBundle.restore(source,input) }.exceptionOrNull() is UserProblem)
        }
        assertTrue(runCatching { ScriptBundle.restore(source,"function unrelated(){}".toByteArray()) }.exceptionOrNull() is UserProblem)
    }

    @Test fun categoryFiltersPreserveOnlyShelvesFromTheSameHome() {
        val home = CatalogPage()
        val cards = CatalogPage(page=2,pages=4)
        val other = PageState(home=home.copy())
        val saved = linkedMapOf(
            "" to PageState(current=cards,home=home,more=true),
            "old" to PageState(home=home,category="old",filters=mapOf("year" to "last")),
            "other" to other)
        val filters = JSONObject("""{"new":[{"key":"year","name":"年份","value":[{"n":"去年","v":"last"}]}]}""")
        val response = CatalogPage(filters=filters)
        val updated = home.mergeShelfFilters("new",response,saved)
        assertTrue(home.filtersFor("new").isEmpty())
        assertFalse(updated.filtersFor("new").isEmpty())
        assertSame(updated,saved.getValue("").home)
        assertSame(cards,saved.getValue("").current)
        assertTrue(saved.getValue("").more)
        assertSame(updated,saved.getValue("old").home)
        assertEquals("last",saved.getValue("old").filters["year"])
        assertSame(other,saved.getValue("other"))
        assertSame(updated,updated.mergeShelfFilters("new",response,saved))
        // A value-equivalent response may be decoded into fresh JSON objects.
        val repeated = response.copy(filters=JSONObject(filters.toString()))
        val again = updated.mergeShelfFilters("new",repeated,saved)
        assertSame(again,saved.getValue("").home)
        assertSame(cards,saved.getValue("").current)
        val cleared = CatalogPage(filters=JSONObject().put("new",JSONArray()))
        val fresh = again.mergeShelfFilters("new",cleared,null)
        assertTrue(fresh.filtersFor("new").isEmpty())
        assertSame(again,saved.getValue("").home)
    }

    @Test fun mergesOnlyTheOpenedCategoryAndForwardsFiltersToLinkedClients() {
        val id = "uz.s:series"
        val groups = JSONArray("""[{"key":"year","name":"年份","value":[{"n":"全部","v":""},{"n":"去年","v":"last"}]}]""")
        val home = CatalogPage(filters=JSONObject().put("elsewhere",groups))
        val raw = JSONObject().put("list",JSONArray()).put("filters",JSONObject().put(id,groups)
            .put("elsewhere",JSONArray())).toString()
        val category = CatalogCodec.directory(raw,site(),CatalogRequest("category",id),linked=true)
        val merged = home.withCategoryFilters(id,category)
        assertTrue(home.filtersFor(id).isEmpty())
        assertEquals(home.filtersFor("elsewhere"),merged.filtersFor("elsewhere"))
        assertEquals("last",merged.filtersFor(id).single().options.last().value)
        assertEquals(groups.toString(),category.wire(false).getJSONObject("filters").getJSONArray(id).toString())
        assertSame(merged,merged.withCategoryFilters(id,CatalogPage()))
        val clear = CatalogPage(filters=JSONObject().put(id,JSONArray()))
        assertTrue(merged.withCategoryFilters(id,clear).filtersFor(id).isEmpty())
        for (bad in listOf(JSONArray().put(JSONObject()),JSONArray().put(JSONObject().put("key","bad\nkey")
            .put("value",JSONArray())),JSONArray(List(33) { groups.getJSONObject(0) }))) {
            assertSame(merged,merged.withCategoryFilters(id,CatalogPage(filters=JSONObject().put(id,bad))))
        }
    }
}
