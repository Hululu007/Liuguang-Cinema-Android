package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.UzVideoIssue
import cn.liuguang.cinema.data.UzPlayerPage
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class UzVideoIssueTest {
    private fun problem(state: String, issue: Any, http: Int = 200, debug: Boolean = true): String {
        val frame = JSONObject().put("state",state).put("issue",issue).put("status",403)
            .put("message","https://example.org/private")
        return requireNotNull(UzVideoIssue.problem(frame,http,debug).message)
    }

    @Test fun debugUsesBoundedCodesAndTheHostsActualStatusOnly() {
        assertTrue(problem("uzRejected","NEXT").startsWith("UZD NEXT H200 "))
        assertTrue(problem("uzRejected","private").startsWith("UZD UPSTREAM H200 "))
        assertTrue(problem("uzEnvironment",false,0).startsWith("UZD ENV H0 "))
        assertTrue(problem("error",JSONObject().put("private","x"),600).startsWith("UZD UNKNOWN H0 "))
        assertTrue(problem("reference","URL",500).startsWith("UZD URL H500 "))
        for (code in listOf("NOHTML","ATTRMISS","ATTRINDEX","ATTRNODE","ATTRREAD","ATTRCALL","ATTRDATA","DATACHILD")) {
            assertTrue(problem("uzRejected",code).startsWith("UZD $code H200 "))
            assertFalse(code in problem("uzRejected",code,debug=false))
        }
        for (code in listOf("SNIFFORIGIN","SNIFFOPTIONS","SNIFFMULTI","SNIFFHEADER",
            "SNIFFUA","SNIFFSCRIPT","SNIFFPAGE")) {
            assertTrue(problem("uzUnsupported",code,0).startsWith("UZD $code H0 "))
            assertFalse(code in problem("uzUnsupported",code,debug=false))
            assertTrue(problem("uzUnsupported","$code private").startsWith("UZD UNKNOWN H200 "))
        }
        assertTrue(problem("private","hidden",-10).startsWith("UZD UNKNOWN H0 "))
        for (tag in listOf("uzRejected","uzUnsupported","uzFilter","uzFormat","changed","type","private")) {
            val text = problem(tag,"secret")
            assertFalse("private" in text || "secret" in text || "403" in text)
            assertTrue(Regex("""[\u4e00-\u9fff A-Za-z0-9，。·（）]{1,80}""").matches(text))
        }
    }

    @Test fun productionNeverIncludesRuntimeDiagnostics() {
        val message = problem("uzRejected","PARENT",401,false)
        assertFalse("UZD" in message || "PARENT" in message || "401" in message || "private" in message)
        assertEquals(message,problem("uzRejected","private",200,false))
        assertTrue("专属环境" in problem("uzEnvironment","ENV",200,false))
        for (state in listOf("uzBrowser","uzPageBlocked")) {
            val frame = JSONObject().put("state",state).put("issue","private")
            val error = UzVideoIssue.problem(frame,200,false)
            assertTrue(error is UzPlayerPage.Failure)
            assertFalse("private" in error.message.orEmpty())
            assertFalse("UZD" in error.message.orEmpty())
        }
        assertTrue("浏览器标识" in problem("uzBrowser","private",200,false))
    }
}
