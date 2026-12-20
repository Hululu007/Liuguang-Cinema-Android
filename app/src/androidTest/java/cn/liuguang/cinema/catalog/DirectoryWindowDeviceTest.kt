package cn.liuguang.cinema.catalog

import android.content.ContextWrapper
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.BuildConfig
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.InetAddress
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class DirectoryWindowDeviceTest {
    private val runner get() = InstrumentationRegistry.getInstrumentation()

    private fun log(line: String) = runner.sendStatus(0,Bundle().apply { putString("stream","\nQA window $line\n") })

    private suspend fun control(text: String, click: Boolean = true) {
        withTimeout(9_000L) {
            while (true) {
                val root = runner.uiAutomation.rootInActiveWindow
                if (root != null && root.packageName == runner.targetContext.packageName) {
                    val target = root.findAccessibilityNodeInfosByText(text).singleOrNull {
                        it.text?.toString() == text && it.isVisibleToUser && it.isEnabled && it.isClickable
                    }
                    if (target != null && (!click || target.performAction(AccessibilityNodeInfo.ACTION_CLICK))) return@withTimeout
                }
                delay(85)
            }
        }
    }

    @Test fun nativeEditorPersistsRealProxyConcurrencyAndBackDiscardsChanges() {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("verifyWindow") == "1")
        val app = runner.targetContext
        check(BuildConfig.DEBUG && app.packageName == "cn.liuguang.cinema.sitelinkqa.debug")
        val root = Files.createTempDirectory(app.cacheDir.toPath(),"qa-window-").toFile()
        val local = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir() = root
            override fun getCacheDir() = File(root,"cache").apply { mkdirs() }
        }
        val simultaneous = CountDownLatch(3)
        try {
            MockWebServer().use { server ->
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        if (request.method != "GET" || request.path != "/line/2" ||
                            request.getHeader("Cookie") != null || request.getHeader("Authorization") != null)
                            return MockResponse().setResponseCode(403)
                        simultaneous.countDown()
                        if (!simultaneous.await(4,TimeUnit.SECONDS)) return MockResponse().setResponseCode(408)
                        return MockResponse().setResponseCode(206).setBody("x")
                    }
                }
                server.start(InetAddress.getByName("127.0.0.1"),0)
                runBlocking(Dispatchers.IO) {
                    runner.sendStatus(0,Bundle().apply { putString("stream","\nQA foreground-request\n") })
                    suspend fun resumed() = withTimeout(15_000L) { while (!DirectoryForeground.available()) delay(80) }
                    resumed()
                    val store = Vault(local)
                    val catalog = Catalog(local,store)
                    val editor = Site("window-fixture","a","工具",3,"csp_WindowProbe","https://test.invalid/component.jar")
                    val player = editor.copy(key="b",name="播放")
                    catalog.entries.value = listOf(Repository(editor.source,"QA",JSONObject(),listOf(editor,player),emptyList()))
                    suspend fun home() = catalog.query(player,CatalogRequest("home")).films.single()
                    try {
                        store.put("local.directory.automatic",false)
                        catalog.trust(editor,catalog.review(editor,DirectoryTransportDeviceTest().archive(server.port)))
                        assertEquals("options-1-1",home().id)
                        val card = catalog.query(editor,CatalogRequest("home")).films.single()
                        assertTrue(editor.nativeForm(card))
                        val remote = withContext(DirectoryGesture.remote()) { catalog.spiderAction(editor,"discard") }
                        assertEquals("local only",JSONObject(remote).getString("msg"))
                        assertTrue(DirectoryForeground.available())
                        log("remote=denied initial=1")
                        val open = async {
                            try {
                                withContext(DirectoryGesture.card()) { catalog.detail(editor,card) }
                                error("A native form is not a playable title")
                            } catch (_: DirectoryHost.DirectoryDismissed) { }
                        }
                        control("打开下一步")
                        log("first=visible")
                        control("应用三路读取",false)
                        delay(1300)
                        check(open.isActive)
                        control("应用三路读取")
                        open.await()
                        resumed()
                        log("second=kept save=pressed")
                        assertEquals("options-3-2",home().id)
                        // This local fixture never starts a torrent or calls a
                        // share host. Its player handles both raw identifiers.
                        val magnet = "magnet:?xt=urn:btih:" + "0".repeat(40)
                        val share = "https://pan.quark.cn/s/aaaaaaaaaaaa"
                        val digest = requireNotNull(catalog.siteGrant(player))
                        for (id in listOf(magnet,share)) assertTrue(catalog.componentFirst(player,id))
                        assertFalse(catalog.hostFilesFirst(player,"0".repeat(64),true))
                        assertTrue(catalog.hostFilesFirst(player,digest,true))
                        for (id in listOf(magnet,share)) {
                            assertFalse(catalog.componentFirst(player,id))
                            assertTrue(catalog.componentFirst(player,id,force=true))
                            assertTrue(catalog.componentFirst(editor,id))
                        }
                        assertTrue(catalog.hostFilesFirst(player,digest,false))
                        val sharedItem = Playback(singleFilm("受控分享",share,player.hash))
                        val resolved = catalog.preparePlayback(sharedItem)
                        check(catalog.ownsPlaybackProxy(resolved.stream,player.hash))
                        assertEquals(0,server.requestCount)
                        val film = singleFilm("受控代理",magnet,player.hash)
                        val media = catalog.preparePlayback(Playback(film),recoverEmpty=false,gesture=false)
                        check(catalog.ownsPlaybackProxy(media.stream,player.hash))
                        val connection = URL(media.stream).openConnection() as java.net.HttpURLConnection
                        try {
                            connection.instanceFollowRedirects = false
                            connection.readTimeout = 10_000
                            assertEquals(200,connection.responseCode)
                            assertArrayEquals(byteArrayOf(2,3),connection.inputStream.use { it.readBytes() })
                        } finally { connection.disconnect() }
                        assertEquals(3,server.requestCount)
                        assertEquals((0..2).map { "bytes=$it-$it" }.toSet(),List(3) {
                            server.takeRequest(1,TimeUnit.SECONDS)?.getHeader("Range")
                        }.toSet())
                        log("line=2 simultaneous=3 proxy=owned magnet=component share=component")
                        val ranged = catalog.mapProxy("proxy://do=progressive",player)
                        for ((start,size) in listOf(1048576 to 17825792,19713293 to 262144)) {
                            val read = URL(ranged).openConnection() as java.net.HttpURLConnection
                            val end = start+size-1
                            try {
                                read.instanceFollowRedirects = false
                                read.readTimeout = 12_000
                                read.setRequestProperty("Range","bytes=$start-$end")
                                assertEquals(206,read.responseCode)
                                assertEquals("bytes $start-$end/20971520",read.getHeaderField("Content-Range"))
                                assertEquals(size,read.contentLength)
                                val chunk = ByteArray(64*1024)
                                var received = 0
                                read.inputStream.use { input ->
                                    while (true) {
                                        val count = input.read(chunk)
                                        if (count < 0) break
                                        for (i in 0 until count) check(chunk[i] == (start+received+i).toByte())
                                        received += count
                                    }
                                }
                                assertEquals(size,received)
                                log("bytes=$received seek=$start")
                            } finally { read.disconnect() }
                        }
                        val cancel = async {
                            try {
                                withContext(DirectoryGesture()) { catalog.spiderAction(editor,"discard") }
                                error("Cancelled form returned success")
                            } catch (_: DirectoryHost.DirectoryDismissed) { }
                        }
                        control("等待放弃更改",false)
                        check(runner.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK))
                        cancel.await()
                        resumed()
                        catalog.clearLookupCache()
                        assertEquals("options-3-2",home().id)
                        log("back=discarded restored=3")
                    } finally {
                        try { catalog.revoke(editor) } finally { catalog.dispose(); store.flush() }
                    }
                }
            }
        } finally {
            check(root.canonicalFile.parentFile == app.cacheDir.canonicalFile && root.name.startsWith("qa-window-"))
            check(root.deleteRecursively())
        }
    }
}
