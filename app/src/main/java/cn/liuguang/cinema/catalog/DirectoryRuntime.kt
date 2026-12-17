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
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.nio.ByteBuffer
import java.util.zip.ZipInputStream

/** Reads only the reviewed file descriptor. In-memory DEX alone drops resources accessed
 * through Init.class.getResourceAsStream(), even for an otherwise valid directory. */
internal class DirectoryRuntime(private val baseContext: Context, private val isolated: Boolean = true) {
    private val app = DirectoryContext(baseContext, isolated)
    init { com.github.catvod.Init.init(app) }
    private var session: String? = null
    private var libraries: ParcelFileDescriptor? = null
    private var stableLibraries: File? = null
    private var classes: ClassLoader? = null
    private val spiders = LinkedHashMap<String,Spider>(8,1f,true)
    private var initFault: DirectoryFault? = null
    private var phase = "archive"

    fun obtain(archive: ParcelFileDescriptor, request: org.json.JSONObject): Spider {
        phase = "archive"
        val token = request.getString("session")
        if (!isolated && session != null && session != token) close()
        check(session == null || session == token)
        session = token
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
        val spider = type.asSubclass(Spider::class.java).getDeclaredConstructor().newInstance()
        phase = "extension"
        try {
            spider.siteKey = request.getString("key")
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

    private fun initialize(loader: ClassLoader) {
        val entry = try { loader.loadClass("com.github.catvod.spider.Init") } catch (_: ClassNotFoundException) { return }
        require(owns(loader,entry))
        val method = try { entry.getMethod("init",Context::class.java) } catch (_: NoSuchMethodException) { return }
        // TVBox archives can contain independent pure-Java sites alongside a native
        // bootstrap. Preserve that failure for dependent sites without disabling all.
        // On Android 14-17 (targetSdk >= 34), System.load() / DexClassLoader reject writable
        // files. Pre-creating writable scratch dirs and applying umask 0277 during Init.init
        // makes any extracted .so/.dex files mode 0400 (read-only) upon creation while the
        // creating FileOutputStream still writes them cleanly.
        var previousMask = -1
        if (!isolated) {
            runCatching {
                app.cacheDir
                app.filesDir
                app.codeCacheDir
                previousMask = android.system.Os.umask(0b010_111_111)
            }
        }
        try {
            method.invoke(null,app)
        } catch (e: InvocationTargetException) {
            val cause = e.targetException
            if (cause is VirtualMachineError || cause is ThreadDeath) throw cause
            initFault = classify(e)
        } catch (e: LinkageError) {
            initFault = classify(e)
        } finally {
            if (previousMask >= 0) runCatching { android.system.Os.umask(previousMask) }
        }
    }

    fun close() {
        spiders.values.forEach { runCatching { it.close() } }
        spiders.clear()
        libraries?.close()
        libraries = null
        stableLibraries?.let { runCatching { it.deleteRecursively() } }
        stableLibraries = null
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
    private fun owns(loader: ClassLoader, type: Class<*>): Boolean =
        generateSequence(loader) { it.parent }.takeWhile { it is InMemoryDexClassLoader && it !== app.classLoader }
            .any { it === type.classLoader }

    private fun classes(archive: ParcelFileDescriptor): ClassLoader {
        val parts = sortedMapOf<Int,ByteBuffer>()
        val assets = mutableMapOf<String,ByteArray>()
        var left = 96 * 1024 * 1024
        val rawBytes = ParcelFileDescriptor.AutoCloseInputStream(archive).use { it.bounded(DirectoryHost.MAX_JAR) }
        val offset = DirectoryPackage.zipOffset(rawBytes)
        require(offset >= 0)
        ZipInputStream(ByteArrayInputStream(rawBytes, offset, rawBytes.size - offset)).use { zip ->
            var count = 0
            while (true) {
                val entry = zip.nextEntry ?: break
                val path = entry.name
                require(++count <= 4096 && path.length <= 512 && !path.startsWith('/') && ".." !in path.split('/') && '\\' !in path)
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
        val parent = if (assets.isEmpty()) app.classLoader else Resources(app.classLoader,assets)
        val native = DirectoryLibraries.matching(assets,System.getProperty("os.arch").orEmpty(),android.os.Process.is64Bit(),loadableOnly = true)
        if (native.isNotEmpty()) {
            val stamp = assets.entries.sortedBy { it.key }.joinToString("|") { it.key + ":" + it.value.size }.sha256().take(16)
            if (!isolated) {
                val base = runCatching { File(baseContext.codeCacheDir, "catalog-native") }.getOrNull()
                    ?: runCatching { File(baseContext.cacheDir, "catalog-native") }.getOrNull()
                if (base != null && Build.VERSION.SDK_INT >= 29) {
                    val zipFile = DirectoryLibraries.prepareFile(assets, base, stamp)
                    if (zipFile != null) {
                        stableLibraries = zipFile
                        return InMemoryDexClassLoader(parts.values.toTypedArray(), "${zipFile.absolutePath}!/lib", parent)
                    } else initFault = DirectoryFault.NATIVE
                } else if (base != null) {
                    val extracted = DirectoryLibraries.extract(assets, File(base, "dir-$stamp"))
                    if (extracted != null) {
                        stableLibraries = extracted
                        DirectoryLibraries.preload(extracted)
                    } else initFault = DirectoryFault.NATIVE
                }
            } else if (Build.VERSION.SDK_INT >= 30) {
                libraries = try { DirectoryLibraries.prepare(assets) }
                catch (_: Exception) { initFault = DirectoryFault.NATIVE; null }
                libraries?.let { archive ->
                    return InMemoryDexClassLoader(parts.values.toTypedArray(),"/proc/self/fd/${archive.fd}!/lib",parent)
                }
            }
        }
        return if (Build.VERSION.SDK_INT >= 27) InMemoryDexClassLoader(parts.values.toTypedArray(),parent)
            else parts.values.fold(parent) { loader, data -> InMemoryDexClassLoader(data,loader) }
    }

    private class Resources(parent: ClassLoader, private val files: Map<String,ByteArray>) : ClassLoader(parent) {
        override fun getResourceAsStream(name: String): InputStream? {
            val bytes = files[name.trimStart('/')] ?: return super.getResourceAsStream(name)
            return ByteArrayInputStream(bytes)
        }
        override fun findResource(name: String): URL? {
            val bytes = files[name.trimStart('/')] ?: return null
            return URL(null,"memory:/directory/$name",object : URLStreamHandler() {
                override fun openConnection(u: URL) = object : URLConnection(u) {
                    override fun connect() { connected = true }
                    override fun getInputStream(): InputStream = ByteArrayInputStream(bytes)
                    override fun getContentLength(): Int = bytes.size
                }
            })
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
