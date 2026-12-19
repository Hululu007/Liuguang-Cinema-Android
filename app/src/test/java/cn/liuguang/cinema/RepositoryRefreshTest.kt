package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import okhttp3.mockwebserver.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit

class RepositoryRefreshTest {
    private val text = """{"spider":"./code.jar","sites":[{"key":"one","type":1,"api":"./api"},{"key":"two","type":3,"api":"csp_Local"}],"lives":[{"url":"./channels"}]}"""
    private fun repo(root: String, peer: Boolean = false) = CatalogCodec.repository(root,"测试",JSONObject(text),peer)

    @Test fun primaryFallbackUsesItsOwnRelativeFilesAndSurvivesReload() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val root = server.url("/home/main.json").toString()
            val mirror = server.url("/other.json").toString()
            val old = RepositoryRefresh.configure(repo(root),"家庭放映室",mirror,true)
            server.enqueue(MockResponse().setBody("{}"))
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location","/v2/box.json"))
            server.enqueue(MockResponse().setBody(text))
            val backup = RepositoryRefresh.fetch(old)
            assertEquals(3,server.requestCount)
            assertTrue(backup.usingBackup)
            assertEquals(root,backup.origin)
            val saved = Repository.restore(JSONObject(backup.json().toString()))
            assertEquals(backup.id,saved.id)
            assertEquals("家庭放映室",saved.name)
            assertTrue(saved.automatic && saved.usingBackup)
            assertEquals(mirror,saved.backup)
            assertEquals(root,saved.sites.first().source)
            assertEquals(server.url("/v2/api").toString(),saved.sites.first().api)
            assertEquals(server.url("/v2/code.jar").toString(),saved.sites.last().jar)
            assertEquals(server.url("/v2/channels").toString(),saved.lives.first().url)
            assertNotEquals(old.sites.last().hash,saved.sites.last().hash)
            assertEquals(2,RepositoryRefresh.replacements(old,saved).size)
            server.enqueue(MockResponse().setBody(text))
            val primary = RepositoryRefresh.fetch(saved)
            assertFalse(primary.usingBackup)
            assertEquals(4,server.requestCount)
            assertEquals(old.sites.first().hash,primary.sites.first().hash)
            assertEquals(old.sites.last().hash,primary.sites.last().hash)
        }
    }

    @Test fun collectionOriginsStayPublicAcrossRefreshAndLegacyRestore() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setBody(text))
            val direct = repo(server.url("/nested").toString())
            val legacy = direct.json().apply { remove("nested") }
            assertFalse(Repository.restore(legacy).publicOrigin)
            val old = Repository.restore(direct.copy(nested = true).json())
            assertFalse(old.fromPeer)
            assertTrue(old.publicOrigin)
            assertThrows(UserProblem::class.java) {
                RepositoryRefresh.configure(old,"家庭",server.url("/backup").toString(),true)
            }
            assertTrue(runCatching { RepositoryRefresh.fetch(old) }.isFailure)
            assertEquals(0,server.requestCount)
        }
    }

    @Test fun onlyAnOptedInPublicNameCanUseTheAlternativeDnsDuringImport() {
        val host = "https://example.org/list"
        val error = java.net.UnknownHostException()
        assertTrue(RepositoryTransport.usePublicRetry(host,error,"ali"))
        assertTrue(RepositoryTransport.usePublicRetry("http://示例.net:8080/list",error,"dnspod"))
        for (provider in listOf("system","","untrusted"))
            assertFalse(RepositoryTransport.usePublicRetry(host,error,provider))
        for (address in listOf("http://localhost/","http://home.local/","http://192.168.1.3/",
            "http://router.lan/","https://example.internal/","http://localhost.test","https://u:p@example.org/"))
            assertFalse(address,RepositoryTransport.usePublicRetry(address,error,"ali"))
        for (cause in listOf(java.net.SocketTimeoutException(),java.io.EOFException(),javax.net.ssl.SSLException("tls")))
            assertFalse(RepositoryTransport.usePublicRetry(host,cause,"ali"))
    }

    @Test fun manualImportRetriesDisconnectOnceButNeverRetriesHttpOrCancelledCalls() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val address = server.url("/config").toString()
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
            server.enqueue(MockResponse().setBody(text))
            val response = RepositoryTransport.fetchImport(address,false)
            assertEquals(text,RepositoryTransport.content(response))
            assertEquals(2,server.requestCount)
            repeat(2) { server.takeRequest() }
            for (code in listOf(401,403,429,503)) {
                server.enqueue(MockResponse().setResponseCode(code))
                val error = runCatching { RepositoryTransport.fetchImport(address,false) }.exceptionOrNull()
                assertTrue(error is UserProblem)
                assertNotNull(server.takeRequest(1,TimeUnit.SECONDS))
            }
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val call = launch(Dispatchers.IO) { RepositoryTransport.fetchImport(address,false) }
            assertNotNull(server.takeRequest(4,TimeUnit.SECONDS))
            call.cancelAndJoin()
            assertTrue(call.isCancelled)
            assertEquals(7,server.requestCount)
        }
    }

    @Test fun cancellationDoesNotStartBackup() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val old = RepositoryRefresh.configure(repo(server.url("/a").toString()),"家庭",server.url("/b").toString(),true)
            val call = launch(Dispatchers.IO) { RepositoryRefresh.fetch(old) }
            assertNotNull(server.takeRequest(4,TimeUnit.SECONDS))
            call.cancelAndJoin()
            assertTrue(call.isCancelled)
            assertEquals(1,server.requestCount)
        }
    }
    @Test fun localAndPeerBoundariesAndDuplicateKeys() {
        val old = repo("https://example.org/main.json",true)
        for (url in listOf(old.origin,"https://localhost/main.json","https://127.0.0.1/","https://abc:xyz@example.org/",
            "https://example.org/b#xx","https://lan.local/main.json","http://example.org/b")) {
            assertThrows(UserProblem::class.java) { RepositoryRefresh.configure(old,"家",url,true) }
        }
        assertFalse(RepositoryRefresh.configure(repo("file:one"),"家","",true).automatic)
        val next = repo(old.origin,true).copy(sites = List(2){ old.sites.first().copy(api = "https://example.org/new") })
        assertTrue(RepositoryRefresh.replacements(old,next).isEmpty())
        val peer = Repository.restore(old.json())
        assertTrue(peer.fromPeer && peer.sites.all { it.publicOnly } && peer.lives.all { it.fromPeer })
    }

    @Test fun timeSlotsUseDeviceLocalTimeAndPreviousDay() {
        val morning = ZonedDateTime.parse("2026-04-08T06:00:00+08:00[Asia/Shanghai]")
        fun at(hour: Long) = morning.plusHours(hour).toInstant().toEpochMilli()
        assertEquals(at(-12),RepositoryRefresh.slot(morning.minusSeconds(1)))
        assertEquals(at(0),RepositoryRefresh.slot(morning))
        assertEquals(at(0),RepositoryRefresh.slot(morning.plusHours(6).minusSeconds(1)))
        assertEquals(at(6),RepositoryRefresh.slot(morning.plusHours(6)))
        assertEquals(at(12),RepositoryRefresh.slot(morning.plusHours(23)))
    }
}
