package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CatalogCommandsTest {
    private fun rows(source:String) = CatalogCodec.parse("""{"list":[$source]}""","repo")

    @Test fun commandsMayHaveNoIdOrShareADummyIdAndNeverLeaveTheDevice() {
        val page = rows("""
            {"vod_id":"0","vod_name":"设置","action":"private-action-one"},
            {"vod_id":"0","vod_name":"刷新","action":"private-action-two","cate":{}},
            {"vod_name":"登录","action":{"actionId":"private-action-login"}},
            {"vod_id":"private-action-legacy","vod_tag":"action","vod_name":"切换"},
            {"vod_id":"video","vod_name":"正片"}""")
        assertEquals(listOf("action","action","action","action",""),page.films.map { it.vodTag })
        assertEquals(5,page.films.distinctBy { it.identity }.size)
        assertEquals("private-action-one",page.films.first().catalogAction?.payload)
        assertEquals("private-action-login",JSONObject(page.films[2].catalogAction!!.payload).getString("actionId"))
        assertFalse(page.films[2].bookmark().toString().contains("private-action-login"))
        assertFalse(page.films[2].toString().contains("private-action-login"))
        val shared = page.wire(false,search=true)
        assertFalse(shared.toString().contains("private-action-"))
        assertEquals(1,shared.getJSONArray("list").length())
        assertEquals("video",shared.getJSONArray("list").getJSONObject(0).getString("vod_id"))
    }

    @Test fun categoryDescriptorMakesAFolderAndDoesNotMergeWithAMovieOfTheSameName() {
        val page = rows("""
            {"vod_id":"1","vod_name":"星空","cate":{"land":true}},
            {"vod_id":"1","vod_name":"星空"},
            {"vod_id":"2","vod_name":"普通","cate":false,"action":""},
            {"vod_id":"3","vod_name":"其他","cate":"动作","action":null}""")
        assertEquals(listOf("folder","","",""),page.films.map { it.vodTag })
        assertNotEquals(page.films[0].identity,page.films[1].identity)
        val other = Film("other","v","星空")
        assertEquals(listOf(1,2),groupSearch(page.films.take(2)+other).map { it.choices.size })
        val menu = Film("third","toggle","星空",vodTag="action")
        assertEquals(listOf(1,1),groupSearch(listOf(menu,other)).map { it.choices.size })
    }

    @Test fun remoteActionsAreBoundToTheirOwnPublicOrigin() {
        val root = "https://video.example.org:8443"
        val source = Site(root,"a","站点",4,"$root/api")
        val endpoint = "$root/menu?op=check&n=1"
        assertEquals(endpoint,CatalogAction.endpoint(source,endpoint))
        for (value in listOf("/do","https://video.example.org/do","https://foreign.example.org:8443/do",
            "https://name@video.example.org:8443/do","$root/menu#ignore","$endpoint\r","http://video.example.org:8443/menu")) {
            assertNull(CatalogAction.endpoint(source,value))
        }
        for (blocked in listOf("http://127.0.0.1:7777","http://[::1]","https://router.lan","https://192.168.1.8"))
            assertNull(CatalogAction.endpoint(source.copy(api="$blocked/api"),"$blocked/do"))
        assertNull(CatalogAction.endpoint(source.copy(fromPeer=true),endpoint))
        assertNull(CatalogAction.endpoint(source.copy(type=3),endpoint))
    }

    @Test fun malformedCommandCannotFallThroughToDetailOrUseATruncatedValue() {
        val rows = listOf("z".repeat(8193),"invalid\u0000value").mapIndexed { i, action ->
            JSONObject().put("vod_id","x$i").put("vod_name","操作").put("action",action)
        }
        val good = JSONObject().put("vod_id","ok").put("vod_name","正常")
        assertEquals(listOf("ok"),rows((rows+good).joinToString(",")).films.map { it.id })
    }
}
