package cn.liuguang.cinema.data

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withContext
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

// Only a missing default route justifies retrying a failed directory read.
// HTTP responses, trust checks, invalid catalogs and TLS errors stay actionable.
internal fun connectionFailure(error: Exception) =
    error is SocketException || error is SocketTimeoutException || error is UnknownHostException

internal suspend fun ConnectivityManager.disconnected(): Boolean = withContext(Dispatchers.IO) {
    try { activeNetwork == null } catch (_: SecurityException) { false }
}

@OptIn(FlowPreview::class)
internal suspend fun <T : Any> Flow<T?>.awaitStableRoute(settleMillis: Long = 650): Boolean =
    distinctUntilChanged().debounce(settleMillis).firstOrNull { it != null } != null

internal suspend fun ConnectivityManager.waitForCatalogNetwork(): Boolean {
    // A local repository may be reachable even if internet validation never succeeds.
    // On API 26+ the default callback supplies link properties after onAvailable.
    val routes = callbackFlow<Network?> {
        val listener = object : ConnectivityManager.NetworkCallback() {
            private var current: Network? = null
            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                current = network
                trySend(network.takeIf { properties.linkAddresses.isNotEmpty() })
            }
            override fun onLost(network: Network) {
                if (network == current) {
                    current = null
                    trySend(null)
                }
            }
        }
        registerDefaultNetworkCallback(listener)
        awaitClose { unregisterNetworkCallback(listener) }
    }.flowOn(Dispatchers.IO)
    return try {
        routes.awaitStableRoute()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: RuntimeException) {
        // A system callback limit or missing permission must leave manual retry available.
        android.util.Log.w("Catalog", "Network observation unavailable: ${failure.javaClass.simpleName}")
        false
    }
}
