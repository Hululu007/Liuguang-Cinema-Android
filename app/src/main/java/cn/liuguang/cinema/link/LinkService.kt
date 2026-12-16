package cn.liuguang.cinema.link

import android.app.*
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import cn.liuguang.cinema.MainActivity
import cn.liuguang.cinema.R
import cn.liuguang.cinema.data.*
import java.net.Socket
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

class LinkService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var runner: Job? = null
    @Volatile private var active: LinkClient? = null

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onCreate() {
        super.onCreate()
        CinemaData.initialize(this)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("site_link", "站点解析深度联动", NotificationManager.IMPORTANCE_LOW))
    }

    private fun notification(text: String): Notification {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = PendingIntent.getActivity(this, 41, Intent(this, MainActivity::class.java).setAction("site_link")
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP), flags)
        val stop = PendingIntent.getService(this, 42, Intent(this, javaClass).setAction("stop"), flags)
        return Notification.Builder(this, "site_link").setContentTitle("流光影院 · 站点联动")
            .setContentText(text).setContentIntent(open).setSmallIcon(R.drawable.notification)
            .setOngoing(true).addAction(Notification.Action.Builder(null, "停止", stop).build()).build()
    }
    private fun report(text: String) {
        status.value = text
        getSystemService(NotificationManager::class.java).notify(41765, notification(text))
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val store = CinemaData.vault
        if (intent?.action == "stop") store.put("link.enabled", false)
        if (!store.flag("link.enabled")) { stopSelf(); return START_NOT_STICKY }
        val invite = invitation
        invitation = null
        if (runner?.isActive == true && invite == null && intent?.action != "retry") return START_STICKY
        startForeground(41765, notification("正在连接电脑"))
        val target = invite?.peer ?: Peer.read(store.json("link.peer"))
        if (target == null) { stopSelf(); return START_NOT_STICKY }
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
            var preferred = peer.routes().firstOrNull() ?: run {
                report("配对未完成，请选择已配对的蓝牙电脑")
                store.put("link.enabled", false)
                stopSelf(startId)
                return@launch
            }
            val scopes = store.revision.map { DeviceSync.scope(store) }.distinctUntilChanged()
            catalog.generation.combine(scopes) { revision, mask -> revision to mask }.collectLatest {
                while (isActive && store.flag("link.enabled")) {
                    val routes = routesFor(this@LinkService,peer)
                    if (routes.isEmpty()) {
                        report(if (peer.host.isNotEmpty()) "需要允许访问局域网" else "需要附近设备权限")
                        if (pending != null) store.put("link.enabled",false)
                        stopSelf(startId)
                        return@collectLatest
                    }
                    if (preferred !in routes) preferred = routes.first()
                    val radio = if (routes.size == 2 && failures % 2 != 0) !preferred else preferred
                    val label = if (radio) "蓝牙" else if (peer.usb) "数据线" else "局域网"
                    val sites = catalog.sharedSites().associateBy { it.hash }
                    val sync = DeviceSync(store, catalog, peer, syncStatus)
                    val socket = Socket()
                    val connection = LinkClient(peer, sites, socket) { site, request -> catalog.query(site, request, true) }
                    active = connection
                    val current = currentCoroutineContext()
                    val blocker = CoroutineScope(current).launch(start = CoroutineStart.UNDISPATCHED) {
                        try { awaitCancellation() } finally { connection.close() }
                    }
                    try {
                        report("正在通过${label}连接 ${peer.name}")
                        suspend fun exchange() {
                            connection.run(pending, Build.MODEL, sync, radio) {
                                current.ensureActive()
                                synchronized(store) {
                                    if (!store.flag("link.enabled")) throw CancellationException()
                                    val saved = Peer.read(store.json("link.peer"))
                                    if (saved != null && saved.key != peer.key) throw CancellationException()
                                    if (saved != peer) store.put("link.peer", peer.json())
                                }
                                pending = null
                                failures = 0
                                preferred = radio
                                store.flush()
                                current.ensureActive()
                                report("已连接 ${peer.name} · $label · ${sites.size} 个站点")
                            }
                        }
                        if (radio) BluetoothRoute.connect(this@LinkService, peer.radio, socket, ::exchange)
                        else exchange()
                    } catch (ex: CancellationException) { throw ex }
                    catch (ex: Exception) {
                        current.ensureActive()
                        failures++
                        val advice = when {
                            ex is UserProblem -> ex.forUser()
                            radio -> "检查两端蓝牙及系统配对状态"
                            peer.usb -> "检查数据线和手机的 USB 网络共享"
                            else -> "检查两端网络与电脑防火墙"
                        }
                        if (pending != null && failures >= 2 * routes.size + 1) {
                            report("配对未完成，请$advice，再刷新电脑配对码")
                            store.put("link.enabled", false)
                            stopSelf(startId)
                            return@collectLatest
                        }
                        syncStatus.value = "设备离线，连接后自动同步"
                        report("等待 ${peer.name} 上线 · ${if (routes.size > 1 && failures % 2 == 1) "正在切换连接方式" else advice}")
                    } finally {
                        blocker.cancel()
                        connection.close()
                        if (active === connection) active = null
                    }
                    val switching = routes.size > 1 && failures % 2 != 0
                    if (!switching && pending == null && failures >= 2 && peer.host.isNotEmpty() && false in routes) {
                        LinkClient.discover(peer)?.let { peer = peer.copy(host = it) }
                    }
                    delay(when {
                        switching -> 180L
                        failures < 3 -> 1200L
                        failures < 8 || pending != null -> 3200L
                        else -> 9000L
                    })
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        runner?.cancel()
        active?.close()
        scope.cancel()
        if (!CinemaData.vault.flag("link.enabled") && !status.value.startsWith("配对未完成")) status.value = "已关闭"
        syncStatus.value = "连接后自动同步"
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        val syncStatus = MutableStateFlow("连接后自动同步")
        val status = MutableStateFlow("尚未连接")
        @Volatile private var invitation: Invitation? = null
        private fun routesFor(context: Context,peer: Peer) = peer.routes().filter { radio ->
            if (radio) BluetoothRoute.permitted(context) else LocalNetwork.allowed(context)
        }
        fun resume(context: Context) {
            val store = CinemaData.vault
            if (!store.flag("link.enabled")) return
            val peer = Peer.read(store.json("link.peer")) ?: return
            if (routesFor(context,peer).isEmpty()) {
                status.value = if (peer.host.isNotEmpty()) "需要允许访问局域网" else "需要附近设备权限"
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
            invitation = request
            CinemaData.vault.put("link.enabled", true)
            context.startForegroundService(Intent(context, LinkService::class.java))
        }
        fun stop(context: Context, forget: Boolean = false) {
            invitation = null
            val store = CinemaData.vault
            store.put("link.enabled", false)
            if (forget) {
                store.put("link.peer", null)
                store.put("link.scopes", null)
                store.put("link.seen", null)
            }
            context.stopService(Intent(context, LinkService::class.java))
            status.value = "已关闭"
        }
    }
}
