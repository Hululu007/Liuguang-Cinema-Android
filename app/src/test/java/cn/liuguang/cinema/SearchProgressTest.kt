package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class SearchProgressTest {
    private val a = Site("repo A","a","甲",1,"https://a.example.org/api")
    private val b = Site("repo B","b","乙",1,"https://b.example.org/api")
    private val c = Site("repo A","c","丙",1,"https://c.example.org/api")
    private fun row(site: Site, id: String="id", year: String="2025", title: String="风起", genre: String="电影") =
        Film(site.hash,id,title,year=year,genre=genre,area="中国大陆")

    @Test fun coldDirectoryGetsOneBoundedRetryAndNeverRefetchesCompletedSites() = runBlocking {
        val cold = Site("repo D","d","慢目录",3,"csp_TestDirectory")
        val calls = mutableListOf<Pair<String,Boolean>>()
        var state = SearchState("风起")
        val batch = SearchBatch(this,state,listOf(cold,b),mutableMapOf(),2,
            query = { site,_,refresh ->
                calls += site.hash to refresh
                if (site == cold && !refresh) awaitCancellation()
                CatalogPage(films=listOf(row(site)))
            },publish={ state=it },clock={ 100L },firstTimeoutMs=70)
        try {
            batch.start(false,emptyMap())
            withTimeout(2000) { while (state.loading) yield() }
            assertEquals(0,state.errors)
            assertEquals(2,state.results.size)
            assertEquals(listOf(false,true),calls.filter { it.first==cold.hash }.map { it.second })
            assertEquals(1,calls.count { it.first==b.hash })
        } finally { batch.cancel() }
    }

    @Test fun noColdRetryAfterCancelOrForLargeSearchPagesAndExplicitReload() = runBlocking {
        val cold = Site("repo D","d","慢目录",3,"csp_TestDirectory")
        suspend fun verify(refresh:Boolean=false,page:Int=1,wide:Boolean=false,cancel:Boolean=false) {
            val started = CompletableDeferred<Unit>()
            var calls = 0
            var state=SearchState("风起")
            val batch=SearchBatch(this@runBlocking,state,if(wide) listOf(cold,b,c) else listOf(cold),mutableMapOf(),2,
                query={ site,_,_ ->
                    if (site==cold) { calls++; started.complete(Unit); awaitCancellation() }
                    CatalogPage(films=listOf(row(site)))
                },publish={ state=it },clock={100L},firstTimeoutMs=60)
            try {
                batch.start(refresh,mapOf(cold.hash to page))
                withTimeout(2000) {
                    started.await()
                    if (cancel) { batch.cancel(); delay(90) } else while (state.loading) yield()
                }
                assertEquals(1,calls)
                if (!cancel) assertEquals(SearchPhase.Timeout,state.sites[cold.hash]?.phase)
            } finally { batch.cancel() }
        }
        verify(refresh=true); verify(page=2); verify(wide=true); verify(cancel=true)
    }

    @Test fun retryCanFinishWhileAnotherSiteRunsWithoutRefetchingSuccess() = runBlocking {
        val responses = mutableListOf<SearchState>()
        val calls = mutableListOf<Pair<String,Boolean>>()
        val gate = CompletableDeferred<Unit>()
        val slow = CompletableDeferred<Unit>()
        val batch = SearchBatch(this,SearchState("风起"),listOf(a,b,c),mutableMapOf(),3,
            query={ site,page,refresh ->
                calls += site.hash to refresh
                if (site == a && !refresh) error("unavailable")
                if (site == b) { slow.complete(Unit); gate.await() }
                CatalogPage(films=listOf(row(site)),page=page,pages=2)
            },publish={ responses+=it },clock={ 100L })
        try {
            batch.start(false,emptyMap())
            withTimeout(2000) { slow.await(); while (responses.last().finished < 2) yield() }
            val failed = responses.last()
            assertTrue(failed.loading)
            assertEquals(1,failed.errors)
            assertEquals(SearchPhase.Running,failed.sites[b.hash]?.phase)
            assertFalse(batch.retry(c))
            assertTrue(batch.retry(a))
            assertFalse(batch.retry(a))
            withTimeout(2000) { while (responses.last().results.size < 2) yield() }
            assertTrue(responses.last().loading)
            gate.complete(Unit)
            withTimeout(2000) { while (responses.last().loading) yield() }
            val result = responses.last()
            assertEquals(0,result.errors)
            assertEquals(3,result.finished)
            assertEquals(3,result.results.distinctBy { it.identity }.size)
            assertEquals(3,result.next.size)
            assertEquals(listOf(a.hash to true),calls.filter { it.second })
            assertEquals(4,calls.size)
            val filtered = requireNotNull(result.filterToSite(c.hash))
            assertEquals(setOf(c.hash),filtered.sites.keys)
            assertEquals(1,filtered.total)
        } finally { batch.cancel() }
    }

    @Test fun retriesOnlyFailedPaginationAndNeverDropsEarlierPages() = runBlocking {
        val first = row(a,"p1")
        var result = SearchState("风起",results=listOf(first))
        val batch = SearchBatch(this,result,listOf(a),mutableMapOf(c.hash to 1),2,
            query={ site,page,reload ->
                check(page==2)
                if (!reload) error("dropped")
                CatalogPage(films=listOf(first,row(site,"p2")),page=page,pages=3)
            },publish={ result=it },clock={10L})
        try {
            batch.start(false,mapOf(a.hash to 2))
            withTimeout(2000) { while(result.loading) yield() }
            assertEquals(listOf(first),result.results)
            assertTrue(batch.retry(a))
            withTimeout(2000) { while(result.loading) yield() }
            assertEquals(listOf("p1","p2"),result.results.map { it.id })
            assertEquals(mapOf(c.hash to 1,a.hash to 3),result.next)
            assertEquals(1,result.sites[a.hash]?.found)
        } finally { batch.cancel() }
    }

    @Test fun canceledGenerationCannotPublishFromUncooperativeSource() = runBlocking {
        var output = 0
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val batch = SearchBatch(this,SearchState("风起"),listOf(a,b),mutableMapOf(),1,
            query={ site,_,_ ->
                withContext(NonCancellable) { started.complete(Unit); gate.await() }
                CatalogPage(films=listOf(row(site)))
            },publish={ output++ },clock={10L})
        batch.start(false,emptyMap())
        withTimeout(2000) { started.await() }
        val baseline = output
        batch.cancel()
        gate.complete(Unit)
        repeat(3) { yield() }
        assertEquals(baseline,output)
        assertFalse(batch.retry(a))
    }

    @Test fun filtersKeepSourceGroupsAndSeparateRemakes() {
        val list=listOf(row(a),row(b),row(c,"new","2026","风起时","剧集"),row(c,"old","2019"))
        val common=SearchFilter(genre="电影",area="大陆",year="2025").groups(list,"风起")
        assertEquals(1,common.size)
        assertEquals(2,common.single().choices.size)
        assertEquals("风起时",SearchFilter(sort=SearchSort.Year).groups(list,"风起").first().film.name)
        assertEquals(2,SearchFilter(sort=SearchSort.Sources).groups(list.reversed(),"风起").first().choices.size)
        assertEquals("风起",SearchFilter().groups(list.reversed(),"风起").first().film.name)
        val subset=setOf(a.hash,b.hash)
        assertTrue(matchesScope(b.hash,CUSTOM_SCOPE,subset))
        assertFalse(matchesScope(c.hash,CUSTOM_SCOPE,subset))
        assertTrue(matchesScope(c.hash,"",subset))
        assertFalse(matchesScope(b.hash,a.hash,subset))
    }
}
