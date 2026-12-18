package cn.liuguang.cinema.catalog

import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.Os
import android.system.OsConstants
import androidx.annotation.RequiresApi
import java.io.File
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Android's class loader looks for uncompressed, 16 KiB-aligned libraries.
 * Pure-Java archives stay in isolatedProcess; reviewed archives that ship a
 * matching ABI .so run in a dedicated child process backed by a read-only ZIP. */
internal object DirectoryLibraries {
    private val anySo = Regex("""(?:(?:lib|assets|jni|raw)/)?(?:[A-Za-z0-9_.-]+/)*([A-Za-z0-9_.+-]{1,120}\.so)""", RegexOption.IGNORE_CASE)
    private val loadableLib = Regex("""(?:lib|assets|jni)/(?:[A-Za-z0-9_.-]+/)*(lib[A-Za-z0-9_.+-]{1,90}\.so)""")
    private fun machine(bytes: ByteArray): Int {
        if (bytes.size < 64 || bytes[0].toInt() != 127 || bytes[1].toInt() != 69 ||
            bytes[2].toInt() != 76 || bytes[3].toInt() != 70 || bytes[5].toInt() != 1 ||
            bytes[16].toInt() != 3 || bytes[17].toInt() != 0 || bytes[19].toInt() != 0) return -1
        return bytes[18].toInt() and 255
    }
    fun hasNativeEntries(archive: File): Boolean = runCatching {
        ZipFile(archive).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val name = entries.nextElement().name
                if (anySo.matches(name)) return@use true
            }
            false
        }
    }.getOrDefault(false)

    fun matching(assets: Map<String,ByteArray>, arch: String, wide: Boolean, loadableOnly: Boolean = false): Map<String,ByteArray> {
        val target = when (arch) {
            "aarch64", "arm64", "arm64-v8a" -> 183
            "armv7l", "arm", "armeabi-v7a", "armv8l" -> 40
            "x86_64", "amd64" -> 62
            "x86", "i386", "i686" -> 3
            else -> return emptyMap()
        }
        val matcher = if (loadableOnly) loadableLib else anySo
        val candidates = linkedMapOf<String,ByteArray>()
        val ambiguous = mutableSetOf<String>()
        for ((path,data) in assets) {
            val name = matcher.matchEntire(path)?.groupValues?.get(1) ?: continue
            if (machine(data) != target || data[4].toInt() != (if (wide) 2 else 1)) continue
            if (candidates.put(name,data)?.contentEquals(data) == false) ambiguous.add(name)
        }
        candidates.keys.removeAll(ambiguous)
        return candidates
    }

    /** API 26-28 fallback: keep matching libraries in a private read-only directory. */
    fun extract(assets: Map<String,ByteArray>, directory: File): File? {
        val files = matching(assets,System.getProperty("os.arch").orEmpty(),Process.is64Bit(),loadableOnly = true)
        return extractFiles(files, directory)
    }

    fun extractFiles(files: Map<String,ByteArray>, directory: File): File? {
        if (files.isEmpty() || !directory.exists() && !directory.mkdirs()) return null
        return try {
            for ((name,data) in files) {
                val target = File(directory,name)
                if (!target.isFile || target.length() != data.size.toLong() ||
                    !target.readBytes().contentEquals(data)) {
                    if (target.exists()) target.setWritable(true,true)
                    target.writeBytes(data)
                }
                target.setReadOnly()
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
        if (target == null || !target.exists()) return
        if (target.isDirectory) {
            target.listFiles()?.forEach { lockReadOnly(it) }
        }
        runCatching { target.setWritable(false, false) }
    }

    fun preload(directory: File) {
        val files = directory.listFiles()?.filter { it.isFile && it.name.startsWith("lib") && it.name.endsWith(".so") }
            ?: return
        for (file in files.sortedBy { it.name }) runCatching { System.load(file.absolutePath) }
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
    fun prepareFile(assets: Map<String,ByteArray>, directory: File, stamp: String, matched: Boolean = false): File? {
        val files = if (matched) assets else matching(assets,System.getProperty("os.arch").orEmpty(),Process.is64Bit(),loadableOnly = true)
        if (files.isEmpty()) return null
        if (!directory.exists() && !directory.mkdirs()) return null
        val dest = File(directory,"libs-$stamp.zip")
        if (dest.isFile && dest.length() > 64L) {
            dest.setReadOnly()
            return dest
        }
        val temp = File.createTempFile("libs-", ".tmp", directory)
        return try {
            FileOutputStream(temp).use { writeAlignedZip(files, it) }
            temp.setReadOnly()
            if (dest.exists()) dest.delete()
            if (!temp.renameTo(dest)) {
                temp.delete()
                return if (dest.isFile) dest else null
            }
            dest.setReadOnly()
            dest
        } catch (_: Exception) {
            temp.delete()
            null
        }
    }

    @RequiresApi(30)
    fun prepare(assets: Map<String,ByteArray>, matched: Boolean = false): ParcelFileDescriptor? {
        val files = if (matched) assets else matching(assets,System.getProperty("os.arch").orEmpty(),Process.is64Bit(),loadableOnly = true)
        if (files.isEmpty()) return null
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
