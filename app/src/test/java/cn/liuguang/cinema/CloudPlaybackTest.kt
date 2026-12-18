package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class CloudPlaybackTest {

    @Test fun cloudFamilyCookiePreservation() {
        assertTrue(MediaNetwork.isSameCloudOrOrigin("https://drive-pc.quark.cn/file".toHttpUrl(), "https://dl-pc.quark.cn/chunk".toHttpUrl()))
        assertTrue(MediaNetwork.isSameCloudOrOrigin("https://drive-pc.uc.cn/file".toHttpUrl(), "https://dl.uc.cn/chunk".toHttpUrl()))
        assertTrue(MediaNetwork.isSameCloudOrOrigin("https://pan.baidu.com/api".toHttpUrl(), "https://bj.baidupcs.com/file".toHttpUrl()))
        assertTrue(MediaNetwork.isSameCloudOrOrigin("https://api.alipan.com/v2".toHttpUrl(), "https://cn-beijing-data.aliyundrive.net/obj".toHttpUrl()))
        assertTrue(MediaNetwork.isSameCloudOrOrigin("https://api.bilibili.com/x".toHttpUrl(), "https://upos-sz-mirrorcos.bilivideo.com/v.m4s".toHttpUrl()))
        assertFalse(MediaNetwork.isSameCloudOrOrigin("https://drive-pc.quark.cn/file".toHttpUrl(), "https://example.com/steal".toHttpUrl()))
        assertFalse(MediaNetwork.isSameCloudOrOrigin("https://pan.baidu.com/api".toHttpUrl(), "https://notbaidu.com/x".toHttpUrl()))
        assertFalse(MediaNetwork.isSameCloudOrOrigin("https://pan.baidu.com/api".toHttpUrl(), "http://pan.baidu.com/x".toHttpUrl()))
        assertFalse(MediaNetwork.isSameCloudOrOrigin("https://api.alipan.com/x".toHttpUrl(), "https://other.oss.aliyuncs.com/x".toHttpUrl()))
        assertFalse(MediaNetwork.isSameCloudOrOrigin("https://drive-pc.uc.cn/file".toHttpUrl(), "https://dl.uc.cn:8000/file".toHttpUrl()))
    }

    @Test fun extendedMediaUrlFormatsAndProtocols() {
        val accepted = listOf(
            "https://cdn.example.com/movie.rmvb",
            "https://cdn.example.com/movie.wmv?token=1",
            "https://cdn.example.com/clip.flv",
            "https://cdn.example.com/clip.f4v",
            "https://cdn.example.com/disc.vob",
            "https://cdn.example.com/cam.m2ts",
            "https://cdn.example.com/film.divx",
            "https://cdn.example.com/song.ape",
            "https://cdn.example.com/song.wma",
            "https://cdn.example.com/song.dsf",
            "https://cdn.example.com/song.mka",
            "rtsp://stream.example.com/live/1",
            "rtmp://stream.example.com/live/ch1",
            "rtmps://stream.example.com/live/ch2"
        )
        for (url in accepted) {
            assertTrue("Expected mediaUrl() true for $url", url.mediaUrl())
        }
        assertFalse("https://example.com/index.html".mediaUrl())
    }

    @Test fun magnetParsePreservesPublicTrackersAndDecodesThunder() {
        val hash = "0123456789abcdef0123456789abcdef01234567"
        val raw = "magnet:?xt=urn:btih:$hash&dn=DemoMovie" +
            "&tr=udp%3A%2F%2Ftracker.opentrackr.org%3A1337%2Fannounce" +
            "&tr=udp%3A%2F%2F127.0.0.1%3A8080%2Fannounce" +
            "&tr=http%3A%2F%2F192.168.1.1%3A6969%2Fannounce"
        val parsed = MagnetStream.parse(raw)
        assertTrue(parsed.startsWith("magnet:?xt=urn:btih:$hash"))
        assertTrue(parsed.contains("dn=DemoMovie"))
        assertTrue(parsed.contains("tracker.opentrackr.org"))
        assertFalse(parsed.contains("127.0.0.1"))
        assertFalse(parsed.contains("192.168.1.1"))

        val thunder = "thunder://" + Base64.getEncoder().encodeToString("AAmagnet:?xt=urn:btih:${hash}ZZ".toByteArray(Charsets.UTF_8))
        assertTrue(MagnetStream.isMagnet(thunder))
        assertEquals("magnet:?xt=urn:btih:$hash", MagnetStream.parse(thunder))
    }

    @Test fun cloudRangeProxyServesParallelChunksAndSeeks() {
        val totalSize = 180 * 1024
        val payload = ByteArray(totalSize) { (it * 31 + 7).toByte() }
        val rangeCalls = AtomicInteger(0)
        val seenCookies = CopyOnWriteArrayList<String>()

        val upstream = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        val pool = Executors.newCachedThreadPool()
        val active = AtomicBoolean(true)
        val acceptThread = Thread {
            while (active.get()) {
                val sock = try { upstream.accept() } catch (_: Exception) { break }
                pool.execute {
                    sock.use { conn ->
                        val input = BufferedInputStream(conn.getInputStream())
                        val out = BufferedOutputStream(conn.getOutputStream())
                        fun readLine(): String? {
                            val sb = StringBuilder()
                            var b = input.read()
                            if (b < 0) return null
                            while (b >= 0) {
                                if (b == '\n'.code) break
                                if (b != '\r'.code) sb.append(b.toChar())
                                b = input.read()
                            }
                            return sb.toString()
                        }
                        readLine() ?: return@use
                        var range: String? = null
                        while (true) {
                            val line = readLine() ?: break
                            if (line.isEmpty()) break
                            val idx = line.indexOf(':')
                            if (idx > 0) {
                                val k = line.substring(0, idx).trim()
                                val v = line.substring(idx + 1).trim()
                                if (k.equals("Range", true)) range = v
                                if (k.equals("Cookie", true)) seenCookies += v
                            }
                        }
                        if (range != null && range.startsWith("bytes=")) {
                            rangeCalls.incrementAndGet()
                            val spec = range.substring(6)
                            val s = spec.substringBefore('-').toInt()
                            val e = spec.substringAfter('-').ifBlank { (totalSize - 1).toString() }.toInt().coerceAtMost(totalSize - 1)
                            val len = e - s + 1
                            val hdr = "HTTP/1.1 206 Partial Content\r\n" +
                                "Content-Type: video/x-matroska\r\n" +
                                "Accept-Ranges: bytes\r\n" +
                                "Content-Range: bytes $s-$e/$totalSize\r\n" +
                                "Content-Length: $len\r\n" +
                                "Connection: close\r\n\r\n"
                            out.write(hdr.toByteArray(Charsets.ISO_8859_1))
                            out.write(payload, s, len)
                        } else {
                            val hdr = "HTTP/1.1 200 OK\r\nContent-Type: video/x-matroska\r\nContent-Length: $totalSize\r\nConnection: close\r\n\r\n"
                            out.write(hdr.toByteArray(Charsets.ISO_8859_1))
                            out.write(payload)
                        }
                        out.flush()
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        val proxy = CloudRangeProxy()
        try {
            val url = proxy.register(
                url = "http://127.0.0.1:${upstream.localPort}/movie.mkv",
                headers = mapOf("Cookie" to "sid=cloud-test", "User-Agent" to "QuarkPC/1.0"),
                config = CloudSettings.Accel(enabled = true, threads = 3, chunkMb = 1),
                hintName = "sample.mkv",
                chunkBytesOverride = 32 * 1024
            )
            assertTrue(url.endsWith("/media.mkv"))
            assertTrue(proxy.isOwnUrl(url))

            val client = OkHttpClient()
            // Full download via multi-threaded chunks
            client.newCall(Request.Builder().url(url).build()).execute().use { resp ->
                assertEquals(200, resp.code)
                val received = resp.body!!.bytes()
                assertArrayEquals(payload, received)
            }
            // Mid-file seek range
            client.newCall(Request.Builder().url(url).header("Range", "bytes=65536-131071").build()).execute().use { resp ->
                assertEquals(206, resp.code)
                val slice = resp.body!!.bytes()
                assertArrayEquals(payload.copyOfRange(65536, 131072), slice)
            }
            assertTrue("Expected multiple parallel range fetches", rangeCalls.get() >= 6)
            assertTrue("Expected Cookie forwarded to upstream", seenCookies.any { it.contains("sid=cloud-test") })
        } finally {
            proxy.stop()
            active.set(false)
            runCatching { upstream.close() }
            pool.shutdownNow()
            acceptThread.join(1000)
        }
    }

    @Test fun tvPushServerValidatesTokenAndDeliversPush() {
        val received = mutableListOf<TvPushServer.PushItem>()
        val server = TvPushServer(preferredPort = 0) { item ->
            received += item
            TvPushServer.PushResult(true, "已接收 ${item.type}")
        }
        val port = server.start(bindLoopbackOnly = true)
        try {
            val client = OkHttpClient()
            // Invalid token rejected
            client.newCall(Request.Builder().url("http://127.0.0.1:$port/?t=WRONG").build()).execute().use { resp ->
                assertEquals(403, resp.code)
            }
            // Valid token serves HTML page
            client.newCall(Request.Builder().url(server.urlFor("127.0.0.1")).build()).execute().use { resp ->
                assertEquals(200, resp.code)
                assertTrue(resp.body!!.string().contains("流光影院"))
            }
            // Push repository URL
            val body = JSONObject()
                .put("token", server.token)
                .put("type", "repo")
                .put("content", "https://example.com/tvbox.json")
                .put("name", "家庭源")
                .toString()
                .toRequestBody("application/json; charset=utf-8".toMediaType())
            client.newCall(Request.Builder().url("http://127.0.0.1:$port/api/push").post(body).build()).execute().use { resp ->
                assertEquals(200, resp.code)
                val json = JSONObject(resp.body!!.string())
                assertTrue(json.getBoolean("ok"))
            }
            assertEquals(1, received.size)
            assertEquals("repo", received.first().type)
            assertEquals("https://example.com/tvbox.json", received.first().content)
            assertEquals("家庭源", received.first().name)
        } finally {
            server.stop()
        }
    }
}
