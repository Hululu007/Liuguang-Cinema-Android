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
    private fun testArchive(): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { jar ->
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

    @Test fun isolatedCatalogAndScope() {
        check(BuildConfig.DEBUG)
        CinemaData.initialize(app)
        runBlocking {
            val catalog = CinemaData.catalog
            val repo = fixture(catalog)
            val site = repo.sites.single()
            try {
                val home = catalog.query(site,CatalogRequest("home"))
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

    @Test fun windowsService() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("windows") == "1")
        check(BuildConfig.DEBUG && app.packageName.endsWith(".debug"))
        val invite = File(app.filesDir,"invite.tmp")
        val radio = InstrumentationRegistry.getArguments().getString("radioAddress").orEmpty()
        val invitation = try {
            val raw = invite.readText().trim()
            if (radio.isEmpty()) Invitation.parse(raw) else {
                check(android.os.Build.HARDWARE in setOf("ranchu","goldfish") && radio.matches(Regex("[0-9A-F]{2}:00:00:BB:BB:BB")))
                check(BluetoothRoute.choices(app).any { it.address == radio })
                Invitation.parse(raw.replace("host=10.0.2.2","host=") + "&bt=1").withRadio(radio, true)
            }
        } finally { invite.delete() }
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
                val movie = catalog.query(site,CatalogRequest("detail","42")).films.single()
                store.record(Playback(movie,line=1,index=1),41412,100000)
                assertEquals(41412L,store.resume(movie).position)
                if (store.bookmarked("favorites").none { it.identity == movie.identity }) store.toggleFavorite(movie)
                store.put("next",false)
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
                    withTimeout(100000) {
                        while (connections.get() < 2 || !LinkService.syncStatus.value.contains("本机更新")) delay(100)
                    }
                    if (radio.isNotEmpty()) {
                        assertTrue(wireless.get() >= 2)
                        assertEquals(listOf(true), Peer.read(store.json("link.peer"))?.routes())
                    }
                    assertEquals("summerNight",store.string("theme"))
                    assertTrue(store.flag("motion"))
                    assertEquals(1.0843f,store.string("scale").toFloat(),0.00001f)
                    assertTrue(store.flag("resume"))
                    val received = store.bookmarked("history").single { it.id == "pc-17" }
                    assertEquals(24120L,store.resume(received,"第1集").position)
                    assertTrue(store.bookmarked("favorites").any { it.id == "pc-17" })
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
