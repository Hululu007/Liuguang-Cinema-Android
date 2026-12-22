package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import com.github.catvod.utils.Path
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class UnifiedRepoAuthAndSearchTest {
    @Test fun pathCredentialBridgeIsThreadScopedAndMapsOnlyKnownCredentialFiles() {
        val creds = mapOf(
            "quark_cookie" to "__puus=q_token",
            "uc_cookie" to "__puus=uc_token",
            "baidu_cookie" to "BDUSS=bd_token",
            "bili_cookie" to "SESSDATA=bili_token",
            "ali_access_token" to "ali_bearer_xyz"
        )
        Path.setCredentialBridge { key -> creds[key] }
        try {
            assertTrue(Path.exists("/sdcard/TV/quark.txt"))
            assertEquals("__puus=q_token", Path.read("/sdcard/TV/quark.txt"))
            assertEquals("__puus=q_token", Path.read("quark_cookie.txt"))
            assertEquals("__puus=uc_token", Path.read("/storage/emulated/0/uc_cookie.txt"))
            assertEquals("BDUSS=bd_token", Path.read("baidu.txt"))
            assertEquals("SESSDATA=bili_token", Path.read("bili_cookie.txt"))
            assertEquals("ali_bearer_xyz", Path.read("ali_access_token.txt"))
            // Ambiguous filenames must not receive credentials.
            assertEquals("", Path.read("token.txt"))
            assertEquals("", Path.read("cookie.txt"))
            assertEquals("", Path.read("random.txt"))

            // Another thread must NOT observe this thread's credential bridge.
            val otherThreadValue = AtomicReference<String>("unset")
            val latch = CountDownLatch(1)
            Thread {
                otherThreadValue.set(Path.read("/sdcard/TV/quark.txt"))
                latch.countDown()
            }.start()
            latch.await()
            assertEquals("", otherThreadValue.get())
        } finally {
            Path.setCredentialBridge(null)
        }
        assertEquals("", Path.read("/sdcard/TV/quark.txt"))
    }

    @Test fun searchPrioritizesCurrentRepositoryInOrderGroupingAndFiltering() {
        val repoA = "https://repo-a.example.org/config.json"
        val repoB = "https://repo-b.example.org/config.json"
        val repoC = "https://repo-c.example.org/config.json"
        val a1 = Site(repoA, "a1", "A站1", 1, "https://a1.example.org/api")
        val a2 = Site(repoA, "a2", "A站2", 1, "https://a2.example.org/api")
        val b1 = Site(repoB, "b1", "B站1", 1, "https://b1.example.org/api")
        val b2 = Site(repoB, "b2", "B站2", 1, "https://b2.example.org/api")
        val c1 = Site(repoC, "c1", "C站1", 1, "https://c1.example.org/api")

        val ordered = searchOrder(listOf(b1, c1, a1, b2, a2), a2, emptyList(), emptyMap(), null, repoA)
        assertEquals(listOf(a2, a1, b1, c1, b2), ordered)

        val currentRepoHashes = setOf(a1.hash, a2.hash)
        val filmB = Film(b1.hash, "1", "星际穿越", year = "2014")
        val filmA = Film(a1.hash, "2", "星际穿越", year = "2014")
        val filmOther = Film(c1.hash, "3", "星际穿越之谜", year = "2014")

        val grouped = groupSearch(listOf(filmB, filmA), preferredSites = currentRepoHashes, selectedSite = a2.hash)
        assertEquals(1, grouped.size)
        assertEquals(a1.hash, grouped.single().film.site)
        assertEquals(listOf(a1.hash, b1.hash), grouped.single().choices.map { it.site })

        val ranked = SearchFilter().groups(listOf(filmB, filmOther, filmA), "星际穿越", currentRepoHashes, a2.hash)
        assertEquals(a1.hash, ranked.first().film.site)

        val onlyCurrent = SearchFilter(currentRepoOnly = true).groups(listOf(filmB, filmOther, filmA), "星际穿越", currentRepoHashes, a2.hash)
        assertEquals(1, onlyCurrent.size)
        assertEquals(a1.hash, onlyCurrent.single().film.site)
    }

    @Test fun searchInterleavesDuplicateSpiderApisAndSerializesSameApiOutsideTimeout() = runBlocking {
        val repoA = "https://repo-a.example.org/config.json"
        val jar = "https://repo-a.example.org/spider.jar"
        val s1 = Site(repoA, "v1", "V1", 3, "csp_AppV7", jar = jar)
        val s2 = Site(repoA, "v2", "V2", 3, "csp_AppV7", jar = jar)
        val s3 = Site(repoA, "v3", "V3", 3, "csp_AppV7", jar = jar)
        val w1 = Site(repoA, "w1", "W1", 3, "csp_Wobg", jar = jar)
        val otherRepo = Site("https://repo-b.example.org/config.json", "b1", "B1", 3, "csp_Other", jar = "https://repo-b.example.org/b.jar")

        // Within current repo, duplicate spider APIs are interleaved while keeping all current-repo sites before other repos.
        val ordered = searchOrder(listOf(s1, s2, s3, w1, otherRepo), s1, emptyList(), emptyMap(), null, repoA)
        assertEquals(listOf(s1, w1, s2, s3, otherRepo), ordered)

        // Same-API sites serialize BEFORE firstTimeoutMs starts, so 3 sequential 90ms calls all succeed under a 160ms timeout,
        // while a distinct API runs in parallel.
        val sameApiActive = AtomicInteger()
        val sameApiPeak = AtomicInteger()
        val totalActive = AtomicInteger()
        val totalPeak = AtomicInteger()
        var state = SearchState("三体")
        val batch = SearchBatch(this, state, listOf(s1, s2, s3, w1), mutableMapOf(), 4,
            query = { site, _, _ ->
                val totalNow = totalActive.incrementAndGet()
                totalPeak.updateAndGet { maxOf(it, totalNow) }
                if (site.api == "csp_AppV7") {
                    val apiNow = sameApiActive.incrementAndGet()
                    sameApiPeak.updateAndGet { maxOf(it, apiNow) }
                }
                try {
                    delay(90)
                    CatalogPage(films = listOf(Film(site.hash, site.key, "三体")))
                } finally {
                    if (site.api == "csp_AppV7") sameApiActive.decrementAndGet()
                    totalActive.decrementAndGet()
                }
            }, publish = { state = it }, clock = { System.nanoTime() / 1_000_000L }, firstTimeoutMs = 160L)
        try {
            batch.start(false, emptyMap())
            withTimeout(4000) { while (state.loading) yield() }
            assertEquals(1, sameApiPeak.get())
            assertTrue("Distinct spider APIs should still run concurrently", totalPeak.get() >= 2)
            assertEquals(0, state.errors)
            assertEquals(4, state.results.size)
        } finally {
            batch.cancel()
        }
    }
}
