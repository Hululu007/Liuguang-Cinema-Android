package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class MediaIndexTest {
    @Test fun oldParserCannotRepopulateAfterClearOrSync() {
        val lock = Any()
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            var source = "before"
            val slot = VaultIndex(lock,{ source }) { value ->
                if (value == "before") {
                    entered.countDown()
                    check(resume.await(3,TimeUnit.SECONDS))
                }
                value
            }
            val reading = executor.submit<String> { slot.get() }
            assertTrue(entered.await(2,TimeUnit.SECONDS))
            synchronized(lock) { source = "new"; slot.invalidate() }
            assertEquals("new",slot.get())
            resume.countDown()
            assertEquals("new",reading.get(3,TimeUnit.SECONDS))
            assertEquals("new",slot.get())
            synchronized(lock) { source = ""; slot.invalidate() }
            assertEquals("",slot.get())
        } finally {
            resume.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun largeTvRailReusesTheSameSnapshotAndKeepsVaultBoundaries() {
        val a = Any()
        val parses = AtomicInteger()
        val data = JSONObject().apply {
            repeat(300) { i -> put("item$i",Resume(position=i*1000L,duration=400000).json().put("updated",1000L+i)) }
        }.toString()
        val index = VaultIndex(a,{ data }) { parses.incrementAndGet(); ProgressIndex(it) }
        repeat(300) { i ->
            assertEquals(i*1000L,index.get().read("item$i").position)
            assertEquals(1000L+i,index.get().updated("item$i"))
        }
        assertEquals(1,parses.get())
        val b = VaultIndex(Any(),{ "{}" },::ProgressIndex)
        assertEquals(0L,b.get().read("item5").position)
        assertEquals(5000L,index.get().read("item5").position)
        index.invalidate()
        assertEquals(5000L,index.get().read("item5").position)
        assertEquals(2,parses.get())
    }

    @Test fun episodeLookupKeepsExactUniqueAndAmbiguousCasesSeparate() {
        val rows = JSONObject()
        fun add(id: String,label: String,ms: Long) {
            rows.put(id+":"+label.sha256(),Resume(episode=label,position=ms).json())
        }
        add("x","第02集",2200)
        add("y","2",3300)
        add("x","S02E02",4600)
        val one = ProgressIndex(rows.toString())
        assertEquals(2200L,one.read("x","2").position)
        assertEquals(3300L,one.read("y","第2集").position)
        assertEquals(4600L,one.read("x","S02E02").position)
        add("x","第2集",5500)
        val two = ProgressIndex(rows.toString())
        assertEquals(0L,two.read("x","2").position)
        assertEquals(5500L,two.read("x","第2集").position)
        assertEquals(2200L,one.read("x","2").position)
    }

    @Test fun favouritesRetainSourceIdentityAndOriginalOrder() {
        val a = Film("src1","12","甲")
        val b = Film("src2","12","乙")
        val records = JSONArray().put(a.bookmark().put("identity",a.identity)).put(b.bookmark().put("identity",b.identity))
        val films = SavedFilms(records.toString())
        assertEquals(2,films.size)
        assertTrue(films.contains(a.identity))
        assertTrue(films.contains(b.identity))
        assertFalse(films.contains(Film("other","12","甲").identity))
        assertEquals(listOf("甲","乙"),films.films.map { it.name })
        assertSame(films.films,films.films)
    }
}
