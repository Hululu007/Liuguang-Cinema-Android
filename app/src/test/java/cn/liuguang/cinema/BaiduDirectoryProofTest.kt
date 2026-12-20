package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** All writes end at this fake transport. No account or network is opened. */
class BaiduDirectoryProofTest {
    private class Fixture {
        var active = true
        var submissions = 0
        var creates = 0
        val pages = mutableListOf<Pair<Boolean,Int>>()
        val present = JSONObject().put("fs_id",40).put("server_filename","sample.mp4").put("size",120).put("isdir",0)
        val other = JSONObject().put("fs_id",41).put("server_filename","another.mp4").put("size",120).put("isdir",0)
        fun page(row: JSONObject?, more: Boolean): JSONObject =
            JSONObject().put("errno",0).put("list",JSONArray().also { if (row != null) it.put(row) }).put("has_more",more)
        var directory: (Boolean,Int) -> JSONObject = { _,_ -> page(null,false) }

        val client = ShareBrowser(requireNotNull(CloudShare.parse("https://pan.baidu.com/s/1abc")),
            Account(Provider.BAIDU,"",secret="session=fixture"),current={ active }) { url,_,body ->
            val target = url.toHttpUrl()
            val pageNumber = target.queryParameter("page")?.toInt() ?: 0
            val result = when (target.encodedPath) {
                "/s/1abc" -> """{"share_uk":200,"shareid":300,"bdstoken":"fixture"}"""
                "/share/list" -> {
                    check(body == null && target.queryParameter("num") == "200")
                    page(if (pageNumber == 1) other else present,pageNumber == 1).toString()
                }
                "/api/create" -> {
                    creates++
                    """{"errno":-8}"""
                }
                "/api/list" -> {
                    check(body == null && target.queryParameter("num") == "200")
                    val submitted = submissions > 0
                    pages.add(submitted to pageNumber)
                    directory(submitted,pageNumber).toString()
                }
                "/share/transfer" -> {
                    check(body != null)
                    submissions++
                    """{"errno":0}"""
                }
                else -> throw AssertionError("unexpected route")
            }
            WebResult(result.toByteArray(),Headers.Builder().build(),url)
        }

        suspend fun selected(): SharedItem {
            client.connect("")
            val initial = client.list()
            assertEquals("2",initial.next)
            val next = client.list(marker=initial.next)
            assertEquals("",next.next)
            return next.items.single()
        }
    }

    @Test fun duplicateBeyondShortFirstPageStopsBeforeTransfer() = runBlocking {
        val f = Fixture()
        f.directory = { _,number -> if (number == 1) f.page(f.other,true) else f.page(f.present,false) }
        val item = f.selected()
        assertTrue(runCatching { f.client.save(item) }.exceptionOrNull() is UserProblem)
        assertEquals(listOf(false to 1,false to 2),f.pages)
        assertEquals(0,f.submissions)
        assertFalse(f.client.pending(item))
    }

    @Test fun incompleteOrConflictingPagesNeverGrantAWrite() = runBlocking {
        for (kind in listOf("empty","duplicate","conflict","malformed","overflow","cancelled")) {
            val f = Fixture()
            f.directory = { _,number -> when (kind) {
                "empty" -> f.page(null,true)
                "duplicate" -> f.page(f.other,true)
                "conflict" -> f.page(f.other,false).put("total",2)
                "malformed" -> f.page(JSONObject(),false)
                "overflow" -> f.page(JSONObject(f.other.toString()).put("fs_id",number),true)
                else -> f.page(f.other,true).also { f.active = false }
            } }
            val item = f.selected()
            assertTrue(kind,runCatching { f.client.save(item) }.exceptionOrNull() is UserProblem)
            assertEquals(0,f.submissions)
            assertTrue(f.pages.size in 1..25)
            if (kind == "overflow") assertEquals(25,f.pages.size)
        }
    }

    @Test fun nameAndSizeAreVerifiedAgainAcrossPagesAfterTheOneSubmission() = runBlocking {
        val f = Fixture()
        f.directory = { submitted,number ->
            if (number == 1) f.page(f.other,submitted)
            else f.page(JSONObject(f.present.toString()).put("fs_id",100),false)
        }
        val item = f.selected()
        assertEquals("100",f.client.save(item).id)
        assertEquals("100",f.client.save(item).id)
        assertEquals(listOf(false to 1,true to 1,true to 2),f.pages)
        assertEquals(1,f.submissions)
        assertEquals(1,f.creates)
    }

    @Test fun ambiguousPostTransferRemainsPendingWithoutReplay() = runBlocking {
        val f = Fixture()
        f.directory = { submitted,number -> if (submitted)
            f.page(JSONObject(f.present.toString()).put("fs_id",100+number),number == 1)
            else f.page(null,false) }
        val item = f.selected()
        repeat(2) { assertTrue(runCatching { f.client.save(item) }.exceptionOrNull() is UserProblem) }
        assertTrue(f.client.pending(item))
        assertNull(f.client.cached(item))
        assertEquals(1,f.submissions)
        assertEquals(1,f.creates)
    }
}
