package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SubscriptionManifestTest {
    private val base = "https://list.example/a/index.json"

    @Test fun catalogBudgetUsesPersistedUtf8IncludingEscapesAndEmoji() {
        val doc = JSONObject().put("title", "电影🎬\n\"高清\"")
        val repo = CatalogCodec.repository(base,"样本",doc)
        assertTrue(repo.catalogBytes > doc.toString().length)
        assertEquals(doc.toString().toByteArray(Charsets.UTF_8).size.toLong(),repo.catalogBytes)
        val small = JSONObject().put("title","ABC")
        assertEquals(small.toString().length.toLong(),repo.copy(raw = small).catalogBytes)
    }

    @Test fun separatesUzRolesAndPersistsOnlyDescriptions() {
        val rows = """[
            {"name":"电影","api":"../api.php/provide/vod","type":"0"},
            {"name":"频道","api":"//tv.example/live.txt","type":10},
            {"name":"重复","api":"https://tv.example/live.txt","type":10},
            {"name":"视频","api":"./vod.txt","type":100,"instance":"secret"},
            {"name":"新版","api":"./vod.txt","type":101,"env":"secret","codeID":"secret"},
            {"name":"荐","api":"rec.txt","type":200},
            {"name":"网盘","api":"drive.txt","type":300,"env":["secret"]},
            {"name":"弹幕","api":"danmu.txt","type":400,"remark":"secret"},
            {"name":"停用","api":"gone.txt","deprecated":1,"type":101},
            {"name":"无效","api":"file:///private/x","type":10},
            {"name":"无效","api":"https://u:p@example.org/j","type":100},
            {"name":"未知","api":"./other","type":600}
        ]"""
        for (content in listOf(rows,"""{"data":$rows}""","""{"data":{"sites":$rows}}""")) {
            val doc = RepositoryInput.document(content,base)
            val repo = CatalogCodec.repository(base,"测试",doc)
            val restored = Repository.restore(repo.json())
            assertEquals(1,restored.sites.single().type)
            assertEquals("https://list.example/api.php/provide/vod",restored.sites.single().directApi)
            assertEquals("https://tv.example/live.txt",restored.lives.single().url)
            assertEquals(5,restored.uzModules.size)
            assertEquals("https://list.example/a/vod.txt",doc.objects("uzExtensions").first().text("api"))
            assertFalse(restored.json().toString().contains("secret"))
            assertTrue(RepositoryInput.children(base,doc).isEmpty())
        }
        val only = RepositoryInput.document("""[{"api":"one.txt","type":300,"name":"工具"}]""",base)
        val tools = CatalogCodec.repository(base,"测试",only)
        assertTrue(tools.hasContent && tools.sites.isEmpty() && tools.lives.isEmpty())
    }

    @Test fun typedTvBoxAndPlainAddressListsRemainDistinct() {
        val rows = """[{"key":"a","type":0,"api":"./vod.xml"},{"type":3,"api":"csp_X"},
            {"sourceName":"甲","sourceUrl":"./a"},"./b","clan://localhost/config",{"url":"./a"}]"""
        val doc = RepositoryInput.document(rows,base)
        assertEquals(listOf(0,3),CatalogCodec.repository(base,"",doc).sites.map { it.type })
        assertEquals(listOf("https://list.example/a/a" to "甲","https://list.example/a/b" to ""),
            RepositoryInput.children(base,doc))
        val list = """{"storeHouse":[{"sourceName":"仓","sourceUrl":"/sub"}]}"""
        val warning = "<br />\r\n<b>Warning</b>: bad key on line 8<br />\r\n<br />\r\n<b>Deprecated</b>: text<br />\r\n"
        assertEquals("/sub",RepositoryInput.document(warning + list,base).objects("storeHouse").single().text("sourceUrl"))
        for (body in listOf("<html>$list</html>","<script>$list</script>","$warning$list<p>bad</p>",warning + "x".repeat(8192) + list))
            assertTrue(runCatching { RepositoryInput.document(body,base) }.isFailure)
    }

    @Test fun preservesInlineChannelsAndEmbeddedNewlines() {
        val raw = """{"sites":[{"key":"a","name":"上
下","type":1,"api":"/vod"}],"lives":[[],[{"name":"内联","channels":[{"name":"一","url":"https://example.org/live.m3u8"}]}],"./list.m3u"]}"""
        val repo = CatalogCodec.repository(base,"",RepositoryInput.document(raw,base))
        assertEquals("上\n下",repo.sites.single().name)
        assertEquals(2,repo.lives.size)
        assertEquals("一,https://example.org/live.m3u8",repo.lives.first().inline)
        assertEquals("https://list.example/a/list.m3u",repo.lives.last().url)
        val deep = JSONObject().put("lives",org.json.JSONArray("[".repeat(9)+"1"+"]".repeat(9)))
        assertThrows(UserProblem::class.java) { CatalogCodec.repository(base,"",deep) }
    }

    @Test fun mirrorListsNeedMatchingParentAndUnambiguousNames() {
        fun list(parent:String,name:String,path:String,vararg names:String) =
            SubscriptionBranches.Branch(parent,path,name,false,names.mapIndexed { i,n -> "$base/$path/$i" to n })
        val a = list("one","主","a","一","二","三")
        val b = list("one","备用","b","三","二","一","四")
        val c = list("two","镜像","c","一","二","三")
        val entries = SubscriptionBranches.expand(listOf(a,b,c))
        assertEquals(7,entries.size)
        assertEquals(listOf("$base/b/2"),entries.first().mirrors)
        assertEquals(6,SubscriptionBranches.expand(listOf(a,c.copy(parent="one",name="其他"))).size)
        assertEquals(6,SubscriptionBranches.expand(listOf(a,c.copy(parent="one",linked=true))).size)
        val duplicate = list("one","备用","d","一","一","二")
        assertEquals(6,SubscriptionBranches.expand(listOf(a,duplicate)).size)
    }

    @Test fun readsNestedListsInOrderAndFallsBackWithoutChangingIdentity() = runBlocking {
        val seen = mutableListOf<String>()
        fun list(name:String) = """{"urls":[{"url":"/$name/1","name":"甲"},{"url":"/$name/2","name":"乙"}]}"""
        val result = SubscriptionBranches.read(listOf(base),null,"",emptyMap()) { url,publicOnly,_ ->
            seen += url
            assertEquals(url != base,publicOnly)
            val (body,final) = when (url) {
                base -> """{"storeHouse":[{"sourceName":"主","sourceUrl":"a"},{"sourceName":"备用","sourceUrl":"b"},
                    {"sourceName":"本地","sourceUrl":"clan://localhost/tvbox"}]}""" to "https://dest.example/dir/index"
                "https://dest.example/dir/a" -> list("a") to url
                "https://dest.example/dir/b" -> list("b") to url
                "https://dest.example/a/1" -> throw java.io.IOException()
                "https://dest.example/b/1","https://dest.example/a/2" -> """{"sites":[{"key":"v","type":1,"api":"./vod"}],"urls":["$base"]}""" to url
                else -> error("unexpected call")
            }
            WebResult(body.toByteArray(),Headers.Builder().build(),final)
        }
        assertEquals(0,result.failed)
        assertEquals(6,seen.size)
        assertEquals(listOf("https://dest.example/a/1","https://dest.example/a/2"),result.entries.map { it.origin })
        assertTrue(result.entries.all { it.nested && it.publicOrigin && !it.fromPeer })
        assertEquals("https://dest.example/b/vod",result.entries.first().sites.single().api)
        assertEquals("https://dest.example/b/2",result.entries.last().backup)
        assertTrue(result.entries.first().usingBackup)
        assertFalse(result.entries.last().usingBackup)
    }

    @Test fun cancellationNeverStartsBackupOrWritesPartialResult() {
        assertThrows(CancellationException::class.java) {
            runBlocking { SubscriptionBranches.read(listOf(base),null,"",emptyMap()) { _,_,_ -> throw CancellationException() } }
        }
    }
}
