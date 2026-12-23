package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.DirectoryNativeCredentials
import cn.liuguang.cinema.catalog.LocalProxyEndpoint
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class Release323Test {
    private val tempDirs = mutableListOf<File>()

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().also { tempDirs += it }

    @After fun cleanup() {
        LocalRepositoryStorage.testRoot = null
        BiliClient.preferHevcOverride = null
        ParserHealth.clear()
        tempDirs.forEach { LocalRepositoryStorage.deletePackage(it) }
    }

    private fun writeZip(target: File, charset: Charset = Charsets.UTF_8, entries: Map<String, ByteArray>) {
        ZipOutputStream(FileOutputStream(target), charset).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
    }

    @Test fun localPackageUtf8DiscoveryAliasRewritingAndPrune() {
        val root = tempDir("lg-local-utf8")
        LocalRepositoryStorage.testRoot = root
        val work = tempDir("lg-zip-src")
        val jarBytes = "PK\u0003\u0004dummy".toByteArray(Charsets.ISO_8859_1)
        val config = JSONObject()
            .put("spider", "clan://localhost/tvbox/spider.jar;md5;0123456789abcdef0123456789abcdef")
            .put("sites", JSONArray().put(
                JSONObject()
                    .put("key", "local_js")
                    .put("name", "本地站点")
                    .put("type", 3)
                    .put("api", "http://127.0.0.1:9978/file/tvbox/js/site.js")
                    .put("jar", "assets://spider.jar;md5;0123456789abcdef0123456789abcdef")
                    .put("ext", "clan://localhost/rules/r1.json\$\$\$file:///sdcard/tvbox/rules/r2.json")
            ))
            .put("lives", JSONArray().put(JSONObject().put("name", "本地直播").put("url", "./live.txt")))
            .put("parses", JSONArray().put(JSONObject().put("name", "本地").put("url", "./rules/r1.json")))
            .put("urls", JSONArray().put(JSONObject().put("name", "子仓").put("url", "./sub.json")))
        val zip = File(work, "demo.zip")
        writeZip(zip, Charsets.UTF_8, mapOf(
            "live.txt" to "CCTV1,https://live.example/1.m3u8".toByteArray(),
            "config.json" to config.toString().toByteArray(),
            "spider.jar" to jarBytes,
            "js/site.js" to "export default {}".toByteArray(),
            "rules/r1.json" to "{}".toByteArray(),
            "rules/r2.json" to "{}".toByteArray(),
            "sub.json" to JSONObject().put("sites", JSONArray()).toString().toByteArray(),
            "__MACOSX/._config.json" to "junk".toByteArray()
        ))

        val staged = LocalRepositoryStorage.stageZipFile(zip, "demo.zip")
        assertEquals("config.json", staged.configFile.name)
        assertTrue(LocalRepositoryStorage.isManagedFile(staged.configUri))
        val parsed = RepositoryInput.document(staged.configFile.readText(), staged.configUri)
        val normalized = LocalRepositoryStorage.normalizeDocument(parsed, staged.configFile, staged.packDir)
        assertTrue(normalized.getString("spider").endsWith("/spider.jar;md5;0123456789abcdef0123456789abcdef"))
        assertTrue(normalized.getString("spider").startsWith("file:/"))
        val site = normalized.getJSONArray("sites").getJSONObject(0)
        assertTrue(site.getString("api").startsWith("file:/") && site.getString("api").endsWith("/js/site.js"))
        assertTrue(site.getString("jar").endsWith("/spider.jar;md5;0123456789abcdef0123456789abcdef"))
        val extParts = site.getString("ext").split("$$$")
        assertEquals(2, extParts.size)
        assertTrue(extParts[0].endsWith("/rules/r1.json"))
        assertTrue(extParts[1].endsWith("/rules/r2.json"))
        assertTrue(normalized.getJSONArray("lives").getJSONObject(0).getString("url").endsWith("/live.txt"))
        val children = RepositoryInput.children(staged.configUri, normalized)
        assertEquals(1, children.size)
        assertTrue(LocalRepositoryStorage.samePackage(staged.configUri, children[0].first))

        // Second package is strictly isolated from the first.
        val staged2 = LocalRepositoryStorage.stageZipFile(zip, "second.zip")
        assertFalse(LocalRepositoryStorage.samePackage(staged.configUri, staged2.configUri))
        LocalRepositoryStorage.prune(listOf(staged.configUri))
        assertTrue(staged.packDir.exists())
        assertFalse(staged2.packDir.exists())
    }

    @Test fun localPackageSupportsGb18030AndRejectsTraversalAndSymlink() {
        val root = tempDir("lg-local-gbk")
        LocalRepositoryStorage.testRoot = root
        val work = tempDir("lg-zip-gbk")
        val gbk = Charset.forName("GB18030")
        val gbkZip = File(work, "chinese.zip")
        writeZip(gbkZip, gbk, mapOf(
            "测试配置.json" to """{"sites":[{"key":"a","name":"甲","type":1,"api":"https://example.org/api"}]}""".toByteArray(Charsets.UTF_8)
        ))
        val staged = LocalRepositoryStorage.stageZipFile(gbkZip, "chinese.zip")
        assertEquals("测试配置.json", staged.configFile.name)

        val traversal = File(work, "bad.zip")
        writeZip(traversal, Charsets.UTF_8, mapOf("../escape.json" to "{}".toByteArray()))
        assertThrows(UserProblem::class.java) { LocalRepositoryStorage.stageZipFile(traversal, "bad.zip") }

        val sym = File(work, "sym.zip")
        writeZip(sym, Charsets.UTF_8, mapOf("config.json" to """{"sites":[]}""".toByteArray()))
        val raw = sym.readBytes()
        for (i in 0..raw.size - 46) {
            if (raw[i] == 0x50.toByte() && raw[i + 1] == 0x4b.toByte() &&
                raw[i + 2] == 0x01.toByte() && raw[i + 3] == 0x02.toByte()) {
                val attr = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(0xA1FF shl 16).array()
                System.arraycopy(attr, 0, raw, i + 38, 4)
            }
        }
        sym.writeBytes(raw)
        assertTrue(LocalRepositoryStorage.hasSymlinkEntry(sym))
        assertThrows(UserProblem::class.java) { LocalRepositoryStorage.stageZipFile(sym, "sym.zip") }
    }

    @Test fun episodeResolutionBenignEmptyProtocolRelativeMultiQualityAndProxy() {
        val site = Site("https://repo.example/r", "s", "站点", 3, "csp_Demo")
        val req = Playback(singleFilm("片名", "ep1", site.hash))
        for (msg in listOf("播放失败", "资源失效", "线路失效", "暂无资源")) {
            assertTrue(msg, EpisodeAddress.extract(site, req, "ep1", """{"url":"","parse":0,"msg":"$msg"}""").emptyAddress)
        }
        assertThrows(SitePlaybackInteractionException::class.java) {
            EpisodeAddress.extract(site, req, "ep1", """{"url":"","parse":0,"msg":"请先登录"}""")
        }
        assertFalse(EpisodeAddress.extract(site, req, "ep1", """{"url":"","parse":0,"msg":"会员专享"}""").emptyAddress)
        val protoRel = EpisodeAddress.extract(site, req, "ep1", """{"url":"//cdn.example/video.m3u8","parse":0}""")
        assertEquals("https://cdn.example/video.m3u8", protoRel.choices.single().url)
        val multi = EpisodeAddress.extract(site, req, "ep1",
            "{\"url\":\"超清\$https://cdn.example/1080.m3u8#标清\$https://cdn.example/720.m3u8\",\"parse\":0}")
        assertEquals(2, multi.choices.size)
        assertEquals("https://cdn.example/1080.m3u8", multi.choices[0].url)
        assertEquals("https://cdn.example/720.m3u8", multi.choices[1].url)

        val rewritten = LocalProxyEndpoint.split().player(
            """{"url":"http://127.0.0.1:9978/proxy?token=abc&do=play&id=42"}"""
        )
        assertTrue(rewritten, rewritten.contains("proxy://do=play"))
        assertTrue(rewritten, rewritten.contains("token=abc"))

        val pSlow = ParseItem("慢", 1, "https://slow.example/p?url=")
        val pFast = ParseItem("快", 1, "https://fast.example/p?url=")
        val pBad = ParseItem("坏", 1, "https://bad.example/p?url=")
        ParserHealth.success(pSlow.url, 1800)
        ParserHealth.success(pFast.url, 220)
        ParserHealth.failure(pBad.url)
        val ordered = ParserHealth.order(listOf(pSlow, pBad, pFast))
        assertEquals(listOf("快", "慢", "坏"), ordered.map { it.name })
    }

    @Test fun nativeCredentialsMergeClearProviderAndRepoIsolation() {
        val delta = JSONObject()
            .put("prefs", JSONObject().put("cfg", JSONArray().put(false).put(
                JSONObject().put("quark_custom", "q1").put("uc_custom", "u1")
            )))
            .put("files", JSONObject()
                .put("files/quark_custom.txt", "q-file")
                .put("files/uc_custom.txt", "u-file"))
            .toString()
        val merged = DirectoryNativeCredentials.merge("{}", delta)
        assertTrue(merged.contains("quark_custom"))
        assertTrue(merged.contains("uc_custom"))
        val obj = JSONObject(merged)
        assertEquals("q-file", obj.getJSONObject("files").getString("files/quark_custom.txt"))
        assertEquals("u-file", obj.getJSONObject("files").getString("files/uc_custom.txt"))
        assertEquals(LoginSite.QUARK, DirectoryNativeCredentials.providerForFile("files/quark_custom.txt"))
        assertEquals(LoginSite.UC, DirectoryNativeCredentials.providerForFile("files/uc_custom.txt"))
        assertEquals(LoginSite.BAIDU, DirectoryNativeCredentials.providerForFile("files/TV/bduss.txt"))
        assertFalse(DirectoryNativeCredentials.isEligibleFile("../escape.txt", "ok".toByteArray()))
        assertFalse(DirectoryNativeCredentials.isEligibleFile("files/lib.so", "ok".toByteArray()))
    }

    @Test fun cloudBlockCacheQualityMarginAndBiliHevcBackups() {
        val cache = CloudBlockCache(maxBytes = 1024)
        cache.put(0, 511, "\"v1\"", ByteArray(512) { 1 })
        assertNotNull(cache.get(0, 511, "\"v1\""))
        cache.put(512, 1023, "\"v1\"", ByteArray(512) { 2 })
        // Touch first entry so second is LRU.
        assertNotNull(cache.get(0, 511, "\"v1\""))
        cache.put(1024, 1535, "\"v1\"", ByteArray(512) { 3 })
        assertNotNull(cache.get(0, 511, "\"v1\""))
        assertNull(cache.get(512, 1023, "\"v1\""))
        assertNotNull(cache.get(1024, 1535, "\"v1\""))
        // Validator change clears stale entries.
        assertNull(cache.get(0, 511, "\"v2\""))
        assertNull(cache.get(1024, 1535, "\"v1\""))

        val margin = QualityMargin(weak = false, live = false)
        assertTrue(margin.factor(0, 10_000_000, 20_000) > 0.98f)
        margin.rebuffer(1000)
        assertTrue(margin.factor(2000, 10_000_000, 20_000) <= 0.72f)

        val dashDoc = JSONObject().put("timelength", 120_000L).put("dash", JSONObject()
            .put("duration", 120)
            .put("video", JSONArray()
                .put(JSONObject()
                    .put("id", 80).put("codecid", 7).put("codecs", "avc1.640032")
                    .put("bandwidth", 2_000_000).put("width", 1920).put("height", 1080)
                    .put("frame_rate", "30/1")
                    .put("base_url", "https://upos-avc.bilivideo.com/main.m4s")
                    .put("backup_url", JSONArray().put("https://upos-avc2.bilivideo.com/bak.m4s"))
                    .put("SegmentBase", JSONObject().put("Initialization", "0-999").put("indexRange", "1000-1500")))
                .put(JSONObject()
                    .put("id", 80).put("codecid", 12).put("codecs", "hvc1.1.6.L150.90")
                    .put("bandwidth", 1_500_000).put("width", 1920).put("height", 1080)
                    .put("frame_rate", "30/1")
                    .put("base_url", "https://upos-hevc.bilivideo.com/main.m4s")
                    .put("backup_url", JSONArray()
                        .put("https://upos-hevc2.bilivideo.com/bak1.m4s")
                        .put("https://upos-hevc3.bilivideo.com/bak2.m4s"))
                    .put("SegmentBase", JSONObject().put("Initialization", "0-999").put("indexRange", "1000-1500")))
                .put(JSONObject()
                    .put("id", 64).put("codecid", 12).put("codecs", "hvc1.1.6.L120.90")
                    .put("bandwidth", 800_000).put("width", 1280).put("height", 720)
                    .put("frame_rate", "30/1")
                    .put("base_url", "https://upos-hevc720.bilivideo.com/main.m4s")
                    .put("backup_url", JSONArray().put("https://upos-hevc720b.bilivideo.com/bak.m4s"))
                    .put("SegmentBase", JSONObject().put("Initialization", "0-999").put("indexRange", "1000-1500"))))
            .put("audio", JSONArray().put(JSONObject()
                .put("id", 30280).put("mime_type", "audio/mp4").put("bandwidth", 192_000)
                .put("base_url", "https://upos-a.bilivideo.com/a.m4s")
                .put("backup_url", JSONArray().put("https://upos-a2.bilivideo.com/a2.m4s")))))

        BiliClient.preferHevcOverride = true
        val hevcPick = BiliClient.parsePlayback(dashDoc)
        assertTrue(hevcPick.primaryVideo.contains("hevc"))
        assertEquals(listOf("https://upos-hevc2.bilivideo.com/bak1.m4s", "https://upos-hevc3.bilivideo.com/bak2.m4s"),
            hevcPick.video.first().backupUrls)
        assertEquals(listOf("https://upos-a2.bilivideo.com/a2.m4s"), hevcPick.audio.first().backupUrls)

        val play = Playback(
            singleFilm("b", "bili:1:2:0", "bili"),
            stream = hevcPick.primaryVideo,
            resolvedIndex = 0,
            streams = hevcPick.video,
            publicOnly = true,
            biliAccess = BiliAccess("bili:1:2:0", 0L, false, false, "")
        )
        val indexed = requireNotNull(IndexedVideo.build(play))
        assertTrue(indexed.xml.contains("<BaseURL>https://upos-hevc.bilivideo.com/main.m4s</BaseURL>"))
        assertTrue(indexed.xml.contains("<BaseURL>https://upos-hevc2.bilivideo.com/bak1.m4s</BaseURL>"))
        assertTrue(indexed.xml.contains("<BaseURL>https://upos-hevc3.bilivideo.com/bak2.m4s</BaseURL>"))

        BiliClient.preferHevcOverride = false
        val avcPick = BiliClient.parsePlayback(dashDoc)
        assertTrue(avcPick.primaryVideo.contains("avc"))
    }

    @Test fun emptyResponseBroadDenialFilterAndProtocolRelativeSniffer() {
        val site = Site("https://catalog.example/repo", "empty_test", "源", 3, "csp_Empty")
        val play = Playback(singleFilm("show", "id", site.hash))
        val benign = """{"list":[],"msg":"播放地址获取异常","parse":0,"jx":0,"url":"","error":"upstream timeout"}"""
        assertTrue(EpisodeAddress.extract(site, play, "id", benign).emptyAddress)
        for (denied in listOf("地区受限", "风控拦截", "需要验证码", "会员专享", "permission")) {
            val raw = JSONObject().put("list", JSONArray()).put("parse", 0).put("jx", 0)
                .put("url", "").put("msg", denied).toString()
            assertFalse(denied, EpisodeAddress.extract(site, play, "id", raw).emptyAddress)
        }
        val html = """<script>var u = "//cdn.example/stream/index.m3u8?k=1";</script>"""
        assertEquals(
            "https://cdn.example/stream/index.m3u8?k=1",
            cn.liuguang.cinema.catalog.WebSniffer.extractMedia(html, "https://player.example/watch", publicOnly = true)
        )
        val localHtml = """<script>var u = "//127.0.0.1/a.m3u8";</script>"""
        assertNull(
            cn.liuguang.cinema.catalog.WebSniffer.extractMedia(localHtml, "https://player.example/watch", publicOnly = true)
        )
    }
}
