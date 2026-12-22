package cn.liuguang.cinema.link

import android.app.*
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import cn.liuguang.cinema.MainActivity
import cn.liuguang.cinema.R
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.platform.FocusIslandNotifier
import cn.liuguang.cinema.platform.NotificationChannels
import cn.liuguang.cinema.platform.LegalAccess
import cn.liuguang.cinema.widget.CinemaWidgets
import java.net.Socket
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.channels.Channel
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLHandshakeException

class LinkService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var runner: Job? = null
    private val notices = MutableStateFlow<String?>(null)
    private var lastPostedAt = 0L
    @Volatile private var active: LinkClient? = null
    private val networkSignal = Channel<Unit>(Channel.CONFLATED)
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var lastWakeAt = 0L

    private fun wakeNetwork() {
        val now = SystemClock.elapsedRealtime()
        synchronized(this) {
            if (now - lastWakeAt < 200L) return
            lastWakeAt = now
        }
        networkSignal.trySend(Unit)
    }

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onCreate() {
        super.onCreate()
        if (!LegalAccess.allowed(this)) { stopSelf(); return }
        CinemaData.initialize(this)
        NotificationChannels.ensure(this)
        scope.launch(Dispatchers.Main.immediate) {
            val store = CinemaData.vault
            // Rapid route changes must leave the latest status in the drawer.
            // Refresh on privacy / live status changes even with a stable link.
            notices.combine(store.revision) { text,_ ->
                Triple(text,store.flag("private"),FocusIslandNotifier.isEnabled(store))
            }.distinctUntilChanged().collectLatest { (text,privacy,_) ->
                if (text == null) return@collectLatest
                if (!privacy) delay((lastPostedAt+650L-SystemClock.elapsedRealtime()).coerceAtLeast(0L))
                ensureActive()
                if (text != notices.value || !store.flag("link.enabled")) return@collectLatest
                runCatching { getSystemService(NotificationManager::class.java).notify(41765,notification(text)) }
                lastPostedAt = SystemClock.elapsedRealtime()
            }
        }
        val connectivity = getSystemService(ConnectivityManager::class.java)
        if (connectivity != null) {
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) { wakeNetwork() }
                override fun onLost(network: Network) { wakeNetwork() }
                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                    if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) wakeNetwork()
                }
            }
            try {
                connectivity.registerDefaultNetworkCallback(callback)
                networkCallback = callback
            } catch (_: Exception) { /* Network callbacks are an optimization; retry loop still works. */ }
        }
    }

    private fun notification(text: String): Notification {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = PendingIntent.getActivity(this, 41, Intent(this, MainActivity::class.java).setAction("site_link")
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP), flags)
        val stop = PendingIntent.getService(this, 42, Intent(this, javaClass).setAction("stop"), flags)
        val store = CinemaData.vault
        val payload = FocusIslandNotifier.linkPayload(text.startsWith("已连接"),text)
        val privacy = store.flag("private")
        val builder = Notification.Builder(this, NotificationChannels.LIVE_ISLAND)
            .setContentTitle(payload.title)
            .setContentText(if (privacy) payload.state else payload.content)
            .setContentIntent(open).setSmallIcon(FocusIslandNotifier.icon(payload))
            .setColor(FocusIslandNotifier.tone(payload).argb)
            .setCategory(Notification.CATEGORY_SERVICE).setVisibility(Notification.VISIBILITY_PRIVATE)
            .setShowWhen(false).setLocalOnly(true)
            .setOngoing(true).setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this,
                R.drawable.notify_link), "停止联动", stop).build())
        if (!privacy && FocusIslandNotifier.isEnabled(store))
            FocusIslandNotifier.apply(this,builder,payload,useProgressStyle=payload.indeterminate)
        return builder.build()
    }
    private fun report(text: String) {
        status.value = text
        notices.value = text
        runCatching { CinemaWidgets.updateAll(this) }
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!CinemaData.ready || !LegalAccess.allowed(this)) { stopSelf(); return START_NOT_STICKY }
        val store = CinemaData.vault
        if (intent?.action == "stop") store.put("link.enabled", false)
        if (!store.flag("link.enabled")) {
            CinemaData.catalog.stopRelaying()
            stopSelf()
            return START_NOT_STICKY
        }
        val invite = invitation
        invitation = null
        if (runner?.isActive == true && invite == null && intent?.action != "retry") return START_STICKY
        notices.value = null
        startForeground(41765, notification("正在连接电脑"))
        lastPostedAt = SystemClock.elapsedRealtime()
        val target = invite?.peer ?: Peer.read(store.json("link.peer"))
        if (target == null) {
            clearMissingTarget({ store.put("link.enabled", it) }, ::report)
            stopSelf()
            return START_NOT_STICKY
        }
        val previous = runner
        previous?.cancel()
        active?.close()
        runner = scope.launch {
            previous?.join()
            ensureActive()
            val catalog = CinemaData.catalog
            catalog.load()
            var peer: Peer = target
            var pending = invite?.let { PendingPairing(it.code) }
            var failures = 0
            if (peer.routes().isEmpty()) {
                report("配对未完成，请选择已配对的蓝牙电脑")
                store.put("link.enabled", false)
                stopSelf(startId)
                return@launch
            }
            var primary=peer.path
            // Revision numbers also invalidate a quick revoke / restore pair that emits
            // the same final options. Ordinary progress and preference writes stay live.
            combine(catalog.generation, store.syncRevision, store.siteAccountRevision, store.biliRevision) { _, _, _, _ -> Unit }.collectLatest {
                while (isActive && store.flag("link.enabled")) {
                    val routes = routesFor(this@LinkService,peer)
                    if (routes.isEmpty()) {
                        report(if (peer.path==LinkPath.LAN) "需要允许访问局域网" else "需要附近设备权限")
                        if (pending != null) store.put("link.enabled",false)
                        stopSelf(startId)
                        return@collectLatest
                    }
                    // Only use a second transport when Bluetooth backup was explicitly enabled.
                    if (primary !in routes) primary=routes.first()
                    val route=chooseRoute(peer, routes, failures, primary)
                    val radio=route==LinkPath.RADIO
                    val label=route.title
                    val sites = catalog.linkedSites().announce(catalog.sharedSites())
                    val sync = DeviceSync(store, catalog, peer, syncStatus, syncRequests)
                    val socket = Socket()
                    val playback = LinkedPlayback()
                    val interaction = LinkedInteraction(catalog,store,requestLocal = { request, allowed ->
                        localEntry.offer(sync,request) {
                            progressSession === sync && runCatching {
                                sync.checkCurrent()
                                catalog.checkShared(request.site)
                                allowed()
                            }.getOrDefault(false)
                        }
                    })
                    val connection = LinkClient(peer, sites, socket,
                        interaction = interaction,
                        relay = LinkedMedia(catalog),
                        verification = { site, search, video ->
                            val valid = {
                                progressSession === sync && runCatching {
                                    sync.checkCurrent()
                                    catalog.checkShared(site)
                                    catalog.siteAccounts.biliConsent(site) != null
                                }.getOrDefault(false)
                            }
                            valid() && runCatching {
                                review.offer(scope, sync, search, video, LinkedPrivacy(store.linkSensitiveValues()), valid)
                            }.getOrDefault(false)
                        },
                        selected = { site, request, film -> catalog.queryShared(site,request,film) },
                        query = { site, request -> catalog.queryShared(site, request) },
                        playback = playback,
                        resolve = { site, token, split -> playback.resolve(catalog,site,token,split) })
                    active = connection
                    val current = currentCoroutineContext()
                    val blocker = CoroutineScope(current).launch(start = CoroutineStart.UNDISPATCHED) {
                        try { awaitCancellation() } finally { connection.close() }
                    }
                    try {
                        report("正在通过${label}连接 ${peer.name}")
                        suspend fun exchange() {
                            if (radio) report("蓝牙已接通，正在核对电脑身份")
                            connection.run(pending, Build.MODEL, sync, route) {
                                current.ensureActive()
                                synchronized(store) {
                                    if (!store.flag("link.enabled")) throw CancellationException()
                                    val saved = Peer.read(store.json("link.peer"))
                                    if (saved != null && saved.key != peer.key) throw CancellationException()
                                    if (saved != peer) store.put("link.peer", peer.json())
                                }
                                pending = null
                                failures = 0
                                primary = peer.path
                                while (networkSignal.tryReceive().isSuccess) { /* Drop stale wakeups. */ }
                                store.flush()
                                current.ensureActive()
                                sync.checkCurrent()
                                progressSession = sync
                                activeSyncScopes.value = sync.activeScopes
                                report("已连接 ${peer.name} · $label · ${sites.size} 个站点")
                            }
                        }
                        if (radio) BluetoothRoute.connect(this@LinkService, peer.radio, socket, ::exchange)
                        else exchange()
                    } catch (ex: CancellationException) { throw ex }
                    catch (ex: Exception) {
                        current.ensureActive()
                        failures++
                        val advice = failureAdvice(ex, route)
                        if (pending != null && failures >= 3 * routes.size + 2) {
                            report("配对未完成 · $advice。请刷新电脑配对码重试")
                            store.put("link.enabled", false)
                            stopSelf(startId)
                            return@collectLatest
                        }
                        report("等待 ${peer.name} 上线 · ${if (routes.size > 1 && failures % 2 == 1) "正在切换连接方式" else advice}")
                    } finally {
                        if (progressSession === sync) progressSession = null
                        review.clear(sync)
                        localEntry.clear(sync)
                        blocker.cancel()
                        connection.close()
                        if (active === connection) {
                            active = null
                            activeSyncScopes.value = 0
                            syncStatus.value = "连接后自动同步"
                        }
                    }
                    val switching = routes.size > 1 && failures % 2 != 0
                    if (!switching && pending == null && failures >= 2 && route==LinkPath.LAN && LinkPath.LAN in routes) {
                        LinkClient.discover(peer)?.let { peer = peer.copy(host = it) }
                    }
                    val wait = when {
                        switching -> 180L
                        route == LinkPath.USB && failures < 5 -> 450L
                        failures < 3 -> 1200L
                        failures < 8 || pending != null -> 3200L
                        else -> 9000L
                    }
                    // A destroyed service can close the channel between the last socket
                    // callback and the suspension. Closed is terminal, not a retry signal.
                    val wake = withTimeoutOrNull(wait) { networkSignal.receiveCatching() }
                    current.ensureActive()
                    if (wake?.isClosed==true) return@collectLatest
                    if (wake?.isSuccess==true) {
                        failures = 0
                        while (networkSignal.tryReceive().isSuccess) { /* Drain coalesced callbacks. */ }
                    }
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        runner?.cancel()
        active?.close()
        networkCallback?.let { callback ->
            runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(callback) }
        }
        networkCallback = null
        scope.cancel()
        networkSignal.close()
        if (CinemaData.ready && !CinemaData.vault.flag("link.enabled")) {
            CinemaData.catalog.stopRelaying()
            if (!status.value.startsWith("配对未完成")) status.value = "已关闭"
        }
        syncStatus.value = "连接后自动同步"
        progressSession = null
        activeSyncScopes.value = 0
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        val syncStatus = MutableStateFlow("连接后自动同步")
        internal val activeSyncScopes = MutableStateFlow(0)
        internal val review = LinkedBiliReview()
        internal val localEntry = LinkedLocalEntry()
        @Volatile private var progressSession: DeviceSync? = null
        internal val sendingProgress get() = progressSession?.sendingProgress == true
        internal fun requestProgress() { progressSession?.requestProgress() }
        private val syncRequests = MutableStateFlow(0L)
        internal fun requestSync() {
            if (activeSyncScopes.value != 0) syncRequests.value++
        }
        val status = MutableStateFlow("尚未连接")
        @Volatile private var invitation: Invitation? = null
        private fun routesFor(context: Context,peer: Peer) = peer.available(
            peer.path==LinkPath.LAN && LocalNetwork.allowed(context),
            peer.radio.isNotEmpty() && BluetoothRoute.permitted(context))
        internal fun chooseRoute(peer: Peer, routes: List<LinkPath>, failures: Int, primary: LinkPath): LinkPath {
            val first = if (primary in routes) primary else routes.first()
            if (routes.size <= 1) return first
            val alternate = routes.firstOrNull { it != first } ?: first
            return if (failures % 2 == 1) alternate else first
        }
        internal fun failureAdvice(ex: Exception, route: LinkPath): String = when {
            ex is UserProblem -> ex.forUser()
            ex is SecurityException -> "需要允许访问局域网或附近设备权限"
            ex is SSLHandshakeException || ex is java.security.cert.CertificateException ->
                "证书校验失败，请核对电脑配对信息与系统时间"
            ex is SocketTimeoutException || ex is InterruptedIOException -> when (route) {
                LinkPath.USB -> "数据线回环超时，请确认 USB 调试授权后重试"
                LinkPath.RADIO -> "蓝牙连接超时，请确认电脑端蓝牙已就绪并重试"
                else -> "连接超时，请检查局域网连接与电脑防火墙"
            }
            ex is ConnectException || ex is NoRouteToHostException -> when (route) {
                LinkPath.USB -> "数据线通道未就绪：请连接数据线并在手机上允许此电脑调试"
                LinkPath.RADIO -> "未发现已配对电脑：请在系统蓝牙中重新配对并确认电脑端已开启"
                else -> "未找到电脑：请确认两端在同一局域网且电脑端联动已开启"
            }
            route == LinkPath.USB -> "数据线通道未就绪：请连接数据线并允许 USB 调试，或切换其他方式"
            route == LinkPath.RADIO -> "确认电脑端显示蓝牙已就绪，并核对系统蓝牙配对"
            else -> "检查两端网络与电脑防火墙"
        }
        internal const val MISSING_TARGET_STATUS = "配对未完成，请重新与电脑配对"
        /** A service can be started with a stale enabled flag after its pairing was removed. */
        internal fun clearMissingTarget(disable: (Boolean) -> Unit, report: (String) -> Unit) {
            disable(false)
            report(MISSING_TARGET_STATUS)
        }
        fun resume(context: Context) {
            val store = CinemaData.vault
            if (!store.flag("link.enabled")) return
            val peer = Peer.read(store.json("link.peer")) ?: return
            if (routesFor(context,peer).isEmpty()) {
                status.value = if (peer.path==LinkPath.LAN) "需要允许访问局域网" else "需要附近设备权限"
                return
            }
            context.startForegroundService(Intent(context, LinkService::class.java))
        }
        fun retry(context: Context, target: Peer? = null) {
            val store = CinemaData.vault
            val saved = Peer.read(store.json("link.peer")) ?: return
            if (target != null && target.key == saved.key && target.pin == saved.pin && target.routes().isNotEmpty())
                store.put("link.peer", target.json())
            if (store.flag("link.enabled")) context.startForegroundService(Intent(context, LinkService::class.java).setAction("retry"))
        }
        fun connect(context: Context, request: Invitation) {
            require(request.peer.routes().isNotEmpty() && Peer.read(CinemaData.vault.json("link.peer")) == null)
            require(routesFor(context,request.peer).isNotEmpty())
            // Materialize exactly the choices shown at confirmation. Existing
            // pairings and an explicit zero are never upgraded implicitly.
            val store = CinemaData.vault
            synchronized(store) {
                if (store.string("link.scopes").isEmpty()) store.put("link.scopes",DeviceSync.selected(store).encode())
            }
            invitation = request
            CinemaData.vault.put("link.enabled", true)
            try { context.startForegroundService(Intent(context,LinkService::class.java)) }
            catch (e: Exception) {
                if (invitation===request) {
                    invitation=null
                    CinemaData.vault.put("link.enabled",false)
                }
                throw e
            }
        }
        fun stop(context: Context, forget: Boolean = false) {
            invitation = null
            val store = CinemaData.vault
            store.put("link.enabled", false)
            CinemaData.catalog.stopRelaying()
            if (forget) {
                store.put("link.peer", null)
                store.put("link.scopes", null)
                store.put("link.seen", null)
                store.put("link.importCursor", null)
                store.put("link.sendCursor", null)
            }
            context.stopService(Intent(context, LinkService::class.java))
            status.value = "已关闭"
        }
    }
}
