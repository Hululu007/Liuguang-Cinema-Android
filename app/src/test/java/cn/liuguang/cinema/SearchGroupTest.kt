package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import org.junit.Assert.*
import org.junit.Test

class SearchGroupTest {
    @Test fun equivalentMainlandLabelsResumeButDifferentYearsRegionsOrDirectorsDoNot() {
        val original=first.copy(area="中国大陆",director="甲",lines=listOf(
            Line("主线",listOf(Episode("第01集","1"),Episode("第02集","2")))))
        val play=Playback(original)
        val target=original.copy(site="b",id="22",area="内地",lines=listOf(
            Line("线一",listOf(Episode("01","a"),Episode("02","b")))))
        listOf("大陆","内地","中国内地","中国大陆","中国").forEach {
            val same=target.copy(area=it)
            assertTrue(play.samePart(same,0,0))
            assertEquals(1,groupSearch(listOf(original,same)).size)
            assertEquals(listOf(same),listOf(same,original).recentWorks(4))
        }
        assertFalse(play.samePart(target,0,1))
        for (other in listOf(target.copy(year="2020"),target.copy(area="香港"),target.copy(director="乙"))) {
            assertFalse(play.samePart(other,0,0))
            assertEquals(2,listOf(other,original).recentWorks(4).size)
        }
        assertEquals(2,listOf(target.copy(year=""),original).recentWorks(4).size)
        assertEquals(2,listOf(target.copy(site="local"),original).recentWorks(4).size)
        assertEquals(2,listOf(target.copy(site="a"),original).recentWorks(4).size)
        val v1=target.copy(remark="更新至15集")
        val v2=target.copy(id="third",remark="全30集")
        val text=cn.liuguang.cinema.ui.sourceLabels(listOf(v1,v2)) { "同名站" to 2 }
        assertNotEquals(text.getValue(v1.identity).name,text.getValue(v2.identity).name)
        assertTrue(text.getValue(v2.identity).description.contains("仓 2"))
        assertTrue(text.getValue(v2.identity).description.contains("全30集"))
    }

    @Test fun sameWorkPosterFallbackIsInMemoryOnly() {
        val from=first.copy(picture="https://img.example.org/a.jpg",publicOnly=true)
        val to=first.copy(site="b",picture="https://img.example.org/b.jpg",publicOnly=true)
        val prepared=CoverArt.withPosterBackup(to,from)
        assertEquals(listOf(to.picture,from.picture),CoverArt.candidates(prepared,false).map { it.url })
        assertFalse(prepared.bookmark().toString().contains("a.jpg"))
        assertSame(to,CoverArt.withPosterBackup(to,from.copy(picture="http://127.0.0.1/private.jpg")))
        assertSame(to,CoverArt.withPosterBackup(to,from.copy(year="2021")))
        assertSame(to,CoverArt.withPosterBackup(to,from.copy(publicOnly=false)))
    }

    private val first = Film("a","id1","红色灯塔",year = "2026")
    private val other = Film("b","id2"," 红色灯塔 ",year = "2026")
    @Test fun switcherKeepsAlternateCutsWithoutMergingOrAutoplayingThem() {
        val match = other.copy(remark="30集")
        val additional = match.copy(id="extended",remark="30集 + 彩蛋")
        val source = first.copy(remark="30集")
        val rows = listOf(source,additional,other.copy(id="old",year="2006"),
            match,match,other.copy(id="nav",vodTag="folder"),other.copy(id="action",vodTag="action"))
        assertEquals(listOf(match,additional),source.switchCandidates(rows))
        assertEquals(listOf(1,1,1),groupSearch(listOf(source,additional,match)).map { it.choices.size })
    }

    @Test fun rejectedSourceCannotResetTheHandoffClock() {
        val item = Playback(first,start=83911)
        assertEquals(83911L,item.handoffPosition(0,false,false))
        assertEquals(83911L,item.handoffPosition(-1,false,false))
        assertEquals(85300L,item.handoffPosition(85300,false,false))
        assertEquals(0L,item.handoffPosition(0,true,false))
        assertEquals(0L,item.handoffPosition(83333,false,true))
        assertEquals(0L,item.copy(live=true).handoffPosition(1234,false,false))
    }

    @Test fun exactTitleAndYearKeepEverySite() {
        val extra = Film("extra","id1","孤岛")
        val single = groupSearch(listOf(first,extra,other))
        assertEquals(listOf(first,extra),single.map { it.film })
        assertEquals(listOf(first,other),single[0].choices)
        assertNotEquals(first.identity,other.identity)
    }
    @Test fun missingYearsMergeWithoutJoiningConflictingYearsOrCuts() {
        assertEquals(2,groupSearch(listOf(first,other.copy(year = "2025"))).size)
        for (year in listOf("未知","", "2026年"))
            assertEquals(1,groupSearch(listOf(first,other.copy(year = year))).size)
        assertEquals(1,groupSearch(listOf(first.copy(year = ""),other.copy(year = ""))).size)
        assertEquals(3,groupSearch(listOf(first,other,other.copy(id = "cut"))).size)
        val unknown = Film("c", "unknown", first.name)
        assertEquals(3,groupSearch(listOf(first,other.copy(year = "2025"),unknown)).size)
    }
    @Test fun remakesAreGroupedByYearBeforeCheckingDuplicateSites() {
        val older = first.copy(id = "old",year = "1995")
        val second = other.copy(id = "other-old",year = "1995")
        val ambiguous = other.copy(site="unknown",year = "")
        val result = groupSearch(listOf(first,older,ambiguous,second,other))
        assertEquals(listOf(listOf(first,other),listOf(older,second),listOf(ambiguous)),result.map { it.choices })
        val independent = listOf(first.copy(director = "John Smith"),other.copy(director = "John Doe"))
        assertEquals(2,groupSearch(independent).size)
        val a = first.copy(director = "张三 / 李四")
        val b = other.copy(director = "王五，李四")
        assertTrue(a.sameWorkAs(b))
        assertEquals(1,groupSearch(listOf(a,b)).size)
        assertEquals(3,groupSearch(listOf(a,b,first.copy(site="c",director="张三、王五"))).size)
    }
    @Test fun manyMatchingMirrorsKeepSourceOrder() {
        val batch = (1..650).map { first.copy(site = "$it",director = "导演",area = "中国大陆") }
        assertEquals(batch, groupSearch(batch + batch).single().choices)
    }
    @Test fun normalizedTitlesKeepSeasonsAndConflictingMetadataSeparate() {
        assertEquals(1,groupSearch(listOf(first,other.copy(name = "红色 灯塔【1080P】"))).size)
        assertEquals(2,groupSearch(listOf(first,other.copy(name = "红色灯塔第二季"))).size)
        assertEquals(2,groupSearch(listOf(first.copy(area = "大陆"),other.copy(area = "香港"))).size)
        assertEquals(1,groupSearch(listOf(first.copy(area = "中国大陆"),other.copy(area = "大陆"))).size)
        assertEquals(2,groupSearch(listOf(first.copy(director = "甲"),other.copy(director = "乙"))).size)
        assertEquals(1,groupSearch(listOf(first,first,other)).size)
    }
}
