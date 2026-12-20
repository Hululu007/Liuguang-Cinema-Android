package cn.liuguang.cinema.catalog

import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.BuildConfig
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
class DirectoryTransportDeviceTest {
    internal fun archive(port: Int): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { target ->
            ZipInputStream(controlledComponentArchive().inputStream()).use { source ->
                while (true) {
                    val entry = source.nextEntry ?: break
                    require(entry.name.matches(Regex("""classes[0-9]*\.dex""")))
                    target.putNextEntry(ZipEntry(entry.name))
                    source.copyTo(target)
                    target.closeEntry()
                }
            }
            target.putNextEntry(ZipEntry("fixture/transport"))
            target.write(ByteBuffer.allocate(4).putInt(port).array())
            target.closeEntry()
        }
        return bytes.toByteArray()
    }

    @Test fun cachedClientsAndMainCallbacksStayWithTheirActualRequest() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.DEBUG && app.packageName in setOf("cn.liuguang.cinema.sitelinkqa.debug","cn.liuguang.cinema.qa.debug"))
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (listOf("Cookie","Authorization","X-Template").any { request.getHeader(it) != null })
                        return MockResponse().setResponseCode(403)
                    val path = request.path.orEmpty()
                    if (request.method == "GET" && path.matches(Regex("/[ab]/[1-3]/(site|sdk)")))
                        return MockResponse().setBody("ok")
                    if (request.method == "POST" && path == "/a/3/save")
                        return MockResponse().setResponseCode(307).setHeader("Location","/never")
                    return MockResponse().setResponseCode(404)
                }
            }
            server.start(InetAddress.getByName("127.0.0.1"),0)
            val root = Files.createTempDirectory(app.cacheDir.toPath(),"qa-transport-").toFile()
            val local = object : ContextWrapper(app) {
                override fun getNoBackupFilesDir() = root
                override fun getCacheDir() = File(root,"cache").apply { mkdirs() }
            }
            try {
                runBlocking {
                    val store = Vault(local)
                    val catalog = Catalog(local,store)
                    val sites = listOf("a","b").map {
                        Site("transport-fixture",it,"回环目录",3,"csp_ClientProbe","https://test.invalid/component.jar")
                    }
                    val first = sites.first()
                    catalog.entries.value = listOf(Repository(first.source,"QA",JSONObject(),sites,emptyList()))
                    try {
                        store.put("local.directory.automatic",false)
                        catalog.trust(first,catalog.review(first,archive(server.port)))
                        check(sites.all(catalog::authorized))
                        suspend fun home(site: Site) =
                            catalog.query(site,CatalogRequest("home"),reload=true).films.single().id
                        assertEquals("a1",home(first))
                        assertEquals("b2",home(sites.last()))
                        assertEquals("a3",home(first))
                        assertEquals("checked",JSONObject(catalog.spiderAction(first,"submit")).getString("msg"))
                        catalog.clearLookupCache()
                        assertEquals("b1",home(sites.last()))
                    } finally {
                        try { catalog.revoke(first) } finally { catalog.dispose(); store.flush() }
                    }
                }
                val expected = listOf("/a/1/site","/a/1/sdk","/b/2/site","/b/2/sdk","/a/3/site","/a/3/sdk",
                    "/a/3/save","/b/1/site","/b/1/sdk")
                assertEquals(expected.size,server.requestCount)
                for (path in expected) {
                    val request = requireNotNull(server.takeRequest(2,TimeUnit.SECONDS))
                    assertEquals(path,request.path)
                    if (path.endsWith("/save")) assertEquals("mode=3",request.body.readUtf8())
                }
            } finally {
                check(root.canonicalFile.parentFile == app.cacheDir.canonicalFile && root.name.startsWith("qa-transport-"))
                check(root.deleteRecursively())
            }
        }
    }
}
