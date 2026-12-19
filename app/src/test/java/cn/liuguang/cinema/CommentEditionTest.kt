package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class CommentEditionTest {
    private val drama=Playback(Film("site","a","三体",year="2023",remark="共30集",genre="国产剧",
        lines=listOf(Line("蓝光",(1..30).map { Episode("第${it}集","part-$it") }))))
    private val cartoon=CommentSeries(CommentSource.Bili,"ss101","三体","2022",emptyList(),CommentKind.Animation,15)
    private val tv=cartoon.copy(id="ss202",kind=CommentKind.Series,year="2023",total=30)

    @Test fun timeAndTypeRatherThanTitleAlone() {
        assertEquals("2022",CommentMetadata.year("1670630400"))
        assertEquals("2022",CommentMetadata.year("1670630400000"))
        assertEquals("2023",CommentMetadata.year("2023-01-15 21:30"))
        assertEquals("",CommentMetadata.year("0"))
        val edition=CommentEdition(drama)
        assertFalse(edition.accepts(cartoon))
        assertFalse(edition.accepts(cartoon.copy(year="2023",total=30)))
        assertFalse(edition.accepts(tv.copy(total=15)))
        assertTrue(edition.accepts(tv))
        assertEquals(listOf(tv),CommentMatcher.choose(listOf(cartoon,tv),"三体","2023",edition))
        assertTrue(CommentMatcher.choose(listOf(cartoon),"三体","2023",edition).isEmpty())
        assertFalse(edition.compatibleLength(CommentEpisode("1","正片",1,1500_000),2622_208))
        assertTrue(edition.compatibleLength(CommentEpisode("1","正片",1,2580_000),2622_208))
        assertTrue(edition.compatibleLength(CommentEpisode("1","正片",1,0),2622_208))
        val unknown=CommentEdition(drama.copy(film=drama.film.copy(genre="",remark="",year="")))
        assertFalse(unknown.accepts(cartoon.copy(year="",total=0)))
        assertNotEquals(edition.cacheKey,unknown.cacheKey)
    }

    @Test fun keepsCorrectAnimationAndSeasonWhenKnown() {
        val anime=CommentEdition(drama.copy(film=drama.film.copy(year="2022",genre="国产动漫",remark="全15话")))
        assertTrue(anime.accepts(cartoon))
        assertFalse(anime.accepts(tv))
        assertFalse(anime.accepts(cartoon.copy(title="三体 第二季")))
        assertEquals(2,CommentMetadata.season("剧名 S02E03"))
        assertEquals(12,CommentMetadata.season("剧名 第十二季"))
        assertEquals(1,CommentMetadata.season("剧名 第一季"))
        assertTrue(cartoon.description.contains("动画"))
        assertTrue(tv.description.contains("30集"))
    }

    @Test fun ignoresWrongAnimationEvenWhenItIsTheFirstProvider() = runBlocking {
        val visited=mutableListOf<String>()
        val api=CommentCatalog(http=CommentHttp { url,_,_,_ ->
            visited+=url.substringBefore('?')
            when {
                "search/all" in url -> """{"code":0,"data":{"result":[{"result_type":"media_bangumi","data":[{"season_id":101,"title":"三体","index_show":"全15话","pubtime":1670630400}]}]}}"""
                "/qwtv/search" in url -> """{"data":[{"id":"liveaction","title":"三体","year":2023}]}"""
                "/qwtv/drama/details" in url -> """{"data":{"episodeList":[{"sid":"right","title":"第1集","episodeNo":1}]}}"""
                "/EPISODE/right" in url -> """[{"p":"3.5,1,25,65280,0,0,0","d":"电视剧"}]"""
                else -> error("Wrong version queried")
            }.toByteArray()
        })
        val match=CommentMatcher.match(api,drama,listOf(listOf(CommentSource.Bili),listOf(CommentSource.Renren)),0,2622208) {}
        assertEquals(CommentSource.Renren,match?.window?.match?.source)
        assertEquals("电视剧",match?.cues?.single()?.text)
        assertTrue(visited.none { "/season" in it || "list.so" in it })
    }

    @Test fun metadataOnlyInSeasonDetailStillProtectsTheWrongEdition() = runBlocking {
        var called=false
        val api=CommentCatalog(http=CommentHttp { url,_,_,_ ->
            when {
                "search/all" in url -> """{"code":0,"data":{"result":[{"result_type":"media_ft","data":[{"season_id":101,"title":"三体"}]}]}}"""
                "/season?" in url -> { called=true; """{"result":{"season_id":101,"title":"三体","type_name":"国创","publish":{"pub_time":"2022-12-10"},"episodes":[{"cid":3001,"title":"1","duration":1413000}]}}""" }
                else -> error("Should not request comments")
            }.toByteArray()
        })
        assertNull(CommentMatcher.match(api,drama,listOf(listOf(CommentSource.Bili)),0,2622208) {})
        assertTrue(called)
    }
}
