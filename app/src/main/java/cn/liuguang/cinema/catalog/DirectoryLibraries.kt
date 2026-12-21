package cn.liuguang.cinema.catalog

import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.Os
import android.system.OsConstants
import androidx.annotation.RequiresApi
import java.io.File
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import cn.liuguang.cinema.data.hex
import cn.liuguang.cinema.data.sha256
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Android's class loader looks for uncompressed, 16 KiB-aligned libraries.
 * Only the dedicated native helper process uses private on-disk loader images. */
internal object DirectoryLibraries {
    private val anySo = Regex("""[\p{L}\p{N}_.+-]{1,120}\.so(?:\.[0-9]{1,4}){0,3}""", RegexOption.IGNORE_CASE)
    private val loadableLib = Regex("""lib[\p{L}\p{N}_.+-]{1,90}\.so""")
    private val conventionalRoots = setOf("lib","assets","jni","jniLibs")
    private val packagedNativeRoots = setOf("lib","jni","jniLibs")
    // Exclude already-extracted/foreign native binaries from in-memory classpath
    // resources while preserving assets/ entries spiders may open via getResourceAsStream.
    internal fun isPackagedNativeEntry(path: String): Boolean =
        path.substringBefore('/') in packagedNativeRoots && libraryName(path) != null
    // Check only a bounded leaf for the name. ZIPs often contain unrelated
    // resources and deeply nested folders. Never turn a ZIP path into a disk path.
    private fun libraryName(path: String, loadableOnly: Boolean = false): String? {
        if (path.length !in 4..512 || path.startsWith('/') || '\\' in path || path.any(Char::isISOControl)) return null
        val leaf = path.substringAfterLast('/')
        if (!anySo.matches(leaf) || leaf.toByteArray().size > 255) return null
        if (loadableOnly && (path.substringBefore('/') !in conventionalRoots || !loadableLib.matches(leaf))) return null
        if ('/' in path && path.split('/').any { it.isEmpty() || it == ".." || it == "." }) return null
        return leaf
    }
    private fun machine(bytes: ByteArray): Int {
        if (bytes.size < 64 || bytes[0].toInt() != 127 || bytes[1].toInt() != 69 ||
            bytes[2].toInt() != 76 || bytes[3].toInt() != 70 || bytes[5].toInt() != 1 ||
            bytes[16].toInt() != 3 || bytes[17].toInt() != 0 || bytes[19].toInt() != 0) return -1
        return bytes[18].toInt() and 255
    }
    fun machines(assets: Map<String,ByteArray>): Set<Int> = assets.filterKeys { libraryName(it) != null }
        .values.map(::machine).filter { it >= 0 }.toSet()

    fun failure(error: UnsatisfiedLinkError, conflicts: Set<String> = emptySet(),
                foreign: Set<String> = emptySet(), malformed: Set<String> = emptySet()): DirectoryFault {
        val message = error.message.orEmpty().lowercase()
        // Look only at complete leaf names inside the process. Never pass a
        // native exception's text, file path or executable name over Binder.
        val names = if (conflicts.isEmpty() && foreign.isEmpty() && malformed.isEmpty()) emptySet() else
            error.message.orEmpty().take(8192).split(Regex("""[^\p{L}\p{N}_.+-]+""")).toSet()
        return when {
            "already loaded" in message || "already opened" in message -> DirectoryFault.NATIVE_CONFLICT
            "wrong elf" in message || "is 32-bit" in message || "is 64-bit" in message || "unexpected e_machine" in message -> DirectoryFault.NATIVE_ABI
            "not accessible" in message || "namespace" in message && "not permitted" in message -> DirectoryFault.NATIVE_NAMESPACE
            "no implementation found" in message || "jni_onload" in message -> DirectoryFault.NATIVE_JNI
            names.any { it in conflicts } -> DirectoryFault.NATIVE_VERSION
            names.any { it in foreign } -> DirectoryFault.NATIVE_ABI
            names.any { it in malformed } -> DirectoryFault.NATIVE_FORMAT
            "cannot locate symbol" in message || "needed by" in message -> DirectoryFault.NATIVE_DEPENDENCY
            "couldn't find" in message || "not found" in message || "no such file" in message -> DirectoryFault.NATIVE_MISSING
            "bad elf" in message || "invalid elf" in message || "alignment" in message || "load segment" in message -> DirectoryFault.NATIVE_FORMAT
            else -> DirectoryFault.NATIVE
        }
    }

    fun hasNativeEntries(archive: File): Boolean = runCatching {
        ZipFile(archive).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val name = entries.nextElement().name
                if (libraryName(name) != null) return@use true
            }
            false
        }
    }.getOrDefault(false)

    fun processArchitecture(): String =
        (if (Process.is64Bit()) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS).firstOrNull().orEmpty()

    private fun targetMachine(arch: String) = when (arch) {
        "aarch64", "arm64", "arm64-v8a" -> 183
        "armv7l", "arm", "armeabi-v7a", "armv8l" -> 40
        "x86_64", "amd64" -> 62
        "x86", "i386", "i686" -> 3
        "riscv64" -> 243
        else -> -1
    }

    fun canonicalAbi(arch: String): String = when (targetMachine(arch)) {
        183 -> "arm64-v8a"
        40 -> "armeabi-v7a"
        62 -> "x86_64"
        3 -> "x86"
        243 -> "riscv64"
        else -> ""
    }

    fun hasCompatible(assets: Map<String,ByteArray>, arch: String, wide: Boolean): Boolean {
        val target = targetMachine(arch)
        return target >= 0 && assets.any { (path,data) -> libraryName(path) != null && machine(data) == target &&
            data[4].toInt() == (if (wide) 2 else 1) }
    }

    class Selection(val files: Map<String,ByteArray>, val conflicts: Set<String>, val foreign: Set<String>,
                    val malformed: Set<String>)

    /** A canonical APK library wins over an archived backup of the same name.
     * Never choose by ZIP order when two equally specific versions disagree. */
    fun select(assets: Map<String,ByteArray>, arch: String, wide: Boolean, loadableOnly: Boolean = false): Selection {
        val target = targetMachine(arch)
        val abi = canonicalAbi(arch)
        val candidates = linkedMapOf<String,ByteArray>()
        val ambiguous = mutableSetOf<String>()
        val foreign = mutableSetOf<String>()
        val malformed = mutableSetOf<String>()
        val ranking = mutableMapOf<String,Int>()
        for ((path,data) in assets) {
            val name = libraryName(path,loadableOnly) ?: continue
            val actual = machine(data)
            if (actual < 0) {
                malformed.add(name)
                continue
            }
            if (actual != target || data[4].toInt() != (if (wide) 2 else 1)) {
                foreign.add(name)
                continue
            }
            val rank = when (path) {
                "lib/$abi/$name" -> 3
                "jni/$abi/$name", "jniLibs/$abi/$name" -> 2
                "assets/$abi/$name", "assets/lib/$abi/$name" -> 1
                else -> 0
            }
            val prior = ranking[name] ?: -1
            if (rank > prior) {
                ranking[name] = rank
                candidates[name] = data
                ambiguous.remove(name)
            } else if (rank == prior && !candidates.getValue(name).contentEquals(data)) ambiguous.add(name)
        }
        foreign.removeAll(candidates.keys)
        malformed.removeAll(candidates.keys)
        malformed.removeAll(foreign)
        candidates.keys.removeAll(ambiguous)
        return Selection(candidates,ambiguous,foreign,malformed)
    }

    fun matching(assets: Map<String,ByteArray>, arch: String, wide: Boolean, loadableOnly: Boolean = false) =
        select(assets,arch,wide,loadableOnly).files

    /** A loader can be evicted and rebuilt while its service connection stays
     * alive. ART may retain the old mapping after the file has been unlinked. */
    fun imageId() = "catalog" + java.util.UUID.randomUUID().toString().replace("-", "")
    private val imageName = Regex("catalog[0-9a-f]{32}")
    private val cachedZipName = Regex("""libs-([0-9a-f]{64})\.zip""")
    private val sessionZipName = Regex("""session-catalog[0-9a-f]{32}-libs-[0-9a-f]{64}\.zip""")
    private val legacyName = Regex("session-catalog[0-9a-f]{32}")
    private val dexName = Regex("""classes(?:[2-9]|1[0-2])?\.dex""")
    private val openedRoots = hashSetOf<String>()

    // POSIX unlinks read-only images directly. On a Windows JVM the DOS
    // attribute and transient open handles can block cleanup even after close.
    // Never make an Android image writable or follow a replaced symbolic link.
    private fun removeOwned(file: File) {
        if (File.separatorChar != '\\') {
            file.delete()
            return
        }
        val path = file.toPath()
        // Windows can accept a deletion but keep the entry in the directory
        // until an outstanding handle closes. Once accepted, only observe it:
        // never delete a new file that a concurrent writer put at that path.
        var pending = false
        repeat(6) { retry ->
            if (!pending) {
                if (Files.isSymbolicLink(path)) return
                if (file.isFile) runCatching {
                    Files.setAttribute(path,"dos:readonly",false,java.nio.file.LinkOption.NOFOLLOW_LINKS)
                }
                pending = file.delete()
            }
            if (file.parentFile?.list()?.contains(file.name) == false) return
            if (retry < 5) try {
                Thread.sleep(20L shl retry)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
    }

    // Only the dedicated :directory_native process uses these images. Remove
    // leftovers from a previous process once, before creating the first image.
    @Synchronized fun openRoot(root: File) {
        require(!Files.isSymbolicLink(root.toPath()))
        if (!openedRoots.add(root.absolutePath)) return
        root.listFiles()?.forEach { file ->
            if (Files.isSymbolicLink(file.toPath())) return@forEach
            when {
                file.isFile && sessionZipName.matches(file.name) -> removeOwned(file)
                file.isDirectory && legacyName.matches(file.name) -> disposeLegacy(file)
            }
        }
    }

    // Native ownership needs a separate loader image; app SELinux policies can deny hard links.
    fun forSession(archive: File, session: String): File {
        require(imageName.matches(session) && archive.isFile && !Files.isSymbolicLink(archive.toPath()) &&
            !Files.isSymbolicLink(archive.absoluteFile.parentFile!!.toPath()))
        val content = requireNotNull(cachedZipName.matchEntire(archive.name)).groupValues[1]
        val alias = File(archive.parentFile,"session-$session-${archive.name}")
        require(!Files.isSymbolicLink(alias.toPath()))
        if (!alias.isFile || digest(alias).hex() != content) publish(alias) { out ->
            val hash = MessageDigest.getInstance("SHA-256")
            archive.inputStream().use { input ->
                java.security.DigestInputStream(input,hash).copyTo(out,64 * 1024)
            }
            check(hash.digest().hex() == content)
        }
        check(alias.setReadOnly())
        return alias
    }

    /** API 26-28 fallback: keep matching libraries in a private read-only directory. */
    fun extract(assets: Map<String,ByteArray>, directory: File): File? {
        val files = matching(assets,processArchitecture(),Process.is64Bit(),loadableOnly = true)
        return extractFiles(files, directory)
    }

    // A new version can keep every name and byte count. Native code mapped by a
    // previous session must never be modified in place, even on API 26–28.
    fun cacheId(files: Map<String,ByteArray>): String =
        files.entries.sortedBy { it.key }.joinToString("\n") { it.key + ":" + it.value.sha256() }.sha256()

    private fun safeNames(files: Map<String,ByteArray>) = files.isNotEmpty() &&
        files.keys.all { libraryName(it) == it }

    private fun safeDirectory(directory: File): Boolean {
        val path = directory.absoluteFile.toPath()
        if (Files.isSymbolicLink(path) || path.parent?.let { Files.isSymbolicLink(it) } == true) return false
        return directory.isDirectory || directory.mkdirs() || directory.isDirectory
    }

    private fun publish(target: File, write: (OutputStream) -> Unit) {
        require(!Files.isSymbolicLink(target.toPath()))
        val temp = File.createTempFile("libs-", ".tmp", target.parentFile)
        var published = false
        try {
            FileOutputStream(temp).use { out ->
                check(temp.setReadOnly())
                write(out)
            }
            Files.move(temp.toPath(),target.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
            published = true
        } finally {
            if (!published) removeOwned(temp)
        }
    }

    private fun digest(target: File): ByteArray {
        val hash = MessageDigest.getInstance("SHA-256")
        target.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                hash.update(buffer,0,read)
            }
        }
        return hash.digest()
    }

    private fun matches(target: File, size: Long, expected: ByteArray): Boolean =
        target.isFile && target.length() == size && !Files.isSymbolicLink(target.toPath()) && digest(target).contentEquals(expected)

    fun extractFiles(files: Map<String,ByteArray>, directory: File): File? {
        if (!safeNames(files) || !safeDirectory(directory)) return null
        return try {
            for ((name,data) in files) {
                val target = File(directory,name)
                if (!matches(target,data.size.toLong(), MessageDigest.getInstance("SHA-256").digest(data)))
                    publish(target) { it.write(data) }
                check(target.setReadOnly())
            }
            directory
        } catch (_: Exception) { null }
    }

    /** Releases matching-ABI .so entries whose names do not start with lib, read-only on disk. */
    fun releaseExtras(assets: Map<String,ByteArray>, arch: String, wide: Boolean, directory: File): File? {
        val all = matching(assets, arch, wide, loadableOnly = false)
        val loadable = matching(assets, arch, wide, loadableOnly = true)
        val extras = all.filterKeys { it !in loadable }
        if (extras.isEmpty()) return null
        return extractFiles(extras, directory)
    }

    /** Used before a writable-DEX retry so previously extracted libraries stay read-only. */
    fun lockReadOnly(target: File?) {
        if (target == null || Files.isSymbolicLink(target.toPath()) || !target.exists()) return
        if (target.isDirectory) {
            target.listFiles()?.forEach { lockReadOnly(it) }
            return
        }
        runCatching { target.setWritable(false, false) }
    }

    /** API 26–28 has no library path constructor for InMemoryDexClassLoader.
     * A DexClassLoader must own both the DEX and libraries. Calling System.load
     * here would register JNI with the host and lose per-directory ownership. */
    fun legacyImage(base: File, files: Map<String,ByteArray>, dex: Map<Int,ByteBuffer>): File {
        require(safeNames(files) && 1 in dex && dex.keys.all { it in 1..12 })
        require(safeDirectory(base))
        val directory = File(base,"session-" + imageId())
        check(directory.mkdir())
        try {
            checkNotNull(extractFiles(files,directory))
            for ((index,buffer) in dex) {
                val target = File(directory,dexFileName(index))
                val copy = buffer.asReadOnlyBuffer()
                publish(target) { output ->
                    val bytes = ByteArray(64 * 1024)
                    while (copy.hasRemaining()) {
                        val length = minOf(copy.remaining(),bytes.size)
                        copy.get(bytes,0,length)
                        output.write(bytes,0,length)
                    }
                }
            }
            return directory
        } catch (error: Throwable) {
            disposeLegacy(directory)
            throw error
        }
    }

    fun dexFileName(index: Int) = if (index == 1) "classes.dex" else "classes$index.dex"

    fun disposeLegacy(directory: File) {
        if (!legacyName.matches(directory.name) || Files.isSymbolicLink(directory.toPath())) return
        directory.listFiles()?.forEach { file ->
            if (!Files.isSymbolicLink(file.toPath()) && file.isFile &&
                (dexName.matches(file.name) || anySo.matches(file.name))) removeOwned(file)
        }
        removeOwned(directory)
    }

    private class CountingStream(out: OutputStream) : FilterOutputStream(out) {
        var written = 0L
            private set
        override fun write(b: Int) { out.write(b); written++ }
        override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); written += len }
    }

    private fun writeAlignedZip(files: Map<String,ByteArray>, target: OutputStream) {
        val counting = CountingStream(target)
        ZipOutputStream(counting).use { zip ->
            for ((name,data) in files) {
                val path = "lib/$name"
                val offset = counting.written
                val rem = ((offset + 30L + path.toByteArray(Charsets.UTF_8).size) % 16384L).toInt()
                var pad = (16384 - rem) % 16384
                if (pad in 1..5) pad += 16384
                val entry = ZipEntry(path).apply {
                    method = ZipEntry.STORED
                    size = data.size.toLong()
                    compressedSize = size
                    crc = CRC32().apply { update(data) }.value
                    time = 1_600_000_000_000L
                    if (pad > 0) extra = ByteArray(pad).also {
                        it[0] = 0x35; it[1] = 0xd9.toByte()
                        it[2] = (pad - 4).toByte(); it[3] = ((pad - 4) ushr 8).toByte()
                        it[5] = 64
                    }
                }
                zip.putNextEntry(entry)
                check(counting.written % 16384L == 0L)
                zip.write(data)
                zip.closeEntry()
            }
        }
    }

    /** Creates an immutable, 16 KiB-aligned STORED ZIP for Android 10-17 InMemoryDexClassLoader. */
    fun prepareFile(assets: Map<String,ByteArray>, directory: File, matched: Boolean = false): File? {
        val files = if (matched) assets else matching(assets,processArchitecture(),Process.is64Bit(),loadableOnly = true)
        if (!safeNames(files) || !safeDirectory(directory)) return null
        return try {
            // Hash the exact bytes the loader sees, including ZIP headers, padding,
            // entry order and central directory. Do not materialize a second ZIP in RAM.
            val ordered = files.toSortedMap()
            val hash = MessageDigest.getInstance("SHA-256")
            val sink = CountingStream(object : OutputStream() {
                override fun write(b: Int) = hash.update(b.toByte())
                override fun write(b: ByteArray, off: Int, len: Int) = hash.update(b,off,len)
            })
            writeAlignedZip(ordered,sink)
            val digest = hash.digest()
            val dest = File(directory,"libs-${digest.hex()}.zip")
            if (!matches(dest,sink.written,digest)) publish(dest) { writeAlignedZip(ordered,it) }
            check(dest.setReadOnly())
            dest
        } catch (_: Exception) { null }
    }

    @RequiresApi(30)
    fun prepare(assets: Map<String,ByteArray>, matched: Boolean = false): ParcelFileDescriptor? {
        val files = if (matched) assets else matching(assets,processArchitecture(),Process.is64Bit(),loadableOnly = true)
        if (!safeNames(files)) return null
        val memory = Os.memfd_create("catalog-libs",OsConstants.MFD_CLOEXEC)
        try {
            ParcelFileDescriptor.dup(memory).use { writer ->
                writeAlignedZip(files, ParcelFileDescriptor.AutoCloseOutputStream(writer))
            }
            runCatching { Os.fchmod(memory,256) }
            Os.lseek(memory,0L,OsConstants.SEEK_SET)
            return ParcelFileDescriptor.dup(memory)
        } finally { Os.close(memory) }
    }
}
