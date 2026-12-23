package cn.liuguang.cinema.catalog

import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import cn.liuguang.cinema.data.bounded
import cn.liuguang.cinema.data.sha256
import com.github.catvod.crawler.Spider
import dalvik.system.DexClassLoader
import dalvik.system.InMemoryDexClassLoader
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.ZipInputStream

/** The default proxy() delegates back to proxyLocal(). A local miss may
 * already have consumed a one-shot URL, so only try a distinct override. */
internal fun Spider.directoryProxy(params: MutableMap<String,String>): Array<out Any?>? {
    proxyLocal(params)?.let { return it }
    if (Thread.currentThread().isInterrupted) throw InterruptedException()
    if (javaClass.getMethod("proxy",Map::class.java).declaringClass == Spider::class.java) return null
    return proxy(params)
}

/** Jar-first class loader for directory archives. Framework and CatVod base contracts stay
 * parent-first; every other class is resolved from this archive's DEX before the host
 * compatibility layer. Some bootstraps ship a proxy stub whose implementation
 * lives in Init.proxyInvoke and lack the route builder used by their children. */
internal open class JarFirstClassLoader(
    private val host: ClassLoader,
    jarLookup: (String) -> Class<*>? = { null }
) : ClassLoader(host), com.github.catvod.proxy.Proxy.Relay {
    @Volatile private var proxyBridge: Method? = null
    private val proxying = ThreadLocal<Boolean>()
    @Volatile internal var proxyEndpoint: LocalProxyEndpoint? = null
        get() = field ?: directProxy?.address

    // A complete, archive-owned Proxy keeps normal class resolution. Only
    // the split bootstrap below needs the host's compatibility alias.
    @Volatile private var directProxy: LocalProxyEndpoint.Declaration? = null
    private val declaredProxy by lazy {
        val names = listOf("com.github.catvod.spider.Proxy","com.github.catvod.proxy.Proxy")
        fun resolve(owner: ClassLoader): LocalProxyEndpoint.Declaration? = names.firstNotNullOfOrNull { name ->
            val type = try { owner.loadClass(name) } catch (_: ClassNotFoundException) { null }
                catch (_: LinkageError) { null } ?: return@firstNotNullOfOrNull null
            if (type.name != name || (if (owner === this) !owns(type) else type.classLoader !== owner))
                return@firstNotNullOfOrNull null
            LocalProxyEndpoint.declaredBy(type) { if (owner === this) owns(it) else it.classLoader === owner }
        }
        // A verified SDK may expose the complete implementation only after
        // initialization. This lookup doesn't replace its own Proxy, nor does
        // it ever resolve against another session or a parent implementation.
        resolve(this) ?: listOf("com.github.catvod.spider.Init","com.github.catvod.Init").firstNotNullOfOrNull { name ->
            val entry = try { loadClass(name) } catch (_: ClassNotFoundException) { null }
                catch (_: LinkageError) { null } ?: return@firstNotNullOfOrNull null
            if (!owns(entry)) return@firstNotNullOfOrNull null
            val child = listOf("loader","getLoader").firstNotNullOfOrNull getter@ { method ->
                try {
                    val read = entry.getDeclaredMethod(method)
                    if (!Modifier.isStatic(read.modifiers) || !Modifier.isPublic(read.modifiers) ||
                        !ClassLoader::class.java.isAssignableFrom(read.returnType)) return@getter null
                    read.invoke(null) as? ClassLoader
                } catch (_: ReflectiveOperationException) { null }
                catch (_: LinkageError) { null }
            } ?: return@firstNotNullOfOrNull null
            if (child === entry.classLoader || !permitsDelegate(child)) return@firstNotNullOfOrNull null
            resolve(child) ?: proxyBridge?.takeIf { it.declaringClass === entry && it.name == "proxyInvoke" }
                ?.let { LocalProxyEndpoint.Declaration(LocalProxyEndpoint.split(),it) }
        }
    }
    // A child DEX created during Init often uses context.classLoader as
    // parent. Preserve its host contract, then expose missing wrappers from
    // this archive only. Its own bootstrap and split proxy must remain local.
    private class BootstrapParent(val owner: JarFirstClassLoader) : ClassLoader(owner.host) {
        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            if ((name == "com.github.catvod.spider.Proxy" || name.startsWith("com.github.catvod.spider.Proxy$")) &&
                owner.hasProxyBridge())
                throw ClassNotFoundException(name)
            return super.loadClass(name, resolve)
        }
        override fun findClass(name: String): Class<*> {
            if (preferParent(name) ||
                name == "com.github.catvod.spider.Init" || name.startsWith("com.github.catvod.spider.Init$") ||
                name == "com.github.catvod.Init" || name.startsWith("com.github.catvod.Init$"))
                throw ClassNotFoundException(name)
            return owner.loadClass(name)
        }
    }
    internal fun bootstrapParent(): ClassLoader = BootstrapParent(this)

    internal fun permitsDelegate(child: ClassLoader): Boolean {
        // An SDK can create its delegate with the application loader as its
        // parent. Reject the parent itself and any other archive in the chain.
        val application = JarFirstClassLoader::class.java.classLoader
        if (child === host || child === application || child is JarFirstClassLoader || child is JarFirstBridge || child is BootstrapParent)
            return false
        var ancestor = child.parent
        repeat(32) {
            val owner = ancestor ?: return false
            if (owner is JarFirstClassLoader) return owner === this
            if (owner is JarFirstBridge) return owner.owner === this
            if (owner is BootstrapParent) return owner.owner === this
            if (owner === host || owner === application) return true
            ancestor = owner.parent
        }
        return false
    }
    internal fun bindLocalProxy() {
        // Split SDKs may publish their URL builder only after the first spider
        // has been initialized. An early callback alone is not a route proof.
        if (proxyEndpoint == null && directProxy == null) directProxy = declaredProxy
    }

    internal fun hasProxyBridge() = proxyBridge != null
    internal fun installProxyBridge(method: Method) {
        check(Modifier.isStatic(method.modifiers) && method.name in setOf("proxyInvoke","proxy") &&
            method.parameterTypes.contentEquals(arrayOf(Map::class.java)))
        proxyBridge = method
    }
    override fun invokeProxy(params: MutableMap<String,String>): Array<out Any?>? {
        val bridge = proxyBridge ?: directProxy?.handler ?: return null
        if (proxying.get() == true) return null
        proxying.set(true)
        return try {
            bridge.invoke(null,params) as? Array<*>
        } finally {
            proxying.remove()
        }
    }

    @Volatile private var lookup = jarLookup
    private val lock = Any()
    private val owned = CopyOnWriteArrayList<ClassLoader>()
    private val resolved = java.util.concurrent.ConcurrentHashMap<String, Any>()

    internal fun installJarLookup(value: (String) -> Class<*>?) {
        lookup = value
        resolved.clear()
    }
    internal fun addOwnedLoader(value: ClassLoader) { if (owned.none { it === value }) owned.add(value) }

    public override fun loadClass(name: String, resolve: Boolean): Class<*> {
        if (preferParent(name) || name == "com.github.catvod.spider.Proxy" && proxyBridge != null)
            return super.loadClass(name, resolve)
        when (val cached = resolved[name]) {
            is Class<*> -> return cached
            MISS -> return super.loadClass(name, resolve)
        }
        synchronized(lock) {
            when (val cached = resolved[name]) {
                is Class<*> -> return cached
                MISS -> return super.loadClass(name, resolve)
            }
            findLoadedClass(name)?.let {
                resolved[name] = it
                return it
            }
            val fromJar = try { lookup(name) } catch (_: ClassNotFoundException) { null }
            if (fromJar != null) {
                fromJar.classLoader?.let { addOwnedLoader(it) }
                resolved[name] = fromJar
                return fromJar
            }
            resolved[name] = MISS
            return super.loadClass(name, resolve)
        }
    }

    internal fun owns(type: Class<*>): Boolean {
        var current = type.classLoader ?: return false
        var guard = 0
        while (guard++ < 32) {
            if (current === host) return false
            if (current === this || owned.any { it === current }) return true
            if (current is JarFirstClassLoader) return current === this
            current = current.parent ?: return false
        }
        return false
    }

    companion object {
        private val MISS = Any()
        private val parentPrefixes = listOf(
            "java.", "javax.", "android.", "androidx.", "dalvik.", "sun.",
            "org.json.", "org.xml.", "org.w3c."
        )
        @JvmStatic fun preferParent(name: String): Boolean {
            if (name == "com.github.catvod.crawler.Spider" || name.startsWith("com.github.catvod.crawler.Spider$") ||
                name == "com.github.catvod.crawler.SpiderDebug" || name.startsWith("com.github.catvod.crawler.SpiderDebug$"))
                return true
            return parentPrefixes.any { name.startsWith(it) }
        }
    }
}

/** Wraps every directory's JAR-first loader with a host fallback for missing classes. */
private class JarFirstBridge(
    private val host: ClassLoader,
    val owner: JarFirstClassLoader
) : ClassLoader(host) {
    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        if (JarFirstClassLoader.preferParent(name)) return super.loadClass(name, resolve)
        return owner.loadClass(name, resolve)
    }
}

private val findClassMethod by lazy {
    ClassLoader::class.java.getDeclaredMethod("findClass", String::class.java).apply { isAccessible = true }
}

private fun findOwnClass(loader: ClassLoader, name: String): Class<*> {
    try {
        return findClassMethod.invoke(loader, name) as Class<*>
    } catch (e: InvocationTargetException) {
        val cause = e.targetException
        if (cause is ClassNotFoundException) throw cause
        if (cause is RuntimeException) throw cause
        if (cause is Error) throw cause
        throw ClassNotFoundException(name, cause)
    }
}

/** Writable-build DEX/loading retry policy. Kept pure so the Android-14+ fallback is unit-testable. */
internal object DirectoryInitPolicy {
    val maskLock = Any()
    const val RETRY_UMASK = 0b010_111_111
    // Accept Unicode and obfuscated DEX names without admitting descriptors,
    // paths, empty segments or a package outside the fixed CatVod namespace.
    private val segment = Regex("""[\p{L}\p{N}_$][\p{L}\p{N}\p{M}_$]*""")
    fun className(api: String): String {
        require(api.length in 5..164 && api.startsWith("csp_"))
        val suffix = api.substring(4)
        require(suffix.split('.').all(segment::matches))
        return "com.github.catvod.spider.$suffix"
    }

    fun provider(name: String, loader: ClassLoader, owns: (Class<*>) -> Boolean): Class<out Spider> {
        // Resolving a missing entry can fall through to the host. In
        // particular do not run its static initializer as a probe.
        val type = Class.forName(name,false,loader)
        require(type.name == name && owns(type))
        return type.asSubclass(Spider::class.java)
    }

    fun calls(entries: List<Class<*>>, owns: (Class<*>) -> Boolean): List<Pair<Class<*>,Method>> {
        val methods = linkedMapOf<Method,Class<*>>()
        for (entry in entries) {
            if (!owns(entry)) continue
            val method = initializer(entry) ?: continue
            if (owns(method.declaringClass)) methods[method] = entry
        }
        // Two Init aliases can inherit the very same static implementation.
        // Preserve call order and the more specific spider.Init proxy entry.
        return methods.map { (method,entry) -> entry to method }
    }
    // Pick a single public contract before executing anything. Never probe an
    // overload by invoking it, since an initializer can register listeners.
    fun initializer(entry: Class<*>): Method? {
        for (parameter in listOf(Context::class.java,android.app.Application::class.java)) {
            val method = try { entry.getMethod("init",parameter) }
                catch (_: NoSuchMethodException) { continue }
            if (Modifier.isStatic(method.modifiers)) return method
        }
        return null
    }
    private val writable = Regex("""\bwrite?able\s+(?:dex|file|jar|apk|code|library|shared object)\b""", RegexOption.IGNORE_CASE)
    fun isWritableDclFailure(error: Throwable, sdk: Int): Boolean {
        if (sdk < 34) return false
        val types = generateSequence(error) { value ->
            if (value is InvocationTargetException) value.targetException else value.cause
        }.take(12).toList()
        return types.any {
            if (it !is SecurityException && it !is UnsatisfiedLinkError) return@any false
            val hint = it.message.orEmpty().take(2048).trim()
            hint.equals("writable",true) ||
                (writable.containsMatchIn(hint) && !hint.contains("not writable",true))
        }
    }
}

/** Reads only the reviewed file descriptor. In-memory DEX alone drops resources accessed
 * through Init.class.getResourceAsStream(), even for an otherwise valid directory. */
internal class DirectoryRuntime(private val baseContext: Context, private val isolated: Boolean = true) {
    private val app = DirectoryContext(baseContext, isolated)
    val transport = DirectoryTransport()
    fun cookieBridge(network: IReadPublic?) = app.setCookieBridge(network)
    fun syncSharedCredentials(enabled: Boolean) = app.syncSharedCredentialFiles(enabled)
    fun editSettings(edits: DirectoryOptions.Edits?) = app.editSettings(edits)
    fun editNativeCredentials(edits: DirectoryNativeCredentials.Edits?) = app.editNativeCredentials(edits)
    fun snapshotTextFiles(): Map<String, LongArray> = app.snapshotTextFiles()
    fun diffNativeCredentialFiles(before: Map<String, LongArray>, edits: DirectoryNativeCredentials.Edits) =
        app.diffNativeCredentialFiles(before, edits)
    fun detectClearedSyncedProviders() = app.detectClearedSyncedProviders()
    fun openWindow(ticket: String, bridge: IReadPublic, edits: DirectoryOptions.Edits?,
                   nativeCreds: DirectoryNativeCredentials.Edits? = null) =
        if (isolated) null else DirectoryWindow.open(ticket,app,bridge,app.hasCookieBridge(),edits,nativeCreds)
    private var session: String? = null
    private var archiveDigest: String? = null
    private var storageScope: String? = null
    private var libraries: ParcelFileDescriptor? = null
    private var stableLibraries: File? = null
    private var libraryAlias: File? = null
    private var legacyImage: File? = null
    private var conflictingLibraries: Set<String> = emptySet()
    private var incompatibleLibraries: Set<String> = emptySet()
    private var malformedLibraries: Set<String> = emptySet()
    private var stableExtras: File? = null
    private var classes: ClassLoader? = null
    private val spiders = LinkedHashMap<String,Spider>(8,1f,true)
    @Volatile private var initFault: DirectoryFault? = null
    private val active = java.util.IdentityHashMap<Spider,Int>()
    private val stage = ThreadLocal<String>()
    private var phase: String
        get() = stage.get() ?: "archive"
        set(value) { stage.set(value) }

    // The JAR bootstrap belongs to the session. Individual spider constructors
    // and init() may perform network I/O and are protected by the API's lease.
    @Synchronized private fun loader(archive: ParcelFileDescriptor, request: org.json.JSONObject,
                                     network: IReadPublic, mapped: Boolean): ClassLoader {
        val token = request.getString("session")
        val digest = request.getString("jar")
        val storage = if (isolated) "" else request.optString("_storage")
        require(digest.matches(Regex("[0-9a-f]{64}")))
        check(session == null || session == token && archiveDigest == digest && storageScope == storage)
        classes?.let { return it }
        session = token
        archiveDigest = digest
        storageScope = storage
        if (storage.isNotEmpty()) {
            app.setArchiveKey(storage)
            app.restoreSettings(network.readSettings())
            app.restoreNativeCredentials(network.readNativeCredentials())
            app.syncSharedCredentialFiles(mapped)
        }
        return try {
            classes(archive).also { created ->
                phase = "init"
                if (created is JarFirstClassLoader) app.setArchiveLoader(created.bootstrapParent())
                Thread.currentThread().contextClassLoader = created
                if (!isolated) network.initializing(true)
                try {
                    transport.bootstrap { initialize(created) }
                } finally {
                    DirectoryService.ensureHelperThreadShield()
                    if (!isolated) network.initializing(false)
                }
                app.setArchiveLoader(created)
                classes = created
            }
        } catch (failure: Throwable) {
            releaseImage()
            app.setArchiveLoader(null)
            throw failure
        }
    }

    fun obtain(archive: ParcelFileDescriptor, request: org.json.JSONObject, network: IReadPublic,
               mapped: Boolean = false): Spider {
        com.github.catvod.Init.init(app)
        phase = "archive"
        val api = request.getString("api")
        val name = DirectoryInitPolicy.className(api)
        val id = api + ":" + request.getString("site")
        val loader = loader(archive,request,network,mapped)
        app.syncSharedCredentialFiles(mapped)
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        Thread.currentThread().contextClassLoader = loader
        phase = "query"
        synchronized(spiders) {
            spiders[id]?.let { active[it] = (active[it] ?: 0)+1; return it }
        }
        phase = "class"
        val type = DirectoryInitPolicy.provider(name,loader) { owns(loader,it) }
        val constructor = type.getDeclaredConstructor()
        constructor.isAccessible = true
        val spider = constructor.newInstance()
        phase = "extension"
        try {
            spider.siteKey = request.getString("key")
            spider.ext = request.getString("ext")
            spider.context = app
            spider.local = com.github.catvod.utils.Local(spider.siteKey)
            spider.init(app,request.getString("ext"))
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
        } catch (failure: Throwable) {
            runCatching { spider.close() }
            throw failure
        }
        synchronized(spiders) {
            spiders[id] = spider
            active[spider] = 1
        }
        phase = "query"
        return spider
    }

    fun release(spider: Spider?) {
        stage.remove()
        if (spider == null) return
        val retired = synchronized(spiders) {
            val count = active[spider] ?: return
            if (count > 1) active[spider] = count-1 else active.remove(spider)
            if (spiders.size <= 32) return
            val idle = mutableListOf<Spider>()
            val iterator = spiders.values.iterator()
            while (spiders.size > 32 && iterator.hasNext()) {
                val value = iterator.next()
                if (!active.containsKey(value)) {
                    iterator.remove()
                    idle.add(value)
                }
            }
            idle
        }
        retired.forEach { runCatching { it.close() } }
    }

    private fun initCalls(loader: ClassLoader): List<Pair<Class<*>, Method>> {
        val entries = listOf("com.github.catvod.Init", "com.github.catvod.spider.Init").mapNotNull { name ->
            try { loader.loadClass(name) } catch (_: ClassNotFoundException) { null }
        }
        return DirectoryInitPolicy.calls(entries) { owns(loader,it) }
    }

    private fun invokeAll(calls: List<Pair<Class<*>, Method>>, before: (Int) -> Unit = {}): Throwable? {
        for ((index,call) in calls.withIndex()) {
            before(index)
            val method = call.second
            try {
                method.invoke(null, app)
            } catch (e: InvocationTargetException) {
                val cause = e.targetException
                if (cause is VirtualMachineError || cause is ThreadDeath) throw cause
                return cause
            } catch (e: LinkageError) {
                return e
            } catch (e: Throwable) {
                if (e is VirtualMachineError || e is ThreadDeath) throw e
                return e
            }
        }
        return null
    }

    private fun initialize(loader: ClassLoader) {
        val calls = initCalls(loader)
        if (calls.isEmpty()) return
        if (!isolated && loader is JarFirstClassLoader) {
            val entry = calls.singleOrNull { it.first.name == "com.github.catvod.spider.Init" }?.first
            if (entry != null) {
                val bridge = runCatching {
                    val bundled = loader.loadClass("com.github.catvod.spider.Proxy")
                    LocalProxyEndpoint.bootstrap(entry,bundled,loader::owns)
                }.getOrNull()
                if (bridge != null) {
                    loader.installProxyBridge(bridge)
                }
            }
        }
        if (isolated) {
            invokeAll(calls)?.let { initFault = classify(it) }
            return
        }
        runCatching {
            app.cacheDir
            app.filesDir
            app.codeCacheDir
        }
        // Some CAT bootstraps swallow Android's writable-file exception
        // and return with no delegate. The temporary ELF has a random name.
        val protectFirstLoad = Build.VERSION.SDK_INT >= 34 && calls.any { (entry,_) ->
            entry.name == "com.github.catvod.spider.Init" &&
                runCatching { owns(loader,loader.loadClass("com.github.catvod.spider.BaseSpiderCAT")) }.getOrDefault(false)
        }
        var failedAt = 0
        val first = if (protectFirstLoad) readOnlyInit(calls) else invokeAll(calls) { failedAt = it }
        if (first == null && loader is JarFirstClassLoader && loader.hasProxyBridge()) {
            val entry = calls.first { it.first.name == "com.github.catvod.spider.Init" }.first
            runCatching {
                val child = entry.getMethod("loader").invoke(null) as? ClassLoader ?: return@runCatching
                if (child === entry.classLoader || !loader.permitsDelegate(child) || child === baseContext.classLoader)
                    return@runCatching
                val candidate = child.loadClass("com.github.catvod.spider.Proxy")
                if (candidate.classLoader !== child) return@runCatching
                val declared = LocalProxyEndpoint.declaredBy(candidate) { it.classLoader === child }
                    ?: return@runCatching
                loader.installProxyBridge(declared.handler)
                loader.proxyEndpoint = declared.address
            }
        }
        if (first == null) return
        if (protectFirstLoad || !DirectoryInitPolicy.isWritableDclFailure(first, Build.VERSION.SDK_INT)) {
            initFault = classify(first)
            return
        }
        // Android 14+ rejects writable extracted .so/.dex/.jar. Keep directories 0700,
        // mark already extracted files read-only and retry once with umask 0277.
        app.lockdownScratch()
        DirectoryLibraries.lockReadOnly(stableLibraries)
        DirectoryLibraries.lockReadOnly(stableExtras)
        // A completed bootstrap can register listeners or create login state. Never replay it.
        initFault = readOnlyInit(calls.drop(failedAt))?.let { classify(it) }
    }

    // Only the native catalog's private worker process reaches this point.
    // Files are born read-only. Restore the mask even on failure.
    private fun readOnlyInit(calls: List<Pair<Class<*>, Method>>): Throwable? = synchronized(DirectoryInitPolicy.maskLock) {
        var previousMask = -1
        try {
            previousMask = android.system.Os.umask(DirectoryInitPolicy.RETRY_UMASK)
            invokeAll(calls)
        } catch (e: Throwable) {
            if (e is VirtualMachineError || e is ThreadDeath) throw e
            e
        } finally {
            if (previousMask >= 0) runCatching { android.system.Os.umask(previousMask) }
            runCatching { app.normalizeScratchDirectories() }
        }
    }

    private fun releaseImage() {
        runCatching { libraries?.close() }
        libraries = null
        stableLibraries = null
        libraryAlias?.delete()
        libraryAlias = null
        legacyImage?.let { DirectoryLibraries.disposeLegacy(it) }
        legacyImage = null
        stableExtras = null
    }

    fun close() {
        spiders.values.forEach { runCatching { it.close() } }
        spiders.clear()
        active.clear()
        releaseImage()
        conflictingLibraries = emptySet()
        incompatibleLibraries = emptySet()
        malformedLibraries = emptySet()
        app.cleanupScratch()
        com.github.catvod.utils.Path.clearVirtual()
        // A worker may be releasing another session. Never clear a JAR's
        // persisted preferences, including its login, on idle eviction.
        com.github.catvod.utils.Local.release(app)
        com.github.catvod.utils.Local.release(classes)
        app.setArchiveLoader(null)
        classes = null
        session = null
        archiveDigest = null
        storageScope = null
        initFault = null
        phase = "archive"
    }

    fun failure(error: Throwable): DirectoryFault {
        val specific = classify(error)
        if (specific == DirectoryFault.MISSING && (initFault?.name?.startsWith("NATIVE") == true ||
                initFault in setOf(DirectoryFault.STORAGE,DirectoryFault.PERMISSION))) return initFault!!
        return if (specific == DirectoryFault.QUERY || specific == DirectoryFault.PARAMETER)
            initFault ?: specific else specific
    }

    // API 26 needs one in-memory loader per DEX. Only this archive's chain may
    // supply provider classes, never a similarly named class in the host.
    private fun owns(loader: ClassLoader, type: Class<*>): Boolean {
        if (loader is JarFirstClassLoader) return loader.owns(type)
        return generateSequence(loader) { it.parent }.takeWhile { it is InMemoryDexClassLoader && it !== app.classLoader }
            .any { it === type.classLoader }
    }

    private fun classes(archive: ParcelFileDescriptor): ClassLoader {
        val parts = sortedMapOf<Int,ByteBuffer>()
        val assets = mutableMapOf<String,ByteArray>()
        var left = 192 * 1024 * 1024
        val rawBytes = ParcelFileDescriptor.AutoCloseInputStream(archive).use { it.bounded(DirectoryHost.MAX_JAR) }
        // The host may have cached a length/mtime stamp. Recheck the exact
        // descriptor's content once per newly created class loader.
        require(rawBytes.sha256() == archiveDigest)
        val offset = DirectoryPackage.zipOffset(rawBytes)
        require(offset >= 0)
        ZipInputStream(ByteArrayInputStream(rawBytes, offset, rawBytes.size - offset)).use { zip ->
            var count = 0
            while (true) {
                val entry = zip.nextEntry ?: break
                val path = entry.name
                require(++count <= 12000 && path.length <= 512 && !path.startsWith('/') && ".." !in path.split('/') && '\\' !in path)
                if (entry.isDirectory) continue
                val data = zip.bounded(left)
                left -= data.size
                val dex = Regex("classes([0-9]*)\\.dex").matchEntire(path)
                if (dex != null) {
                    val index = dex.groupValues[1].ifEmpty { "1" }.toInt()
                    require(index in 1..12 && index !in parts && data.size > 64)
                    parts[index] = ByteBuffer.allocateDirect(data.size).apply { put(data); rewind() }
                } else if (!path.startsWith("META-INF/")) {
                    require(assets.put(path,data) == null)
                }
            }
        }
        require(1 in parts)
        val arch = DirectoryLibraries.processArchitecture()
        val wide = android.os.Process.is64Bit()
        val loadable = DirectoryLibraries.matching(assets, arch, wide, loadableOnly = true)
        val selected = DirectoryLibraries.select(assets,arch,wide)
        conflictingLibraries = selected.conflicts
        incompatibleLibraries = selected.foreign
        malformedLibraries = selected.malformed
        val allNative = selected.files
        val extra = allNative.filterKeys { it !in loadable }
        // An archive may contain optional codecs or stale backups. Only a
        // failed load of a matching library is evidence of an ABI/version
        // mismatch. Keep the sets for classify(), never shadow a missing
        // provider or a query failure just because a foreign ELF was bundled.
        var libraryPath: String? = null
        if (allNative.isNotEmpty()) {
            if (!isolated) {
                val base = runCatching { File(baseContext.codeCacheDir, "catalog-native") }.getOrNull()
                    ?: runCatching { File(baseContext.cacheDir, "catalog-native") }.getOrNull()
                base?.let { DirectoryLibraries.openRoot(it) }
                if (base != null && Build.VERSION.SDK_INT >= 29) {
                    val zipFile = DirectoryLibraries.prepareFile(allNative, base, matched = true)
                    if (zipFile != null) {
                        stableLibraries = zipFile
                        val alias = DirectoryLibraries.forSession(zipFile,DirectoryLibraries.imageId())
                        libraryAlias = alias
                        libraryPath = "${alias.absolutePath}!/lib"
                    } else initFault = DirectoryFault.NATIVE
                } else if (base != null) {
                    val image = DirectoryLibraries.legacyImage(base,allNative,parts)
                    legacyImage = image
                    stableLibraries = image
                    libraryPath = image.absolutePath
                } else initFault = DirectoryFault.STORAGE
            } else if (Build.VERSION.SDK_INT >= 30) {
                libraries = try { DirectoryLibraries.prepare(allNative, matched = true) }
                catch (_: Exception) { initFault = DirectoryFault.NATIVE; null }
                libraries?.let { libraryPath = "/proc/self/fd/${it.fd}!/lib" }
            }
        }
        if (!isolated && extra.isNotEmpty()) {
            val base = runCatching { File(app.codeCacheDir, "native") }.getOrNull()
            if (base != null) {
                val stamp = DirectoryLibraries.cacheId(extra)
                val released = DirectoryLibraries.extractFiles(extra, File(base, "extra-$stamp"))
                if (released != null) stableExtras = released
            }
        }
        if (!isolated && libraryPath != null) {
            val own = baseContext.applicationInfo
            val abi = DirectoryLibraries.canonicalAbi(arch)
            // Split installs can put the matching host dependency in a different APK.
            val paths = mutableListOf(libraryPath)
            own.nativeLibraryDir?.takeIf { File(it).isDirectory }?.let(paths::add)
            if (abi.isNotEmpty()) for (path in listOfNotNull(own.sourceDir) + own.splitSourceDirs.orEmpty()) {
                if (File(path).isFile) paths.add("$path!/lib/$abi")
            }
            libraryPath = paths.distinct().joinToString(File.pathSeparator)
        }
        val resourceAssets = assets.filterKeys { !DirectoryLibraries.isPackagedNativeEntry(it) }
        val parent = if (resourceAssets.isEmpty()) baseContext.classLoader else Resources(baseContext.classLoader,resourceAssets)
        val outer = JarFirstClassLoader(parent)
        val bridge = JarFirstBridge(parent, outer)
        outer.addOwnedLoader(bridge)
        val sources = ArrayList<ClassLoader>()
        val legacy = legacyImage
        if (legacy != null) {
            val dexPath = parts.keys.joinToString(File.pathSeparator) {
                File(legacy,DirectoryLibraries.dexFileName(it)).absolutePath
            }
            sources += DexClassLoader(dexPath,legacy.absolutePath,libraryPath,bridge)
        } else if (Build.VERSION.SDK_INT >= 27) {
            val buffers = parts.values.toTypedArray()
            sources += if (libraryPath != null && Build.VERSION.SDK_INT >= 29) InMemoryDexClassLoader(buffers, libraryPath, bridge)
                else InMemoryDexClassLoader(buffers, bridge)
        } else {
            var parentLoader: ClassLoader = bridge
            for (data in parts.values) {
                val source = InMemoryDexClassLoader(data, parentLoader)
                sources += source
                parentLoader = source
            }
        }
        sources.forEach { outer.addOwnedLoader(it) }
        outer.installJarLookup { name ->
            var found: Class<*>? = null
            for (source in sources) {
                try {
                    found = findOwnClass(source, name)
                    break
                } catch (_: ClassNotFoundException) {}
            }
            if (found == null) throw ClassNotFoundException(name)
            found
        }
        return outer
    }

    private class Resources(parent: ClassLoader, private val files: Map<String,ByteArray>) : ClassLoader(parent) {
        private fun url(name: String, bytes: ByteArray) =
            URL(null,"memory:/directory/$name",object : URLStreamHandler() {
                override fun openConnection(u: URL) = object : URLConnection(u) {
                    override fun connect() { connected = true }
                    override fun getInputStream(): InputStream = ByteArrayInputStream(bytes)
                    override fun getContentLength(): Int = bytes.size
                }
            })
        override fun getResourceAsStream(name: String): InputStream? {
            val bytes = files[name.trimStart('/')] ?: return super.getResourceAsStream(name)
            return ByteArrayInputStream(bytes)
        }
        override fun getResource(name: String): URL? {
            val key = name.trimStart('/')
            val bytes = files[key] ?: return super.getResource(name)
            return url(name, bytes)
        }
        override fun findResource(name: String): URL? {
            val bytes = files[name.trimStart('/')] ?: return null
            return url(name, bytes)
        }
    }

    private fun classify(error: Throwable): DirectoryFault {
        val types = generateSequence(error) { value ->
            if (value is InvocationTargetException) value.targetException else value.cause
        }.take(8).toList()
        if (cn.liuguang.cinema.BuildConfig.DEBUG) {
            val cause = types.last()
            val dependency = if (cause is ClassNotFoundException || cause is NoClassDefFoundError)
                Regex("(?:com|org|android|okhttp3|okio|kotlin|javax|java)[./][a-zA-Z0-9_./$]{1,116}")
                    .find(cause.message.orEmpty())?.value.orEmpty() else ""
            val reason = listOf("Permission denied","No such file","is a directory","Invalid","read-only",
                "dlopen failed","cannot locate","not found","not accessible","Missing","wrong ELF","failed to connect","not permitted",
                "Name or service","Unable to resolve","null object reference","is 32-bit","x86").firstOrNull { cause.message.orEmpty().contains(it,true) }.orEmpty()
            val kind = cause.javaClass.simpleName.takeIf { it.matches(Regex("[A-Za-z]{1,72}")) }.orEmpty()
            val frame = cause.stackTrace.filter { !it.className.startsWith("java.lang.reflect.") && !it.className.contains("BaseDexClassLoader") }
                .take(5).joinToString(" ") { (it.className.substringAfterLast('.') + "." + it.methodName).filter { c -> c.isLetterOrDigit() || c == '.' }.take(48) }
            android.util.Log.d("DirectoryQA","$phase $kind dep=$dependency $reason $frame")
        }
        return when {
            types.any { it is DirectoryTransport.Expired || it is DirectoryTransport.ExpiredCall } -> DirectoryFault.TRANSPORT
            types.any { it is UnsatisfiedLinkError } -> DirectoryLibraries.failure(
                types.filterIsInstance<UnsatisfiedLinkError>().last(),conflictingLibraries,incompatibleLibraries,malformedLibraries)
            types.any { it is SecurityException || it is java.nio.file.AccessDeniedException } -> DirectoryFault.PERMISSION
            phase == "class" && error is ClassNotFoundException -> DirectoryFault.MISSING
            phase == "query" && types.any { it is ClassNotFoundException || it is NoClassDefFoundError } &&
                types.any { it.message.orEmpty().replace('/','.').contains("com.github.catvod.spider.") } ->
                DirectoryFault.PROVIDER_DEPENDENCY
            types.any { it is ClassNotFoundException || it is NoClassDefFoundError } -> DirectoryFault.DEPENDENCY
            types.any { it is NoSuchMethodError || it is NoSuchFieldError || it is VerifyError ||
                it is NoSuchMethodException || it is IncompatibleClassChangeError } -> DirectoryFault.CONTRACT
            phase == "archive" -> DirectoryFault.ARCHIVE
            types.any { it is java.io.FileNotFoundException || it is android.system.ErrnoException &&
                it.errno in setOf(android.system.OsConstants.ENOENT,android.system.OsConstants.EACCES,android.system.OsConstants.EROFS) } -> DirectoryFault.STORAGE
            types.any { it is java.io.IOException } -> DirectoryFault.NETWORK
            phase == "init" -> DirectoryFault.INIT
            phase == "extension" -> DirectoryFault.PARAMETER
            else -> DirectoryFault.QUERY
        }
    }
}

internal enum class DirectoryFault(val text: String) {
    PIPE_EMPTY("目录进程未返回内容，请重试或检查组件版本"),
    PROCESS("目录组件已中断，请重试或检查组件版本"),
    INIT_INTERRUPTED("组件初始化时进程中断，已停止自动重试，请刷新仓库或检查组件版本"),
    TRANSPORT("目录网络会话已结束，请重新发起请求"),
    STARTING("站点组件仍在初始化，请稍后刷新"),
    UPDATE("站点组件加载失败，请检查网络或刷新仓库"),
    VERIFICATION("站点尚未完成验证，请检查网络后刷新"),
    PROVIDER_DEPENDENCY("站点调用的组件缺失，请刷新仓库或更新组件"),
    ARCHIVE("组件文件不完整，或没有可用的 Android 目录"),
    NATIVE("目录原生库加载失败，请在诊断中核对当前组件"),
    NATIVE_ABI("组件原生库与当前进程架构不一致，需要对应 ABI 的组件版本"),
    NATIVE_CONFLICT("原生库被另一目录加载器占用，请重新建立目录会话"),
    NATIVE_VERSION("组件包含多个无法区分的同名原生库，请核对组件版本与依赖"),
    NATIVE_MISSING("组件未提供所需的原生库，请核对完整组件及依赖"),
    NATIVE_DEPENDENCY("原生库缺少依赖库或符号，请更新完整组件"),
    NATIVE_JNI("原生库与组件的 JNI 接口不一致，请核对配套版本"),
    NATIVE_NAMESPACE("原生库请求了系统不允许访问的依赖，不能绕过系统限制"),
    NATIVE_FORMAT("原生库格式或装载段对齐不受当前系统支持，需要重编译组件"),
    STORAGE("此目录需要单独的文件缓存，当前运行环境无法提供"),
    PERMISSION("此组件依赖隔离目录无法使用的系统权限"),
    MISSING("此版本没有匹配的站点入口，请刷新仓库"),
    DEPENDENCY("目录依赖的类不完整，请检查组件版本"),
    CONTRACT("站点依赖的目录接口与此版本不匹配"),
    NETWORK("站点未返回数据，请检查网络或更换站点"),
    INIT("目录组件初始化失败，请核对版本或切换站点"),
    PARAMETER("站点初始化参数不可用，请刷新仓库"),
    QUERY("站点目录读取失败，请重试或更换站点")
}
