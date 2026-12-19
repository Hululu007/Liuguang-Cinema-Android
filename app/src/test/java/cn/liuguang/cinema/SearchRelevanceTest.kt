package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class SearchRelevanceTest {
    private val a=Site("repo","a","a",1,"https://example.org/api")
    private val b=Site("repo","b","b",1,"https://example.org/full")
    private fun film(id:String,name:String,year:String="2023",genre:String="电视剧") =
        Film(a.hash,id,name,year=year,genre=genre)

    @Test fun exactNamesMetadataCreditsAndExplicitSortAreIndependent() {
        val list=listOf(film("1","三体幕后",year="2025"),film("2","三体","2022","动画"),
            film("3","三体",year="2023"),film("4","三 · 体","2020"),
            film("5","深海","2024","电影").copy(actor="张三体"))
        fun ranked(query:String)=SearchFilter().groups(list,query).map { it.film.id }
        assertEquals("3",ranked("三体 2023 电视剧").first())
        assertEquals("2",ranked("三体 2022 动漫").first())
        assertEquals("4",ranked("三·体 2020").first())
        assertEquals("5",ranked("张三体").first())
        assertEquals("5",ranked("深海 张三体").first())
        assertTrue(ranked("三体").indexOf("4")<ranked("三体").indexOf("1"))
        assertEquals("1",SearchFilter(sort=SearchSort.Year).groups(list,"三体 2023").first().film.id)
        assertEquals(5,ranked("三体").size)
    }

    @Test fun phoneticsSeasonAndTypingMistakesNeverChangeWorkIdentity() = runBlocking {
        for (query in listOf("ll地球","LIUlangdq","ＬＬＤＱ","流浪地求","流浪地球","流浪地球（4K）","流浪求地")) {
            val score=SearchRelevance(query)
            assertTrue(query,score.title("流浪地球")>score.title("无关片名"))
            assertEquals("流浪地球",rankPredictions(query,emptyList(),listOf("无关片名","流浪地球"),emptyList()).first())
        }
        assertTrue(SearchRelevance("星際穿越").title("星际穿越")>900)
        assertEquals(1400,SearchRelevance("庆余年 第二季").title("庆余年 第2季"))
        assertEquals(0,SearchRelevance("庆余年 第二季").title("庆余年 第3季"))
        assertEquals(0,SearchRelevance("三体").title("三十"))
        assertTrue(SearchRelevance("Intersetllar").title("Interstellar")>500)
        val hits=TitlePronunciations(sequenceOf("流浪地球","无关")).predict("流浪地求")
        assertFalse(hits.single().exact)
        assertEquals("流浪地求",tvSearchTerm("流浪地求",hits))
        assertEquals(2,groupSearch(listOf(film("a","流浪地球"),film("b","流浪地求").copy(site=b.hash))).size)
    }

    @Test fun hintsAndRemoteVariantsHaveSeparateTrustBoundaries() {
        assertEquals("三体",SearchRelevance("三体（2023）").alternate())
        assertEquals("流浪地",SearchRelevance("流浪地求").alternate())
        assertEquals("三体",SearchRelevance("三体 第2季").alternate())
        assertEquals("流浪地球",SearchRelevance("流 浪 地 球").alternate())
        for (query in listOf("三体","BV1abc123","1917","https://s.example.org/星际穿越?key=1","/storage/title 2024","@user 2023"))
            assertNull(query,SearchRelevance(query).alternate())
        assertEquals(listOf("三体","三体：纪念版","The Three-Body Problem"),
            rankPredictions("三体",listOf("三体：纪念版"),listOf("三体"),listOf("三体","https://example.org/a","The Three-Body Problem")))
    }

    @Test fun emptyOnlyFallbackQualifiesResultsAndRetainsRealQueryForPaging()=runBlocking {
        val calls=mutableListOf<String>()
        var state=SearchState("三体 2023")
        fun batch(sites:List<Site>)=SearchBatch(this,state,sites,mutableMapOf(),2,
            query={ site,page,_ ->
                calls+="${site.name}:$page:raw"
                if (site==a) CatalogPage() else CatalogPage(films=listOf(film("keep","站点原始结果").copy(site=b.hash)))
            },publish={ state=it },clock={0L},secondary={ site,term,page,_ ->
                calls+="${site.name}:$page:$term"
                CatalogPage(films=listOf(film(page.toString(),"三体"),film("junk","错误结果")),page=page,pages=2)
            })
        val first=batch(listOf(a,b))
        try {
            first.start(false,emptyMap())
            withTimeout(2000) { while (state.loading) yield() }
            assertEquals(setOf("1","keep"),state.results.map { it.id }.toSet())
            assertEquals("三体",state.sites[a.hash]?.alternate)
            assertEquals(2,state.next[a.hash])
            assertEquals(3,calls.size)
        } finally { first.cancel() }
        val second=batch(listOf(a))
        try {
            second.start(false,state.next)
            withTimeout(2000) { while (state.loading) yield() }
            assertEquals("a:2:三体",calls.last())
            assertEquals(3,state.results.size)
            assertTrue(state.next.isEmpty())
        } finally { second.cancel() }
    }

    @Test fun editsCancelSecondaryAndASecondaryFailureNeverHidesPrimaryStatus()=runBlocking {
        val waiting=CompletableDeferred<Unit>()
        var state=SearchState("流浪地求")
        val batch=SearchBatch(this,state,listOf(a,b),mutableMapOf(),2,
            query={ _,_,_-> CatalogPage() },publish={ state=it },clock={0L},
            secondary={ site,_,_,_ ->
                if (site==b) error("unavailable")
                waiting.complete(Unit)
                awaitCancellation()
            })
        try {
            batch.start(false,emptyMap())
            withTimeout(2000) { waiting.await(); while (state.finished!=1) yield() }
            assertEquals(SearchPhase.Complete,state.sites[b.hash]?.phase)
            assertTrue(state.results.isEmpty())
            val before=state
            batch.cancel()
            yield()
            assertSame(before,state)
        } finally { batch.cancel() }
    }
}
