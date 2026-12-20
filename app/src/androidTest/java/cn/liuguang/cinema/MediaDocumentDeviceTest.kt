package cn.liuguang.cinema

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.ManifestProbe
import cn.liuguang.cinema.player.MediaDocumentFailure
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Controlled, local OkHttp chain. The terminal interceptor constructs an
 * explicit test response. Never reaches DNS, remote sites or actual accounts. */
class MediaDocumentDeviceTest {
    @Test fun singleResponseAndGrantIsolation() = runBlocking(Dispatchers.IO) {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val root = Files.createTempDirectory(app.cacheDir.toPath(),"qa-media-document-").toFile()
        val context = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir() = root
            override fun getCacheDir() = File(root,"cache").apply { mkdirs() }
        }
        try {
            val store = Vault(context)
            val owner = Catalog(context,store)
            val site = Site("fixture","source","受控目录",1,"https://example.org/api")
            val repository = Repository(site.source,"受控样本",JSONObject(),listOf(site),emptyList())
            owner.entries.value = listOf(repository)
            try {
                val url = "https://example.org/watch?value=fixture"
                val item = Playback(singleFilm("作品",url,site.hash),publicOnly=true)
                val request = Request.Builder().url(url).build()
                val page = "<html><video src='/stream/main.m3u8'></video></html>"
                fun inspect(input: Playback,body: String,kind: MediaDocumentFailure.Kind): ManifestProbe {
                    val probe = requireNotNull(ManifestProbe.forItem(input,owner))
                    val calls = AtomicInteger()
                    val http = OkHttpClient.Builder().addInterceptor(probe)
                        .addInterceptor { chain ->
                            calls.incrementAndGet()
                            Response.Builder().request(chain.request()).code(200).message("OK")
                                .protocol(Protocol.HTTP_1_1).body(body.toResponseBody()).build()
                        }.build()
                    val failure = runCatching { http.newCall(request).execute().use { it.body?.bytes() } }.exceptionOrNull()
                    assertEquals(kind,MediaDocumentFailure.find(requireNotNull(failure))?.kind)
                    assertEquals(1,calls.get())
                    return probe
                }
                val notice = inspect(item,page,MediaDocumentFailure.Kind.PAGE)
                assertNull(notice.takePage(item.copy(start=1)))
                val next = requireNotNull(notice.takePage(item))
                assertEquals("https://example.org/stream/main.m3u8",next.episode.url)
                assertSame(item.film,next.film)
                assertTrue(next.publicOnly)
                assertNull(notice.takePage(item))
                val changed = inspect(item,page,MediaDocumentFailure.Kind.PAGE)
                owner.clearLookupCache()
                assertNull(changed.takePage(item))
                val secret = item.copy(headers=mapOf("Cookie" to "fixture"))
                assertNull(inspect(secret,page,MediaDocumentFailure.Kind.PAGE).takePage(secret))
                assertNull(inspect(item,"""{"code":403,"url":"https://example.org/clip.mp4"}""",
                    MediaDocumentFailure.Kind.RIGHTS).takePage(item))
                val removed = inspect(item,page,MediaDocumentFailure.Kind.PAGE)
                owner.entries.value = emptyList()
                assertNull(removed.takePage(item))
            } finally {
                owner.dispose()
                store.flush()
            }
        } finally {
            check(root.canonicalFile.parentFile == app.cacheDir.canonicalFile && root.name.startsWith("qa-media-document-"))
            check(root.deleteRecursively())
        }
    }
}
