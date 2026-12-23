package cn.liuguang.cinema.catalog

import cn.liuguang.cinema.data.LoginSite
import cn.liuguang.cinema.data.SiteAccounts
import cn.liuguang.cinema.data.Vault
import cn.liuguang.cinema.data.sha256
import org.json.JSONArray
import org.json.JSONObject

/** Encrypted, strictly repository-scoped storage for native-scanned spider
 * credentials (preferences rejected by DirectoryOptions and small text files).
 * Never synced, never shared across repositories, cleared only for this repo. */
internal object DirectoryNativeCredentials {
    const val MAX_TOTAL = 64 * 1024
    const val MAX_PREF_VALUE = 8192
    const val MAX_FILE_BYTES = 16384
    private const val MAX_NAMESPACES = 24
    private const val MAX_PREFS_PER_NS = 32
    private const val MAX_FILES = 24
    private val safeRelPath = Regex("""^(?:files|files/TV|cache|cache/TV|ext_files|ext_files/TV)/[A-Za-z0-9._-]{1,96}$""")
    private val excludedSuffix = Regex("""(?i)\.(?:so|dex|jar|png|jpe?g|webp|gif|zip|db|sqlite|tmp|part)$""")

    fun vaultKey(source: String): String = "local.repoNativeCreds.v1." + source.sha256()

    @JvmStatic fun isEligibleFile(relPath: String, bytes: ByteArray?): Boolean {
        if (!safeRelPath.matches(relPath) || excludedSuffix.containsMatchIn(relPath)) return false
        if (bytes == null) return true
        if (bytes.size > MAX_FILE_BYTES) return false
        return bytes.none { it == 0.toByte() }
    }

    @JvmStatic fun providerForFile(relPath: String): LoginSite? {
        val name = relPath.substringAfterLast('/').lowercase()
        return when {
            name.contains("quark") -> LoginSite.QUARK
            name.contains("uc_") || name == "uc.txt" || name.startsWith("pan_uc") || name.endsWith("_uc.txt") -> LoginSite.UC
            name.contains("baidu") || name.contains("bduss") || name.startsWith("bd_") -> LoginSite.BAIDU
            name.contains("bili") -> LoginSite.BILI
            name.contains("alipan") || name.contains("aliyun") || name.startsWith("ali_") || name == "ali.txt" -> LoginSite.ALI
            else -> null
        }
    }

    fun read(store: Vault, source: String): String = synchronized(store) {
        if (source.isBlank() || store.flag("private")) return@synchronized "{}"
        store.string(vaultKey(source), "{}").ifBlank { "{}" }
    }

    fun merge(raw: String, deltaRaw: String): String {
        if (deltaRaw.isBlank() || deltaRaw.length > MAX_TOTAL) return raw.ifBlank { "{}" }
        val root = runCatching { JSONObject(raw.ifBlank { "{}" }) }.getOrDefault(JSONObject())
        val delta = runCatching { JSONObject(deltaRaw) }.getOrNull() ?: return root.toString()
        val prefs = root.optJSONObject("prefs") ?: JSONObject()
        delta.optJSONObject("prefs")?.let { prefDelta ->
            for (ns in prefDelta.keys()) {
                if (ns.length !in 1..256 || ns.any(Char::isISOControl)) continue
                val row = prefDelta.optJSONArray(ns) ?: continue
                if (row.length() != 2 || row.opt(0) !is Boolean) continue
                val clear = row.getBoolean(0)
                val target = if (clear) JSONObject() else (prefs.optJSONObject(ns) ?: JSONObject())
                val changes = row.optJSONObject(1) ?: JSONObject()
                for (key in changes.keys()) {
                    if (key.length !in 1..256 || key.any(Char::isISOControl)) continue
                    if (changes.isNull(key)) target.remove(key)
                    else {
                        val value = changes.opt(key) as? String ?: continue
                        if (value.length <= MAX_PREF_VALUE && (target.has(key) || target.length() < MAX_PREFS_PER_NS)) {
                            target.put(key, value)
                        }
                    }
                }
                if (target.length() == 0) prefs.remove(ns)
                else if (prefs.has(ns) || prefs.length() < MAX_NAMESPACES) prefs.put(ns, target)
            }
        }
        if (prefs.length() == 0) root.remove("prefs") else root.put("prefs", prefs)

        val files = root.optJSONObject("files") ?: JSONObject()
        delta.optJSONObject("files")?.let { fileDelta ->
            for (rel in fileDelta.keys()) {
                if (!safeRelPath.matches(rel) || excludedSuffix.containsMatchIn(rel)) continue
                if (fileDelta.isNull(rel)) files.remove(rel)
                else {
                    val content = fileDelta.opt(rel) as? String ?: continue
                    val size = content.toByteArray(Charsets.UTF_8).size
                    if (size <= MAX_FILE_BYTES && '\u0000' !in content &&
                        (files.has(rel) || files.length() < MAX_FILES)) {
                        files.put(rel, content)
                    }
                }
            }
        }
        if (files.length() == 0) root.remove("files") else root.put("files", files)

        val encoded = root.toString()
        return if (encoded.length <= MAX_TOTAL) encoded else raw.ifBlank { "{}" }
    }

    fun save(store: Vault, source: String, deltaRaw: String): Boolean = synchronized(store) {
        if (source.isBlank() || store.flag("private") || deltaRaw.isBlank()) return@synchronized false
        val key = vaultKey(source)
        val before = store.string(key, "{}").ifBlank { "{}" }
        val after = merge(before, deltaRaw)
        if (after == before) return@synchronized false
        store.put(key, if (after == "{}") null else after)
        true
    }

    /** Clears only credentials belonging to [login] within this single repository. */
    fun clearProvider(store: Vault, source: String, login: LoginSite): Boolean = synchronized(store) {
        if (source.isBlank()) return@synchronized false
        val key = vaultKey(source)
        val raw = store.string(key)
        if (raw.isBlank()) return@synchronized false
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return@synchronized false
        var changed = false
        root.optJSONObject("prefs")?.let { prefs ->
            val namespaces = prefs.keys().asSequence().toList()
            for (ns in namespaces) {
                val obj = prefs.optJSONObject(ns) ?: continue
                val keys = obj.keys().asSequence().toList()
                for (k in keys) {
                    val mapped = SiteAccounts.preferenceKey(ns, k)?.let(SiteAccounts::alias)
                        ?: SiteAccounts.alias(k)
                    val matchesName = when (login) {
                        LoginSite.QUARK -> k.contains("quark", true)
                        LoginSite.UC -> Regex("(?i)(?:^|[._-])uc(?:[._-]|$|cookie|ck|token|pan)").containsMatchIn(k)
                        LoginSite.BAIDU -> k.contains("baidu", true) || k.contains("bduss", true) || k.contains("bd_ck", true) || k.contains("bd_cookie", true)
                        LoginSite.BILI -> k.contains("bili", true) || k.equals("SESSDATA", true)
                        LoginSite.ALI -> k.contains("ali", true)
                    }
                    if (mapped == login || matchesName) {
                        obj.remove(k)
                        changed = true
                    }
                }
                if (obj.length() == 0) prefs.remove(ns)
            }
            if (prefs.length() == 0) root.remove("prefs")
        }
        root.optJSONObject("files")?.let { files ->
            val paths = files.keys().asSequence().toList()
            for (rel in paths) {
                if (providerForFile(rel) == login) {
                    files.remove(rel)
                    changed = true
                }
            }
            if (files.length() == 0) root.remove("files")
        }
        if (changed) store.put(key, if (root.length() == 0) null else root.toString())
        changed
    }

    fun clearRepository(store: Vault, source: String) = synchronized(store) {
        if (source.isNotBlank()) store.put(vaultKey(source), null)
    }

    /** Thread-safe delta collector attached to an interactive or editable native request. */
    class Edits {
        private val prefDelta = JSONObject()
        private val fileDelta = JSONObject()

        @Synchronized fun recordPref(namespace: String, clear: Boolean, key: String?, value: String?) {
            if (namespace.length !in 1..256 || namespace.any(Char::isISOControl)) return
            val existing = prefDelta.optJSONArray(namespace)
            val prevClear = existing?.optBoolean(0) == true
            val values = if (clear) JSONObject() else (existing?.optJSONObject(1) ?: JSONObject())
            if (key != null && key.length in 1..256 && key.none(Char::isISOControl)) {
                if (value == null) values.put(key, JSONObject.NULL)
                else if (value.length <= MAX_PREF_VALUE) values.put(key, value)
            }
            if (clear || values.length() > 0) {
                prefDelta.put(namespace, JSONArray().put(clear || prevClear).put(values))
            }
        }

        @Synchronized fun recordFile(relPath: String, content: String?) {
            if (!safeRelPath.matches(relPath) || excludedSuffix.containsMatchIn(relPath)) return
            if (content == null) {
                fileDelta.put(relPath, JSONObject.NULL)
            } else if (content.toByteArray(Charsets.UTF_8).size <= MAX_FILE_BYTES && '\u0000' !in content) {
                fileDelta.put(relPath, content)
            }
        }

        @Synchronized fun changes(): String? {
            if (prefDelta.length() == 0 && fileDelta.length() == 0) return null
            val out = JSONObject()
            if (prefDelta.length() > 0) out.put("prefs", prefDelta)
            if (fileDelta.length() > 0) out.put("files", fileDelta)
            val raw = out.toString()
            return raw.takeIf { it.length <= MAX_TOTAL }
        }
    }
}
