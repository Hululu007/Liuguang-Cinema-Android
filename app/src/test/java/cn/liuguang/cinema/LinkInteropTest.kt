package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.link.*
import cn.liuguang.cinema.ui.matchPairedComputer
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.io.File
import java.util.Base64
import kotlinx.coroutines.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.Assert.*

/** Optional integration with the real Windows regression host. No production account or media is needed. */
class LinkInteropTest {
    @Test fun singleBluetoothPairingMatchesPairedComputerAndSdpRetryPolicy() {
        assertTrue(BluetoothRoute.SDP_WAIT_MS in 1..4_500L)
        assertTrue(BluetoothRoute.CONNECT_TIMEOUT_MS in 1_000..30_000L)
        assertFalse(BluetoothRoute.includeBondedDevice(2, null))
        assertTrue(BluetoothRoute.includeBondedDevice(2, BluetoothRoute.MAJOR_COMPUTER))
        assertTrue(BluetoothRoute.includeBondedDevice(0, null))
        assertTrue(BluetoothRoute.includeBondedDevice(3, null))
        assertTrue(BluetoothRoute.includeBondedDevice(1, null))
        assertTrue(BluetoothRoute.deviceRank(1, BluetoothRoute.MAJOR_COMPUTER) < BluetoothRoute.deviceRank(3, null))
        assertTrue(BluetoothRoute.deviceRank(3, null) <= BluetoothRoute.deviceRank(0, null))
        val radios = listOf(BondedComputer("DESKTOP-ABC", "AA:BB:CC:DD:EE:01"),
            BondedComputer("Living Room TV", "AA:BB:CC:DD:EE:02"))
        assertEquals("AA:BB:CC:DD:EE:01", matchPairedComputer("desktop-abc", radios)?.address)
        assertEquals("AA:BB:CC:DD:EE:01",
            matchPairedComputer("Windows Computer", listOf(radios[0]), singleFallback = true)?.address)
        assertNull(matchPairedComputer("Windows Computer", radios, singleFallback = true))
        val pin = "b".repeat(64)
        val code = "a".repeat(64)
        val raw = "liuguang://site/v1?host=&pin=$pin&code=$code&name=DESKTOP-ABC&bt=1"
        val invite = Invitation.parse(raw)
        assertTrue(invite.offersRadio && invite.peer.path == LinkPath.RADIO && invite.peer.radio.isEmpty())
        val bound = invite.withRadio("AA:BB:CC:DD:EE:01", primary = true)
        assertEquals(LinkPath.RADIO, bound.peer.path)
        assertEquals("AA:BB:CC:DD:EE:01", bound.peer.radio)
        assertFalse(bound.peer.standby)
        assertEquals(listOf(LinkPath.RADIO), bound.peer.routes())
    }

    @Test fun boundedSyncBatchesVisitEveryRepositoryAndRecord() {
        val site = "a".repeat(64)
        val rows = (1..80).map { SyncRow(REPOS,"https://example.org/box$it.json",1,title="订阅$it") } +
            (1..300).map { SyncRow(HISTORY,"work:$it=part+1",1,site,"作品$it") } +
            (1..700).map { SyncRow(FAVORITES,"favorite_$it",1,site,"收藏$it") }
        assertTrue(rows.all { it.valid(ALL,2) })
        var cursor = ""
        val visited = mutableSetOf<String>()
        repeat(3) {
            val page = batchRows(rows.reversed(),cursor)
            val batch = page.rows
            assertEquals(minOf(MAX_ROWS, rows.size - visited.size), batch.size)
            assertTrue(batch.none { it.identity in visited })
            assertTrue(batch.size <= MAX_ROWS)
            val frame = org.json.JSONObject().put("rows",org.json.JSONArray(batch.map { it.json() }))
            assertTrue(frame.toString().toByteArray().size < LinkFrames.MAX)
            visited += batch.map { it.identity }
            assertEquals(rows.size - visited.size, page.remaining)
            cursor = page.nextCursor
        }
        assertEquals(rows.map { it.identity }.toSet(),visited)
        assertEquals("",cursor)
        assertEquals(SyncPage(emptyList(),0), batchRows(rows,"f".repeat(64)))
        val original = rows.first()
        assertEquals(listOf(original.copy(at=2)),batchRows(listOf(original.copy(at=2),original),"").rows)
        val failed = rotateRows(rows.filter { it.scope == REPOS },"",3)
        val next = rotateRows(rows.filter { it.scope == REPOS },failed.last().identity,3)
        assertTrue(next.none { it in failed })
        val large = rows.filter { it.scope == HISTORY }.mapIndexed { i, row ->
            row.copy(id="字".repeat(508)+i,title="片".repeat(160))
        }
        val first = batchRows(large,"")
        assertTrue(first.rows.size in 1 until large.size)
        assertTrue(first.rows.sumOf { it.json().toString().toByteArray().size + 1 } <= 512 * 1024)
        val tail = batchRows(large, first.nextCursor)
        assertEquals(first.remaining, tail.rows.size + tail.remaining)
        assertTrue(tail.rows.none { it in first.rows })
        for (id in listOf("https://example.org/work","file:///private","../private","token=secret","."))
            assertFalse(SyncRow(HISTORY,id,1,site,"作品").valid(ALL,2))
    }

    @Test fun blockingBluetoothTimeoutAndCancellationCloseBeforeJoining() = runBlocking {
        val blocked = java.util.concurrent.CountDownLatch(1)
        val started = java.util.concurrent.CountDownLatch(1)
        val job = launch {
            BluetoothRoute.connectBlocking({ started.countDown(); blocked.await() },{ blocked.countDown() },5_000)
        }
        withContext(Dispatchers.IO) { assertTrue(started.await(2,java.util.concurrent.TimeUnit.SECONDS)) }
        withTimeout(2_000) { job.cancelAndJoin() }
        assertEquals(0L,blocked.count)
        val timed = java.util.concurrent.CountDownLatch(1)
        try {
            BluetoothRoute.connectBlocking({ timed.await() },{ timed.countDown() },100)
            fail("A stalled native connect must time out")
        } catch (_: java.io.IOException) { assertEquals(0L,timed.count) }
    }

    @Test fun multiChannelPeerPreservesSwitchableRoutesAndRouteChoices() {
        val pin = "b".repeat(64)
        val key = "c".repeat(64)
        val lan = Peer("192.168.1.5", pin, "PC", key, radio = "AA:BB:CC:DD:EE:01",
            path = LinkPath.LAN, standby = true)
        val restored = Peer.read(lan.json())!!
        assertEquals(lan, restored)
        assertEquals(listOf(LinkPath.LAN, LinkPath.RADIO), restored.routes())
        assertEquals(listOf(LinkPath.LAN, LinkPath.RADIO), restored.available(lan = true, bluetooth = true))
        assertEquals(listOf(LinkPath.LAN), restored.available(lan = true, bluetooth = false))
        assertEquals(listOf(LinkPath.RADIO), restored.available(lan = false, bluetooth = true))
        assertEquals(LinkPath.RADIO, LinkService.chooseRoute(restored, restored.routes(), 1, LinkPath.LAN))
        assertEquals(LinkPath.LAN, LinkService.chooseRoute(restored, restored.routes(), 2, LinkPath.LAN))
        val usb = Peer("", pin, "PC", key, path = LinkPath.USB)
        assertEquals(listOf(LinkPath.USB), usb.routes())
        assertEquals(listOf(LinkPath.USB), usb.available(lan = false, bluetooth = false))
        assertEquals(usb, Peer.read(usb.json()))
        assertTrue(LinkClient.USB_PROBE_MS <= 1_000)
        assertTrue(LinkService.failureAdvice(java.net.SocketTimeoutException(), LinkPath.USB).contains("超时"))
        assertTrue(LinkService.failureAdvice(java.net.ConnectException(), LinkPath.USB).contains("数据线"))
        assertTrue(LinkService.failureAdvice(javax.net.ssl.SSLHandshakeException("x"), LinkPath.LAN).contains("证书"))
        assertTrue(LinkService.failureAdvice(SecurityException("x"), LinkPath.LAN).contains("权限"))
    }

    @Test fun qrReaderDecodesGeneratedQrPixelsWithoutNetwork() {
        val text = "https://example.org/box/root.json?token=fixture"
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 320, 320,
            mapOf(EncodeHintType.MARGIN to 2))
        val pixels = IntArray(matrix.width * matrix.height)
        for (y in 0 until matrix.height) for (x in 0 until matrix.width) {
            pixels[y * matrix.width + x] = if (matrix[x, y]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        }
        assertEquals(text, QrReader.decodePixels(matrix.width, matrix.height, pixels))
        val inverted = IntArray(pixels.size) { pixels[it].inv() }
        assertEquals(text, QrReader.decodePixels(matrix.width, matrix.height, inverted))
        assertNull(QrReader.decodePixels(2, 2, IntArray(4) { 0xFFFFFFFF.toInt() }))
    }

    @Test fun validatePairingText() {
        val address = "liuguang://site/v1?host=192.168.1.7&pin=" + "4".repeat(64) + "&code=" + "8".repeat(64) + "&name=QA"
        assertEquals("QA", Invitation.parse(address).peer.name)
        listOf("127.0.0.1","example.org","169.254.0.1","192.168.1.257","10.1.01.2","100.64.0.1","8.8.8.8").forEach {
            assertThrows(UserProblem::class.java) { Invitation.parse(address.replace("192.168.1.7", it)) }
        }
        assertThrows(UserProblem::class.java) { Invitation.parse(address + "&name=second") }
        val radio = Invitation.parse(address.replace("192.168.1.7","") + "&bt=1")
        assertTrue(radio.offersRadio)
        assertTrue(radio.peer.routes().isEmpty())
        assertNull(Peer.read(radio.peer.json()))
        val only = radio.withRadio("12:34:56:78:9A:BC", primary = true)
        assertEquals(listOf(LinkPath.RADIO),only.peer.routes())
        assertEquals(only.peer, Peer.read(only.peer.json()))
        val cable = Invitation.parse(address + "&bt=1&usb=1").withRadio("12:34:56:78:9A:BC", primary = false)
        assertEquals(listOf(LinkPath.LAN,LinkPath.RADIO),cable.peer.routes())
        assertEquals(cable.peer, Peer.read(cable.peer.json()))
        assertEquals(listOf(LinkPath.RADIO),cable.withRadio("12:34:56:78:9A:BC",true).peer.routes())
        assertEquals(listOf(LinkPath.LAN),Invitation.parse(address + "&usb=1").peer.routes())
        val wired=Invitation.parse(address.replace("192.168.1.7","")+"&cable=1")
        assertEquals(listOf(LinkPath.USB),wired.peer.available(lan=false,bluetooth=false))
        assertEquals(wired.peer,Peer.read(wired.peer.json()))
        val backup=Invitation.parse(address.replace("192.168.1.7","")+"&cable=1&bt=1")
            .withRadio("12:34:56:78:9A:BC",false).peer
        assertEquals(listOf(LinkPath.USB,LinkPath.RADIO),backup.available(false,true))
        assertEquals(listOf(LinkPath.USB),backup.available(true,false))
        assertEquals(listOf(LinkPath.RADIO),only.peer.available(false,true))
        assertTrue(only.peer.available(true,false).isEmpty())
        assertThrows(UserProblem::class.java) { Invitation.parse(address+"&cable=1") }
        val legacy=cable.peer.json().apply { remove("path"); remove("standby"); put("usb",true) }
        assertEquals(listOf(LinkPath.LAN,LinkPath.RADIO),Peer.read(legacy)!!.routes())
        listOf("&bt=2","&bt=1&bt=1","&usb=no","&radio=123","&unknown=1").forEach { suffix ->
            assertThrows(UserProblem::class.java) { Invitation.parse(address + suffix) }
        }
        assertThrows(UserProblem::class.java) { Invitation.parse(address.replace("192.168.1.7","") + "&bt=1&usb=1") }
        assertThrows(IllegalArgumentException::class.java) { radio.withRadio("abcd", true) }
    }

    @Test fun retryLostPairingConfirmation() {
        val attempt = PendingPairing("4".repeat(64))
        assertNotNull(attempt.codeForChallenge())
        assertNotNull("A transport failure before authentication does not spend the code", attempt.codeForChallenge())
        attempt.sent()
        assertNull("Try the new binding if its confirmation was lost", attempt.codeForChallenge())
        attempt.sent()
        assertNotNull("Return to the code if it was never delivered", attempt.codeForChallenge())
    }

    @Test fun windowsSession() {
        val dir = System.getenv("CINEMA_LINK_TEST_DIR")
        assumeTrue("An explicit Windows fixture is required", !dir.isNullOrEmpty())
        val file = File(dir, "invite.tmp")
        val site = Site("https://example.org/box.json","link-fixture","目录验收",3,"csp_NiuLai",
            "https://example.org/example.jar", Base64.getEncoder().encodeToString(ByteArray(65).apply { this[0] = 1 }))
        runBlocking {
            withTimeout(90_000) {
                while (!file.exists() || file.length() < 120) delay(100)
                val invitation = Invitation.parse(file.readText())
                // The local JVM fixture and the emulator use different routes to the same loopback endpoint.
                var connected = 0
                val peer = invitation.peer
                val query: suspend (Site, CatalogRequest) -> CatalogPage = { source, req ->
                    val movie = Film(source.hash, "42", "星光")
                    when (req.op) {
                        "home" -> CatalogPage(listOf(Category("cinema","电影")), listOf(movie))
                        "category" -> CatalogPage(films = listOf(movie.copy(id = req.value + "-" + req.filters["year"] + "-" + req.page)))
                        "search" -> CatalogPage(films = listOf(movie.copy(name = req.value)))
                        "detail" -> CatalogPage(films = listOf(movie.copy(id = req.value, lines = listOf("main","backup").map { path ->
                            Line(path, (1..2).map { Episode("第" + it + "集", "https://media.example.org/" + path + "/" + it + ".mp4") })
                        })))
                        else -> error("bad operation")
                    }
                }
                val pending = PendingPairing(invitation.code)
                repeat(2) { index ->
                    if (index == 1) delay(500)
                    val client = LinkClient(peer, mapOf(site.hash to site), java.net.Socket("127.0.0.1", LinkClient.PORT), query)
                    try {
                        client.use { it.run(pending, "QA") { connected++ } }
                    } catch (_: java.io.IOException) { assertEquals(index + 1, connected) }
                }
                assertEquals(2, connected)
            }
        }
    }

}
