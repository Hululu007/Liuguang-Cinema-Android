package cn.liuguang.cinema

import cn.liuguang.cinema.data.Film
import cn.liuguang.cinema.ui.TvTitleIndex
import cn.liuguang.cinema.ui.buildTvIndex
import cn.liuguang.cinema.ui.tvCredits
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class TvCatalogPredictionsTest {
    private val movie = Film("one","a","雪线",year="2025",actor="王明，郭云山、王明",director="方丹")
    private val other = movie.copy(site="two",id="b")
    private val sequel = movie.copy(id="c",name="雪线 2",year="2026",actor="王明")
    private val words = TitlePronunciations(sequenceOf("雪线","雪线 2","郭云山","方丹","王明","历史中的影片"))

    @Test fun castAndDirectorUseOnlyAuthorizedCardsAndKeepSourceGroups() = runBlocking {
        val index = TvTitleIndex(words,listOf(movie,other,sequel))
        for (input in listOf("GYS","GuoYShan","guoyunshan")) {
            val hits = index.lookup(input)
            assertEquals("郭云山",hits.choices.first().title)
            assertEquals(setOf(movie,other),hits.previews.single().choices.toSet())
        }
        assertEquals(listOf("雪线","雪线 2"),index.lookup("FD").previews.map { it.film.name })
        assertEquals(2,index.lookup("WM").previews.size)
        assertEquals(1,TvTitleIndex(words,listOf(other)).lookup("GYS").previews.single().choices.size)
        assertTrue(index.lookup("lszdyp").previews.isEmpty())
        assertTrue(index.lookup("G").previews.isEmpty())
        assertTrue(TvTitleIndex(words,emptyList()).lookup("GYS").previews.isEmpty())
    }

    @Test fun fullCatalogKeepsLibraryWordsAndNeverCreatesAnUnverifiedCard() = runBlocking {
        val cards = (0..1650).asSequence().map { Film("one","item$it","片单$it") }
        val library = sequenceOf(Film("one","favorite","流浪地球"),Film("two","elsewhere","流浪地球二"))
        val index = buildTvIndex(cards,library,emptyList(),emptyList(),{ it=="one" },{ true })
        val match = index.lookup("liuldq")
        assertEquals("流浪地球",match.choices.single().title)
        assertTrue(match.previews.isEmpty())
        assertEquals("片单1599",index.lookup("pd1599").previews.single().film.name)
    }

    @Test fun unavailableCatalogDoesNotSupplyPrivateTitlesOrConsumeSlots() = runBlocking {
        val blocked = (0..1700).asSequence().map { Film("hidden","b$it","机密$it") }
        val index = buildTvIndex(blocked+sequenceOf(movie,other),emptySequence(),emptyList(),emptyList(),
            { it!="two" },{ it=="one" })
        assertTrue(index.lookup("jm").choices.isEmpty())
        assertEquals(listOf(movie),index.lookup("xx").previews.single().choices)
    }

    @Test fun skipUrlAndUnknownCastFieldsAndLimitLongLists() {
        assertEquals(listOf("方丹","王明","郭云山"),movie.tvCredits().toList())
        assertTrue(movie.copy(director="不详",actor="https://example.org/people/test").tvCredits().none())
        assertTrue(movie.copy(director="未知导演",actor="暂无").tvCredits().none())
        assertEquals(12,movie.copy(actor=(1..80).joinToString(",") { "演员$it" }).tvCredits().count())
    }
}
