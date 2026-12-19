package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import org.junit.Assert.*
import org.junit.Test

class SearchGroupTest {
    private val first = Film("a","id1","红色灯塔",year = "2026")
    private val other = Film("b","id2"," 红色灯塔 ",year = "2026")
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
