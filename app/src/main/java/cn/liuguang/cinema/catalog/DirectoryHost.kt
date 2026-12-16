package cn.liuguang.cinema.catalog

import android.content.*
import android.os.*
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class DirectoryHost(private val context: Context, private val store: Vault) {
    private val folder = File(context.noBackupFilesDir, "directories").apply { mkdirs() }
    private val workers = Semaphore(if (Build.VERSION.SDK_INT >= 29) 3 else 1)
    private fun grant(site: Site) = "directory." + site.source.sha256() + "." + site.jar.ifBlank { site.hash }.sha256()
    private fun approved(site: Site): File? {
        val hash = store.string(grant(site))
        if (!Regex("[0-9a-f]{64}").matches(hash)) return null
        return File(folder, hash).takeIf { it.isFile }
    }

    fun isTrusted(site: Site) = approved(site) != null
    suspend fun stage(site: Site, bytes: ByteArray? = null): String = withContext(Dispatchers.IO) {
        val address = site.jar.substringBefore(';')
        if (bytes == null && (!address.web() || !address.startsWith("https://")))
            throw UserProblem("目录组件需要 HTTPS 地址，也可以在本机选择已核对的 JAR 文件")
        val archive = bytes ?: Net.read(address, limit = MAX_JAR, publicOnly = true).bytes
        if (archive.size !in 8..MAX_JAR || !archive.copyOfRange(0, 4).contentEquals(byteArrayOf(80,75,3,4)))
            throw UserProblem("目录组件不是标准 Android JAR 文件")
        val sha = archive.sha256()
        val declared = site.jar.substringAfter(';', "").trim()
        if (declared.startsWith("sha256;", true) && !sha.equals(declared.substringAfter(';'), true))
            throw UserProblem("文件摘要与仓库声明不一致，已拒绝载入")
        if (declared.startsWith("md5;", true)) {
            val md5 = java.security.MessageDigest.getInstance("MD5").digest(archive).hex()
            if (!md5.equals(declared.substringAfter(';'), true)) throw UserProblem("组件与仓库校验值不一致")
        }
        val target = File(folder, sha)
        if (!target.exists()) {
            val temp = File.createTempFile("check", ".partial", folder)
            try {
                temp.writeBytes(archive)
                check(temp.setReadOnly() && (temp.renameTo(target) || target.isFile))
            } finally { temp.delete() }
        }
        sha
    }

    fun trust(site: Site, hash: String) {
        check(hash.matches(Regex("[0-9a-f]{64}")) && File(folder, hash).isFile)
        store.put(grant(site), hash)
    }
    fun revoke(site: Site) = store.put(grant(site), null)
    fun prune(remaining: List<Site>) {
        val keep = remaining.mapNotNull(::approved).toSet()
        folder.listFiles()?.filter { it.isFile && it !in keep && it.name.length == 64 }?.forEach { it.delete() }
    }

    suspend fun read(site: Site, request: CatalogRequest): String = workers.withPermit {
        withTimeout(21_000) {
            val file = approved(site) ?: throw UserProblem("此目录组件尚未授权")
            if (file.length() !in 8L..MAX_JAR.toLong() || file.readBytes().sha256() != file.name) {
                revoke(site)
                throw UserProblem("目录组件已改变，请重新核对")
            }
            val query = JSONObject().put("op", request.op).put("value", request.value).put("page", request.page)
                .put("filters", JSONObject(request.filters)).put("key", site.key).put("api", site.api)
                .put("ext", site.ext?.toString().orEmpty()).toString()
            if (query.toByteArray().size > 192 * 1024) throw UserProblem("站点初始化参数过大")
            val binder = CompletableDeferred<IDirectory>()
            val service = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, interfaceBinder: IBinder) {
                    binder.complete(IDirectory.Stub.asInterface(interfaceBinder))
                }
                override fun onServiceDisconnected(name: ComponentName) {
                    binder.completeExceptionally(UserProblem("目录组件已中断"))
                }
                override fun onNullBinding(name: ComponentName) {
                    binder.completeExceptionally(UserProblem("设备不支持此目录"))
                }
            }
            val intent = Intent(context, DirectoryService::class.java)
            val bound = if (Build.VERSION.SDK_INT >= 29) context.bindIsolatedService(intent, Context.BIND_AUTO_CREATE,
                "catalog" + UUID.randomUUID().toString().replace("-", ""), context.mainExecutor, service)
                else context.bindService(intent, service, Context.BIND_AUTO_CREATE)
            if (!bound) throw UserProblem("无法启动独立目录进程")
            val job = SupervisorJob(currentCoroutineContext()[Job])
            val scope = CoroutineScope(Dispatchers.IO + job)
            val count = AtomicInteger(0)
            try {
                val bridge = object : IReadPublic.Stub() {
                    override fun get(address: String, headers: String): ParcelFileDescriptor? {
                        if (!job.isActive || !address.web() || address.length > 8192 || headers.length > 4096 ||
                            count.incrementAndGet() > 12) return null
                        val pipe = ParcelFileDescriptor.createReliablePipe()
                        scope.launch {
                            try {
                                val obj = JSONObject(headers)
                                val safe = obj.keys().asSequence().filter {
                                    it.lowercase() in setOf("user-agent", "accept", "referer", "origin", "accept-language")
                                }.associateWith { obj.getString(it) }
                                val result = Net.read(address, safe, 2 * 1024 * 1024, publicOnly = true)
                                ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { it.write(result.bytes) }
                            } catch (_: Exception) { runCatching { pipe[1].closeWithError("来源拒绝读取") } }
                        }
                        return pipe[0]
                    }
                }
                val remote = binder.await()
                val pipe = ParcelFileDescriptor.createReliablePipe()
                try {
                    pipe[1].use { write ->
                        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { archive ->
                            remote.read(archive, query, write, bridge)
                        }
                    }
                    val result = CompletableDeferred<String>()
                    scope.launch {
                        try {
                            val data = ParcelFileDescriptor.AutoCloseInputStream(pipe[0]).use { it.bounded(2 * 1024 * 1024) }
                            result.complete(String(data, Charsets.UTF_8))
                        } catch (ex: Exception) { result.completeExceptionally(UserProblem("此目录需要额外的系统能力或无法读取")) }
                    }
                    result.await().also {
                        if (it.isEmpty()) throw UserProblem("目录没有返回内容，请检查站点与处理器架构")
                    }
                } finally { runCatching { pipe[0].close() } }
            } finally {
                job.cancel()
                context.unbindService(service)
            }
        }
    }

    companion object { const val MAX_JAR = 32 * 1024 * 1024 }
}
