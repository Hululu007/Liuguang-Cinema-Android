package cn.liuguang.cinema

import cn.liuguang.cinema.ui.deleteTvLetter
import cn.liuguang.cinema.ui.tvKeyChoices
import org.junit.Assert.*
import org.junit.Test

class TvKeypadTest {
    @Test fun keypadReachesEveryLetterAndDigitWithinOneDirectionOfTheCenter() {
        val groups = (1..9).map { tvKeyChoices(it) }
        assertTrue(groups.all { it.keys == setOf(2,4,5,6,8) })
        assertEquals(listOf("1","A","D","G","J","M","P","T","W"),groups.map { it[5] })
        val alphabet = groups.flatMap { it.values }.filter { it.single().isLetterOrDigit() }
        assertEquals(('0'..'9')+('A'..'Z'),alphabet.map { it.single() }.sorted())
        assertEquals("S",groups[6][8])
        assertEquals("Z",groups[8][8])
        assertEquals(" ",groups[0][6])
        assertThrows(IllegalArgumentException::class.java) { tvKeyChoices(10) }
    }

    @Test fun deleteOneUnicodeCodePointWithoutSplittingSurrogates() {
        assertEquals("电影",deleteTvLetter("电影🎬"))
        assertEquals("J",deleteTvLetter("J光"))
        assertEquals("",deleteTvLetter("D"))
        assertEquals("",deleteTvLetter(""))
    }
}
