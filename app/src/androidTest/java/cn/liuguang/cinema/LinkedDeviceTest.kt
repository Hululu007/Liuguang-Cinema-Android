package cn.liuguang.cinema

import android.content.Context
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.catalog.DirectoryPlayerProbe
import cn.liuguang.cinema.catalog.DirectoryGap
import cn.liuguang.cinema.catalog.DirectoryGapProblem
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.link.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.zip.*
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class LinkedDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app: Context = instrumentation.targetContext
    private fun testArchive(optional: Boolean = false, library: Boolean = false, hostDependency: Boolean = false,
                            relay: ByteArray? = null, phoneEntry: Boolean = false): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { jar ->
            if (library) {
                ZipFile(app.applicationInfo.sourceDir).use { appFile ->
                    val libraryName = if (hostDependency) "libijkplayer.so" else "libandroidx.graphics.path.so"
                    val abi = cn.liuguang.cinema.catalog.DirectoryLibraries.processArchitecture()
                    val entry = checkNotNull(appFile.getEntry("lib/$abi/$libraryName"))
                    jar.putNextEntry(ZipEntry("lib/$abi/libdirectory_sample.so"))
                    appFile.getInputStream(entry).use { it.copyTo(jar) }
                    jar.closeEntry()
                }
            }
            if (relay != null) {
                jar.putNextEntry(ZipEntry("fixture/relay.mp4"))
                jar.write(relay)
                jar.closeEntry()
            }
            if (optional) {
                jar.putNextEntry(ZipEntry("fixture/optional"))
                jar.closeEntry()
            }
            if (phoneEntry) {
                jar.putNextEntry(ZipEntry("fixture/usb-entry"))
                jar.write(1)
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
    private suspend fun fixture(catalog: Catalog, shared: Boolean = false, relay: ByteArray? = null,
                                phoneEntry: Boolean = false): Repository {
        val raw = JSONObject().put("sites", JSONArray().put(JSONObject().put("key","link-fixture")
            .put("type",3).put("name","目录验收").put("api","csp_NiuLai").put("jar","https://example.org/example.jar")
            .put("ext",Base64.getEncoder().encodeToString(ByteArray(65).apply { this[0] = if (shared) 2 else 1 }))))
        val repo = catalog.import("https://example.org/box.json",raw.toString(),"目录验收").entries.single()
        val site = repo.sites.single()
        catalog.revoke(site)
        assertFalse(catalog.authorized(site))
        catalog.trust(site,catalog.review(site,testArchive(relay=relay,phoneEntry=phoneEntry)))
        assertTrue(catalog.authorized(site))
        return repo
    }

    /** A known, synthetic file in the component archive lets us verify both
     * ends of the response independently of LibVLC and the TLS framing. */
    private suspend fun checkRelaySample(catalog: Catalog, site: Site, film: Film, bytes: ByteArray) {
        var phase = "descriptor"
        fun report(label: String) = instrumentation.sendStatus(0,android.os.Bundle().apply {
            putString("stream","\nQA transport $label\n")
        })
        try {
            val input = Playback(film,line=0,index=0)
            check(input.episode.url == "proxy://do=fixture")
            phase = "resolution"
            val revision = catalog.playbackRevision
            val prepared = catalog.preparePlayback(input)
            check(catalog.ownsPlaybackProxy(prepared.episode.url,site.hash))
            phase = "opening"
            val relay = LinkedMedia(catalog)
            val first = relay.start(site,prepared,revision)
            check(relay.validatedPacket(site,first))
            check(!relay.validatedPacket(site,JSONObject(first.toString())))
            check(first.getLong("size") == bytes.size.toLong() &&
                Base64.getDecoder().decode(first.getString("bytes")).contentEquals(bytes.copyOfRange(0,LinkedMedia.OPEN)))
            phase = "range"
            val key = first.getString("mediaRange")
            val start = bytes.size-LinkedMedia.LIMIT
            val last = relay.read(site,key,mapOf("offset" to start.toString(),"length" to LinkedMedia.LIMIT.toString()))
            check(last.getInt("offset") == start &&
                Base64.getDecoder().decode(last.getString("bytes")).contentEquals(bytes.copyOfRange(start,bytes.size)))
            check(relay.validatedPacket(site,last))
            last.put("extra","unexpected")
            check(runCatching { relay.validatedPacket(site,last) }.exceptionOrNull() is UserProblem)
            phase = "bounds"
            check(runCatching { relay.read(site,key,mapOf("offset" to start.toString(),
                "length" to (LinkedMedia.LIMIT+1).toString())) }.exceptionOrNull() is UserProblem)
            check(runCatching { relay.read(site,key,mapOf("offset" to bytes.size.toString(),
                "length" to "1")) }.exceptionOrNull() is UserProblem)
            phase = "refresh"
            catalog.clearLookupCache()
            check(relay.available(site))
            check(runCatching { relay.validatedPacket(site,first) }.exceptionOrNull() is UserProblem)
            check(runCatching { relay.read(site,key,mapOf("offset" to "0","length" to "32")) }
                .exceptionOrNull() is UserProblem)
            check(runCatching { relay.start(site,prepared,revision) }.exceptionOrNull() is UserProblem)
            // The desktop now resolves a new episode on this very connection.
            report("relay=verified bytes=${bytes.size}")
        } catch (e: Exception) {
            val line = e.stackTrace.firstOrNull { it.className.startsWith("cn.liuguang.cinema.") }
            val where = line?.fileName?.substringBefore('.')?.filter { it.isLetterOrDigit() }?.take(40)
            report("relay=$phase result=${e.javaClass.simpleName} origin=$where line=${line?.lineNumber}")
            throw e
        }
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

    @Test fun nativeLibrarySurvivesTwoRepositoriesAndSessionRecreation() {
        check(BuildConfig.DEBUG)
        assumeTrue(android.os.Build.VERSION.SDK_INT >= 30)
        CinemaData.initialize(app)
        runBlocking {
            val catalog = CinemaData.catalog
            val bytes = testArchive(library=true)
            val raw = JSONObject().put("spider","https://example.org/native.jar")
                .put("sites",JSONArray().put(JSONObject().put("key","native").put("name","本地库")
                    .put("api","csp_NativeExample").put("type",3)))
            val first = catalog.import("https://example.org/native-one.json",raw.toString(),"原生库一").entries.single()
            val second = catalog.import("https://example.org/native-two.json",raw.toString(),"原生库二").entries.single()
            try {
                for (repo in listOf(first,second)) {
                    val site = repo.sites.single()
                    catalog.trust(site,catalog.review(site,bytes))
                    assertEquals("native-test",catalog.query(site,CatalogRequest("home"),reload=true).films.single().id)
                }
                catalog.clearLookupCache()
                assertEquals("native-test",catalog.query(first.sites.single(),CatalogRequest("home"),reload=true).films.single().id)
            } finally {
                catalog.remove(first)
                catalog.remove(second)
                CinemaData.vault.flush()
            }
        }
    }

    @Test fun nativeLibraryCanUseMatchingHostDependenciesOutsideRepository() {
        check(BuildConfig.DEBUG)
        assumeTrue(android.os.Build.VERSION.SDK_INT >= 30)
        CinemaData.initialize(app)
        runBlocking {
            val catalog = CinemaData.catalog
            val raw = JSONObject().put("spider","https://example.org/external-component.jar")
                .put("sites",JSONArray().put(JSONObject().put("key","external").put("name","独立原生库")
                    .put("api","csp_NativeExample").put("type",3)))
            val repo = catalog.import("https://example.org/unlisted-source.json",raw.toString(),"仓库外组件").entries.single()
            try {
                val site = repo.sites.single()
                catalog.trust(site,catalog.review(site,testArchive(library=true,hostDependency=true)))
                assertEquals("native-test",catalog.query(site,CatalogRequest("home"),reload=true).films.single().id)
            } finally { catalog.remove(repo); CinemaData.vault.flush() }
        }
    }

    @Test fun blankDirectoryRepliesPreserveAuthorityAndDirectEpisodes() {
        check(BuildConfig.DEBUG)
        val scratch = java.nio.file.Files.createTempDirectory(app.cacheDir.toPath(),"blank-reply-").toFile()
        val context = object : android.content.ContextWrapper(app) {
            override fun getNoBackupFilesDir() = scratch
        }
        try {
            runBlocking {
                val store = Vault(context)
                val catalog = Catalog(context,store)
                try {
                    val raw = JSONObject().put("spider","https://example.org/fixture.jar")
                        .put("sites",JSONArray(listOf("OptionsProbe","EmptyReplyProbe").map {
                            JSONObject().put("key",it).put("name",it).put("api","csp_$it").put("type",3)
                        })).toString()
                    val repo = catalog.import("https://example.org/blank-reply.json",raw,"独立组件").entries.single()
                    val (base,empty) = repo.sites
                    catalog.trust(base,catalog.review(base,testArchive()))
                    val events = mutableListOf<DirectoryGap>()
                    val replies = mutableListOf<DirectoryPlayerProbe.Shape>()
                    val observer = DirectoryPlayerProbe({ replies += it }) { events += it }
                    val media = "https://media.example.org/movie.mp4?ticket=sample%2Babc"
                    suspend fun player(site: Site,line: String,id: String) = withContext(observer) {
                        val film = Film(site.hash,"item","影片",lines=listOf(Line(line,listOf(Episode("正片",id)))))
                        catalog.preparePlayback(Playback(film),recoverEmpty=true)
                    }
                    suspend fun gap(block: suspend () -> Unit) =
                        (runCatching { block() }.exceptionOrNull() as? DirectoryGapProblem)?.gap
                    assertEquals(DirectoryGap.MISSING_SEARCH,gap { catalog.query(base,CatalogRequest("search","one")) })
                    assertEquals(DirectoryGap.EMPTY_SEARCH,gap { catalog.query(empty,CatalogRequest("search","one")) })
                    assertTrue(catalog.query(empty,CatalogRequest("search","empty-list")).films.isEmpty())
                    assertTrue(runCatching { catalog.query(empty,CatalogRequest("search","notice")) }
                        .exceptionOrNull() is SiteCatalogInteractionException)
                    for (site in listOf(base,empty)) {
                        val resolved = player(site,"plain",media)
                        assertTrue(resolved.publicOnly && resolved.episode.url == media && resolved.resolvedIndex == 0)
                    }
                    assertEquals(DirectoryGap.MISSING_PLAYER,gap { player(base,"plain","opaque") })
                    assertEquals(DirectoryGap.EMPTY_PLAYER,gap { player(empty,"plain","opaque") })
                    assertEquals(DirectoryGap.GUARDED_PLAYER,gap { player(empty,"网盘",media) })
                    assertTrue(runCatching { player(empty,"notice",media) }.exceptionOrNull() is SitePlaybackInteractionException)
                    assertEquals(media,player(empty,"stream",media).episode.url)
                    assertEquals(DirectoryPlayerProbe.Target.Media,replies.single().target)
                    assertEquals(listOf(DirectoryGap.MISSING_PLAYER,DirectoryGap.EMPTY_PLAYER),events)
                    catalog.remove(repo)
                } finally {
                    catalog.dispose()
                    store.flush()
                }
            }
        } finally { scratch.deleteRecursively() }
    }

    @Test fun directoryOptionsSurviveOnlyInsideTheirApprovedScope() {
        check(BuildConfig.DEBUG)
        val scratch = java.nio.file.Files.createTempDirectory(app.cacheDir.toPath(),"options-probe-").toFile()
        val context = object : android.content.ContextWrapper(app) {
            override fun getNoBackupFilesDir() = scratch
        }
        try {
            runBlocking {
                val store = Vault(context)
                val catalog = Catalog(context,store)
                val raw = JSONObject().put("spider","https://example.org/options.jar")
                    .put("sites",JSONArray(listOf("settings","playback").map {
                        JSONObject().put("key",it).put("name",it).put("api","csp_OptionsProbe").put("type",3)
                    })).toString()
                val bytes = testArchive()
                val repos = listOf("source-a","source-b").map {
                    catalog.import("https://example.org/$it.json",raw,it).entries.single()
                }
                try {
                    for (repo in repos) {
                        val site = repo.sites.first()
                        catalog.trust(site,catalog.review(site,bytes))
                    }
                    val entry = repos.first().sites.first()
                    val sibling = repos.first().sites.last()
                    val other = repos.last().sites.last()
                    suspend fun read(site: Site) = catalog.query(site,CatalogRequest("home"),reload=true).films.single().id
                    suspend fun change(command: String) = withContext(cn.liuguang.cinema.catalog.DirectoryGesture()) {
                        catalog.spiderAction(entry,command)
                    }
                    val initial = "1-default-false-false"
                    val saved = "7-偏好-true-false"
                    assertEquals(initial,read(sibling))
                    change("save")
                    catalog.clearLookupCache()
                    assertEquals(saved,read(sibling))
                    assertEquals(initial,read(other))
                    // Leave the connection open. Failure must discard both the
                    // staged delta and the worker's in-memory preferences.
                    assertTrue(runCatching { change("fail") }.exceptionOrNull() is UserProblem)
                    assertEquals(saved,read(sibling))
                    catalog.spiderAction(entry,"background")
                    catalog.clearLookupCache()
                    assertEquals(saved,read(sibling))
                    assertNull(withTimeoutOrNull(650) { change("cancel") })
                    catalog.clearLookupCache()
                    assertEquals(saved,withTimeout(8000) { read(sibling) })
                    store.put("private",true)
                    try {
                        catalog.clearLookupCache()
                        assertEquals(initial,read(sibling))
                        change("private")
                    } finally { store.put("private",null); catalog.clearLookupCache() }
                    assertEquals(saved,read(sibling))
                    change("reset")
                    catalog.clearLookupCache()
                    assertEquals(initial,read(sibling))
                    change("save")
                    catalog.revoke(entry)
                    catalog.trust(entry,catalog.review(entry,bytes))
                    assertEquals(initial,read(sibling))
                } finally {
                    repos.forEach { catalog.remove(it) }
                    catalog.dispose()
                    store.flush()
                }
            }
        } finally { scratch.deleteRecursively() }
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
                    sync.negotiated(SyncGrant(HISTORY or FAVORITES, SyncDirection.BOTH, false))
                    val frame = JSONObject().put("rows",JSONArray()).put("clock",System.currentTimeMillis())
                        .put("scopes",HISTORY or FAVORITES).put("syncDirection", SyncDirection.BOTH.bits)
                    val oldCursor = store.string("link.sendCursor")
                    if (round == 1) {
                        val skipped = sync.accept(frame.put("skipReplyRows",true))
                        assertEquals(0, skipped.getJSONArray("rows").length())
                        sync.delivered()
                        assertEquals(oldCursor, store.string("link.sendCursor"))
                        frame.remove("skipReplyRows")
                    }
                    val response = sync.accept(frame)
                    assertTrue(response.getBoolean("paged"))
                    assertEquals(oldCursor, store.string("link.sendCursor"))
                    if (round == 0) {
                        val retry = sync.accept(frame)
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

    /** A killed instrumentation process does not execute finally. Recover only
     * our dedicated guest's single controlled fixture, never a user pairing. */
    @Test fun interruptedTransportCleanup() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("physicalTransport") == "1")
        check(BuildConfig.DEBUG && app.packageName == "cn.liuguang.cinema.transportqa.debug")
        CinemaData.initialize(app)
        val store = CinemaData.vault
        check(Account.read(store).isEmpty() && store.string("bili.session").isBlank())
        val catalog = CinemaData.catalog
        runBlocking {
            catalog.load()
            val repos = catalog.entries.value
            if (repos.isEmpty() && Peer.read(store.json("link.peer")) == null) return@runBlocking
            val repo = repos.single()
            val site = repo.sites.single()
            check(repo.origin == "https://example.org/box.json" && site.key == "link-fixture" && site.api == "csp_NiuLai")
            LinkService.stop(app,true)
            catalog.revoke(site)
            catalog.remove(repo)
            store.flush()
            check(Peer.read(store.json("link.peer")) == null)
        }
    }

    /** The transport guest never accepts or launches a command. Observe two
     * real requests: decline the first and let Windows cancel the second. */
    private suspend fun declineUsbEntry(catalog: Catalog, store: Vault, site: Site, grant: String) {
        val queue = LinkService.localEntry
        val title = "受控手机接力"
        val card = catalog.queryShared(site,CatalogRequest("home")).films.single { it.name == title }
        val data = JSONObject(checkNotNull(card.catalogAction).payload)
        check(data.length() == 4 && data.getString("actionId") == "qa-usb-native-entry" &&
            data.getString("type") == "msg" && data.getString("msg") == "请在应用内操作" &&
            data.getInt("marker") == 7193)
        suspend fun notice(): LinkedLocalEntry.Notice {
            val item = checkNotNull(queue.pending.first { it != null })
            check(app.packageName == "cn.liuguang.cinema.transportqa.debug" && BuildConfig.DEBUG)
            check(Peer.read(store.json("link.peer"))?.routes() == listOf(LinkPath.USB))
            check(catalog.entries.value.single().sites.single() === site && site.api == "csp_NiuLai" &&
                site.key == "link-fixture" && catalog.interactionScope(site) == grant && catalog.actionsShared(site))
            check(item.site == site.name && item.title == title && Account.read(store).isEmpty() &&
                store.string("bili.session").isBlank() && !store.flag("private"))
            return item
        }
        val first = withTimeout(60_000) { notice() }
        queue.decline(first)
        val next = withTimeout(20_000) { notice() }
        check(next !== first)
        instrumentation.sendStatus(0,android.os.Bundle().apply {
            putString("stream","\nQA transport handoff=pending\n")
        })
        withTimeout(15_000) { queue.pending.first { it == null } }
        check(queue.pending.value == null && catalog.actionsShared(site) &&
            LinkService.status.value.startsWith("已连接") && LinkService.status.value.contains("数据线"))
        instrumentation.sendStatus(0,android.os.Bundle().apply {
            putString("stream","\nQA transport handoff=cleared\n")
        })
    }

    @Test fun windowsService() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("windows") == "1")
        check(BuildConfig.DEBUG && app.packageName.endsWith(".debug"))
        val physical = InstrumentationRegistry.getArguments().getString("physicalTransport") == "1"
        if (physical) check(app.packageName == "cn.liuguang.cinema.transportqa.debug")
        else check(android.os.Build.HARDWARE in setOf("ranchu","goldfish"))
        val useRadio = physical && InstrumentationRegistry.getArguments().getString("physicalRadio") == "1"
        val dual = useRadio && InstrumentationRegistry.getArguments().getString("fallback") == "1"
        val invite = File(app.filesDir,"invite.tmp")
        val usb = InstrumentationRegistry.getArguments().getString("cable")=="1"
        val phoneEntry = physical && usb && !useRadio
        val pages = InstrumentationRegistry.getArguments().getString("pages")=="1"
        if (pages) check(android.os.Build.HARDWARE == "ranchu" && app.packageName == "cn.liuguang.cinema.qa.debug")
        val radio = InstrumentationRegistry.getArguments().getString("radioAddress").orEmpty()
        val invitation = try {
            val raw = invite.readText().trim()
            if (useRadio) {
                val ticket = Invitation.parse(raw)
                check(ticket.offersRadio && ticket.peer.host.isEmpty() && ticket.peer.path ==
                    (if (dual) LinkPath.USB else LinkPath.RADIO))
                val computer = BluetoothRoute.choices(app).single { it.name.equals(ticket.peer.name,ignoreCase=true) }
                ticket.withRadio(computer.address,!dual)
            } else if (radio.isEmpty()) Invitation.parse(raw) else {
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
        if (usb && !dual) check(invitation.peer.path==LinkPath.USB && invitation.peer.host.isEmpty() && !invitation.offersRadio)
        CinemaData.initialize(app)
        val store = CinemaData.vault
        val catalog = CinemaData.catalog
        check(Peer.read(store.json("link.peer")) == null) { "This test requires a disposable debug profile" }
        check(!store.flag("private")) { "History sync requires a fresh non-private debug profile" }
        val capture = InstrumentationRegistry.getArguments().getString("captureLink") == "1"
        check(!capture || android.os.Build.HARDWARE == "ranchu")
        val scenario = if (physical) null else ActivityScenario.launch(MainActivity::class.java)
        try {
            runBlocking {
                if (physical) {
                    check(Account.read(store).isEmpty() && store.string("bili.session").isBlank())
                    instrumentation.sendStatus(0,android.os.Bundle().apply { putString("stream","\nQA foreground-request\n") })
                    withTimeout(30000) { while (!cn.liuguang.cinema.catalog.DirectoryForeground.available()) delay(100) }
                    instrumentation.sendStatus(0,android.os.Bundle().apply { putString("stream","\nQA transport foreground=true\n") })
                }
                val relay = InstrumentationRegistry.getArguments().getString("verifyPhoneProxy") == "1"
                val bytes = if (!relay) null else {
                    check(!physical && radio.isEmpty() && app.packageName == "cn.liuguang.cinema.qa.debug" &&
                        android.os.Build.HARDWARE == "ranchu" && Account.read(store).isEmpty())
                    val sample = File(app.filesDir,"relay.mp4")
                    check(sample.length() in 512L*1024..5L*1024*1024)
                    try { sample.readBytes().also { check(LinkedMedia.recognize(it)) } } finally { check(sample.delete()) }
                }
                if (phoneEntry) check(store.array("repos").length() == 0 && catalog.entries.value.isEmpty() &&
                    LinkService.localEntry.pending.value == null)
                val repo = fixture(catalog,shared=true,relay=bytes,phoneEntry=phoneEntry)
                val site = repo.sites.single()
                val movie = catalog.queryShared(site,CatalogRequest("detail","42")).films.single()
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
                        // Only fixed stage names. LinkService.status can contain a private peer name.
                        val phase = when {
                            it.startsWith("已连接") -> "connected"
                            it.startsWith("蓝牙已接通") -> "handshake"
                            it.startsWith("正在通过") -> "opening"
                            it.contains("证书校验") -> "certificate"
                            it.contains("无法连接已配对") -> "rfcomm"
                            it.contains("权限") -> "permission"
                            it.contains("超时") -> "timeout"
                            it.startsWith("等待") -> "waiting"
                            it.startsWith("配对未完成") -> "rejected"
                            else -> "idle"
                        }
                        instrumentation.sendStatus(0,android.os.Bundle().apply { putString("stream","\nQA transport phase=$phase\n") })
                        if (it.startsWith("已连接")) {
                            if (it.contains("蓝牙")) wireless.incrementAndGet()
                            connections.incrementAndGet()
                        }
                    }
                }
                try {
                    if (capture) scenario!!.onActivity { it.model.go(Screen.Link) }
                    LinkService.connect(app,invitation)
                    if (relay) {
                        withTimeout(35000) {
                            while (connections.get() == 0 || Peer.read(store.json("link.peer")) == null) delay(50)
                        }
                        check(!catalog.relayShared(site) && !catalog.actionsShared(site))
                        val scope = checkNotNull(catalog.relayScope(site))
                        catalog.shareRelay(site,scope)
                        check(catalog.relayShared(site) && !catalog.actionsShared(site))
                        checkRelaySample(catalog,site,movie,checkNotNull(bytes))
                        instrumentation.sendStatus(0,android.os.Bundle().apply {
                            putString("stream","\nQA transport relay=granted\n")
                        })
                    }
                    if (physical) {
                        withTimeout(55000) {
                            while (connections.get() == 0 || Peer.read(store.json("link.peer")) == null) delay(50)
                        }
                        val scope = checkNotNull(catalog.interactionScope(site))
                        catalog.shareActions(site,scope)
                        check(catalog.actionsShared(site))
                        instrumentation.sendStatus(0,android.os.Bundle().apply { putString("stream","\nQA transport granted=true\n") })
                        if (phoneEntry) declineUsbEntry(catalog,store,site,scope)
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
                    if (physical) {
                        withTimeout(135000) {
                            while (store.resume(movie).position !in 44412L until 57000L) delay(50)
                        }
                        val position = store.resume(movie).position
                        assertEquals(position, store.resume(movie,movie.lines[1].episodes[1].name).position)
                        // Model a deliberate rewind. A larger time from an older session cannot win.
                        store.record(Playback(movie,line=1,index=1),13640,100000)
                        instrumentation.sendStatus(0,android.os.Bundle().apply {
                            putString("stream","\nQA transport progress=$position rewind=13640\n")
                        })
                    }
                    val minimum = when { dual -> 4; physical || relay -> 3; else -> 2 }
                    val rejoined = withTimeoutOrNull(if (physical || relay) 210000L else 100000L) {
                        while (connections.get() < minimum || !LinkService.syncStatus.value.contains("本机更新")) delay(50)
                        true
                    }
                    check(rejoined == true) {
                        "Sessions=${connections.get()} synced=${LinkService.syncStatus.value.contains("本机更新")} " +
                            "pending=${LinkService.syncStatus.value.contains("分批")} favorites=${store.array("favorites").length()}"
                    }
                    if (usb && !dual) {
                        assertEquals(listOf(LinkPath.USB),Peer.read(store.json("link.peer"))?.routes())
                        assertEquals(0,wireless.get())
                        assertTrue(LinkService.status.value.contains("数据线"))
                    }
                    if (dual) {
                        assertTrue(wireless.get() >= 1)
                        assertEquals(listOf(LinkPath.USB,LinkPath.RADIO), Peer.read(store.json("link.peer"))?.routes())
                    }
                    if (radio.isNotEmpty() || useRadio && !dual) {
                        assertTrue(wireless.get() >= 2)
                        assertEquals(listOf(LinkPath.RADIO), Peer.read(store.json("link.peer"))?.routes())
                    }
                    if (physical) {
                        LinkService.requestProgress()
                        withTimeout(14000) { while (store.resume(movie).position != 19980L) delay(50) }
                        assertEquals(19980L,store.resume(movie,movie.lines[1].episodes[1].name).position)
                        assertEquals(1,store.bookmarked("history").count { it.identity == movie.identity })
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
                    // The desktop must not revoke the real channel before the phone checks
                    // its final sync. The runner relays only this test marker, never media or data.
                    instrumentation.sendStatus(0,android.os.Bundle().apply {
                        putString("stream","\nQA transport checkpoints=verified\n")
                    })
                    // The desktop performs a final real directory read on the rejoined session, then revokes it.
                    withTimeout(30000) { while (!LinkService.status.value.startsWith("等待 ")) delay(50) }
                    if (physical) instrumentation.sendStatus(0,android.os.Bundle().apply {
                        putString("stream","\nQA transport sessions=${connections.get()} wireless=${wireless.get()} synchronized=true\n")
                    })
                    if (relay) {
                        LinkService.stop(app)
                        check(!catalog.relayShared(site))
                        check(Peer.read(store.json("link.peer")) != null)
                        store.put("link.enabled",true)
                        check(!catalog.relayShared(site))
                    }
                } finally {
                    report.cancel()
                    LinkService.stop(app,true)
                    check(!catalog.relayShared(site))
                    catalog.revoke(site)
                    catalog.remove(repo)
                    assertNull(Peer.read(store.json("link.peer")))
                    assertEquals(0,DeviceSync.scope(store))
                    store.flush()
                }
            }
        } finally { scenario?.close() }
    }
}
