package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.ScriptSandbox
import cn.liuguang.cinema.data.*
import com.github.catvod.Init
import java.nio.charset.Charset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Headers
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class Wave1FixesTest {
    @Test fun directoryIdsAcceptLongValuesAndDepthIsSeparateFromLength() {
        assertNotNull(CatalogRequest("search", "a".repeat(65536)))
        assertThrows(IllegalArgumentException::class.java) {
            CatalogRequest("search", "a".repeat(65537))
        }
        assertNull(directoryPathProblem(65536, 63))
        assertEquals("目录路径过长，请返回上一级", directoryPathProblem(65537, 0))
        assertEquals("目录层级过深，请返回上一级", directoryPathProblem(12000, 64))

        val settings = Site("https://example.org/site", "menu", "设置", 3, "csp_Config")
        val drive = settings.copy(key = "drive", api = "csp_Pan123")
        val folder = DirectoryFolder(settings, Film(settings.hash, "", settings.name), 0, returnDrive = drive)
        val longId = "k".repeat(12000)
        val rows = folder.settingsRows(CatalogPage(categories = listOf(
            Category(longId, "长目录"),
            Category("k".repeat(65537), "超长")
        )))
        assertEquals(1, rows.films.size)
        assertEquals(longId, rows.films.single().id)
        assertEquals("长目录", rows.films.single().name)

        val site = Site("https://example.org/repo", "dir", "电影", 3, "csp_Directory",
            jar = "https://example.org/lib.jar")
        val parent = Film(site.hash, "folder-key", "三体", vodTag = "folder")
        val file = Film(site.hash, longId, "全部线路", vodTag = "file")
        val selected = DetailIdentity.selectFile(site, parent, file)
        assertEquals("三体", selected.name)
        assertEquals(longId, selected.id)
        val tooLong = file.copy(id = "k".repeat(65537))
        assertSame(tooLong, DetailIdentity.selectFile(site, parent, tooLong))
    }

    @Test fun catalogCateFallbackTenItemPagingAndLenientSearchRows() {
        val folder = CatalogCodec.parse(
            """{"list":[{"cate":{"id":"folder-1","name":"目录甲"},"vod_tag":"folder"}]}""",
            "hash"
        ).films.single()
        assertEquals("folder-1", folder.id)
        assertEquals("目录甲", folder.name)
        assertTrue(folder.isCatalogFolder)

        fun list(count: Int) = (1..count).joinToString(",", "{\"list\":[", "]}") {
            """{"vod_id":"$it","vod_name":"片$it"}"""
        }
        assertEquals(2, CatalogCodec.parse(list(10), "hash").pages)
        assertEquals(1, CatalogCodec.parse(list(9), "hash").pages)

        val site = Site("https://example.org", "s", "站", 3, "csp_Test")
        val search = CatalogCodec.directory(
            """{"list":[{"ad":"banner"}]}""", site, CatalogRequest("search", "x")
        )
        assertTrue(search.films.isEmpty())
        val partial = CatalogCodec.parse("""{"list":[{"vod_id":"only"}]}""", "hash")
        assertTrue(partial.films.isEmpty())
        assertThrows(UserProblem::class.java) {
            CatalogCodec.parse("""{"list":[{"ad":"banner"}]}""", "hash")
        }
    }

    @Test fun scriptSandboxKeepsMultiValueHeadersAndUsesJavaGb18030() {
        val headers = Headers.Builder()
            .add("Set-Cookie", "a=1; Path=/")
            .add("Set-Cookie", "b=2; Path=/")
            .add("Content-Type", "text/plain")
            .add("X-Test", "yes")
            .build()
        val out = ScriptSandbox.responseHeaders(headers)
        val cookies = out.getJSONArray("Set-Cookie")
        assertEquals(2, cookies.length())
        assertEquals("a=1; Path=/", cookies.getString(0))
        assertEquals("b=2; Path=/", cookies.getString(1))
        assertEquals(2, out.getJSONArray("set-cookie").length())
        assertEquals("text/plain", out.getString("Content-Type"))
        assertEquals("text/plain", out.getString("content-type"))
        assertEquals("yes", out.getString("X-Test"))
        assertEquals("yes", out.getString("x-test"))

        assertEquals(Charset.forName("GB18030"), ScriptSandbox.gb18030)
        val encoded = ScriptSandbox.gbkEncode("三体")
        assertArrayEquals(byteArrayOf(0xC8.toByte(), 0xFD.toByte(), 0xCC.toByte(), 0xE5.toByte()), encoded)
        assertEquals("三体", ScriptSandbox.gbkDecode(encoded))
        assertEquals("三体 测试", ScriptSandbox.gbkDecode(ScriptSandbox.gbkEncode("三体 测试")))
        assertTrue(ScriptSandbox.evaluationTimeout("x".repeat(200_000)) >
            ScriptSandbox.evaluationTimeout("x"))
        assertTrue(ScriptSandbox.evaluationTimeout("x".repeat(2_000_000)) <= 30_000L)
    }

    @Test fun initUsesScalableDaemonPoolAndCompatibilityMethodsAreSafe() {
        val field = Init::class.java.getDeclaredField("EXECUTOR")
        field.isAccessible = true
        val executor = field.get(null) as ThreadPoolExecutor
        assertTrue(executor.corePoolSize >= 4)
        assertEquals(24, executor.maximumPoolSize)
        val latch = CountDownLatch(1)
        val thread = AtomicReference<Thread>()
        Init.execute {
            thread.set(Thread.currentThread())
            latch.countDown()
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        assertTrue(thread.get().isDaemon)
        assertEquals("catvod-compat", thread.get().name)
        assertSame(Init.getContext(), Init.get())
        assertNull(Init.activity())
        assertNull(Init.getCurrentActivity())
        assertNull(cn.liuguang.cinema.catalog.DirectoryWindow.ensureOpen())
        val done = CountDownLatch(1)
        Init.post(Runnable { done.countDown() }, 0L)
        assertTrue(done.await(5, TimeUnit.SECONDS))
        val delayed = CountDownLatch(1)
        Init.run(Runnable { delayed.countDown() }, 0)
        assertTrue(delayed.await(5, TimeUnit.SECONDS))

        // Uncaught linkage/runtime faults in spider callbacks must not kill the compat thread/helper.
        val afterFault = CountDownLatch(1)
        Init.execute { throw NoSuchMethodError("optionalHook") }
        Init.execute { afterFault.countDown() }
        assertTrue(afterFault.await(5, TimeUnit.SECONDS))

        val worker = Thread("spider-daemon")
        val main = Thread("main")
        assertTrue(cn.liuguang.cinema.catalog.DirectoryService.shouldContainHelperThreadError(
            worker, main, NoSuchMethodError("danmuStart")
        ))
        assertTrue(cn.liuguang.cinema.catalog.DirectoryService.shouldContainHelperThreadError(
            worker, main, IllegalStateException("boom")
        ))
        assertFalse(cn.liuguang.cinema.catalog.DirectoryService.shouldContainHelperThreadError(
            main, main, NoSuchMethodError("main")
        ))
        assertFalse(cn.liuguang.cinema.catalog.DirectoryService.shouldContainHelperThreadError(
            worker, main, OutOfMemoryError("oom")
        ))
    }
}
