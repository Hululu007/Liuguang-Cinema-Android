package cn.liuguang.cinema.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** The cache is read synchronously after initialization. A single writer serializes durable updates. */
class Vault(context: Context) {
    private val directory = File(context.noBackupFilesDir, "vault").apply { mkdirs() }
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private data class Write(val name: String, val value: String, val barrier: CompletableDeferred<Unit>? = null)
    private val requests = Channel<Write>(Channel.UNLIMITED)
    val syncChanges = MutableStateFlow(0L)
    val syncedPreferences = MutableStateFlow(0L)
    private val memory = mutableMapOf<String, String>()
    val errors = MutableStateFlow("")
    val revision = MutableStateFlow(0L)
    internal val roomRevision = MutableStateFlow(0L)
    internal val libraryRevision = MutableStateFlow(0L)
    private val positions = VaultIndex(this,{ string("progress","{}") },::ProgressIndex)
    private val watched = VaultIndex(this,{ string("history","[]") },::SavedFilms)
    private val starred = VaultIndex(this,{ string("favorites","[]") },::SavedFilms)

    internal fun savedFilms(name: String) = when (name) {
        "history" -> watched.get()
        "favorites" -> starred.get()
        else -> error("Unknown library")
    }
    internal fun progressIndex() = positions.get()
    // Dedicated revisions keep unrelated history, search and playback writes from
    // restarting logins. No credential or identifier is placed in a StateFlow.
    val driveRevision = MutableStateFlow(0L)
    val biliRevision = MutableStateFlow(0L)
    internal fun loginRevision(site: LoginSite) =
        if (site == LoginSite.BILI) biliRevision.value else driveRevision.value
    private val key: SecretKey by lazy {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey("liuguang.v1", null) as? SecretKey) ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder("liuguang.v1", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
        }.generateKey()
    }
    init {
        io.launch {
            val failed = mutableSetOf<String>()
            for ((name, value, barrier) in requests) {
                if (barrier != null) {
                    if (failed.isEmpty() || name.isNotEmpty() && name !in failed) barrier.complete(Unit)
                    else barrier.completeExceptionally(UserProblem("无法保存本机数据，请在重试前检查存储空间与设备密钥"))
                    continue
                }
                try { save(name, value); failed -= name }
                catch (_: Exception) {
                    failed += name
                    errors.value = "无法保存本机数据，请检查存储空间与设备密钥"
                }
            }
        }
    }
    suspend fun flush(name: String = "") {
        val result = CompletableDeferred<Unit>()
        requests.send(Write(name, "", result))
        result.await()
    }
    private fun file(name: String) = AtomicFile(File(directory, name.sha256()))
    /** On Android 8 a large one-shot Keystore operation can lose data. Feed one GCM
     * record in bounded calls. The v1 key, IV, associated data and single tag stay unchanged.
     * Never expose any plaintext until doFinal has authenticated the entire record. */
    private fun transform(cipher: Cipher, input: ByteArray, start: Int, expected: Int): ByteArray {
        val chunk = 16 * 1024
        var cursor = start
        var written = 0
        var output: ByteArray? = null
        while (input.size - cursor > chunk) {
            val block = cipher.update(input,cursor,chunk)
            if (block != null && block.isNotEmpty()) {
                if (output == null) output = ByteArray(expected)
                block.copyInto(output,written)
                written += block.size
            }
            cursor += chunk
        }
        val last = cipher.doFinal(input,cursor,input.size - cursor)
        check(written + last.size == expected) { "Incomplete authenticated record" }
        return if (output == null) last else last.copyInto(output,written)
    }
    private fun read(name: String): String {
        val bytes = try { file(name).readFully() } catch (_: java.io.FileNotFoundException) { return "" }
        require(bytes.size >= IV_BYTES + TAG_BYTES)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, bytes.copyOfRange(0,IV_BYTES)))
        cipher.updateAAD(name.toByteArray())
        return String(transform(cipher,bytes,IV_BYTES,bytes.size - IV_BYTES - TAG_BYTES), Charsets.UTF_8)
    }
    private fun save(name: String, value: String) {
        val file = file(name)
        if (value.isEmpty()) { file.delete(); return }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(name.toByteArray())
        val input = value.toByteArray()
        val bytes = transform(cipher,input,0,input.size + TAG_BYTES)
        check(cipher.iv.size == IV_BYTES)
        val stream = file.startWrite()
        try {
            stream.write(cipher.iv)
            stream.write(bytes)
            file.finishWrite(stream)
        } catch (ex: Exception) { file.failWrite(stream); throw ex }
    }

    @Synchronized fun string(name: String, fallback: String = ""): String = memory.getOrPut(name) {
        try { read(name) } catch (_: Exception) { errors.value = "无法读取本机加密数据，请核对系统密钥"; "" }
    }.ifEmpty { fallback }
    @Synchronized fun put(name: String, value: Any?) {
        val text = value?.toString().orEmpty()
        if (name in preferences && string(name) != text) {
            stage(name, text)
            stage("link.at." + name, System.currentTimeMillis().toString())
            syncChanges.value++
        } else {
            stage(name,text)
            if (name in setOf("history","favorites","repos")) syncChanges.value++
        }
    }
    @Synchronized internal fun stage(name: String, text: String) {
        val changed = memory.put(name,text) != text
        check(requests.trySend(Write(name,text)).isSuccess)
        if (changed) {
            when (name) {
                "progress" -> positions.invalidate()
                "history" -> watched.invalidate()
                "favorites" -> starred.invalidate()
            }
            when (name) {
                "progress", "history", "favorites", "private", "resume" -> libraryRevision.value++
            }
        }
        if (changed) when (name) {
            "bili.session" -> biliRevision.value++
            "accounts", "account.defaults" -> driveRevision.value++
        }
        if (changed) when (name) {
            "history", "favorites", "downloads", "accounts", "bili.session", "bili.profile", "private" ->
                roomRevision.value++
        }
        revision.value++
    }
    companion object {
        private const val IV_BYTES = 12
        private const val TAG_BYTES = 16
        val preferences = setOf("theme", "scale", "motion", "next", "resume", "awake", "adaptive")
    }
    fun flag(name: String, fallback: Boolean = false) = string(name, fallback.toString()).toBoolean()
    fun json(name: String) = JSONObject(string(name, "{}"))
    fun array(name: String) = JSONArray(string(name, "[]"))
    @Synchronized fun update(name: String, action: (JSONObject) -> Unit) = put(name, json(name).also(action))
    fun resume(film: Film, episode: String = ""): Resume = progressIndex().read(film.identity,episode)
    @Synchronized fun record(play: Playback, position: Long, duration: Long) {
        if (play.live || position < 0 || play.film.site.startsWith("ephemeral:") || flag("private")) return
        val key = play.film.identity
        val now = System.currentTimeMillis()
        val last = Resume(play.currentLine.name, play.episode.name, position, duration.coerceAtLeast(0)).json().put("updated",now)
        update("progress") { progress ->
            progress.put(key, last).put(play.historyKey, last)
            progress.keys().asSequence().filter { it.startsWith(key + ":") }
                .sortedByDescending { progress.optJSONObject(it)?.optLong("updated") ?: 0L }.drop(30).toList().forEach(progress::remove)
            if (progress.length() > 2200) progress.keys().asSequence()
                .sortedBy { progress.optJSONObject(it)?.optLong("updated") ?: 0L }
                .take(progress.length() - 2200).toList().forEach(progress::remove)
        }
        val history = array("history").objects().filterNot { it.text("identity") == key }.take(299)
        put("history", JSONArray(listOf(play.film.bookmark().put("identity", key).put("updated",now)) + history))
    }
    @Synchronized fun removeBookmarks(key: String, ids: Set<String>) {
        require(key == "history" || key == "favorites")
        if (ids.isEmpty()) return
        if (key == "history") update("progress") { p ->
            p.keys().asSequence().filter { it.substringBefore(':') in ids }.toList().forEach { p.remove(it) }
        }
        put(key, JSONArray(array(key).objects().filterNot { it.text("identity") in ids }))
    }
    @Synchronized fun toggleFavorite(film: Film) {
        if (film.isCatalogAction || film.isCatalogFolder) return
        val items = array("favorites").objects().toMutableList()
        if (!items.removeAll { it.text("identity") == film.identity })
            items.add(0, film.bookmark().put("identity", film.identity).put("updated",System.currentTimeMillis()))
        put("favorites", JSONArray(items))
    }
    fun bookmarked(name: String) = if (name == "history" || name == "favorites") savedFilms(name).films
        else array(name).objects().mapNotNull(DetailIdentity::bookmark)
}

object CinemaData {
    lateinit var vault: Vault
        private set
    lateinit var catalog: Catalog
        private set
    val ready: Boolean get() = ::vault.isInitialized
    @Synchronized fun initialize(context: Context) {
        if (::vault.isInitialized) return
        val app = context.applicationContext
        vault = Vault(app)
        Net.lookup.configure(vault.string(PublicLookup.KEY))
        CoverArt.installImageLoader(app)
        catalog = Catalog(app, vault)
    }
}
