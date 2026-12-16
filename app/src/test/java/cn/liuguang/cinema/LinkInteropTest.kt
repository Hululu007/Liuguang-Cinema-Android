package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.link.*
import java.io.File
import java.util.Base64
import kotlinx.coroutines.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.Assert.*

/** Optional integration with the real Windows regression host. No production account or media is needed. */
class LinkInteropTest {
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
        assertEquals(listOf(true), only.peer.routes())
        assertEquals(only.peer, Peer.read(only.peer.json()))
        val cable = Invitation.parse(address + "&bt=1&usb=1").withRadio("12:34:56:78:9A:BC", primary = false)
        assertEquals(listOf(false, true), cable.peer.routes())
        assertEquals(cable.peer, Peer.read(cable.peer.json()))
        assertEquals(listOf(true, false), cable.peer.copy(preferRadio = true).routes())
        assertEquals(listOf(false), Invitation.parse(address + "&usb=1").peer.routes())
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
