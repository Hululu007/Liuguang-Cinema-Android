package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.link.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BackupTest {
    private val history = SyncRow(HISTORY,"movie5",500L,"a".repeat(64),"夜航","蓝光","第 3 集",5678L,15000L)
    private val repo = SyncRow(REPOS,"https://example.org/source.json",1,title = "家庭放映室")
    private val example = PortableLibrary(listOf(history,repo), mapOf("theme" to "summerLight","speed" to "3.0"))
    @Test fun onlySelectedCategoriesRoundTrip() {
        val expected = example.filter(ALL xor REPOS)
        val pass = "口令 with space 11".toCharArray()
        val first = expected.seal(pass)
        val second = expected.seal(pass)
        assertFalse(first.contentEquals(second))
        assertFalse(String(first).contains("movie5"))
        assertEquals(expected,PortableLibrary.open(first,pass))
        assertEquals(0,PortableLibrary.open(second,pass).repositories.size)
        assertThrows(UserProblem::class.java) { PortableLibrary.open(first,"wrong pass".toCharArray()) }
        first[first.lastIndex] = (first.last().toInt() xor 1).toByte()
        assertThrows(UserProblem::class.java) { PortableLibrary.open(first,pass) }
        assertThrows(UserProblem::class.java) { PortableLibrary.open(first.copyOf(30),pass) }
        assertThrows(UserProblem::class.java) { PortableLibrary.open(ByteArray(BackupFile.LIMIT + 1),pass) }
    }
    @Test fun untrustedContentCannotGrantAccessOrChangeNetworkSettings() {
        fun payload(settings: Map<String,String>,rows: List<SyncRow> = listOf(history)) =
            JSONObject().put("schema",1).put("rows",JSONArray(rows.map { it.json() })).put("settings",JSONObject(settings)).toString()
        for ((name,value) in mapOf("link.peer" to "other","link.enabled" to "true","ua" to "abc", "folders" to "content://x",
            "speed" to "99","scale" to "NaN","directory.anything" to "a".repeat(64),"private" to "false","engine" to "cmd")) {
            assertThrows(IllegalArgumentException::class.java) { PortableLibrary.decode(payload(mapOf(name to value))) }
        }
        for (row in listOf(history.copy(position = 15001),history.copy(line = "https://example.org/secret"),
            history.copy(id = "a?token=b"),repo.copy(id = "http://127.0.0.1/internal"),
            repo.copy(id = "https://example.org/api?key=x"),repo.copy(site = "a".repeat(64)),
            repo.copy(scope = 3),repo.copy(value = "cookie"))) {
            assertThrows(IllegalArgumentException::class.java) { PortableLibrary.decode(payload(emptyMap(),listOf(row))) }
        }
        assertThrows(IllegalArgumentException::class.java) { PortableLibrary.decode(payload(emptyMap(),listOf(history,history))) }
        assertEquals(example,PortableLibrary.decode(payload(example.choices,example.rows)))
    }
}
