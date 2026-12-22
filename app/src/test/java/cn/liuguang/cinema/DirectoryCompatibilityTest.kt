package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.catalog.*
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DirectoryCompatibilityTest {
    @Test fun proxyFallbackNeverRepeatsAnInheritedLocalHandler() {
        val params = hashMapOf("do" to "seg")
        val calls = mutableListOf<String>()
        open class Legacy : com.github.catvod.crawler.Spider() {
            override fun proxyLocal(query: MutableMap<String,String>): Array<Any?>? {
                calls += "local"
                return if (query["do"] == "ok") arrayOf(200,"text/plain","legacy") else null
            }
        }
        class Both : Legacy() {
            override fun proxy(query: MutableMap<String,String>): Array<Any?> {
                calls += "proxy"
                return arrayOf(200,"text/plain","new")
            }
        }
        assertNull(Legacy().directoryProxy(params))
        assertEquals(listOf("local"),calls)
        calls.clear()
        assertEquals("new",Both().directoryProxy(params)?.last())
        assertEquals(listOf("local","proxy"),calls)
        calls.clear()
        assertEquals("legacy",Both().directoryProxy(hashMapOf("do" to "ok"))?.last())
        assertEquals(listOf("local"),calls)
    }

    @Test fun nestedProxyKeepsExactSignedPayloadButCannotSelectAnotherSite() {
        val raw = "proxy://do=seg&site=other&id=7+1&%73ite=wrong&p=site=inside&sig=z%2B4%3D#tag"
        val expected = "http://127.0.0.1:18719/proxy?do=seg&id=7+1&p=site=inside&sig=z%2B4%3D&site=real"
        assertEquals(expected,SpiderProxyServer.bound(raw,18719,"real"))
        val output = SpiderProxyServer.rewriteM3u8("#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"$raw\"\n$raw",
            "https://example.org/live/index.m3u8",18719,"real")
        assertTrue(output.contains("URI=\"$expected\""))
        assertTrue(output.endsWith(expected))
    }

    @Test fun differentProvidersCanRunWhileSameAdapterWaitsAndCancellationReleasesItsLease() {
        val count = java.util.concurrent.atomic.AtomicInteger()
        val lru = RuntimeLru<String>(2) { count.incrementAndGet() }
        val first = lru.acquire("jar","foo") { "archive" }
        val other = java.util.concurrent.CompletableFuture<Boolean>()
        val blocked = java.util.concurrent.CountDownLatch(1)
        val canceled = java.util.concurrent.atomic.AtomicBoolean()
        val waiter = Thread {
            val parallel = lru.acquire("jar","bar") { error("second loader") }
            try {
                other.complete(parallel.value == first.value)
                blocked.countDown()
                val unexpected = lru.acquire("jar","foo") { error("stale loader") }
                unexpected.release()
                canceled.set(false)
            } catch (_: InterruptedException) {
                canceled.set(true)
            } finally { parallel.release() }
        }
        waiter.start()
        try {
            assertTrue(other.get(3,java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(blocked.await(1,java.util.concurrent.TimeUnit.SECONDS))
            waiter.interrupt()
            waiter.join(2000)
            assertFalse(waiter.isAlive)
            assertTrue(canceled.get())
            lru.closeAll()
            assertEquals(0,count.get())
        } finally { first.release() }
        assertEquals(1,count.get())
    }

    @Test fun concurrentNoticesNeverCrossSites() {
        com.github.catvod.utils.Notify.show("first")
        val other = java.util.concurrent.CompletableFuture.supplyAsync {
            com.github.catvod.utils.Notify.show("second")
            com.github.catvod.utils.Notify.consumeLast()
        }
        assertEquals("second",other.get(2,java.util.concurrent.TimeUnit.SECONDS))
        assertEquals("first",com.github.catvod.utils.Notify.consumeLast())
        assertEquals("",com.github.catvod.utils.Notify.consumeLast())
    }

    @Test fun spiderProxyRouteStaysBoundToCurrentSource() {
        val base = com.github.catvod.spider.Proxy.getProxyUrlDo("play")
        assertEquals("proxy://do=play",base)
        assertEquals("http://127.0.0.1:18719/proxy?do=play&id=7",SpiderProxyServer.map("$base&id=7",18719))
        val escaped = com.github.catvod.proxy.Proxy.getProxyUrlDo("片 库&site=another#")
        assertTrue(escaped.endsWith("%26site%3Danother%23"))
        assertFalse(escaped.contains("&site="))
    }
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

    @Test fun seasonAliasesShareOnlyOfficialSessionRequestsAndKeepDistinctSites() = runBlocking {
        val queries = java.util.concurrent.atomic.AtomicInteger()
        val directory = BiliDirectory { url, headers ->
            assertTrue(url.startsWith("https://api.bilibili.com/"))
            when {
                "/spi" in url -> {
                    assertFalse(headers.containsKey("Cookie"))
                    """{"code":0,"data":{"b_3":"visitor123"}}"""
                }
                "/nav" in url -> """{"data":{"wbi_img":{"img_url":"https://example.com/${"a".repeat(32)}.jpg","sub_url":"https://example.com/${"b".repeat(32)}.jpg"}}}"""
                "/pgc/view" in url -> {
                    assertEquals("SESSDATA=local", headers["Cookie"])
                    """{"code":0,"result":{"season_id":12,"title":"剧集","episodes":[{"aid":1,"cid":2,"id":3,"title":"01","badge":"会员"}]}}"""
                }
                else -> {
                    queries.incrementAndGet()
                    val guest = headers["Cookie"] == "buvid3=visitor123"
                    if (!guest) assertEquals("SESSDATA=local; buvid3=visitor123",headers["Cookie"])
                    if ("search_type=video" in url) """{"code":0,"data":{"result":[{"aid":8,"title":"投稿"}]}}"""
                    else """{"code":0,"data":{"result":[{"season_id":${if (guest) 13 else 12},"title":"<em>剧集</em>"},{"season_id":"1?url","title":"无效"}]}}"""
                }
            }
        }
        val a = site.copy(api="csp_HBBiliYSCAT")
        val b = site.copy(api="csp_BiliYsAmns", source="local-other")
        assertTrue(a.bili && b.bili && !b.copy(api="csp_BiliYsAmnsOther").bili)
        val query = CatalogRequest("search","剧集")
        assertEquals(listOf("ss12","av8"),directory.query(a,query,userSession="local").films.map { it.id })
        val other = directory.query(b,query,userSession="local")
        assertTrue(other.films.all { it.site == b.hash })
        assertEquals(3,queries.get())
        assertEquals("bili:1:2:3",directory.query(b,CatalogRequest("detail","ss12"),userSession="local")
            .films.single().lines.single().episodes.single().url)
        assertEquals("ss13",directory.query(b,query,linked=true,userSession="local").films.first().id)
        assertEquals(6,queries.get())
        directory.clearSession()
        directory.query(b,query,userSession="local")
        assertEquals(9,queries.get())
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

    @Test fun searchKeepsOneSeriesQueryAlongsideRegularBiliVideo() {
        val season = site.copy(key="series",api="csp_HBBiliYSCAT")
        val mirror = site.copy(key="movie",api="csp_BiliYsAmns")
        val sites = listOf(site,season,mirror,site.copy(key="video",api="csp_BiliCAT"))
        assertEquals(listOf(mirror,site),searchOrder(sites,mirror,emptyList(),emptyMap()))
        assertEquals(listOf(season),searchOrder(sites,site,emptyList(),emptyMap(),site))
        assertEquals(listOf(site),searchOrder(sites,site,emptyList(),emptyMap(),season))
    }
    @Test fun nativeListAndSettingsRetainTheirOwnShelves() {
        assertTrue(site.copy(api="csp_DouDouGuard").ownRecommendations)
        assertTrue(site.copy(api="csp_PianDan").ownRecommendations)
        assertTrue(site.copy(name="片单推荐",api="csp_Original").ownRecommendations)
        assertFalse(site.copy(api="csp_Other").ownRecommendations)
    }
    @Test fun aggregatePreservesSeparateSiteScopesAndInterleavesLargeShelves() {
        val v2 = site.copy(key="other",api="csp_BiliAmns")
        val a = (1..110).map { site.copy(key="s$it",api="csp_S$it") }
        val b = a.first().copy(source=base+"?other")
        val c1 = a.first().copy(source=base+"?third",key="t1",api="csp_T1")
        val c2 = a.first().copy(source=base+"?third",key="t2",api="csp_T2")
        val b2 = a.first().copy(source=base+"?other",key="o2",api="csp_O2")
        val all = a + site + b + b2 + c1 + c2 + v2
        val first = searchOrder(all,v2,emptyList(),emptyMap())
        assertEquals(v2,first.first())
        assertEquals(1,first.count { it.bili })
        // Current repository sites precede other repositories; remaining repositories interleave.
        val firstOther = first.indexOfFirst { it.source != base }
        assertEquals(111,firstOther)
        assertEquals(listOf(base+"?other",base+"?third",base+"?other",base+"?third"),first.drop(firstOther).map { it.source })
        assertEquals(115,first.size)
        val continuation = first.drop(96).associate { it.hash to 1 } + (b.hash to 2)
        val more = searchOrder(all,v2,emptyList(),continuation)
        assertEquals(19,more.size)
        assertEquals(b,more.last())
        assertEquals(listOf(site),searchOrder(listOf(site),v2,emptyList(),emptyMap()))
        assertFalse(searchOrder(all,v2,emptyList(),emptyMap(),site).any { it.bili })
    }

    @Test fun nativeFailuresKeepSpecificCausesWithoutLeakingPaths() {
        val failures = mapOf(
            "already opened by ClassLoader" to DirectoryFault.NATIVE_CONFLICT,
            "is 32-bit instead of 64-bit" to DirectoryFault.NATIVE_ABI,
            "library not found" to DirectoryFault.NATIVE_MISSING,
            "cannot locate symbol example" to DirectoryFault.NATIVE_DEPENDENCY,
            "No implementation found for example" to DirectoryFault.NATIVE_JNI,
            "not accessible for namespace" to DirectoryFault.NATIVE_NAMESPACE,
            "bad ELF magic" to DirectoryFault.NATIVE_FORMAT)
        for ((message,expected) in failures) {
            val result = DirectoryLibraries.failure(UnsatisfiedLinkError(message + " /data/private/account"))
            assertEquals(expected,result)
            assertFalse(result.text.contains("/data"))
            assertFalse(result.text.contains("account"))
        }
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
        val versioned = mapOf("lib/arm64-v8a/libcrypto.so.3" to elfArm64)
        assertEquals(setOf("libcrypto.so.3"),DirectoryLibraries.matching(versioned,"arm64-v8a",true).keys)
        assertTrue(DirectoryLibraries.hasCompatible(versioned,"arm64-v8a",true))
        assertFalse(DirectoryLibraries.hasCompatible(versioned,"armeabi-v7a",false))
        val outside = mapOf("custom/vendor/任意库.so" to elfArm64)
        assertEquals(setOf("任意库.so"),DirectoryLibraries.matching(outside,"arm64-v8a",true).keys)
        val generic = mapOf("custom/vendor/unrelated.so" to elfArm64,"raw/libother.so" to elfArm64,
            "jni/arm64-v8a/libhelper.so.2.0" to elfArm64)
        assertEquals(setOf("unrelated.so","libother.so","libhelper.so.2.0"),DirectoryLibraries.matching(generic,"arm64-v8a",true).keys)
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

    @Test fun proxyDelegateCannotBorrowAHostOrSiblingArchive() {
        val app = requireNotNull(JarFirstClassLoader::class.java.classLoader)
        val host = object : ClassLoader(app) {}
        val own = JarFirstClassLoader(host)
        val other = JarFirstClassLoader(host)
        assertFalse(own.permitsDelegate(app))
        assertFalse(own.permitsDelegate(own))
        assertFalse(own.permitsDelegate(host))
        assertFalse(own.permitsDelegate(other))
        assertFalse(own.permitsDelegate(object : ClassLoader(other) {}))
        assertFalse(own.permitsDelegate(object : ClassLoader(null) {}))
        assertTrue(own.permitsDelegate(object : ClassLoader(own) {}))
        assertTrue(own.permitsDelegate(object : ClassLoader(host) {}))
        assertTrue(own.permitsDelegate(object : ClassLoader(app) {}))
        val parent = own.bootstrapParent()
        assertFalse(own.permitsDelegate(parent))
        assertTrue(own.permitsDelegate(object : ClassLoader(parent) {}))
        assertFalse(other.permitsDelegate(object : ClassLoader(parent) {}))
    }

    @Test fun bootstrapParentPreservesHostAndDoesNotShadowTheChildInitializer() {
        val host = requireNotNull(JarFirstClassLoader::class.java.classLoader)
        val requests = mutableListOf<String>()
        val owner = JarFirstClassLoader(host) { name ->
            requests += name
            if (name == "fixture.NativeCallback") Runnable::class.java else null
        }
        val child = object : ClassLoader(owner.bootstrapParent()) {}
        assertSame(kotlin.Unit::class.java,child.loadClass("kotlin.Unit"))
        assertSame(Runnable::class.java,child.loadClass("fixture.NativeCallback"))
        assertThrows(ClassNotFoundException::class.java) { child.loadClass("com.github.catvod.spider.Init") }
        assertEquals(listOf("fixture.NativeCallback"),requests)
        assertThrows(ClassNotFoundException::class.java) { child.loadClass("fixture.Missing") }
        assertFalse(owner.owns(child.loadClass("kotlin.Unit")))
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

    @Test fun localAutoApprovalStillRequiresTheDeclaredDigest() {
        val bytes = archive("classes.dex")
        val spec = DirectoryPackage.parse("https://example.org/local.jar;md5;${"0".repeat(32)}")
        assertThrows(UserProblem::class.java) { spec.verify(bytes) }
        assertEquals(bytes.sha256(), DirectoryPackage.parse("https://example.org/local.jar").verify(bytes))
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val zip = png + ByteArray(900_000) + bytes
        assertEquals(8 + 900_000, DirectoryPackage.zipOffset(zip))
    }

    @Test fun nativeCacheNeverCrossesSameSizeUpdatesAndRebuildsCorruptZip() {
        val directory = java.nio.file.Files.createTempDirectory("cinema-component").toFile()
        val lib = "libcatalog.so"
        fun data(version: Int) = ByteArray(257) { (it + version).toByte() }
        fun prepare(version: Int) = checkNotNull(DirectoryLibraries.prepareFile(
            mapOf(lib to data(version)),directory,matched=true))
        fun contents(file: java.io.File) = java.util.zip.ZipFile(file).use { zip ->
            val entry = zip.getEntry("lib/$lib")
            assertEquals(ZipEntry.STORED,entry.method)
            zip.getInputStream(entry).use { it.readBytes() }
        }
        try {
            val old = prepare(1)
            val current = prepare(2)
            assertArrayEquals(data(2),contents(current))
            assertArrayEquals(data(1),contents(old))
            assertEquals(current,prepare(2))
            val damaged = current.readBytes()
            damaged[16384] = (damaged[16384].toInt() xor 1).toByte()
            assertTrue(current.setWritable(true,true))
            current.writeBytes(damaged)
            assertArrayEquals(data(2),contents(prepare(2)))
            assertEquals(2,directory.listFiles()!!.size)
        } finally {
            directory.listFiles()?.forEach { it.setWritable(true,true) }
            directory.deleteRecursively()
        }
    }

    @Test fun sessionLibraryImagesShareCacheButNotLoaderPaths() {
        val directory = java.nio.file.Files.createTempDirectory("cinema-libraries").toFile()
        try {
            val archive = requireNotNull(DirectoryLibraries.prepareFile(mapOf("libdir.so" to byteArrayOf(1,2,3)),directory,matched=true))
            val one = DirectoryLibraries.forSession(archive,"catalog" + "a".repeat(32))
            val two = DirectoryLibraries.forSession(archive,"catalog" + "b".repeat(32))
            assertNotEquals(one.absolutePath,two.absolutePath)
            assertFalse(java.nio.file.Files.isSameFile(one.toPath(),two.toPath()))
            assertArrayEquals(one.readBytes(),two.readBytes())
            assertEquals(one,DirectoryLibraries.forSession(archive,"catalog" + "a".repeat(32)))
            assertThrows(IllegalArgumentException::class.java) { DirectoryLibraries.forSession(archive,"../bad") }
            assertTrue(one.setWritable(true,true))
            assertTrue(one.delete())
            assertArrayEquals(archive.readBytes(),two.readBytes())
            assertTrue(archive.setReadOnly())
        } finally {
            directory.listFiles()?.forEach { it.setWritable(true,true) }
            directory.deleteRecursively()
        }
    }

    @Test fun extractedLibrariesOnlyReuseVerifiedNamesAndContents() {
        val directory = java.nio.file.Files.createTempDirectory("cinema-native").toFile()
        val files = mapOf("libdir.so" to byteArrayOf(3,4), "asset-v8.so" to byteArrayOf(8))
        try {
            assertNotEquals(DirectoryLibraries.cacheId(files),DirectoryLibraries.cacheId(files + ("libdir.so" to byteArrayOf(4,3))))
            assertEquals(DirectoryLibraries.cacheId(files),DirectoryLibraries.cacheId(files.entries.reversed().associate { it.toPair() }))
            assertNull(DirectoryLibraries.extractFiles(mapOf("../other.so" to byteArrayOf(8)),directory))
            assertNull(DirectoryLibraries.prepareFile(mapOf("lib/name.so" to byteArrayOf(8)),directory,matched=true))
            assertEquals(directory,DirectoryLibraries.extractFiles(files,directory))
            val first = directory.resolve("libdir.so")
            assertTrue(first.setWritable(true,true))
            first.writeBytes(byteArrayOf(0,0))
            assertEquals(directory,DirectoryLibraries.extractFiles(files,directory))
            assertArrayEquals(files["libdir.so"],first.readBytes())
        } finally {
            directory.listFiles()?.forEach { it.setWritable(true,true) }
            directory.deleteRecursively()
        }
    }

    @Test fun providerNoticesDoNotReplaceRealCategoriesOrBecomeFilms() {
        val home = """{"class":[{"type_id":"own","type_name":"原站分类"}],"filters":{"own":[]},"data":{"list":[]}}"""
        val loading = """{"vod_id":"1","vod_name":"爬虫组件加载中"}"""
        val failed = """{"vod_id":"error","vod_name":"爬虫组件加载失败","vod_remarks":"检查组件更新并重启"}"""
        for (notice in listOf(loading,failed)) {
            val extra = """{"list":[$notice]}"""
            val primary = home.replace("\"list\":[]","\"list\":[$notice]")
            for (result in listOf(DirectoryHome.merge(home) { extra },DirectoryHome.merge(primary) { error("no duplicate query") })) {
                val parsed = CatalogCodec.parse(result,site.hash)
                assertEquals("own",parsed.categories.single().id)
                assertTrue(parsed.films.isEmpty())
                assertTrue(JSONObject(result).getJSONObject("filters").has("own"))
            }
        }
        assertFalse(DirectoryPlaceholder.isPlaceholder("""{"list":[$loading,{"vod_id":"7","vod_name":"真实影片"}]}"""))
        assertFalse(DirectoryPlaceholder.isPlaceholder("""{"list":[{"vod_id":"7","vod_name":"真实影片","vod_remarks":"字幕加载中"}]}"""))
    }

    @Test fun nativeRecommendationsCanFinishWhilePrimaryStillReportsLoading() {
        val status = """{"list":[{"vod_name":"爬虫加载中，请稍等","vod_id":"loading"}]}"""
        val valid = """{"data":{"list":[{"vod_name":"原生推荐","vod_id":"8"}]}}"""
        assertEquals(status,DirectoryHome.merge(status) { error("not until last attempt") })
        var tries = 0
        assertEquals(valid,DirectoryHome.merge(status,lastAttempt=true) { tries++; valid })
        assertEquals(1,tries)
        for (fallback in listOf(status,"{}", "not-json", """{"code":403,"list":[{"vod_name":"test","vod_id":"7"}]}""")) {
            assertEquals(status,DirectoryHome.merge(status,lastAttempt=true) { fallback })
        }
        assertThrows(InterruptedException::class.java) {
            DirectoryHome.merge(status,lastAttempt=true) { throw InterruptedException() }
        }
        val denied = """{"code":403,"data":$status}"""
        assertNull(DirectoryPlaceholder.status(denied))
        assertThrows(UserProblem::class.java) { CatalogCodec.parse(denied,site.hash) }
        for (tip in listOf("组件读取失败","插件读取失败","爬虫读取失败")) {
            assertEquals(DirectoryFault.UPDATE,DirectoryPlaceholder.status(tip))
            assertEquals(tip,DirectoryHome.merge(tip,lastAttempt=true) { error("not a loading state") })
        }
    }

    @Test fun nativeHomeDoesNotReplaceAnInteractionOrRetryAnExplicitDenial() {
        val login = """{"list":[],"msg":"请先扫码登录"}"""
        val menu = """{"type":"menu","options":[{"name":"调整缓冲","action":"buffer"}]}"""
        val denied = """{"data":{"code":403,"list":[]}}"""
        for (raw in listOf(login,menu,denied))
            assertEquals(raw,DirectoryHome.merge(raw) { error("do not issue a second request") })
        assertEquals(menu,DirectoryHome.merge("{}") { menu })
    }

    @Test fun mixedDirectoryNoticesDontBecomeFilmsOrHideSignInActions() {
        val loading = JSONObject().put("vod_id","0").put("vod_name","爬虫加载中")
        val failure = JSONObject().put("vod_id","1").put("vod_name","组件读取失败")
        val retry = JSONObject(failure.toString()).put("vod_id","2").put("vod_remarks","点击登录")
        val movie = JSONObject().put("vod_id","3").put("vod_name","原站").put("vod_remarks","正在加载")
        val text = """{"list":[$loading,$retry,$movie,$failure]}"""
        assertNull(DirectoryPlaceholder.status(text))
        assertEquals(listOf("2","3"),CatalogCodec.parse(text,site.hash).films.map { it.id })
        assertNull(DirectoryPlaceholder.status("""{"list":[$retry]}"""))
        assertThrows(UserProblem::class.java) { CatalogCodec.parse("""{"list":[$loading]}""",site.hash) }
        assertNull(DirectoryPlaceholder.status("组件读取失败，请打开官网验证"))
    }

    @Test fun onlyUnambiguousLoadFailuresSurfaceWithoutAnotherBusyWait() {
        val title = "组件加载失败"
        val row = JSONObject().put("vod_name",title).put("vod_id","error")
        fun result(data: JSONObject) = """{"data":{"result":[$data]}}"""
        for (response in listOf(result(row),"[$row]",title)) {
            assertEquals(DirectoryFault.UPDATE,DirectoryPlaceholder.status(response))
            assertFalse(DirectoryPlaceholder.isPlaceholder(response))
        }
        for ((field,value) in listOf("vod_pic" to "poster","vod_id" to "https://example.org/item",
            "vod_play_url" to "正片","vod_tag" to "action","action" to "open","vod_name" to "组件加载失败，点击登录")) {
            assertNull(DirectoryPlaceholder.status(result(JSONObject(row.toString()).put(field,value))))
        }
        val home = """{"class":[{"type_id":"a","type_name":"目录"}]}"""
        assertThrows(InterruptedException::class.java) { DirectoryHome.merge(home) { throw InterruptedException() } }
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            DirectoryHome.merge(home) { throw java.util.concurrent.CancellationException() }
        }
    }

    @Test fun optionalRecommendationsMayLackANativeDependencyButRequiredCallsStillFail() {
        val home = """{"class":[{"type_id":"15","type_name":"原始片单"}],"list":[]}"""
        assertEquals(home,DirectoryHome.merge(home) { throw UnsatisfiedLinkError() })
        assertThrows(NoClassDefFoundError::class.java) {
            DirectoryHome.merge("{}") { throw NoClassDefFoundError() }
        }
        assertThrows(AssertionError::class.java) {
            DirectoryHome.merge(home) { throw AssertionError() }
        }
        for (text in listOf("请稍候，正在加载中…","正在初始化，请稍等","应用正在加载...","…组件加载中…")) {
            assertTrue(text,DirectoryPlaceholder.isPlaceholder(text))
        }
        for (text in listOf("加载","正在加载《电影》","正在加载中，点击登录","初始化","请稍候，加载已失败")) {
            assertNull(text,DirectoryPlaceholder.status(text))
        }
    }

    @Test fun networkVerificationStatusCannotMasqueradeAsAPosterOrEatAnAction() {
        val row = JSONObject().put("vod_name","站点验证").put("vod_id","notice").put("vod_remarks","请稍后再刷新")
        fun source(entry: JSONObject) = JSONObject().put("list",JSONArray().put(entry)).toString()
        assertEquals("VERIFICATION",DirectoryPlaceholder.status(source(row))?.name)
        val retry = JSONObject(row.toString()).put("vod_name","验证请求，请稍等…").put("vod_remarks","请稍后手动刷新！")
        assertEquals("VERIFICATION",DirectoryPlaceholder.status(source(retry))?.name)
        assertEquals("VERIFICATION",DirectoryPlaceholder.status(source(retry.put("vod_remarks","请稍后手动刷新当前页")))?.name)
        assertNull(DirectoryPlaceholder.status(source(retry.put("vod_remarks","请稍后手动刷新并登录"))))
        assertNull(DirectoryPlaceholder.status(source(retry.put("vod_remarks","请稍后手动刷新").put("vod_name","请扫码验证"))))
        val home = """{"class":[{"type_id":"a","type_name":"片单"}]}"""
        assertEquals(home,DirectoryHome.merge(home) { source(row) })
        for (field in listOf("vod_tag","vod_play_url","action","vod_pic","url","qr","qrcode","link","type_id")) {
            assertNull(field,DirectoryPlaceholder.status(source(JSONObject(row.toString()).put(field,"target"))))
        }
        for (text in listOf("扫码验证","点击验证","登录验证","验证，进入绑定","人机验证，点此搜索",
            "验证授权","安全验证，打开浏览器","验证之路","验证！请先通过验证码")) {
            assertNull(text,DirectoryPlaceholder.status(source(JSONObject(row.toString()).put("vod_name",text))))
        }
        assertNull(DirectoryPlaceholder.status(source(JSONObject(row.toString()).put("vod_remarks","验证中，点击重试"))))
        assertNull(DirectoryPlaceholder.status(source(JSONObject(row.toString()).put("vod_id","https://example.org/login"))))
        assertNull(DirectoryPlaceholder.status(source(JSONObject(row.toString()).put("vod_remarks","请稍后刷新或扫码验证"))))
        assertNull(DirectoryPlaceholder.status("""{"list":[$row,{"vod_id":"movie","vod_name":"影片"}]}"""))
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
        assertFalse(DirectoryInitPolicy.isWritableDclFailure(SecurityException("Writable dex file"), 33))
        assertFalse(DirectoryInitPolicy.isWritableDclFailure(SecurityException("Permission denied"), 35))
        assertFalse(DirectoryInitPolicy.isWritableDclFailure(UnsatisfiedLinkError("Test optional entry only"), 35))
        assertFalse(DirectoryInitPolicy.isWritableDclFailure(UnsatisfiedLinkError("dlopen failed: wrong ELF class"), 35))
        assertFalse(DirectoryInitPolicy.isWritableDclFailure(UnsatisfiedLinkError("not writable"), 35))
        assertTrue(DirectoryInitPolicy.isWritableDclFailure(
            java.lang.reflect.InvocationTargetException(UnsatisfiedLinkError("dlopen failed: writable file is not permitted")), 35))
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

    @Test fun localScriptAutoKeysIncludeRulesLanguageAndDigest() {
        val script = Site(base,"js","脚本",3,"https://example.org/drpy.js",ext="https://example.org/a.js")
        assertTrue(LocalDirectoryPolicy.needsAuto(script))
        assertEquals(LocalDirectoryPolicy.autoKey(script),LocalDirectoryPolicy.autoKey(script.copy(source=base+"?b")))
        assertNotEquals(LocalDirectoryPolicy.autoKey(script),LocalDirectoryPolicy.autoKey(script.copy(ext="https://example.org/b.js")))
        assertNotEquals(LocalDirectoryPolicy.autoKey(script),LocalDirectoryPolicy.autoKey(script.copy(api="https://example.org/drpy.py")))
        assertFalse(LocalDirectoryPolicy.needsAuto(script.copy(fromPeer=true)))
        val jar = site.copy(api="csp_Test",jar="https://example.org/app.jar;md5;${"a".repeat(32)}")
        assertNotEquals(LocalDirectoryPolicy.autoKey(jar),LocalDirectoryPolicy.autoKey(jar.copy(jar="https://example.org/app.jar")))
        assertEquals(LocalDirectoryPolicy.autoKey(jar),LocalDirectoryPolicy.autoKey(jar.copy(jar="https://example.org/app.jar;MD5;${"A".repeat(32)}")))
    }

    @Test fun declaredCuratedComponentsKeepTheirRealDirectoryAndRefresh() {
        val plain = Site(base,"douban","豆瓣",3,"csp_Douban")
        assertTrue(plain.curated)
        for (api in listOf("csp_Piandan","csp_PiandanGuard","csp_Doudou","csp_DoudouGuard",
            "csp_Douban","csp_DoubanGuard","csp_DoubanAmns","csp_DoubanCat")) {
            val original = plain.copy(api=api,jar="https://example.org/real.jar",ext=JSONObject().put("url","https://example.org/own-list.json"))
            assertFalse("$api was redirected to Douban",original.curated)
            assertTrue(original.requiresDirectory)
            assertFalse(original.builtIn)
        }
        assertFalse(plain.copy(api="csp_Piandan").curated)
        assertFalse(plain.copy(ext="https://example.org/custom.json").curated)
        assertFalse(plain.copy(ext=JSONObject()).curated)
    }

    @Test fun homePreservesNativeListsAndOnlyRequestsFallbackForEmptyLists() {
        for (raw in listOf("""[{"vod_id":"a","vod_name":"真实片单"}]""",
            """{"data":{"result":[{"vod_id":"a","vod_name":"真实片单"}]},"pagecount":3}""")) {
            assertEquals(raw,DirectoryHome.merge(raw) { error("unexpected homeVideoContent") })
            assertEquals("真实片单",CatalogCodec.parse(DirectoryHome.merge(raw) { error("duplicate") },site.hash).films.single().name)
        }
        val home = """{"class":[{"type_id":"own","type_name":"原站分类"}],"data":{"list":[]}}"""
        var calls = 0
        val merged = DirectoryHome.merge(home) { calls++; """[{"vod_id":"fresh","vod_name":"原站新片"}]""" }
        val page = CatalogCodec.parse(merged,site.hash)
        assertEquals(1,calls)
        assertEquals("own",page.categories.single().id)
        assertEquals("fresh",page.films.single().id)
        val offline = CatalogCodec.parse(DirectoryHome.merge(home) { error("offline") },site.hash)
        assertEquals("own",offline.categories.single().id)
        assertTrue(offline.films.isEmpty())
        val denied = DirectoryHome.merge(home) { """{"code":403,"list":[{"vod_id":"ad","vod_name":"不应显示"}]}""" }
        assertTrue(CatalogCodec.parse(denied,site.hash).films.isEmpty())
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
