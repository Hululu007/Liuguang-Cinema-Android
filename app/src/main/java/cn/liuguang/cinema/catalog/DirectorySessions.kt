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
 * within it are serial, because many spiders keep unsynchronised static state. */
internal class DirectorySessions(private val context: Context) {
    private val limit = 8
    private val slots = Semaphore(limit)
    private val locks = Array(61) { Mutex() }
    private val live = LinkedHashMap<String,Connection>(limit,1f,true)
    private val cleanup = CoroutineScope(Dispatchers.IO + SupervisorJob())
    @Volatile var revision = 0L
        private set

    fun clear() = synchronized(live) {
        revision++
        live.values.forEach { it.close() }
        live.clear()
    }

    fun invalidate(key: String) = synchronized(live) {
        live.remove(key)?.close()
    }

    suspend fun <T> use(key: String, stamp: Long, ephemeral: Boolean, native: Boolean = false, call: suspend (IDirectory,String) -> T): T {
        // Queue before acquiring a process permit. A busy source must leave room for others.
        val lock = locks[(key.hashCode() and Int.MAX_VALUE) % locks.size]
        return lock.withLock {
            slots.withPermit {
                coroutineScope {
                    val job = currentCoroutineContext().job
                    val connection = synchronized(live) {
                        if (stamp != revision) throw UserProblem("片源或授权已变化，请重新选择")
                        val current = live[key]?.takeIf { it.alive } ?: run {
                            live.remove(key)?.close()
                            if (live.size == limit) {
                                val idle = live.entries.firstOrNull { it.value.active == null } ?: live.entries.firstOrNull()
                                if (idle != null) live.remove(idle.key)?.close()
                            }
                            Connection(native).also { it.open(); live[key] = it }
                        }
                        current.expiry?.cancel()
                        current.expiry = null
                        current.active = job
                        current
                    }
                    var reusable = false
                    try {
                        val result = withTimeoutOrNull(35_000L) {
                            val remote = withTimeoutOrNull(12_000L) { connection.remote.await() }
                                ?: throw UserProblem("目录组件启动超时，请重试")
                            call(remote, connection.token)
                        } ?: throw UserProblem("目录响应超时，请重试或更换站点")
                        ensureActive()
                        reusable = !ephemeral
                        result
                    } finally {
                        synchronized(live) {
                            connection.active = null
                            if (live[key] === connection) {
                                if (!reusable || !connection.alive) live.remove(key)?.close()
                                else connection.expiry = cleanup.launch {
                                    delay(300_000)
                                    synchronized(live) {
                                        if (connection.expiry === coroutineContext.job && live[key] === connection)
                                            live.remove(key)?.close()
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private inner class Connection(private val native: Boolean) : ServiceConnection {
        val token = "catalog" + UUID.randomUUID().toString().replace("-", "")
        val remote = CompletableDeferred<IDirectory>()
        @Volatile var alive = true
        var active: Job? = null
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
            active?.cancel(CancellationException("Directory closed"))
            runCatching { context.unbindService(this) }
        }
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (alive) remote.complete(IDirectory.Stub.asInterface(binder))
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
