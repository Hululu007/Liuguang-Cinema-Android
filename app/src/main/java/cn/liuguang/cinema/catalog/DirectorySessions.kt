package cn.liuguang.cinema.catalog

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.IBinder
import cn.liuguang.cinema.data.UserProblem
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

/** One service connection per verified repository / JAR and caller scope. Queries
 * for a single API are serial. Private and peer sessions serialize the entire JAR. */
internal class DirectorySessions(private val context: Context) {
    private val limit = 12
    private val slots = Semaphore(limit)
    private val locks = Array(127) { Mutex() }
    private val byComponent = Array(59) { Semaphore(8) }
    private val live = LinkedHashMap<String,Connection>(limit,1f,true)
    private val cleanup = CoroutineScope(Dispatchers.IO + SupervisorJob())
    @Volatile private var warmConn: ServiceConnection? = null
    @Volatile var revision = 0L
        private set

    /** Pre-spawn the native helper process ahead of the first JAR spider query. */
    fun warmNative() {
        if (warmConn != null) return
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) = Unit
            override fun onServiceDisconnected(name: ComponentName) { warmConn = null }
        }
        val bound = runCatching {
            context.bindService(Intent(context, NativeDirectoryService::class.java), conn, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
        if (bound) warmConn = conn
    }

    fun clear() = synchronized(live) {
        revision++
        warmConn?.let { conn ->
            warmConn = null
            runCatching { context.unbindService(conn) }
        }
        // Cancelling a live reader may synchronously release its own lease.
        val active = live.values.toList()
        live.clear()
        active.forEach { it.close() }
    }

    fun invalidate(key: String, token: String?) = synchronized(live) {
        // A failed call releases its lease before the caller sees the error.
        // Another lane may already have opened a new connection for this key.
        if (token != null && live[token]?.key == key) live.remove(token)?.close()
    }

    /** The archive may have copied preferences into static fields during init().
     * Retire that generation after a real write. Live streams finish on their
     * original connection and still participate in revocation and the slot cap. */
    fun optionsChanged(group: String, keep: String?) = synchronized(live) {
        val readers = live.values.filter { it.optionGroup == group && it.token != keep }
        for (reader in readers) {
            reader.retired = true
            if (reader.active.isEmpty()) live.remove(reader.token)?.close()
        }
    }

    suspend fun <T> use(key: String, stamp: Long, ephemeral: Boolean, native: Boolean = false,
                        interactive: Boolean = false, api: String = "", optionGroup: String? = null,
                        call: suspend (IDirectory,String) -> T): T {
        // Only reviewed, non-private native components may run different spider APIs
        // at once. A slow catalog must not hold a playback slot while waiting its turn.
        val share = native && !ephemeral && api.isNotEmpty()
        val lane = if (share) "$key:$api" else key
        val lock = locks[(lane.hashCode() and Int.MAX_VALUE) % locks.size]
        return lock.withLock {
            if (share && !interactive) byComponent[(key.hashCode() and Int.MAX_VALUE)%byComponent.size].withPermit {
                connected(key,stamp,ephemeral,native,interactive,optionGroup,call)
            } else connected(key,stamp,ephemeral,native,interactive,optionGroup,call)
        }
    }

    private suspend fun <T> connected(key: String,stamp: Long,ephemeral: Boolean,native: Boolean,
                                      interactive: Boolean,optionGroup: String?,call: suspend (IDirectory,String) -> T): T =
        slots.withPermit {
            coroutineScope {
                val job = currentCoroutineContext().job
                val connection = synchronized(live) {
                    if (stamp != revision) throw UserProblem("片源或授权已变化，请重新选择")
                    // Index by token so a draining generation can coexist with its successor.
                    val previous = live.values.firstOrNull { !it.retired && it.key == key }
                    val current = previous?.takeIf { it.alive }?.let { live[it.token] } ?: run {
                        if (previous != null) live.remove(previous.token)?.close()
                        if (live.size >= limit) {
                            // A live body can retain a lease after returning its query permit.
                            val idle = live.entries.firstOrNull { it.value.active.isEmpty() }
                                ?: throw UserProblem("正在使用的目录过多，请关闭其他播放后重试")
                            live.remove(idle.key)?.close()
                        }
                        Connection(native,key,optionGroup).also { it.open(); live[it.token] = it }
                    }
                    current.expiry?.cancel()
                    current.expiry = null
                    current.active.add(job)
                    current
                }
                var reusable = false
                try {
                    val result = withTimeoutOrNull(if (interactive) 198_000L else 35_000L) {
                        val remote = withTimeoutOrNull(12_000L) { connection.remote.await() }
                            ?: throw UserProblem("目录组件启动超时，请重试")
                        call(remote, connection.token)
                    } ?: throw UserProblem("目录响应超时，请重试或更换站点")
                    ensureActive()
                    reusable = !ephemeral
                    result
                } finally {
                    val media = currentCoroutineContext()[ProxyStream]
                    synchronized(live) {
                        if (media != null && media.attached && media.lease.isActive) {
                            // The producer no longer occupies the API mutex.
                            // Keep its connection alive until the HTTP reader
                            // leaves, and cancel it on a session change.
                            if (live[connection.token] === connection && connection.alive) {
                                connection.active.add(media.lease)
                                media.lease.invokeOnCompletion {
                                    release(connection,media.lease,!ephemeral)
                                }
                            } else media.lease.cancel()
                        }
                        release(connection,job,reusable)
                    }
                }
            }
        }

    private fun release(connection: Connection, job: Job, reusable: Boolean) {
        synchronized(live) {
            val key = connection.token
            connection.active.remove(job)
            if (live[key] !== connection || connection.active.isNotEmpty()) return
            if (!reusable || connection.retired || !connection.alive) live.remove(key)?.close()
            else connection.expiry = cleanup.launch {
                delay(300_000)
                synchronized(live) {
                    if (connection.expiry === coroutineContext.job && live[key] === connection)
                        live.remove(key)?.close()
                }
            }
        }
    }

    private inner class Connection(private val native: Boolean, val key: String, val optionGroup: String?) : ServiceConnection {
        var retired = false
        val token = "catalog" + UUID.randomUUID().toString().replace("-", "")
        val remote = CompletableDeferred<IDirectory>()
        @Volatile private var service: IDirectory? = null
        @Volatile var alive = true
        val active = mutableSetOf<Job>()
        var expiry: Job? = null

        fun open() {
            val bound = if (native) {
                context.bindService(Intent(context,NativeDirectoryService::class.java),this,Context.BIND_AUTO_CREATE)
            } else {
                val intent = Intent(context,DirectoryService::class.java)
                if (Build.VERSION.SDK_INT >= 29)
                    context.bindIsolatedService(intent,Context.BIND_AUTO_CREATE,token,context.mainExecutor,this)
                else context.bindService(intent,this,Context.BIND_AUTO_CREATE)
            }
            if (!bound) {
                close()
                throw UserProblem("无法启动独立目录进程")
            }
        }
        fun close() {
            alive = false
            expiry?.cancel()
            active.toList().forEach { it.cancel(CancellationException("Directory closed")) }
            runCatching { service?.closeSession(token) }
            service = null
            runCatching { context.unbindService(this) }
        }
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (!alive) return
            val bound = IDirectory.Stub.asInterface(binder)
            service = bound
            if (alive) remote.complete(bound) else service = null
        }
        private fun stopped(reason: String) {
            alive = false
            remote.completeExceptionally(UserProblem(reason))
        }
        override fun onServiceDisconnected(name: ComponentName) = stopped("目录组件已中断，请重试")
        override fun onBindingDied(name: ComponentName) = stopped("目录组件已停止，请重试")
        override fun onNullBinding(name: ComponentName) = stopped("设备不支持此目录")
    }
}
