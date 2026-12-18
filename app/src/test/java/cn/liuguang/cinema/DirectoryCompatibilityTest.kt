package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.catalog.*
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DirectoryCompatibilityTest {
    private val base = "https://example.org/box/root.json"
    private val site = Site(base,"book","频道",3,"csp_BiliGuard",ext=JSONObject()
        .put("json","https://example.org/bili.json").put("cookie","fixture-never-send"))
    private fun archive(vararg files:String) = ByteArrayOutputStream().let { out ->
        ZipOutputStream(out).use { zip ->
            for (name in files) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(ByteArray(128) { it.toByte() })
                zip.closeEntry()
            }
        }
        out.toByteArray()
    }

    @Test fun onlyBoundaryDirectionMarksAreFormatting() {
        val bytes = archive("classes.dex","assets/posts.json")
        val digest = MessageDigest.getInstance("MD5").digest(bytes).hex()
        val address = "https://example.org/app.jar?rev=1"
        assertEquals(bytes.sha256(),DirectoryPackage.parse("$address; MD5 ;\u200f$digest\u200e").verify(bytes))
        assertEquals(bytes.sha256(),DirectoryPackage.parse("$address;sha256;${bytes.sha256().uppercase()}").verify(bytes))
        assertThrows(UserProblem::class.java) { DirectoryPackage.parse("$address;md5;${digest.take(8)}\u200e${digest.drop(8)}") }
        assertThrows(UserProblem::class.java) { DirectoryPackage.parse("$address;md5;$digest;") }
        assertThrows(UserProblem::class.java) { DirectoryPackage.parse("$address;md5;$digest").verify(archive("classes.dex")) }
        assertThrows(UserProblem::class.java) { DirectoryPackage.parse(address).verify(archive("classes.dex","../entry")) }
        assertThrows(UserProblem::class.java) { DirectoryPackage.parse(address).verify(archive("configuration.json")) }
    }

    @Test fun namedComponentsDoNotShareAuthorityAcrossFilesOrRepositories() {
        val doc = JSONObject("""{"spider":[{"n":"default","v":"./main.jar"},{"n":"extra","v":"../extra.jar"}],
            "sites":[{"key":"a","api":"csp_A"},{"key":"b","api":"csp_B","spider":"default"},
            {"key":"c","api":"csp_Other","spider":"extra"},{"key":"d","api":"csp_Bili"},
            {"key":"e","api":"csp_E","jar":"/special.jar","spider":"extra"}]}""")
        val a = CatalogCodec.repository(base,"A",doc)
        val b = CatalogCodec.repository(base+"?second","B",doc)
        val groups = directoryGroups(listOf(a,b)) { false }
        assertEquals(listOf(2,1,1,2,1,1),groups.map { it.count })
        assertEquals(6,groups.map { it.id }.distinct().size)
        assertEquals("https://example.org/box/main.jar",groups.first().address)
        assertEquals("https://example.org/extra.jar",groups[1].address)
        assertEquals("https://example.org/special.jar",groups[2].address)
        assertEquals(5,directoryGroups(listOf(a,b)) { it.componentId == groups.first().id }.size)
    }

    @Test fun biliOnlyAcceptsOfficialVideoIdsAndKeepsPublisherDataSeparate() = runBlocking {
        var count = 0
        val directory = BiliDirectory { url, headers ->
            count++
            assertFalse(url.contains("fixture") || headers.values.any { it.contains("fixture") })
            when {
                url.startsWith("https://example.org") -> {
                    assertTrue(headers.isEmpty())
                    """{"class":[{"type_id":"peizhi","type_name":"设置"},{"type_id":"海洋","type_name":"海洋"}]}"""
                }
                "/popular?" in url -> """{"code":0,"data":{"list":[{"aid":8,"title":"<em>作品</em>","pic":"//example.org/a"},{"aid":"-8","title":"无效"}]}}"""
                "/view?aid=8" in url -> """{"code":0,"data":{"aid":8,"title":"作品","pages":[{"part":"正片","cid":1},{"part":"续篇","cid":3}]}}"""
                else -> error("unexpected call")
            }
        }
        val home = directory.query(site,CatalogRequest("home"))
        assertTrue(site.builtIn && site.publicOnly && !site.requiresDirectory)
        assertEquals("海洋",home.categories.last().id)
        assertFalse(home.categories.any { it.id=="peizhi" })
        val card=home.films.single()
        assertEquals(site.hash,card.site)
        assertEquals("作品",card.name)
        assertEquals("av8",card.id)
        val full = directory.query(site,CatalogRequest("detail",card.id)).films.single()
        assertEquals(listOf("bili:8:1:0","bili:8:3:0"),full.lines.single().episodes.map { it.url })
        assertTrue(runCatching { directory.query(site,CatalogRequest("detail","av8?x=1")) }.exceptionOrNull() is UserProblem)
        assertEquals(3,count)
    }

    @Test fun verificationIsNotAnEmptySuccessfulSearch() = runBlocking {
        val directory = BiliDirectory { url, headers ->
            when {
                "/spi" in url -> """{"code":0,"data":{"b_3":"12345678"}}"""
                "/nav" in url -> """{"data":{"wbi_img":{"img_url":"https://example.com/${"a".repeat(32)}.jpg","sub_url":"https://example.com/${"b".repeat(32)}.jpg"}}}"""
                else -> {
                    assertEquals("buvid3=12345678",headers["Cookie"])
                    assertTrue("w_rid=" in url && "keyword=a%20b%26c" in url)
                    """{"code":0,"data":{"v_voucher":"requested"}}"""
                }
            }
        }
        val result=runCatching { directory.query(site,CatalogRequest("search","a b&c")) }
        assertEquals(BiliDirectory.verification,result.exceptionOrNull()?.message)
        assertTrue(BiliDirectory.verificationUrl("1/{pg}").startsWith("https://space.bilibili.com/1/"))
    }

    @Test fun aggregatePreservesSeparateSiteScopesAndInterleavesLargeShelves() {
        val v2 = site.copy(key="other",api="csp_BiliAmns")
        val a = (1..110).map { site.copy(key="s$it",api="csp_S$it") }
        val b = a.first().copy(source=base+"?other")
        val all = a + site + b + v2
        val first = searchOrder(all,v2,emptyList(),emptyMap())
        assertEquals(v2,first.first())
        assertEquals(1,first.count { it.bili })
        assertTrue(first.indexOf(b) in 1..3)
        assertEquals(112,first.size)
        val continuation = first.drop(96).associate { it.hash to 1 } + (b.hash to 2)
        val more = searchOrder(all,v2,emptyList(),continuation)
        assertEquals(17,more.size)
        assertEquals(b,more.last())
        assertEquals(listOf(site),searchOrder(listOf(site),v2,emptyList(),emptyMap()))
        assertFalse(searchOrder(all,v2,emptyList(),emptyMap(),site).any { it.bili })
    }

    @Test fun nativeSoWithoutLibPrefixAndPrefixedJarAreRecognized() {
        val elfArm64 = ByteArray(64).apply {
            this[0] = 127; this[1] = 69; this[2] = 76; this[3] = 70
            this[4] = 2; this[5] = 1; this[16] = 3; this[18] = 183.toByte()
        }
        val zipBytes = ByteArrayOutputStream().let { out ->
            ZipOutputStream(out).use { zip ->
                zip.putNextEntry(ZipEntry("classes.dex"))
                zip.write(ByteArray(128) { it.toByte() })
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("assets/huaban-v8.so"))
                zip.write(elfArm64)
                zip.closeEntry()
            }
            out.toByteArray()
        }
        val tmp = java.io.File.createTempFile("native-so-", ".jar")
        try {
            tmp.writeBytes(zipBytes)
            assertTrue(DirectoryLibraries.hasNativeEntries(tmp))
        } finally { tmp.delete() }
        val allMatched = DirectoryLibraries.matching(mapOf("assets/huaban-v8.so" to elfArm64), "arm64-v8a", true)
        assertTrue("huaban-v8.so" in allMatched)
        val loadableOnly = DirectoryLibraries.matching(mapOf("assets/huaban-v8.so" to elfArm64), "arm64-v8a", true, loadableOnly = true)
        assertTrue(loadableOnly.isEmpty())
        val pngHeader = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val disguised = pngHeader + zipBytes
        assertEquals(8, DirectoryPackage.zipOffset(disguised))
        assertEquals(disguised.sha256(), DirectoryPackage.parse("https://example.org:25252/spider.jar").verify(disguised))
    }

    @Test fun publicEndpointAllowsNonStandardPublicPortsAndRejectsPrivate() {
        assertTrue(Net.isPublicEndpoint("http://example.org:25252/a.js"))
        assertTrue(Net.isPublicEndpoint("https://1.1.1.1:8443/v.m3u8"))
        assertFalse(Net.isPublicEndpoint("http://127.0.0.1:25252/a.js"))
        assertFalse(Net.isPublicEndpoint("http://192.168.1.2:8080/a.js"))
        assertFalse(Net.isPublicEndpoint("http://nas.local:8080/a.js"))
        assertFalse(Net.isPublicEndpoint("http://user:pass@example.org:25252/a.js"))
    }

    @Test fun jarFirstClassLoaderKeepsFrameworkParentFirstAndTriesJarBeforeHost() {
        var lookups = 0
        val host = JarFirstClassLoader::class.java.classLoader ?: ClassLoader.getSystemClassLoader()
        val loader = JarFirstClassLoader(host) { name ->
            lookups++
            if (name == "fixture.JarOnly") String::class.java else throw ClassNotFoundException(name)
        }
        assertFalse(JarFirstClassLoader.preferParent("com.github.catvod.utils.Util"))
        assertFalse(JarFirstClassLoader.preferParent("com.github.catvod.Init"))
        assertFalse(JarFirstClassLoader.preferParent("com.github.catvod.net.OkHttp"))
        assertFalse(JarFirstClassLoader.preferParent("okhttp3.OkHttpClient"))
        assertTrue(JarFirstClassLoader.preferParent("android.content.Context"))
        assertTrue(JarFirstClassLoader.preferParent("androidx.compose.runtime.State"))
        assertTrue(JarFirstClassLoader.preferParent("org.json.JSONObject"))
        assertTrue(JarFirstClassLoader.preferParent("com.github.catvod.crawler.Spider"))
        assertTrue(JarFirstClassLoader.preferParent("com.github.catvod.crawler.SpiderDebug"))
        assertEquals(String::class.java, loader.loadClass("fixture.JarOnly"))
        assertEquals(1, lookups)
        loader.loadClass("java.lang.StringBuilder")
        assertEquals(1, lookups)
        assertEquals(kotlin.Unit::class.java, loader.loadClass("kotlin.Unit"))
        assertTrue(lookups >= 2)
        assertFalse(loader.owns(String::class.java))
    }

    @Test fun localImportRelaxesDeclaredDigestButDefaultVerifyStaysStrict() {
        val bytes = archive("classes.dex")
        val spec = DirectoryPackage.parse("https://example.org/local.jar;md5;${"0".repeat(32)}")
        assertThrows(UserProblem::class.java) { spec.verify(bytes) }
        assertEquals(bytes.sha256(), spec.verify(bytes, strictChecksum = false))
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val zip = png + ByteArray(900_000) + bytes
        assertEquals(8 + 900_000, DirectoryPackage.zipOffset(zip))
    }

    @Test fun placeholderLoadingListsAreDetectedButNormalCataloguesAreNot() {
        assertTrue(DirectoryPlaceholder.isPlaceholder("""{"class":[],"list":[{"vod_id":"1","vod_name":"爬虫组件加载中"}]}"""))
        assertTrue(DirectoryPlaceholder.isPlaceholder("初始化中"))
        assertFalse(DirectoryPlaceholder.isPlaceholder("""{"list":[{"vod_id":"1","vod_name":"实际影片"}]}"""))
        val many = (1..9).joinToString(",") { """{"vod_id":"$it","vod_name":"加载中$it"}""" }
        assertFalse(DirectoryPlaceholder.isPlaceholder("""{"list":[$many]}"""))
    }

    @Test fun writableDexFailureTriggersUmaskRetryOnlyOnAndroid14Plus() {
        assertEquals(0b010_111_111, DirectoryInitPolicy.RETRY_UMASK)
        assertTrue(DirectoryInitPolicy.isWritableDclFailure(
            java.lang.reflect.InvocationTargetException(SecurityException("Writable dex file is not allowed")), 34))
        assertTrue(DirectoryInitPolicy.isWritableDclFailure(UnsatisfiedLinkError("writable"), 35))
        assertFalse(DirectoryInitPolicy.isWritableDclFailure(SecurityException("x"), 33))
        assertFalse(DirectoryInitPolicy.isWritableDclFailure(IllegalArgumentException("x"), 36))
    }

    @Test fun runtimeLruIsolatesSessionsBoundsSizeAndDisposesEvictedWhenIdle() {
        val closed = mutableListOf<String>()
        val lru = RuntimeLru<String>(6) { closed += it }
        val held = lru.acquire("a") { "rt-a" }
        assertEquals("rt-a", held.value)
        val secondA = lru.acquire("a") { error("duplicated runtime") }
        assertEquals("rt-a", secondA.value)
        secondA.release()
        for (i in 2..7) {
            val lease = lru.acquire("k$i") { "rt-k$i" }
            assertEquals("rt-k$i", lease.value)
            lease.release()
        }
        assertTrue("rt-a" !in closed)
        held.release()
        assertEquals("rt-a", closed.last())
        assertFalse("rt-k1" in closed)
        val first = lru.acquire("x") { "rt-x" }
        val other = lru.acquire("y") { "rt-y" }
        assertEquals("rt-x", first.value)
        assertEquals("rt-y", other.value)
        first.release()
        other.release()
    }

    @Test fun localDirectoryPolicyAutoEnablesOnlyNonPeerAndDedupesSameJarUrl() {
        val local = Site("https://example.org/a.json", "a", "A", 3, "csp_X", jar = "https://example.org/app.jar")
        val otherSource = local.copy(source = "https://example.org/b.json", key = "b")
        assertTrue(LocalDirectoryPolicy.needsAuto(local))
        assertFalse(LocalDirectoryPolicy.needsAuto(local.copy(fromPeer = true)))
        assertEquals(LocalDirectoryPolicy.autoKey(local), LocalDirectoryPolicy.autoKey(otherSource))
        assertNotEquals(LocalDirectoryPolicy.autoKey(local),
            LocalDirectoryPolicy.autoKey(local.copy(jar = "https://example.org/other.jar")))
    }

    @Test fun biliVerificationStoresSessionAndTriggersOnRiskControl() = runBlocking {
        var stage = 0
        val directory = BiliDirectory { url, headers ->
            when {
                "/spi" in url -> """{"code":0,"data":{"b_3":"12345678","b_4":"abcdefgh"}}"""
                "/nav" in url -> """{"data":{"wbi_img":{"img_url":"https://example.com/${"a".repeat(32)}.jpg","sub_url":"https://example.com/${"b".repeat(32)}.jpg"}}}"""
                else -> {
                    if (stage == 0) """{"code":-352,"message":"risk"}"""
                    else {
                        assertTrue(headers["Cookie"].orEmpty().contains("bili_ticket=verified123"))
                        assertEquals("TestUA/1.0", headers["User-Agent"])
                        """{"code":0,"data":{"numPages":1,"result":[{"bvid":"BV1xx411c7mD","title":"测试视频","pic":"//example.org/p.jpg","author":"UP"}]}}"""
                    }
                }
            }
        }
        assertEquals(BiliDirectory.verification, runCatching { directory.query(site, CatalogRequest("search", "测试")) }.exceptionOrNull()?.message)
        assertFalse(directory.completeVerification("bili_ticket=bad", "TestUA/1.0", "测试"))
        stage = 1
        assertTrue(directory.completeVerification("buvid3=abc12345; bili_ticket=verified123", "TestUA/1.0", "测试"))
        val page = directory.query(site, CatalogRequest("search", "测试"))
        assertEquals("BV1xx411c7mD", page.films.single().id)
        assertTrue(cn.liuguang.cinema.ui.isAllowedBiliVerifyHost("search.bilibili.com"))
        assertTrue(cn.liuguang.cinema.ui.isAllowedBiliVerifyHost("static.geetest.com"))
        assertFalse(cn.liuguang.cinema.ui.isAllowedBiliVerifyHost("evil.example.com"))
    }

    @Test fun episodeExtractPreservesProxyUrlsAndDetailAllowsFallbackId() {
        val spider = Site(base, "sp", "站点", 3, "csp_Demo", jar = "https://example.org:25252/s.jar")
        val play = Playback(singleFilm("片名", "id-1", spider.hash))
        val extracted = EpisodeAddress.extract(spider, play, "id-1", """{"parse":0,"url":"proxy://do=play&id=1"}""")
        assertEquals("proxy://do=play&id=1", extracted.choices.single().url)
        val nonStd = EpisodeAddress.extract(spider, play, "id-1", """{"parse":0,"url":"http://example.org:25252/live.m3u8"}""")
        assertEquals("http://example.org:25252/live.m3u8", nonStd.choices.single().url)
        val detail = CatalogCodec.parse("""{"list":[{"vod_play_from":"线路1","vod_play_url":"第1集${'$'}play-1"}]}""",
            spider.hash, fallbackId = "vid-99")
        assertEquals("vid-99", detail.films.single().id)
        assertEquals("play-1", detail.films.single().lines.single().episodes.single().url)
        val tagged = CatalogCodec.parse("""{"list":[{"vod_id":"act_1","vod_name":"夸克扫码配置","vod_tag":"action"}]}""", spider.hash)
        assertEquals("action", tagged.films.single().vodTag)
        val rewritten = SpiderProxyServer.rewriteM3u8("#EXTM3U\nproxy://do=seg&id=1\n", "https://example.org/index.m3u8", 18888, "hash99")
        assertTrue(rewritten.contains("http://127.0.0.1:18888/proxy?do=seg&id=1&site=hash99"))
    }

    @Test fun spiderActionParserCredentialReuseAndBiliSessionIsolation() = runBlocking {
        val qrAction = cn.liuguang.cinema.ui.SpiderActionParser.parse(
            """{"actionId":"quark_qr","title":"夸克扫码","imageUrl":"proxy://do=qr&t=1","msg":"请使用夸克扫描"}"""
        ) { "http://127.0.0.1:9999/proxy?do=qr&t=1&site=abc" }
        assertEquals("qrcode", qrAction.type)
        assertEquals("http://127.0.0.1:9999/proxy?do=qr&t=1&site=abc", qrAction.imageUrl)
        assertEquals(LoginSite.QUARK, qrAction.suggestedLogin)

        val multi = cn.liuguang.cinema.ui.SpiderActionParser.parse(
            """{"actionId":"cfg","title":"网盘配置","msg":[{"id":"cookie","name":"Cookie","selectData":"默认:=a,备用:=b"}]}"""
        )
        assertEquals("input", multi.type)
        assertEquals(1, multi.fields.size)
        assertEquals(listOf("默认" to "a", "备用" to "b"), multi.fields.single().choices)

        com.github.catvod.utils.Path.seedVirtual(mapOf("quark_cookie.txt" to "k=v"))
        try {
            assertTrue(com.github.catvod.utils.Path.exists("/virtual/TV/quark_cookie.txt"))
            assertEquals("k=v", com.github.catvod.utils.Path.read("/virtual/TV/quark_cookie.txt"))
        } finally {
            com.github.catvod.utils.Path.clearVirtual()
        }
        assertEquals("", com.github.catvod.utils.Path.read("/virtual/TV/quark_cookie.txt"))

        val seenCookies = mutableListOf<String>()
        val biliDir = BiliDirectory { url, headers ->
            when {
                "/spi" in url -> """{"code":0,"data":{"b_3":"12345678","b_4":"abcdefgh"}}"""
                "/nav" in url -> """{"data":{"wbi_img":{"img_url":"https://example.com/${"a".repeat(32)}.jpg","sub_url":"https://example.com/${"b".repeat(32)}.jpg"}}}"""
                else -> {
                    seenCookies += headers["Cookie"].orEmpty()
                    """{"code":0,"data":{"numPages":1,"result":[{"bvid":"BV1xx411c7mD","title":"本地登录复用","pic":"//example.org/p.jpg","author":"UP"}]}}"""
                }
            }
        }
        biliDir.query(site, CatalogRequest("search", "测试"), linked = false, userSession = "MY_SESS_123")
        assertTrue(seenCookies.last().contains("SESSDATA=MY_SESS_123"))
        biliDir.query(site, CatalogRequest("search", "测试"), linked = true, userSession = "MY_SESS_123")
        assertFalse(seenCookies.last().contains("SESSDATA"))
    }
}
