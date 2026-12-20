package cn.liuguang.cinema

import cn.liuguang.cinema.data.Site
import cn.liuguang.cinema.ui.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class NativeActionTest {
    private val site = Site("repo","id","工具",3,"csp_Unlisted","https://example.org/test.jar")
    private val command = """{"actionId":"open","item":42,"type":"msg","msg":"请在应用内操作"}"""

    @Test fun onlyAFreshUserSelectedNativeCardCanOfferItsFullCommandOnce() {
        val view = SpiderActionParser.parse(command)
        val request = SpiderActionRequest(site,"工具",command)
        assertTrue(view.requiresClient)
        assertTrue(request.nativeEntry(view))
        assertEquals(42,JSONObject(request.payload).getInt("item"))
        assertFalse(SpiderActionRequest(site,"工具",command,initialResponse=true).nativeEntry(view))
        assertFalse(SpiderActionRequest(site.copy(fromPeer=true),"工具",command).nativeEntry(view))
        assertFalse(request.nativeEntry(view.copy(actionId="other")))
        assertFalse(request.nativeEntry(view.copy(terminal=true)))
        assertFalse(request.nativeEntry(view.copy(pollAction="check")))
        assertFalse(request.nativeEntry(view.copy(qrContent="test")))
        assertFalse(request.nativeEntry(view.copy(message="已写入配置")))
        assertFalse(request.nativeEntry(view.copy(message="未登录，请核对账号")))
        request.dispatched(false)
        assertFalse(request.nativeEntry(view))
        assertFalse(SpiderActionParser.parse("").message.contains("已完成"))
    }

    @Test fun completedRepliesNeverOfferOldCommands() {
        val view = SpiderActionParser.parse("""{"status":"success","actionId":"save","action":"repeat","refresh":"again",
            "fields":[{"id":"downloadThreads"}],"options":[{"name":"下一步","action":"submit"}]}""")
        assertTrue(view.terminal)
        assertTrue(view.fields.isEmpty() && view.options.isEmpty())
        assertEquals("",SpiderActionParser.submitPayload(view,emptyMap()))
        assertTrue(view.refreshAction.isEmpty() && view.pollAction.isEmpty())
    }

    @Test fun longFormsKeepAllSettingsAndNeverDowngradeInvalidCommands() {
        fun form(size: Int) = JSONObject().put("type","input").put("actionId","update")
            .put("fields",org.json.JSONArray((1..size).map { JSONObject().put("key","f$it").put("value","v$it") }))
        val view = SpiderActionParser.parse(form(32).toString())
        val payload = JSONObject(SpiderActionParser.submitPayload(view,view.fields.associate { it.id to it.value }))
        assertEquals(33,payload.length())
        assertEquals("v32",payload.getString("f32"))
        fun rejected(raw: String) {
            assertTrue(runCatching { SpiderActionParser.parse(raw) }.exceptionOrNull() is cn.liuguang.cinema.data.UserProblem)
        }
        rejected(form(65).toString())
        rejected(form(1).put("action","x".repeat(16385)).toString())
        rejected("""{"type":"input","fields":[{"key":"level"},{"id":"level"}]}""")
        rejected("""{"type":"input","fields":[{"id":"actionId"}]}""")
        rejected("""{"type":"input","fields":[{"id":"start"},false]}""")
        rejected("""{"type":"input","fields":[{"id":"line","choices":[{}]}]}""")
        rejected("""{"type":"input","fields":[{"id":"line","selectData":"[broken"}]}""")
        rejected("""{"type":"qr","qr":"${"y".repeat(4097)}"}""")
    }

    @Test fun typedOptionsRetainOpaqueValuesAndAvoidReclassifyingARealForm() {
        val form = SpiderActionParser.parse("""{"type":"input","action":{"actionId":"save","scope":7},
            "fields":[{"key":"connections","label":"并发","value":"4",
             "choices":[{"label":"稳定","value":"4"},{"name":"自选","id":"8"}]},
             {"id":"line","selectData":["a","b"]}]}""")
        assertEquals(listOf("稳定" to "4","自选" to "8"),form.fields[0].choices)
        assertEquals("connections",form.fields[0].id)
        assertEquals("并发",form.fields[0].label)
        assertEquals("a" to "a",form.fields[1].choices.first())
        val result = JSONObject(SpiderActionParser.submitPayload(form,mapOf("connections" to "8","line" to "b")))
        assertEquals(7,result.getInt("scope"))
        assertEquals("8",result.getString("connections"))
        assertEquals("b",result.getString("line"))
        assertFalse(form.copy(message="请在APP内操作").requiresClient)
    }
}
