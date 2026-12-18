package cn.liuguang.cinema.catalog

import android.content.Context
import android.os.*
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.ByteArrayOutputStream
import java.io.IOException
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

private class DirectoryPipeException(message: String, cause: Throwable? = null) : IOException(message, cause)

class DirectoryHost(private val context: Context, private val store: Vault) {
    private val folder = File(context.noBackupFilesDir, "directories").apply { mkdirs() }
    private val sessions = DirectorySessions(context)
    private val scripts = Semaphore(2)
    private val verify = Semaphore(3)
    private fun grant(site: Site) = site.componentId
    private data class VerifiedStamp(val length: Long, val modified: Long, val hasNative: Boolean)
    private val preparations = Semaphore(6)
    private val checking = java.util.WeakHashMap<DirectoryRequest,MutableSet<File>>()
    private val approvedFiles = java.util.concurrent.ConcurrentHashMap<String,File>()
    private val verifiedFiles = java.util.concurrent.ConcurrentHashMap<String,VerifiedStamp>()
    private val verifiedScripts = java.util.concurrent.ConcurrentHashMap<String,ByteArray>()
    private fun approved(site: Site): File? {
        val hash = store.string(grant(site))
        if (!Regex("[0-9a-f]{64}").matches(hash)) return null
        return approvedFiles[hash] ?: File(folder,hash).takeIf { it.isFile }?.also { approvedFiles[hash] = it }
    }

    fun isTrusted(site: Site) = approved(site) != null
    internal suspend fun stage(site: Site, bytes: ByteArray? = null, request: DirectoryRequest? = null): String = withContext(Dispatchers.IO) {
        preparations.withPermit {
            if (!site.requiresDirectory) throw UserProblem("此站点无需目录组件")
            val spec = if (site.script) null else DirectoryPackage.parse(site.jar)
            val data = if (spec == null) ScriptBundle.prepare(site,bytes) else bytes ?: run {
                val allowPlain = !site.fromPeer
                val url = spec.fetchAddress(allowPlain)
                val headers = mapOf("User-Agent" to "okhttp/4.12.0")
                try {
                    Net.read(url,headers,MAX_JAR,publicOnly=site.fromPeer,timeoutSeconds=60,allowAnyPort=true).bytes
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    if (!allowPlain && spec.address.startsWith("http://",true))
                        throw UserProblem("此来源未能通过 HTTPS 读取，请选择已核对的本地 JAR")
                    throw e
                }
            }
            ensureActive()
            val sha = spec?.verify(data, strictChecksum = site.fromPeer) ?: data.sha256()
            ensureActive()
            val target = File(folder, sha)
            synchronized(folder) {
                if (request != null) {
                    if (request.closed) throw CancellationException("closed")
                    checking.getOrPut(request) { mutableSetOf() }.add(target)
                }
                val existingStamp = verifiedFiles[sha]
                val alreadyValid = target.isFile && target.length() == data.size.toLong() &&
                    (existingStamp != null && existingStamp.length == target.length() && existingStamp.modified == target.lastModified() ||
                        target.readBytes().sha256() == sha)
                if (!alreadyValid) {
                    val temp = File.createTempFile("check", ".partial", folder)
                    try {
                        temp.writeBytes(data)
                        check(temp.setReadOnly() && temp.renameTo(target))
                    } finally { temp.delete() }
                }
                val hasNative = if (spec != null) DirectoryLibraries.hasNativeEntries(target) else false
                verifiedFiles[sha] = VerifiedStamp(target.length(), target.lastModified(), hasNative)
                if (spec == null && data.size <= ScriptBundle.LIMIT && verifiedScripts.size < 24) {
                    verifiedScripts[sha] = data
                }
            }
            sha
        }
    }

    fun verifyStaged(site: Site,hash: String) {
        if (!hash.matches(Regex("[0-9a-f]{64}"))) throw UserProblem("组件校验值无效")
        val file = File(folder,hash)
        if (!file.isFile || file.length() !in 8L..MAX_JAR.toLong()) throw UserProblem("组件已变化，请重新获取")
        val stamp = verifiedFiles[hash]
        val script = site.scriptSource
        if (stamp != null && stamp.length == file.length() && stamp.modified == file.lastModified()) {
            if (script != null) {
                val cached = verifiedScripts[hash]
                if (cached != null) {
                    ScriptBundle.restore(script, cached)
                    return
                }
            } else {
                val spec = DirectoryPackage.parse(site.jar)
                if (spec.digest.isEmpty() || spec.digest.length == 64 && spec.digest.equals(hash, true)) return
            }
        }
        val data=file.readBytes()
        if (data.sha256() != hash) throw UserProblem("组件已变化，请重新获取")
        if (script != null) {
            ScriptBundle.restore(script,data)
            if (verifiedScripts.size < 24) verifiedScripts[hash] = data
        } else DirectoryPackage.parse(site.jar).verify(data, strictChecksum = site.fromPeer)
        val hasNative = if (script == null) DirectoryLibraries.hasNativeEntries(file) else false
        verifiedFiles[hash] = VerifiedStamp(file.length(), file.lastModified(), hasNative)
    }
    fun trust(site: Site, hash: String) {
        require(site.requiresDirectory && hash.matches(Regex("[0-9a-f]{64}")) && File(folder, hash).isFile)
        store.put(grant(site), hash)
        approvedFiles[hash] = File(folder,hash)
    }
    fun revoke(site: Site) = store.put(grant(site), null)
    internal fun prune(remaining: List<Site>, closed: DirectoryRequest? = null) = synchronized(folder) {
        if (closed != null) checking.remove(closed)
        val keep = remaining.asSequence().filter { it.requiresDirectory }.distinctBy(::grant).mapNotNull(::approved).toMutableSet()
        approvedFiles.entries.removeAll { it.value !in keep }
        val keepNames = keep.mapTo(HashSet()) { it.name }
        verifiedFiles.keys.retainAll(keepNames)
        verifiedScripts.keys.retainAll(keepNames)
        checking.values.forEach(keep::addAll)
        folder.listFiles()?.filter { it.isFile && it !in keep && it.name.length == 64 }?.forEach { it.delete() }
    }

    fun clearSessions() = sessions.clear()

    suspend fun read(site: Site, request: CatalogRequest, linked: Boolean = false): String {
        val query = JSONObject().put("op",request.op).put("value",request.value).put("page",request.page)
            .put("filters",JSONObject(request.filters))
        return invoke(site, query, linked)
    }

    /** Player, live, proxy and action operations share the same verified isolated process. */
    suspend fun call(site: Site, operation: String, value: String = "", extra: JSONObject = JSONObject(),
                     linked: Boolean = false): String {
        val query = JSONObject().put("op",operation).put("value",value).put("page",1)
            .put("filters",JSONObject())
        for (key in extra.keys()) query.put(key, extra.opt(key))
        return invoke(site, query, linked)
    }

    private suspend fun invoke(site: Site, query: JSONObject, linked: Boolean): String {
        val stamp = sessions.revision
        val file = approved(site) ?: throw UserProblem("此目录组件尚未授权")
        val script = site.scriptSource
        if (script != null) return scripts.withPermit {
            val data = checked(file,site)
            val bundle = ScriptBundle.restore(script,data)
            if (stamp != sessions.revision) throw UserProblem("片源或授权已变化，请重新选择")
            val localKey = "script.local." + site.hash
            val local = runCatching { store.json(localKey) }.getOrNull() ?: JSONObject()
            val operation = query.optString("op")
            val value = query.optString("value")
            withTimeoutOrNull(21_000) {
                if (operation in setOf("home","category","search","detail")) {
                    val request = CatalogRequest(operation,value,query.optInt("page",1),
                        query.optJSONObject("filters")?.let { obj ->
                            obj.keys().asSequence().associateWith { obj.optString(it) }
                        } ?: emptyMap())
                    ScriptSandbox.query(context,site,bundle,request,local) { next ->
                        store.put(localKey,next.toString())
                    }
                } else {
                    ScriptSandbox.call(context,site,bundle,operation,value,query.optString("flag"),
                        query,local) { next -> store.put(localKey,next.toString()) }
                }
            }
                ?: throw UserProblem("目录响应超时，请重试或更换站点")
        }
        val scope = if (linked) "peer" else if (site.fromPeer) "synced" else "local"
        query.put("key",site.key).put("api",site.api)
            .put("site",site.hash).put("ext",site.ext?.toString().orEmpty()).put("jar", file.name)
        if (!linked && !site.fromPeer && !store.flag("private")) {
            localCredentials()?.let { query.put("_creds", it) }
        }
        checkedJar(file, site)
        // Local non-peer sources use the crash-isolated native helper process with normal
        // network and persistent per-JAR private storage. Peer/linked sources stay isolated.
        val native = !linked && !site.fromPeer
        val key = "${if (native) "native" else scope}.${grant(site)}.${file.name}"
        var retried = false
        while (true) {
            try {
                val result = sessions.use(key,stamp,store.flag("private"),native = native) { remote,token ->
                    val input = query.put("session",token).put("jar",file.name).toString()
                    if (input.toByteArray().size > 192 * 1024) throw UserProblem("站点初始化参数过大")
                    currentCoroutineContext().ensureActive()
                    withTimeoutOrNull(21_000) {
                        exchange(remote,file,input)
                    } ?: throw UserProblem("目录响应超时，请重试或更换站点")
                }
                if (result.startsWith("!directory/")) {
                    val body = result.substringAfter('/')
                    val code = body.substringBefore('/')
                    val detail = body.substringAfter('/', "").takeIf { it.matches(Regex("[A-Za-z0-9_$]{1,48}")) }
                    val fault = DirectoryFault.entries.firstOrNull { value -> value.name == code } ?: DirectoryFault.QUERY
                    throw UserProblem(if (detail != null) "${fault.text}（$detail）" else fault.text)
                }
                return result
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
                throw UserProblem("片源或授权已变化，请重新选择")
            } catch (e: DirectoryPipeException) {
                if (!retried) {
                    retried = true
                    sessions.invalidate(key)
                    continue
                }
                val detail = diagnostic(e)
                val message = if (e.message.orEmpty().contains("未返回内容"))
                    "目录进程未返回内容，请检查设备架构和组件版本（$detail）"
                else "目录组件已中断，请更换站点或检查组件版本（$detail）"
                throw UserProblem(message)
            } catch (e: RemoteException) {
                if (!retried) {
                    retried = true
                    sessions.invalidate(key)
                    continue
                }
                throw UserProblem("目录组件已中断，请重试（${diagnostic(e)}）")
            }
        }
    }

    private fun diagnostic(error: Throwable): String {
        val cause = generateSequence(error) { it.cause }.take(5).lastOrNull() ?: error
        val name = cause.javaClass.simpleName.takeIf { it.matches(Regex("[A-Za-z0-9_$]{1,48}")) }
        return when {
            error is DirectoryPipeException && error.message.orEmpty().contains("未返回内容") -> "空管道 EOF"
            name != null -> name
            else -> "连接关闭"
        }
    }

    private suspend fun checkedJar(file: File, site: Site): VerifiedStamp {
        if (store.string(grant(site)) != file.name) throw UserProblem("此目录组件尚未授权")
        if (!file.isFile || file.length() !in 8L..MAX_JAR.toLong()) {
            approvedFiles.remove(file.name)
            verifiedFiles.remove(file.name)
            if (store.string(grant(site)) == file.name) revoke(site)
            throw UserProblem("目录组件已改变，请重新核对")
        }
        val cached = verifiedFiles[file.name]
        if (cached != null && cached.length == file.length() && cached.modified == file.lastModified()) {
            return cached
        }
        return verify.withPermit {
            val again = verifiedFiles[file.name]
            if (again != null && again.length == file.length() && again.modified == file.lastModified()) {
                return@withPermit again
            }
            val data = if (file.length() in 8L..MAX_JAR.toLong() && file.isFile) file.readBytes() else null
            if (data == null || data.sha256() != file.name) {
                approvedFiles.remove(file.name)
                verifiedFiles.remove(file.name)
                if (store.string(grant(site)) == file.name) revoke(site)
                throw UserProblem("目录组件已改变，请重新核对")
            }
            if (store.string(grant(site)) != file.name) throw UserProblem("此目录组件尚未授权")
            VerifiedStamp(file.length(), file.lastModified(), DirectoryLibraries.hasNativeEntries(file)).also {
                verifiedFiles[file.name] = it
            }
        }
    }

    private suspend fun checked(file: File, site: Site): ByteArray {
        if (store.string(grant(site)) != file.name) throw UserProblem("此目录组件尚未授权")
        val cached = verifiedScripts[file.name]
        val stamp = verifiedFiles[file.name]
        if (cached != null && stamp != null && file.isFile &&
            stamp.length == file.length() && stamp.modified == file.lastModified()) {
            return cached
        }
        return verify.withPermit {
            val data = if (file.length() in 8L..MAX_JAR.toLong() && file.isFile) file.readBytes() else null
            if (data == null || data.sha256() != file.name) {
                approvedFiles.remove(file.name)
                verifiedFiles.remove(file.name)
                verifiedScripts.remove(file.name)
                if (store.string(grant(site)) == file.name) revoke(site)
                throw UserProblem("目录组件已改变，请重新核对")
            }
            if (store.string(grant(site)) != file.name) throw UserProblem("此目录组件尚未授权")
            verifiedFiles[file.name] = VerifiedStamp(file.length(), file.lastModified(), false)
            if (data.size <= ScriptBundle.LIMIT && verifiedScripts.size < 24) verifiedScripts[file.name] = data
            data
        }
    }

    private suspend fun exchange(remote: IDirectory, file: File, query: String): String {
        val job = SupervisorJob(currentCoroutineContext()[Job])
        val scope = CoroutineScope(Dispatchers.IO + job)
        val count = AtomicInteger(0)
        try {
            val bridge = object : IReadPublic.Stub() {
                override fun get(address: String, headers: String): ParcelFileDescriptor? {
                    return bridgeRequest("GET", address, headers, null)
                }
                override fun request(method: String, address: String, headers: String, body: ByteArray?): ParcelFileDescriptor? {
                    return bridgeRequest(method, address, headers, body)
                }
                private fun bridgeRequest(method: String, address: String, headers: String, body: ByteArray?): ParcelFileDescriptor? {
                    val verb = method.uppercase()
                    if (!job.isActive || verb !in setOf("GET", "POST", "PUT", "HEAD", "PATCH", "DELETE") || !address.web() ||
                        address.length > 8192 || headers.length > 8192 || body != null && body.size > 2 * 1024 * 1024 ||
                        count.incrementAndGet() > 48) return null
                    val pipe = ParcelFileDescriptor.createReliablePipe()
                    scope.launch(start=CoroutineStart.UNDISPATCHED) {
                        try {
                            yield()
                            val obj = runCatching { JSONObject(headers) }.getOrNull()
                            val safe = DirectoryWire.safeHeaders(obj, 8192)
                            val result = Net.exchange(address, verb, safe, body, 8 * 1024 * 1024,
                                publicOnly = true, timeoutSeconds = 12, allowAnyPort = true)
                            val wire = DirectoryWire.encode(result.code, "", result.url, result.headers, result.bytes)
                            DirectoryIo.send(pipe[1],wire)
                        } catch (_: Exception) { runCatching { pipe[1].closeWithError("来源拒绝读取") } }
                    }
                    return pipe[0]
                }
            }
            val pipe = ParcelFileDescriptor.createReliablePipe()
            try {
                pipe[1].use { write ->
                    ParcelFileDescriptor.open(file,ParcelFileDescriptor.MODE_READ_ONLY).use { archive ->
                        remote.read(archive,query,write,bridge)
                    }
                }
                val raw = try { receivePipe(pipe[0], 8 * 1024 * 1024) }
                catch (e: CancellationException) { throw e }
                catch (e: UserProblem) { throw e }
                catch (e: Exception) { throw DirectoryPipeException("目录组件已中断", e) }
                if (raw.isEmpty()) throw DirectoryPipeException("目录进程未返回内容，请检查设备架构和组件版本")
                return raw
            } finally { runCatching { pipe[0].close() } }
        } finally { job.cancel() }
    }

    private suspend fun receivePipe(pipe: ParcelFileDescriptor, limit: Int): String {
        val poll = StructPollfd().apply { fd = pipe.fileDescriptor; events = OsConstants.POLLIN.toShort() }
        val out = ByteArrayOutputStream()
        ParcelFileDescriptor.AutoCloseInputStream(pipe).use { stream ->
            val buffer = ByteArray(16384)
            while (true) {
                while (true) {
                    currentCoroutineContext().ensureActive()
                    if (Os.poll(arrayOf(poll), 125) == 0) continue
                    val flags = poll.revents.toInt()
                    if (flags and poll.events.toInt() != 0) break
                    if (flags and OsConstants.POLLHUP != 0) break
                    throw IOException("directory closed")
                }
                val count = stream.read(buffer)
                if (count < 0) break
                if (out.size() + count > limit) throw UserProblem("目录内容过大，请切换站点")
                out.write(buffer, 0, count)
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }

    /** Collects local user cloud/Bili credentials for reuse by local trusted spiders only. Never invoked for peer requests. */
    private fun localCredentials(): JSONObject? {
        val creds = JSONObject()
        val accounts = runCatching { Account.read(store) }.getOrDefault(emptyList())
        accounts.firstOrNull { it.type == Provider.ALI && (it.refreshToken.isNotBlank() || it.secret.isNotBlank()) }?.let {
            val tok = it.refreshToken.ifBlank { it.secret }
            if (tok.length <= 8192) creds.put("ali", tok)
        }
        accounts.firstOrNull { it.type == Provider.QUARK && it.secret.isNotBlank() }?.let {
            if (it.secret.length <= 8192) creds.put("quark", it.secret)
        }
        accounts.firstOrNull { it.type == Provider.UC && it.secret.isNotBlank() }?.let {
            if (it.secret.length <= 8192) creds.put("uc", it.secret)
        }
        accounts.firstOrNull { it.type == Provider.BAIDU && it.secret.isNotBlank() }?.let {
            if (it.secret.length <= 8192) creds.put("baidu", it.secret)
        }
        val biliSession = runCatching { store.string("bili.session") }.getOrDefault("")
        if (biliSession.isNotBlank() && biliSession.length <= 4096) {
            creds.put("bili", "SESSDATA=$biliSession")
        }
        return creds.takeIf { it.length() > 0 }
    }

    companion object { const val MAX_JAR = 64 * 1024 * 1024 }
}
