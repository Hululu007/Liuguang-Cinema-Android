package cn.liuguang.cinema.catalog

import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import cn.liuguang.cinema.data.bounded
import cn.liuguang.cinema.data.sha256
import com.github.catvod.crawler.Spider
import dalvik.system.InMemoryDexClassLoader
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.ZipInputStream

/** Jar-first class loader for directory archives. Framework and CatVod base contracts stay
 * parent-first; every other class is resolved from this archive's DEX before the host
 * compatibility layer, so bundled Util/OkHttp/Init/Path/Prefers/Proxy are never shadowed. */
internal open class JarFirstClassLoader(
    private val host: ClassLoader,
    jarLookup: (String) -> Class<*>? = { null }
) : ClassLoader(host) {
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
        if (preferParent(name)) return super.loadClass(name, resolve)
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
    private val owner: JarFirstClassLoader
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
    const val RETRY_UMASK = 0b010_111_111
    fun isWritableDclFailure(error: Throwable, sdk: Int): Boolean {
        if (sdk < 34) return false
        val types = generateSequence(error) { value ->
            if (value is InvocationTargetException) value.targetException else value.cause
        }.take(12).toList()
        return types.any { it is SecurityException || it is UnsatisfiedLinkError }
    }
}

/** Reads only the reviewed file descriptor. In-memory DEX alone drops resources accessed
 * through Init.class.getResourceAsStream(), even for an otherwise valid directory. */
internal class DirectoryRuntime(private val baseContext: Context, private val isolated: Boolean = true) {
    private val app = DirectoryContext(baseContext, isolated)
    init { com.github.catvod.Init.init(app) }
    private var session: String? = null
    private var libraries: ParcelFileDescriptor? = null
    private var stableLibraries: File? = null
    private var stableExtras: File? = null
    private var classes: ClassLoader? = null
    private val spiders = LinkedHashMap<String,Spider>(8,1f,true)
    private var initFault: DirectoryFault? = null
    private var phase = "archive"

    fun obtain(archive: ParcelFileDescriptor, request: org.json.JSONObject): Spider {
        phase = "archive"
        val token = request.getString("session")
        check(session == null || session == token)
        session = token
        val jarKey = request.optString("jar").takeIf { it.matches(Regex("[0-9a-fA-F]{8,64}")) } ?: token
        app.setArchiveKey(jarKey)
        val api = request.getString("api")
        require(api.matches(Regex("csp_[A-Za-z0-9_$.]{1,160}")) && ".." !in api)
        val id = request.getString("site")
        seedLocalCredentials(request.optJSONObject("_creds"))
        val loader = classes ?: classes(archive).also { created ->
            Thread.currentThread().contextClassLoader = created
            phase = "init"
            initialize(created)
            classes = created
        }
        Thread.currentThread().contextClassLoader = loader
        phase = "query"
        spiders[id]?.let { return it }
        phase = "class"
        val type = Class.forName("com.github.catvod.spider." + api.removePrefix("csp_"),true,loader)
        require(owns(loader,type))
        val constructor = type.asSubclass(Spider::class.java).getDeclaredConstructor()
        constructor.isAccessible = true
        val spider = constructor.newInstance()
        phase = "extension"
        try {
            spider.siteKey = request.getString("key")
            spider.ext = request.getString("ext")
            spider.context = app
            spider.local = com.github.catvod.utils.Local(spider.siteKey)
            spider.init(app,request.getString("ext"))
        } catch (failure: Throwable) {
            runCatching { spider.close() }
            throw failure
        }
        if (spiders.size == 8) runCatching { spiders.remove(spiders.keys.first())?.close() }
        spiders[id] = spider
        phase = "query"
        return spider
    }

    private fun initCalls(loader: ClassLoader): List<Pair<Class<*>, Method>> {
        val calls = ArrayList<Pair<Class<*>, Method>>(2)
        val seen = HashSet<String>()
        for (name in listOf("com.github.catvod.Init", "com.github.catvod.spider.Init")) {
            val entry = try { loader.loadClass(name) } catch (_: ClassNotFoundException) { continue }
            if (!owns(loader, entry)) continue
            val method = try { entry.getMethod("init", Context::class.java) } catch (_: NoSuchMethodException) { continue }
            if (seen.add(entry.name)) calls += entry to method
        }
        return calls
    }

    private fun invokeAll(calls: List<Pair<Class<*>, Method>>): Throwable? {
        for ((_, method) in calls) {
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
        if (isolated) {
            invokeAll(calls)?.let { initFault = classify(it) }
            return
        }
        runCatching {
            app.cacheDir
            app.filesDir
            app.codeCacheDir
        }
        val first = invokeAll(calls)
        if (first == null) return
        if (!DirectoryInitPolicy.isWritableDclFailure(first, Build.VERSION.SDK_INT)) {
            initFault = classify(first)
            return
        }
        // Android 14+ rejects writable extracted .so/.dex/.jar. Keep directories 0700,
        // mark already extracted files read-only and retry once with umask 0277.
        app.lockdownScratch()
        DirectoryLibraries.lockReadOnly(stableLibraries)
        DirectoryLibraries.lockReadOnly(stableExtras)
        var previousMask = -1
        try {
            previousMask = android.system.Os.umask(DirectoryInitPolicy.RETRY_UMASK)
            val retry = invokeAll(calls)
            initFault = retry?.let { classify(it) }
        } catch (e: Throwable) {
            if (e is VirtualMachineError || e is ThreadDeath) throw e
            initFault = classify(e)
        } finally {
            if (previousMask >= 0) runCatching { android.system.Os.umask(previousMask) }
            runCatching { app.normalizeScratchDirectories() }
        }
    }

    fun close() {
        spiders.values.forEach { runCatching { it.close() } }
        spiders.clear()
        libraries?.close()
        libraries = null
        stableLibraries = null
        stableExtras = null
        app.cleanupScratch()
        com.github.catvod.utils.Path.clearVirtual()
        com.github.catvod.utils.Prefers.clear()
        classes = null
        session = null
        initFault = null
        phase = "archive"
    }

    private fun seedLocalCredentials(creds: org.json.JSONObject?) {
        if (creds == null || creds.length() == 0) return
        val virtual = LinkedHashMap<String, String>()
        fun seed(value: String, prefKeys: List<String>, fileNames: List<String>) {
            if (value.isBlank() || value.length > 8192) return
            for (k in prefKeys) {
                if (com.github.catvod.utils.Prefers.get(k).isEmpty()) com.github.catvod.utils.Prefers.put(k, value)
            }
            for (name in fileNames) {
                virtual[name] = value
                if (!isolated) {
                    runCatching {
                        val file = File(app.filesDir, name)
                        if (!file.exists()) {
                            file.parentFile?.mkdirs()
                            file.writeText(value, Charsets.UTF_8)
                        }
                    }
                }
            }
        }
        seed(creds.optString("ali"), listOf("ali_token", "token", "refresh_token", "alitoken"),
            listOf("token.txt", "ali_token.txt", "alitoken.txt", "TV/token.txt", "TV/ali_token.txt"))
        seed(creds.optString("quark"), listOf("quark_cookie", "cookie_quark", "quark"),
            listOf("quark_cookie.txt", "quark.txt", "TV/quark_cookie.txt", "TV/quark.txt"))
        seed(creds.optString("uc"), listOf("uc_cookie", "cookie_uc", "uc"),
            listOf("uc_cookie.txt", "uc.txt", "TV/uc_cookie.txt", "TV/uc.txt"))
        seed(creds.optString("baidu"), listOf("baidu_cookie", "cookie_baidu", "baidu"),
            listOf("baidu_cookie.txt", "baidu.txt", "TV/baidu_cookie.txt", "TV/baidu.txt"))
        seed(creds.optString("bili"), listOf("bili_cookie", "cookie_bili", "bilibili_cookie"),
            listOf("bili_cookie.txt", "bili.txt", "bilibili_cookie.txt", "TV/bili_cookie.txt"))
        if (virtual.isNotEmpty()) com.github.catvod.utils.Path.seedVirtual(virtual)
    }

    fun failure(error: Throwable): DirectoryFault {
        val specific = classify(error)
        if (specific == DirectoryFault.MISSING && initFault in setOf(DirectoryFault.NATIVE,
                DirectoryFault.STORAGE,DirectoryFault.PERMISSION)) return initFault!!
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
        val arch = System.getProperty("os.arch").orEmpty()
        val wide = android.os.Process.is64Bit()
        val loadable = DirectoryLibraries.matching(assets, arch, wide, loadableOnly = true)
        val allNative = DirectoryLibraries.matching(assets, arch, wide, loadableOnly = false)
        val extra = allNative.filterKeys { it !in loadable }
        var libraryPath: String? = null
        if (allNative.isNotEmpty()) {
            val stamp = allNative.entries.sortedBy { it.key }.joinToString("|") { it.key + ":" + it.value.size }.sha256().take(16)
            if (!isolated) {
                val base = runCatching { File(baseContext.codeCacheDir, "catalog-native") }.getOrNull()
                    ?: runCatching { File(baseContext.cacheDir, "catalog-native") }.getOrNull()
                if (base != null && Build.VERSION.SDK_INT >= 29) {
                    val zipFile = DirectoryLibraries.prepareFile(allNative, base, stamp, matched = true)
                    if (zipFile != null) {
                        stableLibraries = zipFile
                        libraryPath = "${zipFile.absolutePath}!/lib"
                    } else initFault = DirectoryFault.NATIVE
                } else if (base != null) {
                    val extracted = DirectoryLibraries.extractFiles(allNative, File(base, "dir-$stamp"))
                    if (extracted != null) {
                        stableLibraries = extracted
                        DirectoryLibraries.preload(extracted)
                    } else initFault = DirectoryFault.NATIVE
                }
            } else if (Build.VERSION.SDK_INT >= 30) {
                libraries = try { DirectoryLibraries.prepare(allNative, matched = true) }
                catch (_: Exception) { initFault = DirectoryFault.NATIVE; null }
                libraries?.let { libraryPath = "/proc/self/fd/${it.fd}!/lib" }
            }
        }
        if (!isolated && extra.isNotEmpty()) {
            val base = runCatching { File(app.codeCacheDir, "native") }.getOrNull()
            if (base != null) {
                val stamp = extra.entries.sortedBy { it.key }.joinToString("|") { it.key + ":" + it.value.size }.sha256().take(16)
                val released = DirectoryLibraries.extractFiles(extra, File(base, "extra-$stamp"))
                if (released != null) stableExtras = released
            }
        }
        val parent = if (assets.isEmpty()) app.classLoader else Resources(app.classLoader,assets)
        val outer = JarFirstClassLoader(parent)
        val bridge = JarFirstBridge(parent, outer)
        outer.addOwnedLoader(bridge)
        val sources = ArrayList<ClassLoader>()
        if (Build.VERSION.SDK_INT >= 27) {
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
            types.any { it is UnsatisfiedLinkError } -> DirectoryFault.NATIVE
            types.any { it is SecurityException || it is java.nio.file.AccessDeniedException } -> DirectoryFault.PERMISSION
            phase == "class" && error is ClassNotFoundException -> DirectoryFault.MISSING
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
    ARCHIVE("组件文件不完整，或没有可用的 Android 目录"),
    NATIVE("目录的原生库未能加载，请检查设备架构和组件版本"),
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
