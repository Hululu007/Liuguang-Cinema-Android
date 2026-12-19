package cn.liuguang.cinema

import android.content.Context
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.link.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.zip.*
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class LinkedDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app: Context = instrumentation.targetContext
    private fun testArchive(optional: Boolean = false, library: Boolean = false): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { jar ->
            if (library) {
                ZipFile(app.applicationInfo.sourceDir).use { appFile ->
                    val abi = android.os.Build.SUPPORTED_ABIS.first { value ->
                        appFile.getEntry("lib/$value/libandroidx.graphics.path.so") != null
                    }
                    val entry = appFile.getEntry("lib/$abi/libandroidx.graphics.path.so")
                    jar.putNextEntry(ZipEntry("lib/$abi/libdirectory_sample.so"))
                    appFile.getInputStream(entry).use { it.copyTo(jar) }
                    jar.closeEntry()
                }
            }
            if (optional) {
                jar.putNextEntry(ZipEntry("fixture/optional"))
                jar.closeEntry()
            }
            ZipFile(instrumentation.context.applicationInfo.sourceDir).use { apk ->
                apk.entries().asSequence().filter { it.name.matches(Regex("classes[0-9]*\\.dex")) }.forEach { entry ->
                    jar.putNextEntry(ZipEntry(entry.name))
                    apk.getInputStream(entry).use { it.copyTo(jar) }
                    jar.closeEntry()
                }
            }
        }
        return bytes.toByteArray()
    }
    private suspend fun fixture(catalog: Catalog): Repository {
        val raw = JSONObject().put("sites", JSONArray().put(JSONObject().put("key","link-fixture")
            .put("type",3).put("name","目录验收").put("api","csp_NiuLai").put("jar","https://example.org/example.jar")
            .put("ext",Base64.getEncoder().encodeToString(ByteArray(65).apply { this[0] = 1 }))))
        val repo = catalog.import("https://example.org/box.json",raw.toString(),"目录验收").entries.single()
        val site = repo.sites.single()
        catalog.revoke(site)
        assertFalse(catalog.authorized(site))
        catalog.trust(site,catalog.review(site,testArchive()))
        assertTrue(catalog.authorized(site))
        return repo
    }

    @Test fun nativeDirectoryLibrary() {
        check(BuildConfig.DEBUG)
        assumeTrue(android.os.Build.VERSION.SDK_INT >= 30)
        CinemaData.initialize(app)
        runBlocking {
            val catalog = CinemaData.catalog
            val raw = JSONObject().put("spider","https://example.org/native.jar")
                .put("sites",JSONArray().put(JSONObject().put("key","native").put("name","本地库")
                    .put("api","csp_NativeExample").put("type",3)))
            val repo = catalog.import("https://example.org/native.json",raw.toString(),"库测试").entries.single()
            val site = repo.sites.single()
            try {
                catalog.trust(site,catalog.review(site,testArchive(library=true)))
                val row = catalog.query(site,CatalogRequest("home")).films.single()
                assertEquals("native-test",row.id)
            } finally { catalog.remove(repo); CinemaData.vault.flush() }
        }
    }

    @Test fun sameKeyDoesNotExposeAnotherDirectorySession() {
        check(BuildConfig.DEBUG)
        val first = object : android.content.ContextWrapper(app) {
            override fun getApplicationContext() = this
        }
        val second = object : android.content.ContextWrapper(app) {
            override fun getApplicationContext() = this
        }
        val previous = com.github.catvod.Init.context()
        try {
            com.github.catvod.Init.init(first)
            val original = com.github.catvod.utils.Local("repeated")
            original.set("fixture","first")
            assertEquals("first",com.github.catvod.utils.Local("repeated").get("fixture"))
            com.github.catvod.Init.init(second)
            val separate = com.github.catvod.utils.Local("repeated")
            assertNull(separate.get("fixture"))
            separate.set("fixture","second")
            com.github.catvod.utils.Local.clearAll()
            assertNull(separate.get("fixture"))
            com.github.catvod.Init.init(first)
            assertEquals("first",com.github.catvod.utils.Local("repeated").get("fixture"))
            com.github.catvod.utils.Local.clearAll()
        } finally {
            com.github.catvod.Init.init(previous)
        }
    }

    @Test fun directorySessionBoundaries() {
        check(BuildConfig.DEBUG)
        CinemaData.initialize(app)
        runBlocking {
            val catalog = CinemaData.catalog
            val sites = JSONArray()
            for (key in listOf("a","b")) sites.put(JSONObject().put("key",key).put("name",key)
                .put("api","csp_Stateful").put("ext",key).put("type",3))
            val raw = JSONObject().put("spider","https://example.org/test.jar").put("sites",sites)
            val repo = catalog.import("https://example.org/sessions.json",raw.toString(),"目录会话").entries.single()
            val first = repo.sites.first()
            try {
                catalog.trust(first,catalog.review(first,testArchive(optional=true)))
                suspend fun home(site: Site = first, peer: Boolean = false) =
                    catalog.query(site,CatalogRequest("home"),peer,reload=true).films.single().id
                val pid = home().substringBefore('-')
                // A normal second read hits the in-memory home cache. Count actual
                // invocations through explicit refreshes and distinct category keys.
                assertEquals("$pid-a-1",catalog.query(first,CatalogRequest("home")).films.single().id)
                assertEquals("$pid-a-2",home())
                assertEquals("$pid-b-1",home(repo.sites.last()))
                val pages = (1..3).map { number ->
                    async { catalog.query(first,CatalogRequest("category","row-$number")).films.single().id }
                }.awaitAll().sorted()
                assertEquals(listOf("$pid-a-3","$pid-a-4","$pid-a-5"),pages)
                val remote = home(peer=true)
                assertNotEquals(pid,remote.substringBefore('-'))
                assertTrue(remote.endsWith("-a-1"))
                if (android.os.Build.VERSION.SDK_INT >= 29) assertEquals("$pid-a-6",home())
                val slow = withTimeoutOrNull(700) { catalog.query(first,CatalogRequest("category","hang")) }
                assertNull(slow)
                assertTrue(withTimeout(6000) { home() }.endsWith("-a-1"))
                catalog.share(first,false)
                assertTrue(home().endsWith("-a-1"))
                catalog.revoke(first)
                assertTrue(runCatching { home() }.exceptionOrNull() is UserProblem)
            } finally {
                catalog.remove(repo)
                CinemaData.vault.flush()
            }
        }
    }

    @Test fun isolatedCatalogAndScope() {
        check(BuildConfig.DEBUG)
        CinemaData.initialize(app)
        runBlocking {
            val catalog = CinemaData.catalog
            val repo = fixture(catalog)
            val site = repo.sites.single()
            try {
                // This fixture checks the isolated UID on every initialization.
                val home = catalog.query(site,CatalogRequest("home"),linked = true)
                assertEquals("cinema",home.categories.single().id)
                catalog.share(site,false)
                assertFalse(catalog.sharedSites().contains(site))
                assertTrue(runCatching { catalog.query(site,CatalogRequest("search","星光"),true) }.isFailure)
                catalog.share(site,true)
                val movie = catalog.query(site,CatalogRequest("detail","42"),true).films.single()
                assertEquals(2,movie.lines.size)
                assertEquals("https://media.w3.org/2010/05/sintel/trailer.mp4",movie.lines[1].episodes[1].url)
                catalog.revoke(site)
                assertFalse(catalog.authorized(site))
            } finally {
                catalog.remove(repo)
                CinemaData.vault.flush()
            }
        }
    }

    @Test fun synchronizationVisitsAllLocalBookmarksAcrossSessionRecreation() {
        check(BuildConfig.DEBUG && app.packageName.endsWith(".debug"))
        CinemaData.initialize(app)
        runBlocking {
            val store = CinemaData.vault
            val catalog = CinemaData.catalog
            val keys = listOf("private","link.enabled","link.peer","link.scopes","link.seen","link.sendCursor",
                "link.importCursor","history","favorites","progress")
            val before = keys.associateWith { store.string(it) }
            val origin = "https://example.org/sync-pages.json"
            check(catalog.entries.value.none { it.origin == origin })
            val repo = catalog.import(origin, """{"sites":[{"key":"sync-pages","name":"同步回归","type":1,"api":"https://catalog.example.org/api"}]}""",
                "同步回归").entries.single()
            val site = repo.sites.single()
            try {
                val peer = Peer("192.168.1.2","b".repeat(64),"同步回归","c".repeat(64))
                store.put("private",false)
                store.put("link.enabled",true)
                store.put("link.peer",peer.json())
                store.put("link.scopes",HISTORY or FAVORITES)
                store.put("link.seen",null)
                store.put("link.sendCursor",null)
                store.put("progress",null)
                fun bookmarks(kind: String, count: Int) = JSONArray((1..count).map { index ->
                    val film = Film(site.hash,"$kind:$index=part+1","作品$index")
                    film.bookmark().put("identity",film.identity).put("updated",1)
                })
                store.put("history",bookmarks("history",300))
                store.put("favorites",bookmarks("favorite",700))
                val visited = mutableSetOf<String>()
                repeat(3) { round ->
                    // Recreate the endpoint like catalog-triggered reconnects, retaining only
                    // the device's persisted digest cursor, not a live in-memory position.
                    val sync = DeviceSync(store,catalog,peer,kotlinx.coroutines.flow.MutableStateFlow(""))
                    val frame = JSONObject().put("rows",JSONArray()).put("clock",System.currentTimeMillis())
                    val oldCursor = store.string("link.sendCursor")
                    if (round == 1) {
                        val skipped = sync.accept(frame.put("skipReplyRows",true),HISTORY or FAVORITES)
                        assertEquals(0, skipped.getJSONArray("rows").length())
                        sync.delivered()
                        assertEquals(oldCursor, store.string("link.sendCursor"))
                        frame.remove("skipReplyRows")
                    }
                    val response = sync.accept(frame,HISTORY or FAVORITES)
                    assertTrue(response.getBoolean("paged"))
                    assertEquals(oldCursor, store.string("link.sendCursor"))
                    if (round == 0) {
                        val retry = sync.accept(frame,HISTORY or FAVORITES)
                        assertEquals(response.getJSONArray("rows").toString(), retry.getJSONArray("rows").toString())
                    }
                    val rows = response.getJSONArray("rows").objects().map(SyncRow::read)
                    assertTrue(rows.size <= MAX_ROWS)
                    assertTrue(response.toString().toByteArray().size < LinkFrames.MAX)
                    assertTrue(rows.none { it.key in visited })
                    visited += rows.map { it.key }
                    assertEquals(1000 - visited.size,response.getInt("remaining"))
                    sync.delivered()
                }
                assertEquals("",store.string("link.sendCursor"))
                assertEquals(1000,visited.size)
                assertEquals(300,store.array("history").length())
                assertEquals(700,store.array("favorites").length())
            } finally {
                catalog.remove(repo)
                before.forEach { (key,value) -> store.put(key,value) }
                store.flush()
            }
        }
    }

    @Test fun parsesBluetoothOnlyAndDualRouteInvitationsOnAndroid() {
        val addr = "02:00:00:BB:BB:BB"
        val binding = "pin=${"a".repeat(64)}&code=${"b".repeat(64)}&name=TEST-PC-ABC"
        val raw = "liuguang://site/v1?host=10.0.2.2&$binding"
        assertEquals(LinkPath.LAN,Invitation.parse(raw).peer.path)
        val direct = Invitation.parse(raw.replace("host=10.0.2.2","host=") + "&bt=1")
        assertEquals(listOf(LinkPath.RADIO),direct.withRadio(addr,true).peer.routes())
        val combined = Invitation.parse("$raw&bt=1")
        assertEquals(listOf(LinkPath.LAN,LinkPath.RADIO),combined.withRadio(addr,false).peer.routes())
        assertThrows(UserProblem::class.java) { Invitation.parse("$raw&bt=1&bt=1") }
    }

    @Test fun windowsService() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("windows") == "1")
        check(BuildConfig.DEBUG && app.packageName.endsWith(".debug"))
        val invite = File(app.filesDir,"invite.tmp")
        val usb = InstrumentationRegistry.getArguments().getString("cable")=="1"
        val pages = InstrumentationRegistry.getArguments().getString("pages")=="1"
        if (pages) check(android.os.Build.HARDWARE == "ranchu" && app.packageName == "cn.liuguang.cinema.qa.debug")
        val radio = InstrumentationRegistry.getArguments().getString("radioAddress").orEmpty()
        val invitation = try {
            val raw = invite.readText().trim()
            if (radio.isEmpty()) Invitation.parse(raw) else {
                check(android.os.Build.HARDWARE in setOf("ranchu","goldfish") && radio.matches(Regex("[0-9A-F]{2}:00:00:BB:BB:BB")))
                check(BluetoothRoute.choices(app).any { it.address == radio })
                // The relay is deliberately radio-only. Validate the desktop fixture
                // before changing transport, and never include the QR payload in logs.
                check(raw.startsWith("liuguang://site/v1?host=10.0.2.2&")) {
                    "Expected emulator LAN invitation (length=${raw.length},scheme=${raw.startsWith("liuguang://site/")},lan=${"host=10.0.2.2" in raw},cable=${"cable=1" in raw})"
                }
                val desktop = Invitation.parse(raw)
                check(!desktop.offersRadio && desktop.peer.path == LinkPath.LAN)
                val bridged = Invitation.parse(raw.replace("host=10.0.2.2","host=") + "&bt=1")
                check(bridged.peer.pin == desktop.peer.pin && bridged.code == desktop.code)
                bridged.withRadio(radio, true)
            }
        } finally { invite.delete() }
        if (usb) check(invitation.peer.path==LinkPath.USB && invitation.peer.host.isEmpty() && !invitation.offersRadio)
        CinemaData.initialize(app)
        val store = CinemaData.vault
        val catalog = CinemaData.catalog
        check(Peer.read(store.json("link.peer")) == null) { "This test requires a disposable debug profile" }
        check(!store.flag("private")) { "History sync requires a fresh non-private debug profile" }
        val capture = InstrumentationRegistry.getArguments().getString("captureLink") == "1"
        check(!capture || android.os.Build.HARDWARE == "ranchu")
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            runBlocking {
                val repo = fixture(catalog)
                val site = repo.sites.single()
                // Seed from the same account-free isolated path that the desktop requests.
                val movie = catalog.query(site,CatalogRequest("detail","42"),linked = true).films.single()
                if (pages) {
                    check(store.bookmarked("favorites").isEmpty())
                    store.put("favorites",JSONArray((1..1020).map { n ->
                        val item = Film(site.hash,"mobile-$n","安卓批量$n")
                        item.bookmark().put("identity",item.identity).put("updated",1)
                    }))
                }
                store.record(Playback(movie,line=1,index=1),41412,100000)
                assertEquals(41412L,store.resume(movie).position)
                if (store.bookmarked("favorites").none { it.identity == movie.identity }) store.toggleFavorite(movie)
                store.put("next",false)
                val choicesFile=File(app.filesDir,"preferences-v2.txt")
                val contract=if (choicesFile.isFile && android.os.Build.HARDWARE in setOf("ranchu","goldfish")) {
                    val sample=try { choicesFile.readLines().associate { it.substringBefore('=') to it.substringAfter('=') } }
                        finally { choicesFile.delete() }
                    check(sample.keys==LinkedChoices.keys)
                    sample.filterKeys { it !in setOf("theme","scale","resume","motion","next") }.toSortedMap()
                } else emptyMap()
                val work="order."+"a".repeat(64)
                val episodeOrder=JSONObject().put("b".repeat(64),"c".repeat(64)).toString()
                val series="timing.show."+"d".repeat(64)
                if (contract.isNotEmpty()) {
                    val mobile=contract.entries.filterIndexed { index,_ -> index%2==1 }
                        .associate { (k,v) -> k to ChoiceRecord(v,System.currentTimeMillis()) }
                    store.mergePreferences(mobile + (work to ChoiceRecord(episodeOrder,System.currentTimeMillis())))
                    store.flush()
                }
                store.put("link.scopes",ALL)
                val connections = AtomicInteger()
                val wireless = AtomicInteger()
                val report = launch(Dispatchers.IO) {
                    LinkService.status.collect {
                        if (it.startsWith("已连接")) {
                            if (it.contains("蓝牙")) wireless.incrementAndGet()
                            connections.incrementAndGet()
                        }
                    }
                }
                try {
                    activity.onActivity {
                        if (capture) it.model.go(Screen.Link)
                        LinkService.connect(it,invitation)
                    }
                    if (capture) {
                        withTimeout(25000) { while (!LinkService.syncStatus.value.contains("本机更新")) delay(100) }
                        delay(750)
                        val image = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
                        try {
                            File(app.filesDir, "connected.png").outputStream().use {
                                check(image.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it))
                            }
                        } finally { image.recycle() }
                    }
                    val rejoined = withTimeoutOrNull(100000) {
                        while (connections.get() < 2 || !LinkService.syncStatus.value.contains("本机更新")) delay(50)
                        true
                    }
                    check(rejoined == true) {
                        "Sessions=${connections.get()} synced=${LinkService.syncStatus.value.contains("本机更新")} " +
                            "pending=${LinkService.syncStatus.value.contains("分批")} favorites=${store.array("favorites").length()}"
                    }
                    if (usb) {
                        assertEquals(listOf(LinkPath.USB),Peer.read(store.json("link.peer"))?.routes())
                        assertEquals(0,wireless.get())
                        assertTrue(LinkService.status.value.contains("数据线"))
                    }
                    if (radio.isNotEmpty()) {
                        assertTrue(wireless.get() >= 2)
                        assertEquals(listOf(LinkPath.RADIO), Peer.read(store.json("link.peer"))?.routes())
                    }
                    assertEquals("summerNight",store.string("theme"))
                    assertTrue(store.flag("motion"))
                    assertEquals(1.0843f,store.string("scale").toFloat(),0.00001f)
                    assertTrue(store.flag("resume"))
                    if (contract.isNotEmpty()) {
                        store.flush()
                        // Read through a fresh vault to exercise the actual encrypted record format.
                        val restored=Vault(app).preferenceSnapshot()
                        for ((id,value) in contract) assertEquals(id,value,restored[id]?.value)
                        assertEquals(episodeOrder,restored[work]?.value)
                        assertEquals(contract.getValue("timing.global"),restored[series]?.value)
                    }
                    val received = store.bookmarked("history").single { it.id == "pc-17" }
                    assertEquals(24120L,store.resume(received,"第1集").position)
                    val favorites = store.bookmarked("favorites")
                    assertTrue(favorites.any { it.id == "pc-17" })
                    if (pages) {
                        assertEquals(580,favorites.count { it.id.startsWith("desktop-") })
                        assertEquals(1020,favorites.count { it.id.startsWith("mobile-") })
                    }
                    assertFalse(store.string("history").contains("private=fixture"))
                    assertNotNull(Peer.read(store.json("link.peer")))
                    // The desktop performs a final real directory read on the rejoined session, then revokes it.
                    withTimeout(25000) { while (!LinkService.status.value.startsWith("等待 ")) delay(50) }
                } finally {
                    report.cancel()
                    activity.onActivity { LinkService.stop(it,true) }
                    catalog.revoke(site)
                    catalog.remove(repo)
                    assertNull(Peer.read(store.json("link.peer")))
                    assertEquals(0,DeviceSync.scope(store))
                    store.flush()
                }
            }
        }
    }
}
