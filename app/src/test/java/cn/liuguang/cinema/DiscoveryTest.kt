package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class DiscoveryTest {
    private val subject="""{"id":"53","type":"movie","title":"星云","year":"2026","rate":"8.8","url":"https://movie.douban.com/subject/53/"}"""
    private val page="""{"subjects":[$subject,$subject]}"""

    @Test fun onlyTitlesFromTheMovieDirectoryArePicked() {
        assertEquals(listOf(DiscoveryTitle("星云","2026","8.8","53")),FilmDiscovery.parse(page,false))
        assertTrue(FilmDiscovery.parse(page.replace("movie.douban.com","other.invalid"),false).isEmpty())
        assertTrue(FilmDiscovery.parse(page.replace("/53/","/54/"),false).isEmpty())
        assertTrue(FilmDiscovery.parse(page.replace("星云","https://remote.invalid/"),false).isEmpty())
        assertTrue(FilmDiscovery.parse("[$subject]".replace("\"movie\"","\"people\""),true).isEmpty())
        assertTrue(FilmDiscovery.searchPage("a & b?#").endsWith("q=a%20%26%20b%3F%23"))
    }

    @Test fun typingDoesNotLeakIdentifiersOrUsePrivatePreferences() = runBlocking {
        val calls=mutableListOf<String>()
        val client=FilmDiscovery({ calls+=it; "[$subject]" })
        assertTrue(client.popular { false }.isEmpty())
        assertTrue(client.hints("星云") { false }.isEmpty())
        for (text in listOf("星","https://a.b","www.example.com","account@example.org","测试 123456789","2001","magnet:?abc","A".repeat(26))) {
            assertTrue(client.hints(text).isEmpty())
        }
        assertTrue(calls.isEmpty())
        assertEquals("星云",client.hints("星云").single().title)
        assertTrue(calls.single().endsWith("?q=%E6%98%9F%E4%BA%91"))
        assertFalse(Vault.preferences.contains(FilmDiscovery.POPULAR))
        assertFalse(Vault.preferences.contains(FilmDiscovery.SUGGEST))
    }

    @Test fun explicitRetryIsScopedAndCannotWriteAfterPermissionChanges() = runBlocking {
        var calls = 0
        var allowed = true
        val client = FilmDiscovery({
            calls++
            if (calls == 2) allowed = false
            if (calls == 1) "" else page
        },{ 0L })
        assertTrue(client.popular().isEmpty())
        assertTrue(client.popular().isEmpty())
        assertTrue(client.popular(retry=true) { false }.isEmpty())
        assertEquals(1,calls)
        assertTrue(client.popular(retry=true) { allowed }.isEmpty())
        assertTrue(client.popular().isEmpty())
        assertEquals(1,client.popular(retry=true).size)
        assertEquals(3,calls)
    }

    @Test fun cacheOnlyTheListAndBackOffWhenUnavailable() = runBlocking {
        var now=-100L
        var count=0
        val client=FilmDiscovery({ count++; if(count==1) page else "not json" },{ now })
        val first=client.popular()
        assertEquals(1,first.size)
        assertTrue(client.popular { false }.isEmpty())
        assertEquals(first,client.popular())
        assertEquals(1,count)
        now+=21_600_000L
        assertEquals(first,client.popular())
        assertEquals(2,count)
        now+=10_000L
        assertEquals(first,client.popular())
        assertEquals(2,count)
        assertTrue(client.hints("星云").isEmpty())
        assertEquals(3,count)
    }

    @Test fun leavingSearchCancelsBothQueriesAndUnlocksTheList() = runBlocking {
        val started=List(2){CompletableDeferred<Unit>()}
        val client=FilmDiscovery({ url ->
            val event=started[if(url==FilmDiscovery.popularUrl) 0 else 1]
            if(event.complete(Unit)) awaitCancellation() else page
        })
        val popular=launch { client.popular() }
        val hints=launch { client.hints("星云") }
        withTimeout(3_000) { started.forEach { it.await() } }
        popular.cancelAndJoin()
        hints.cancelAndJoin()
        assertTrue(popular.isCancelled && hints.isCancelled)
        assertEquals(1,client.popular().size)
    }
}
