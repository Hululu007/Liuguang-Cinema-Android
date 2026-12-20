package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Official directory shapes via an in-process transport. No login or live request. */
class DriveDirectoryPaginationTest {
    private val numeric = listOf(Provider.BAIDU,Provider.QUARK,Provider.UC)

    private fun page(provider: Provider, marker: String = "", count: Int = 1, term: String = "",
                     metadata: (JSONObject,JSONObject) -> Unit): Folder = runBlocking {
        var calls = 0
        val result = Servers.driveFolder(Account(provider,""),term=term,marker=marker) { url,body ->
            calls++
            assertNull(body)
            val target = url.toHttpUrl()
            val baidu = provider == Provider.BAIDU
            assertEquals(marker.ifBlank { "1" },target.queryParameter(if (baidu) "page" else "_page"))
            assertEquals("100",target.queryParameter(if (baidu) "num" else "_size"))
            assertEquals(term.isNotEmpty(),target.encodedPath.endsWith("/search"))
            val envelope = if (baidu) JSONObject().put("errno",0) else JSONObject().put("code",0)
            val data = if (baidu) envelope else JSONObject().also { envelope.put("data",it) }
            val list = JSONArray()
            repeat(count) { index ->
                list.put(JSONObject().put(if (baidu) "fs_id" else "fid",index+1)
                    .put(if (baidu) "server_filename" else "file_name","movie-$index.mp4"))
            }
            data.put("list",list)
            metadata(envelope,data)
            envelope
        }
        assertEquals(1,calls)
        result
    }

    @Test fun explicitProviderPagesOverrideTheHundredItemHeuristic() {
        for (type in numeric) for (term in listOf("","movie")) {
            assertEquals("2",page(type,term=term) { root,_ -> root.put("has_more",1) }.next)
            assertEquals("3",page(type,marker="2",term=term) { _,data -> data.put("hasMore","true") }.next)
            assertEquals("",page(type,count=100,term=term) { root,_ -> root.put("has_more",false) }.next)
            assertEquals("2",page(type,count=100,term=term) { _,_ -> }.next)
            assertEquals("",page(type,count=0,term=term) { root,_ -> root.put("has_more",true) }.next)
            assertEquals("",page(type,marker="10000",term=term) { root,_ -> root.put("has_more",1) }.next)
        }
    }

    @Test fun providerPageSizeAndTotalCanAppearOnEitherLevel() {
        for (type in numeric) {
            assertEquals("2",page(type,term="movie") { root,_ ->
                root.put("metadata",JSONObject().put("_total",101))
            }.next)
            assertEquals("3",page(type,marker="2",count=20) { _,data ->
                data.put("metadata",JSONObject().put("_size",20).put("_total","41"))
            }.next)
            assertEquals("",page(type,marker="3") { root,_ ->
                root.put("pageSize",20).put("totalCount",41)
            }.next)
            assertEquals("",page(type,count=100) { root,_ ->
                root.put("metadata",JSONObject().put("total",100))
            }.next)
            assertEquals("2",page(type,count=100) { _,data ->
                data.put("metadata",JSONObject().put("_total",0))
            }.next)
        }
    }

    @Test fun invalidNumericCursorCannotReplayTheFirstPage() {
        for (type in numeric) for (marker in listOf("x","-1","0","10001")) {
            assertThrows(UserProblem::class.java) {
                runBlocking { Servers.driveFolder(Account(type,""),marker=marker) { _,_ -> error("unexpected transport") } }
            }
        }
    }

    @Test fun aliCursorAndSelectedSpaceStayTogetherAcrossListAndSearch() = runBlocking {
        for (web in listOf(true,false)) for (term in listOf("","movie")) {
            val account = Account(Provider.ALI,"",userId="a",refreshToken=if(web) "unused" else "")
            var marker = ""
            for (key in listOf("next_marker","nextMarker")) {
                val expected = if (web) "api.alipan.com" else "openapi.alipan.com"
                val result = Servers.driveFolder(account,term=term,marker=marker) { url,raw ->
                    val body = requireNotNull(raw)
                    assertEquals(expected,url.toHttpUrl().host)
                    assertEquals("a",body.getString("drive_id"))
                    assertEquals(marker,body.getString("marker"))
                    assertEquals(term.isEmpty(),body.has("parent_file_id"))
                    val entries = JSONArray().put(JSONObject().put("file_id","file").put("name","movie.mp4").put("drive_id","a"))
                    val data = JSONObject().put("items",entries).put(key,"next-$key")
                    if (web) data else JSONObject().put("data",data)
                }
                assertEquals("file",result.items.single().id)
                assertEquals("next-$key",result.next)
                marker = result.next
            }
        }
    }

    @Test fun wrongSpaceOrBadResponseIsNotAnEmptyDirectory() {
        val account = Account(Provider.ALI,"",userId="a")
        for (doc in listOf("""{"items":[{"drive_id":"b","file_id":"file","name":"movie.mp4"}]}""",
            """{"code":403,"items":[]}""","""{"items":[],"next_marker":"x\ny"}""","""{"data":{}}""")) {
            assertThrows(UserProblem::class.java) {
                runBlocking { Servers.driveFolder(account) { _,_ -> JSONObject(doc) } }
            }
        }
    }
}
