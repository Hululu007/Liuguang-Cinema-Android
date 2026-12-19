package cn.liuguang.cinema

import android.annotation.SuppressLint
import android.net.Uri
import android.os.SystemClock
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.Catalog
import cn.liuguang.cinema.data.RepositoryInput
import cn.liuguang.cinema.data.Vault
import cn.liuguang.cinema.data.sha256
import kotlinx.coroutines.runBlocking
import cn.liuguang.cinema.data.CloudSettings
import cn.liuguang.cinema.data.TvPushServer
import cn.liuguang.cinema.player.CloudRangeProxy
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/** Loopback only. Exercise the shipped browser form and the actual Media3 data source. */
class LocalTransferDeviceTest {
    private val runner = InstrumentationRegistry.getInstrumentation()

    @Before fun isolate() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("localTransfer") == "1")
        check(BuildConfig.DEBUG && runner.targetContext.packageName == "cn.liuguang.cinema.qa.debug")
    }

    // Android ICU rejects some patterns that java.util.regex accepts on desktop.
    @Test fun parserTemplatesPreserveOptionsOnAndroid() {
        val media = "https://media.invalid/电影?ep=3&track=中"
        for (placeholder in listOf("{url}","%7BURL%7D","")) {
            val parsed = cn.liuguang.cinema.data.parserTarget(
                "https://example.invalid/watch?url=$placeholder&quality=hd#local",media)
            val url = Uri.parse(requireNotNull(parsed))
            assertEquals(media,url.getQueryParameter("url"))
            assertEquals("hd",url.getQueryParameter("quality"))
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Test fun webViewUploadsTheBoundaryFileButRejectsOneExtraByte() {
        val received = LinkedBlockingQueue<TvPushServer.PushItem>()
        val server = TvPushServer(0) {
            received.add(it)
            TvPushServer.PushResult(true,"收到")
        }
        val ready = CountDownLatch(1)
        server.start(bindLoopbackOnly = true)
        lateinit var page: WebView
        runner.runOnMainSync {
            page = WebView(runner.targetContext).apply {
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.javaScriptEnabled = true
                settings.cacheMode = WebSettings.LOAD_NO_CACHE
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?,url: String?) { ready.countDown() }
                }
                loadUrl(server.urlFor("127.0.0.1"))
            }
        }
        try {
            assertTrue(ready.await(12,TimeUnit.SECONDS))
            fun js(source: String): String {
                val done = LinkedBlockingQueue<String>()
                runner.runOnMainSync { page.evaluateJavascript(source) { done.add(it ?: "null") } }
                return requireNotNull(done.poll(4,TimeUnit.SECONDS))
            }
            fun upload(extra: Int) {
                val result = js("""
                    (function(){
                      pick('file');
                      const marker='流光📺"\\\n';
                      const base=JSON.stringify({sites:[{key:'test',name:'片单',type:1,api:'https://example.org/api'}],
                        marker, padding:'PAD'})+'\n';
                      const text=base.replace('PAD','a'.repeat(524288+$extra-new Blob([base]).size+3));
                      const d=new DataTransfer();
                      d.items.add(new File([text],'中文片单.json',{type:'application/json'}));
                      document.getElementById('file-in').files=d.files;
                      sendFile();
                      return d.files[0].size;
                    })()
                """.trimIndent())
                assertEquals((524288+extra).toString(),result)
            }
            upload(0)
            val item = requireNotNull(received.poll(10,TimeUnit.SECONDS))
            assertEquals("file",item.type)
            assertEquals("中文片单.json",item.name)
            assertTrue(item.content.endsWith("\n"))
            assertEquals(524288,item.content.toByteArray().size)
            assertTrue(RepositoryInput.addresses(item.content.trim()).isEmpty())
            verifyLocalImport(item)
            val state = "document.getElementById('msg').className"
            val deadline = SystemClock.elapsedRealtime()+5000
            while (SystemClock.elapsedRealtime()<deadline && js(state) != "\"msg ok\"") SystemClock.sleep(40)
            assertEquals("\"msg ok\"",js(state))
            upload(1)
            assertEquals("\"msg err\"",js(state))
            assertNull(received.poll(300,TimeUnit.MILLISECONDS))
        } finally {
            runner.runOnMainSync { page.stopLoading(); page.destroy() }
            server.stop()
        }
    }

    /** Use disposable storage and the same file origin and Catalog path as the TV.
     * Reopen from a new Vault so a successful receipt alone cannot pass this test. */
    private fun verifyLocalImport(item: TvPushServer.PushItem) = runBlocking {
        val app = runner.targetContext
        val scratch = java.io.File(app.cacheDir,"push-" + java.util.UUID.randomUUID())
        check(scratch.mkdir())
        val context = object : android.content.ContextWrapper(app) {
            override fun getNoBackupFilesDir() = scratch
        }
        val raw = item.content.trim()
        val origin = "file:" + raw.sha256()
        try {
            repeat(2) { pass ->
                val vault = Vault(context)
                val catalog = Catalog(context,vault)
                try {
                    if (pass == 0) catalog.import(origin,raw,item.name) else catalog.load()
                    val repo = catalog.entries.value.single()
                    assertEquals(origin,repo.origin)
                    assertEquals("中文片单.json",repo.name)
                    assertEquals("片单",repo.sites.single().name)
                    assertEquals("流光📺\"\\\n",repo.raw.getString("marker"))
                    assertTrue(repo.raw.getString("padding").length > 524000)
                } finally {
                    catalog.dispose()
                    vault.flush()
                }
            }
        } finally { check(scratch.deleteRecursively()) }
    }

    @Test fun media3ReadsTheRequestedOffsetFromAServerIgnoringRange() {
        val bytes = Random(303).nextBytes(213871)
        val server = ServerSocket(0,12,InetAddress.getByName("127.0.0.1"))
        val pool = Executors.newCachedThreadPool()
        val proxy = CloudRangeProxy()
        try {
            pool.execute {
                while (!server.isClosed) {
                    val peer = try { server.accept() } catch (_: IOException) { break }
                    pool.execute {
                        peer.use { socket ->
                            socket.soTimeout = 4000
                            try {
                                val input = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                                var probe = false
                                while (true) {
                                    val line = input.readLine() ?: return@use
                                    if (line.isEmpty()) break
                                    if (line.equals("Range: bytes=0-0",true)) probe = true
                                }
                                val output = socket.getOutputStream()
                                val status = if (probe) "206 Partial Content\r\nContent-Range: bytes 0-0/${bytes.size}" else "200 OK"
                                val n = if (probe) 1 else bytes.size
                                output.write("HTTP/1.1 $status\r\nContent-Length: $n\r\nConnection: close\r\n\r\n".toByteArray())
                                output.write(bytes,0,n)
                            } catch (_: IOException) { /* Speculative calls are cancelled on downgrade. */ }
                        }
                    }
                }
            }
            val url = proxy.register("http://127.0.0.1:${server.localPort}/sample.mp4",emptyMap(),
                CloudSettings.Accel(true,3,1),chunkBytesOverride=16384)
            for (offset in listOf(83231,31263,0)) {
                val source = proxy.dataSourceFactory().createDataSource()
                val requested = 52673
                val spec = DataSpec.Builder().setUri(Uri.parse(url)).setPosition(offset.toLong())
                    .setLength(requested.toLong()).build()
                val result = ByteArrayOutputStream()
                try {
                    assertEquals(requested.toLong(),source.open(spec))
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = source.read(buf,0,buf.size)
                        if (n == C.RESULT_END_OF_INPUT) break
                        result.write(buf,0,n)
                    }
                } finally { source.close() }
                assertArrayEquals(bytes.copyOfRange(offset,offset+requested),result.toByteArray())
            }
        } finally {
            proxy.stop()
            server.close()
            pool.shutdownNow()
            pool.awaitTermination(3,TimeUnit.SECONDS)
        }
    }
}
