package cn.liuguang.cinema.data

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.URI
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.nio.file.Files
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipFile

/** Managed storage and safe normalization for imported local TVBox packages (ZIP archives & SAF folders).
 * Never grants remote configurations access to disk paths, symlinks, or sibling packages. */
internal object LocalRepositoryStorage {
    const val MAX_PACKAGE_BYTES = 256L * 1024 * 1024
    const val MAX_FILES = 4096
    const val MAX_SINGLE_FILE = 64L * 1024 * 1024
    const val MAX_DEPTH = 16

    internal data class StagedPackage(
        val packId: String,
        val packDir: File,
        val configFile: File,
        val configUri: String,
        val label: String
    )

    private val allowedExtensions = setOf(
        "json", "txt", "conf", "js", "mjs", "py", "jar",
        "png", "jpg", "jpeg", "webp", "gif", "ico",
        "m3u", "m3u8", "xml", "md", "php", "gz",
        "bin", "dat", "db", "so", "dex", "pem", "crt"
    )
    private val configExtensions = setOf("json", "txt", "conf", "m3u", "m3u8", "gz")
    private val bareRelativeExtensions = setOf(
        "jar", "js", "mjs", "py", "json", "txt", "conf", "m3u", "m3u8", "xml", "gz"
    )
    private val preferredEntries = listOf(
        "config.json", "api.json", "tvbox.json", "box.json", "index.json",
        "0.json", "m.json", "dc.json", "duo.json", "fty.json", "pg.json", "ok.json"
    )
    private val packIdPattern = Regex("[a-f0-9]{32}")
    private val extAddressKeys = setOf(
        "site", "sites", "siteurl", "siteurls", "site_url", "site_urls",
        "apidomain", "host", "hosts", "url", "urls", "baseurl", "homeurl",
        "endpoint", "jar", "spider", "js", "py", "config", "rule", "rules", "ext", "file"
    )

    @Volatile private var appRoot: File? = null
    @Volatile internal var testRoot: File? = null

    fun init(context: Context) {
        val dir = File(context.noBackupFilesDir, "local-repos")
        if (!dir.exists()) dir.mkdirs()
        appRoot = dir
    }

    private fun rootDir(): File? = (testRoot ?: appRoot)?.also {
        if (!it.exists()) it.mkdirs()
    }

    private fun canonicalRoot(): File? = runCatching { rootDir()?.canonicalFile }.getOrNull()

    private fun hasSymlinkUpTo(file: File, stopAt: File): Boolean {
        var current: File? = file.absoluteFile
        val stopPath = stopAt.canonicalPath
        var guard = 0
        while (current != null && guard++ < 64) {
            if (Files.isSymbolicLink(current.toPath())) return true
            val curCanonical = runCatching { current.canonicalPath }.getOrNull() ?: return true
            if (curCanonical == stopPath) return false
            current = current.parentFile
        }
        return true
    }

    private fun fileFromUri(address: String): File? {
        if (!address.startsWith("file:", ignoreCase = true)) return null
        val uri = runCatching { URI(address) }.getOrNull() ?: return null
        if (!uri.scheme.equals("file", ignoreCase = true)) return null
        if (!uri.rawAuthority.isNullOrEmpty() || uri.rawQuery != null || uri.rawFragment != null) return null
        val rawPath = uri.path ?: return null
        if (rawPath.isEmpty() || '\u0000' in rawPath || rawPath.split('/').any { it == ".." }) return null
        return runCatching { File(uri) }.getOrNull()
    }

    fun isManagedFile(address: String): Boolean {
        val root = canonicalRoot() ?: return false
        val file = fileFromUri(address) ?: return false
        val canonical = runCatching { file.canonicalFile }.getOrNull() ?: return false
        val prefix = root.path.trimEnd(File.separatorChar) + File.separatorChar
        if (!canonical.path.startsWith(prefix)) return false
        if (hasSymlinkUpTo(file, root)) return false
        return canonical.isFile
    }

    fun packageId(address: String): String? {
        val root = canonicalRoot() ?: return null
        val file = fileFromUri(address) ?: return null
        val canonical = runCatching { file.canonicalFile }.getOrNull() ?: return null
        val prefix = root.path.trimEnd(File.separatorChar) + File.separatorChar
        if (!canonical.path.startsWith(prefix)) return null
        val rel = canonical.path.removePrefix(prefix)
        val first = rel.substringBefore(File.separatorChar)
        return first.takeIf(packIdPattern::matches)
    }

    fun packageDir(address: String): File? {
        val root = canonicalRoot() ?: return null
        val id = packageId(address) ?: return null
        val dir = File(root, id)
        return dir.takeIf { it.isDirectory && !Files.isSymbolicLink(it.toPath()) }
    }

    fun samePackage(origin: String, target: String): Boolean {
        val a = packageId(origin) ?: return false
        val b = packageId(target) ?: return false
        return a == b && isManagedFile(origin) && isManagedFile(target)
    }

    fun isManagedForSite(site: Site, address: String): Boolean =
        !site.fromPeer && site.repositoryBase.isNotBlank() && samePackage(site.repositoryBase, address)

    fun readBytes(address: String, limit: Int): ByteArray {
        if (!isManagedFile(address)) throw UserProblem("本地资源不在已导入的仓库目录内")
        val file = fileFromUri(address) ?: throw UserProblem("本地资源路径无效")
        if (file.length() > limit.toLong()) throw UserProblem("本地资源超过允许大小")
        return file.inputStream().use { it.bounded(limit) }
    }

    fun resolveRelative(baseUri: String, raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val file = fileFromUri(baseUri) ?: return trimmed
        val packRoot = packageDir(baseUri) ?: return trimmed
        return resolveLocalAlias(trimmed, file, packRoot)
    }

    fun prune(activeOrigins: Collection<String>) {
        val root = rootDir() ?: return
        val keep = activeOrigins.mapNotNullTo(HashSet()) { packageId(it) }
        val children = root.listFiles() ?: return
        for (child in children) {
            if (!child.isDirectory || Files.isSymbolicLink(child.toPath())) continue
            if (packIdPattern.matches(child.name) && child.name !in keep) {
                deletePackage(child)
            }
        }
    }

    fun deletePackage(dir: File) {
        if (!dir.exists() && !Files.isSymbolicLink(dir.toPath())) return
        if (Files.isSymbolicLink(dir.toPath())) {
            dir.delete()
            return
        }
        if (dir.isDirectory) {
            dir.listFiles()?.forEach { deletePackage(it) }
        }
        dir.setWritable(true, true)
        dir.delete()
    }

    private fun isJunkPath(relative: String): Boolean {
        val parts = relative.split('/').filter { it.isNotEmpty() }
        if (parts.isEmpty()) return true
        if (parts.any { it.equals("__MACOSX", true) || it.equals(".git", true) }) return true
        val leaf = parts.last().lowercase(Locale.ROOT)
        return leaf == ".ds_store" || leaf == "thumbs.db" || leaf == "desktop.ini"
    }

    private fun extensionOf(name: String): String =
        name.substringAfterLast('/', name).substringAfterLast('.', "").lowercase(Locale.ROOT)

    private fun newPackageDir(): Pair<String, File> {
        val root = rootDir() ?: throw UserProblem("本地仓库存储不可用")
        val id = UUID.randomUUID().toString().replace("-", "")
        val dir = File(root, id)
        if (!dir.mkdirs()) throw UserProblem("无法创建本地仓库目录")
        return id to dir
    }

    private fun validateRelativeEntry(raw: String): String {
        val normalized = raw.replace('\\', '/')
        if (normalized.startsWith('/') || ':' in normalized || '\u0000' in normalized)
            throw UserProblem("本地仓库包含非法路径：$raw")
        val parts = normalized.split('/').filter { it.isNotEmpty() }
        if (parts.size > MAX_DEPTH || parts.any { it == ".." || it == "." })
            throw UserProblem("本地仓库包含越界或过深路径：$raw")
        return parts.joinToString("/")
    }

    /** Inspect central directory records to reject POSIX symlinks (mode 0xA000). */
    internal fun hasSymlinkEntry(zipFile: File): Boolean {
        val size = zipFile.length()
        if (size < 22) return false
        java.io.RandomAccessFile(zipFile, "r").use { raf ->
            val searchLen = minOf(size, 65_557L).toInt()
            val tail = ByteArray(searchLen)
            raf.seek(size - searchLen)
            raf.readFully(tail)
            var eocd = -1
            for (i in searchLen - 22 downTo 0) {
                if (tail[i] == 0x50.toByte() && tail[i + 1] == 0x4b.toByte() &&
                    tail[i + 2] == 0x05.toByte() && tail[i + 3] == 0x06.toByte()) {
                    eocd = i
                    break
                }
            }
            if (eocd < 0) return false
            val eocdBuf = ByteBuffer.wrap(tail, eocd, 22).slice().order(ByteOrder.LITTLE_ENDIAN)
            val totalEntries = eocdBuf.getShort(10).toInt() and 0xFFFF
            val cdSize = eocdBuf.getInt(12).toLong() and 0xFFFFFFFFL
            val cdOffset = eocdBuf.getInt(16).toLong() and 0xFFFFFFFFL
            if (cdOffset + cdSize > size || cdSize > 16L * 1024 * 1024 || totalEntries > 16_384) return false
            val cd = ByteArray(cdSize.toInt())
            raf.seek(cdOffset)
            raf.readFully(cd)
            val buf = ByteBuffer.wrap(cd).order(ByteOrder.LITTLE_ENDIAN)
            var pos = 0
            var parsed = 0
            while (pos + 46 <= cd.size && parsed < totalEntries) {
                if (buf.getInt(pos) != 0x02014b50) break
                val extAttr = buf.getInt(pos + 38)
                val unixMode = (extAttr ushr 16) and 0xF000
                if (unixMode == 0xA000) return true
                val nameLen = buf.getShort(pos + 28).toInt() and 0xFFFF
                val extraLen = buf.getShort(pos + 30).toInt() and 0xFFFF
                val commentLen = buf.getShort(pos + 32).toInt() and 0xFFFF
                pos += 46 + nameLen + extraLen + commentLen
                parsed++
            }
        }
        return false
    }

    internal fun stageZipFile(zipFile: File, displayName: String = ""): StagedPackage {
        if (!zipFile.isFile || zipFile.length() > MAX_PACKAGE_BYTES)
            throw UserProblem("请选择不超过 256 MiB 的本地仓库 ZIP 包")
        if (hasSymlinkEntry(zipFile))
            throw UserProblem("本地仓库包含符号链接，已拒绝导入")
        val (packId, packDir) = newPackageDir()
        try {
            extractZipWithFallback(zipFile, packDir)
            val label = displayName.substringBeforeLast('.').trim().take(80).ifBlank { "本地仓库" }
            return discoverEntry(packId, packDir, label)
        } catch (e: Throwable) {
            deletePackage(packDir)
            if (e is UserProblem) throw e
            throw UserProblem("本地仓库 ZIP 解压失败，请确认文件完整")
        }
    }

    fun stageZip(context: Context, input: InputStream, displayName: String = ""): StagedPackage {
        val temp = File.createTempFile("local-repo-", ".zip", context.cacheDir)
        try {
            var written = 0L
            FileOutputStream(temp).use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    written += n
                    if (written > MAX_PACKAGE_BYTES) throw UserProblem("请选择不超过 256 MiB 的本地仓库 ZIP 包")
                    out.write(buf, 0, n)
                }
            }
            return stageZipFile(temp, displayName)
        } finally {
            temp.delete()
        }
    }

    private fun extractZipWithFallback(zipFile: File, destDir: File) {
        val charsets = listOf(Charsets.UTF_8, Charset.forName("GB18030"))
        var lastError: Exception? = null
        for ((index, charset) in charsets.withIndex()) {
            try {
                // Clean partial extraction before retrying with GB18030.
                if (index > 0) destDir.listFiles()?.forEach(::deletePackage)
                extractZip(zipFile, destDir, charset)
                return
            } catch (e: UserProblem) {
                throw e
            } catch (e: IllegalArgumentException) {
                lastError = e
            } catch (e: java.util.zip.ZipException) {
                lastError = e
            } catch (e: java.io.IOException) {
                lastError = e
            }
        }
        throw lastError ?: UserProblem("无法读取本地仓库压缩包")
    }

    private fun extractZip(zipFile: File, destDir: File, charset: Charset) {
        val rootCanonical = destDir.canonicalFile
        val rootPrefix = rootCanonical.path.trimEnd(File.separatorChar) + File.separatorChar
        val seen = HashSet<String>()
        var fileCount = 0
        var totalBytes = 0L
        ZipFile(zipFile, charset).use { archive ->
            val entries = archive.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                val rawName = entry.name
                if (rawName.contains('\uFFFD')) throw IllegalArgumentException("Unmappable entry name")
                if (entry.isDirectory || rawName.endsWith('/') || rawName.endsWith('\\')) continue
                val rel = validateRelativeEntry(rawName)
                if (isJunkPath(rel)) continue
                val ext = extensionOf(rel)
                if (ext !in allowedExtensions) continue
                if (++fileCount > MAX_FILES) throw UserProblem("本地仓库文件数量超过上限（$MAX_FILES）")
                val target = File(rootCanonical, rel)
                val targetCanonical = target.canonicalFile
                if (!targetCanonical.path.startsWith(rootPrefix)) throw UserProblem("本地仓库包含越界路径")
                if (!seen.add(targetCanonical.path.lowercase(Locale.ROOT)))
                    throw UserProblem("本地仓库包含重复路径：$rel")
                if (entry.size > MAX_SINGLE_FILE) throw UserProblem("本地仓库包含超过 64 MiB 的单文件：$rel")
                target.parentFile?.let { parent ->
                    if (!parent.exists() && !parent.mkdirs()) throw UserProblem("无法创建子目录")
                    if (hasSymlinkUpTo(parent, rootCanonical)) throw UserProblem("本地仓库路径异常")
                }
                val buf = ByteArray(64 * 1024)
                var entryBytes = 0L
                archive.getInputStream(entry).use { input ->
                    FileOutputStream(target).use { output ->
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            entryBytes += n
                            totalBytes += n
                            if (entryBytes > MAX_SINGLE_FILE) throw UserProblem("本地仓库单文件解压超过 64 MiB")
                            if (totalBytes > MAX_PACKAGE_BYTES) throw UserProblem("本地仓库解压总体积超过 256 MiB")
                            output.write(buf, 0, n)
                        }
                    }
                }
            }
        }
        if (fileCount == 0) throw UserProblem("本地仓库压缩包中没有可用文件")
    }

    fun stageTree(context: Context, treeUri: Uri): StagedPackage {
        val resolver = context.contentResolver
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val displayName = rootDocId.substringAfterLast('/').substringAfterLast(':').trim()
            .take(80).ifBlank { "本地仓库" }
        val (packId, packDir) = newPackageDir()
        try {
            val rootCanonical = packDir.canonicalFile
            val rootPrefix = rootCanonical.path.trimEnd(File.separatorChar) + File.separatorChar
            data class Node(val docId: String, val relDir: String, val depth: Int)
            val queue = ArrayDeque<Node>()
            queue.add(Node(rootDocId, "", 0))
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE
            )
            var fileCount = 0
            var totalBytes = 0L
            val buf = ByteArray(64 * 1024)
            while (queue.isNotEmpty()) {
                val current = queue.removeFirst()
                val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, current.docId)
                resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val childId = cursor.getString(0) ?: continue
                        val name = (cursor.getString(1) ?: continue).trim()
                        val mime = cursor.getString(2).orEmpty()
                        val size = if (cursor.isNull(3)) -1L else cursor.getLong(3)
                        if (name.isEmpty() || name == "." || name == ".." || '/' in name || '\\' in name || ':' in name) continue
                        val rel = if (current.relDir.isEmpty()) name else "${current.relDir}/$name"
                        if (isJunkPath(rel)) continue
                        if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                            if (current.depth + 1 < MAX_DEPTH) queue.add(Node(childId, rel, current.depth + 1))
                            continue
                        }
                        if (extensionOf(rel) !in allowedExtensions) continue
                        if (++fileCount > MAX_FILES) throw UserProblem("本地仓库文件数量超过上限（$MAX_FILES）")
                        if (size > MAX_SINGLE_FILE) throw UserProblem("本地仓库包含超过 64 MiB 的单文件：$rel")
                        val target = File(rootCanonical, rel)
                        if (!target.canonicalFile.path.startsWith(rootPrefix)) continue
                        target.parentFile?.mkdirs()
                        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                        var entryBytes = 0L
                        resolver.openInputStream(docUri)?.use { input ->
                            FileOutputStream(target).use { output ->
                                while (true) {
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    entryBytes += n
                                    totalBytes += n
                                    if (entryBytes > MAX_SINGLE_FILE) throw UserProblem("本地仓库单文件超过 64 MiB")
                                    if (totalBytes > MAX_PACKAGE_BYTES) throw UserProblem("本地仓库总体积超过 256 MiB")
                                    output.write(buf, 0, n)
                                }
                            }
                        }
                    }
                }
            }
            if (fileCount == 0) throw UserProblem("所选文件夹中没有可用仓库文件")
            return discoverEntry(packId, packDir, displayName)
        } catch (e: Throwable) {
            deletePackage(packDir)
            if (e is UserProblem) throw e
            throw UserProblem("读取本地仓库文件夹失败，请重新授权")
        }
    }

    internal fun discoverEntry(packId: String, packDir: File, fallbackLabel: String): StagedPackage {
        val rootCanonical = packDir.canonicalFile
        val candidates = ArrayList<Pair<File, String>>()
        fun walk(dir: File, relPrefix: String, depth: Int) {
            if (depth > MAX_DEPTH || Files.isSymbolicLink(dir.toPath())) return
            val children = dir.listFiles() ?: return
            for (child in children) {
                if (Files.isSymbolicLink(child.toPath())) continue
                val rel = if (relPrefix.isEmpty()) child.name else "$relPrefix/${child.name}"
                if (child.isDirectory) {
                    walk(child, rel, depth + 1)
                } else if (child.isFile && extensionOf(child.name) in configExtensions) {
                    candidates += child to rel
                }
            }
        }
        walk(rootCanonical, "", 0)
        val sorted = candidates.sortedWith(
            compareBy<Pair<File, String>> { it.second.count { c -> c == '/' } }
                .thenBy { (_, rel) ->
                    val name = rel.substringAfterLast('/').lowercase(Locale.ROOT)
                    val idx = preferredEntries.indexOf(name)
                    if (idx >= 0) idx else preferredEntries.size
                }
                .thenBy { (_, rel) -> if (extensionOf(rel) == "json") 0 else 1 }
                .thenBy { (_, rel) -> rel.lowercase(Locale.ROOT) }
        )
        var liveFallback: StagedPackage? = null
        for ((file, _) in sorted) {
            if (file.length() !in 1L..RepositoryInput.LIMIT.toLong()) continue
            val uri = file.toURI().toASCIIString()
            val bytes = runCatching { file.inputStream().use { it.bounded(RepositoryInput.LIMIT) } }.getOrNull() ?: continue
            val text = runCatching { RepositoryTransport.content(bytes) }.getOrNull() ?: continue
            val doc = runCatching { RepositoryInput.document(text, uri) }.getOrNull() ?: continue
            val normalized = normalizeDocument(doc, file, rootCanonical)
            val hasSites = (normalized.optJSONArray("sites")?.length() ?: 0) > 0
            val hasChildren = RepositoryInput.collectionKeys.any { key ->
                (normalized.optJSONArray(key)?.length() ?: 0) > 0
            }
            if (hasSites || hasChildren) {
                val label = fallbackLabel.ifBlank { normalized.text("name").ifBlank { file.nameWithoutExtension } }
                return StagedPackage(packId, rootCanonical, file, uri, label.take(80))
            }
            val hasLives = (normalized.optJSONArray("lives")?.length() ?: 0) > 0
            if (liveFallback == null && (hasLives || LivePlaylist.isText(text))) {
                val label = fallbackLabel.ifBlank { file.nameWithoutExtension }
                liveFallback = StagedPackage(packId, rootCanonical, file, uri, label.take(80))
            }
        }
        return liveFallback ?: throw UserProblem("未在本地包中找到可用的点播配置、多仓列表或直播源")
    }

    internal fun resolveLocalAlias(raw: String, configFile: File, packRoot: File): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return raw
        val rootCanonical = runCatching { packRoot.canonicalFile }.getOrNull() ?: return raw
        val rootPrefix = rootCanonical.path.trimEnd(File.separatorChar) + File.separatorChar

        // Already a managed file URI inside this exact package.
        if (trimmed.startsWith("file://", true) && !trimmed.startsWith("file:///storage/", true) &&
            !trimmed.startsWith("file:///sdcard/", true)) {
            val baseOnly = trimmed.substringBefore(';').substringBefore('|')
            val existing = fileFromUri(baseOnly)
            if (existing != null) {
                val canon = runCatching { existing.canonicalFile }.getOrNull()
                if (canon != null && canon.path.startsWith(rootPrefix) && canon.isFile && !hasSymlinkUpTo(existing, rootCanonical)) {
                    return trimmed
                }
            }
        }

        val sepIndex = trimmed.indexOfFirst { it == ';' || it == '|' }
        val head = if (sepIndex >= 0) trimmed.substring(0, sepIndex).trim() else trimmed
        val suffix = if (sepIndex >= 0) trimmed.substring(sepIndex) else ""
        if (head.isEmpty()) return raw

        fun tryCandidate(base: File, rel: String): String? {
            val clean = rel.replace('\\', '/').trimStart('/')
            if (clean.isEmpty() || ':' in clean || '\u0000' in clean ||
                clean.split('/').any { it == ".." }) return null
            val target = File(base, clean)
            val canon = runCatching { target.canonicalFile }.getOrNull() ?: return null
            if (!canon.path.startsWith(rootPrefix) || !canon.isFile || hasSymlinkUpTo(target, rootCanonical)) return null
            return canon.toURI().toASCIIString() + suffix
        }

        fun tryWithStrippedPrefix(rawRel: String): String? {
            val decoded = runCatching { URLDecoder.decode(rawRel, "UTF-8") }.getOrDefault(rawRel)
                .replace('\\', '/').trimStart('/')
            tryCandidate(rootCanonical, decoded)?.let { return it }
            configFile.parentFile?.let { parent -> tryCandidate(parent, decoded)?.let { return it } }
            val slash = decoded.indexOf('/')
            if (slash > 0 && slash + 1 < decoded.length) {
                val stripped = decoded.substring(slash + 1)
                tryCandidate(rootCanonical, stripped)?.let { return it }
                configFile.parentFile?.let { parent -> tryCandidate(parent, stripped)?.let { return it } }
            }
            return null
        }

        val lower = head.lowercase(Locale.ROOT)
        return when {
            lower.startsWith("http://127.0.0.1:9978/file/") || lower.startsWith("http://localhost:9978/file/") -> {
                val rest = head.substringAfter("/file/").substringBefore('?').substringBefore('#')
                tryWithStrippedPrefix(rest) ?: raw
            }
            lower.startsWith("clan://localhost/") ->
                tryWithStrippedPrefix(head.substring("clan://localhost/".length)) ?: raw
            lower.startsWith("clan://") ->
                tryWithStrippedPrefix(head.substring("clan://".length)) ?: raw
            lower.startsWith("assets://") ->
                tryWithStrippedPrefix(head.substring("assets://".length)) ?: raw
            lower.startsWith("file:///storage/emulated/0/") ->
                tryWithStrippedPrefix(head.substring("file:///storage/emulated/0/".length)) ?: raw
            lower.startsWith("file:///sdcard/") ->
                tryWithStrippedPrefix(head.substring("file:///sdcard/".length)) ?: raw
            head.startsWith("./") || head.startsWith("../") -> {
                configFile.parentFile?.let { parent ->
                    val target = runCatching { File(parent, head).canonicalFile }.getOrNull()
                    if (target != null && target.path.startsWith(rootPrefix) && target.isFile &&
                        !hasSymlinkUpTo(target, rootCanonical)) return target.toURI().toASCIIString() + suffix
                }
                tryCandidate(rootCanonical, head.removePrefix("./").removePrefix("../")) ?: raw
            }
            head.startsWith("/") -> tryCandidate(rootCanonical, head.removePrefix("/")) ?: raw
            "://" !in head && extensionOf(head) in bareRelativeExtensions -> {
                configFile.parentFile?.let { parent -> tryCandidate(parent, head)?.let { return it } }
                tryCandidate(rootCanonical, head) ?: raw
            }
            else -> raw
        }
    }

    internal fun normalizeDocument(doc: JSONObject, configFile: File, packRoot: File): JSONObject {
        fun rewrite(value: String): String = resolveLocalAlias(value, configFile, packRoot)
        fun rewriteSplit(value: String): String {
            val delim = when {
                "$$$" in value -> "$$$"
                '|' in value && !value.startsWith("http://", true) && !value.startsWith("https://", true) -> "|"
                else -> return rewrite(value)
            }
            return value.split(delim).joinToString(delim) { part ->
                val trimmed = part.trim()
                if (trimmed.isEmpty()) part else rewrite(trimmed)
            }
        }
        fun rewriteExt(value: Any?, addressField: Boolean, depth: Int): Any? {
            if (depth > 16 || value == null || value == JSONObject.NULL) return value
            return when (value) {
                is String -> if (addressField || value.trimStart().let {
                        it.startsWith("clan://", true) || it.startsWith("assets://", true) ||
                            it.startsWith("http://127.0.0.1:9978/file/", true) ||
                            it.startsWith("http://localhost:9978/file/", true) ||
                            it.startsWith("file:///storage/", true) || it.startsWith("file:///sdcard/", true) ||
                            it.startsWith("./") || it.startsWith("../")
                    }) rewriteSplit(value) else value
                is JSONArray -> JSONArray().also { out ->
                    for (i in 0 until value.length()) out.put(rewriteExt(value.opt(i), addressField, depth + 1))
                }
                is JSONObject -> JSONObject().also { out ->
                    for (k in value.keys()) {
                        val isAddr = addressField || k.lowercase(Locale.ROOT) in extAddressKeys
                        out.put(k, rewriteExt(value.opt(k), isAddr, depth + 1))
                    }
                }
                else -> value
            }
        }

        // spider (String or JSONArray of {n/name, v/url})
        when (val sp = doc.opt("spider")) {
            is String -> if (sp.isNotBlank()) doc.put("spider", rewrite(sp))
            is JSONArray -> {
                for (i in 0 until sp.length()) {
                    val row = sp.optJSONObject(i) ?: continue
                    if (row.has("v") && row.opt("v") is String) row.put("v", rewrite(row.optString("v")))
                    if (row.has("url") && row.opt("url") is String) row.put("url", rewrite(row.optString("url")))
                }
            }
        }

        // sites
        doc.optJSONArray("sites")?.let { sites ->
            for (i in 0 until sites.length()) {
                val site = sites.optJSONObject(i) ?: continue
                for (field in listOf("api", "jar", "spider", "playUrl")) {
                    val v = site.opt(field)
                    if (v is String && v.isNotBlank()) site.put(field, rewrite(v))
                }
                if (site.has("ext")) site.put("ext", rewriteExt(site.opt("ext"), addressField = true, depth = 0))
            }
        }

        // lives
        doc.optJSONArray("lives")?.let { lives ->
            for (i in 0 until lives.length()) {
                when (val item = lives.opt(i)) {
                    is String -> if (item.isNotBlank()) lives.put(i, rewrite(item))
                    is JSONObject -> {
                        for (field in listOf("url", "epg")) {
                            val v = item.opt(field)
                            if (v is String && v.isNotBlank()) item.put(field, rewrite(v))
                        }
                        if (item.has("ext")) item.put("ext", rewriteExt(item.opt("ext"), addressField = true, depth = 0))
                    }
                }
            }
        }

        // parses
        doc.optJSONArray("parses")?.let { parses ->
            for (i in 0 until parses.length()) {
                val p = parses.optJSONObject(i) ?: continue
                val v = p.opt("url")
                if (v is String && v.isNotBlank()) p.put("url", rewrite(v))
            }
        }

        // multi-warehouse child config lists
        for (field in RepositoryInput.collectionKeys) {
            val list = doc.optJSONArray(field) ?: continue
            for (i in 0 until list.length()) {
                when (val item = list.opt(i)) {
                    is String -> if (item.isNotBlank()) list.put(i, rewrite(item))
                    is JSONObject -> {
                        for (k in listOf("url", "sourceUrl", "地址")) {
                            val v = item.opt(k)
                            if (v is String && v.isNotBlank()) item.put(k, rewrite(v))
                        }
                    }
                }
            }
        }
        return doc
    }
}
