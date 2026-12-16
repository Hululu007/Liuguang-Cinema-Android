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
    @Test fun keepDifferentYearsMissingYearsAndAmbiguousVersionsSeparate() {
        for (year in listOf("2025","未知","", "2026年")) {
            assertEquals(2,groupSearch(listOf(first,other.copy(year = year))).size)
        }
        assertEquals(2,groupSearch(listOf(first.copy(year = ""),other.copy(year = ""))).size)
        assertEquals(3,groupSearch(listOf(first,other,other.copy(id = "cut"))).size)
    }
}
