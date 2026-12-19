package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class OpeningShelfTest {
    private val site = Site("repo","a","站点",1,"https://example.org/api")
    private val page = CatalogPage(films=listOf(Film("a","42","灯塔")),pages=4)
    private val home = CatalogPage(categories=listOf("","a","a","b","c","d").map { Category(it,it) })
    private val empty = CatalogPage()

    @Test fun aNativeHomeNeverStartsCategoryProbes() = runBlocking {
        val value = site.openingShelf(page) { error("unexpected request") }
        assertSame(page,value.page)
        assertEquals("",value.category)
        assertSame(empty,site.openingShelf(empty) { error("unexpected request") }.page)
    }

    @Test fun chooseTheFirstNonEmptyPageAndKeepItsPagingIdentity() = runBlocking {
        for (entry in listOf(site,site.copy(type=3,api="csp_Wallpaper"),site.copy(type=3,api="csp_PianDan"))) {
            val calls = mutableListOf<CatalogRequest>()
            val result = entry.openingShelf(home) {
                calls += it
                if (it.value=="b") page else empty
            }
            assertEquals(listOf(CatalogRequest("category","a"),CatalogRequest("category","b")),calls)
            assertEquals("b",result.category)
            assertSame(page,result.page)
            assertEquals(4,result.page.pages)
        }
    }

    @Test fun emptyScopeIsBoundedAndToolsNeverWalkMultipleMenus() = runBlocking {
        for ((entry,limit) in listOf(site to 3,site.copy(type=3,api="csp_Config") to 1,
                site.copy(type=3,api="csp_FishDrive") to 1)) {
            val calls = mutableListOf<String>()
            val result = entry.openingShelf(home) { calls+=it.value; empty }
            assertEquals(listOf("a","b","c").take(limit),calls)
            assertEquals("a",result.category)
            assertSame(empty,result.page)
        }
    }

    @Test fun cancellationErrorsAndLoginPromptsAreNeverTurnedIntoSuccess() = runBlocking {
        val error = SiteCatalogInteractionException(site,"{}")
        val failure = runCatching { site.openingShelf(home) { if (it.value=="b") throw error else empty } }
        assertSame(error,failure.exceptionOrNull())
        val io = java.io.IOException("upstream")
        assertSame(io,runCatching { site.openingShelf(home) { throw io } }.exceptionOrNull())
        val called = mutableListOf<String>()
        val entered = CompletableDeferred<Unit>()
        val pending = async {
            site.openingShelf(home) {
                called += it.value
                if (it.value == "b") { entered.complete(Unit); awaitCancellation() }
                empty
            }
        }
        entered.await()
        pending.cancelAndJoin()
        assertTrue(pending.isCancelled)
        assertEquals(listOf("a","b"),called)
    }
}
