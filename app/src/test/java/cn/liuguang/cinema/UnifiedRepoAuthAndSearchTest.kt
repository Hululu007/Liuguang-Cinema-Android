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

    @Test fun siteAccountAliasesAndProxyNormalizationCoverRealWorldSpiders() {
        // Common unambiguous spider cookie preference aliases map cleanly.
        assertEquals(LoginSite.QUARK, SiteAccounts.alias("quark_ck"))
        assertEquals(LoginSite.UC, SiteAccounts.alias("uc_ck"))
        assertEquals(LoginSite.BAIDU, SiteAccounts.alias("baidu_ck"))
        assertEquals(LoginSite.BAIDU, SiteAccounts.alias("bd_ck"))
        assertEquals(LoginSite.BILI, SiteAccounts.alias("bili_ck"))
        assertEquals(LoginSite.QUARK, SiteAccounts.alias("pan_quark_cookie"))
        // Ambiguous keys stay rejected.
        assertNull(SiteAccounts.alias("cookie"))
        assertNull(SiteAccounts.alias("token"))
        assertNull(SiteAccounts.alias("ucCookieOld"))

        // Local proxy rewrite accepts localhost:9978 and 127.0.0.1:9978 with query params.
        val rewritten = cn.liuguang.cinema.catalog.LocalProxyEndpoint.split()
            .route("http://localhost:9978/proxy?do=quark&type=m3u8&fid=abc123")
        assertEquals("proxy://do=quark&type=m3u8&fid=abc123", rewritten)
        val rewrittenLoopback = cn.liuguang.cinema.catalog.LocalProxyEndpoint.split()
            .route("http://127.0.0.1:9978/proxy?do=uc&id=99")
        assertEquals("proxy://do=uc&id=99", rewrittenLoopback)

        // EpisodeAddress normalizes proxy://?do= and preserves push:// cloud shares cleanly.
        val site = Site("https://repo.example.org/cfg.json", "s1", "Cloud", 3, "csp_Cloud", jar = "https://repo.example.org/a.jar")
        val film = Film(site.hash, "v1", "测试", lines = listOf(Line("夸克", listOf(Episode("1", "id1")))))
        val playback = Playback(film, 0, 0)
        val proxySpec = EpisodeAddress.extract(site, playback, "id1", """{"url":"proxy://?do=quark&id=1"}""")
        assertEquals("proxy://do=quark&id=1", proxySpec.choices.first().url)
        val pushSpec = EpisodeAddress.extract(site, playback, "id1", """{"url":"push://https://pan.quark.cn/s/abcdef123456"}""")
        assertTrue(pushSpec.choices.first().url.contains("pan.quark.cn/s/abcdef123456"))

        // BootstrapParent keeps Init$* inner classes local to child DEX loaders (fixes native payload Init$Loader collision).
        val outer = cn.liuguang.cinema.catalog.JarFirstClassLoader(javaClass.classLoader!!) { name ->
            if (name == "com.github.catvod.spider.Init\$Loader") String::class.java else null
        }
        val parent = outer.bootstrapParent()
        assertThrows(ClassNotFoundException::class.java) { parent.loadClass("com.github.catvod.spider.Init") }
        assertThrows(ClassNotFoundException::class.java) { parent.loadClass("com.github.catvod.spider.Init\$Loader") }
        assertThrows(ClassNotFoundException::class.java) { parent.loadClass("com.github.catvod.Init\$Holder") }

        // Helper main-looper shield contains only non-fatal com.github.catvod.* UI faults.
        val spiderUiNpe = NullPointerException("null Context").apply {
            stackTrace = arrayOf(
                StackTraceElement("android.widget.LinearLayout", "<init>", "LinearLayout.java", 242),
                StackTraceElement("com.github.catvod.spider.merge.D.f", "run", "SourceFile", 591)
            )
        }
        val hostNpe = NullPointerException("host bug").apply {
            stackTrace = arrayOf(
                StackTraceElement("cn.liuguang.cinema.catalog.DirectoryService", "onBind", "DirectoryService.kt", 729)
            )
        }
        assertTrue(cn.liuguang.cinema.catalog.DirectoryService.shouldContainHelperMainLooperError(spiderUiNpe))
        assertFalse(cn.liuguang.cinema.catalog.DirectoryService.shouldContainHelperMainLooperError(hostNpe))
        assertFalse(cn.liuguang.cinema.catalog.DirectoryService.shouldContainHelperMainLooperError(OutOfMemoryError()))
    }
}
