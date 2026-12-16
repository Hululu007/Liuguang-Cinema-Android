package cn.liuguang.cinema

import cn.liuguang.cinema.data.UserProblem
import cn.liuguang.cinema.data.awaitStableRoute
import cn.liuguang.cinema.data.connectionFailure
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

class CatalogConnectionTest {
    @Test fun onlyConnectionErrorsCanWaitForConnectivity() {
        listOf(ConnectException(), NoRouteToHostException(), SocketTimeoutException(), UnknownHostException())
            .forEach { assertTrue(connectionFailure(it)) }
        listOf(UserProblem("HTTP 403"), SecurityException(), IOException("invalid response"),
            SSLHandshakeException("certificate"), IllegalArgumentException(), CancellationException())
            .forEach { assertFalse(connectionFailure(it)) }
    }

    @Test fun transientAndRepeatedRouteSignalsAreCoalesced() = runBlocking {
        assertFalse(flowOf("wifi", "wifi", null).awaitStableRoute(30))
        assertTrue(flowOf(null, "wifi", null, "ethernet").awaitStableRoute(30))
    }

    @Test fun firstReadyRouteReleasesTheListener() = runBlocking {
        var closed = 0
        val events = callbackFlow {
            trySend("lan")
            trySend("lan")
            awaitClose { closed++ }
        }
        assertTrue(withTimeout(5000) { events.awaitStableRoute(25) })
        assertEquals(1, closed)
    }

    @Test fun cancellationWhileOfflineAlwaysUnregisters() = runBlocking {
        val listening = CompletableDeferred<Unit>()
        var closed = false
        val waiting = async {
            callbackFlow<String?> {
                listening.complete(Unit)
                trySend(null)
                awaitClose { closed = true }
            }.awaitStableRoute(25)
        }
        withTimeout(5000) { listening.await() }
        waiting.cancelAndJoin()
        assertTrue(closed)
    }
}
