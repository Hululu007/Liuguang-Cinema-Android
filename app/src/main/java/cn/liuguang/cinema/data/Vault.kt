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
    internal val commentHealth = cn.liuguang.cinema.player.CommentHealth()
    internal val commentArchive = cn.liuguang.cinema.player.CommentArchive(File(context.cacheDir,"comments"))
    internal fun commentSession(refresh: Boolean = false): cn.liuguang.cinema.player.CommentArchive.Session? {
        if (flag("private") || !flag("dm.cache",true)) return null
        return commentArchive.session(string("comments.dandan").sha256()+string("comments.dandan.relay").sha256(), refresh)
    }
    private val directory = File(context.noBackupFilesDir, "vault").apply { mkdirs() }
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private data class Write(val name: String, val value: String, val barrier: CompletableDeferred<Unit>? = null,
                             val cleanup:List<String> = emptyList())
    private val requests = Channel<Write>(Channel.UNLIMITED)
    val syncChanges = MutableStateFlow(0L)
    val syncedPreferences = MutableStateFlow(0L)
    private val memory = mutableMapOf<String, String>()
    val errors = MutableStateFlow("")
    val revision = MutableStateFlow(0L)
    internal val roomRevision = MutableStateFlow(0L)
    internal val libraryRevision = MutableStateFlow(0L)
    internal val episodeOrders = EpisodeOrders(this)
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
            for ((name, value, barrier, cleanup) in requests) {
                if (barrier != null) {
                    if (failed.isEmpty() || name.isNotEmpty() && name !in failed) barrier.complete(Unit)
                    else barrier.completeExceptionally(UserProblem("无法保存本机数据，请在重试前检查存储空间与设备密钥"))
                    continue
                }
                try {
                    save(name, value)
                    // Never discard a v1 field before the complete v2 record is durable.
                    if (cleanup.isNotEmpty() && read(name)==value) cleanup.forEach { file(it).delete() }
                    failed -= name
                }
                catch (_: Exception) {
                    failed += name
                    errors.value = "无法保存本机数据，请检查存储空间与设备密钥"
                }
            }
        }
    }
    suspend fun flush(name: String = "") {
        val result = CompletableDeferred<Unit>()
        val durable=ChoiceRecord.key(name).let { id -> when {
            id in preferences -> ChoiceRecord.PREFIX+id
            id in workChoices -> ChoiceRecord.PREFIX+ChoiceRecord.groups.getValue(id).dropLast(1)
            else -> name
        } }
        requests.send(Write(durable,"",result))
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

    private val choices = HashMap<String,ChoiceRecord>()
    private val workChoices = ChoiceRecord.groups.keys.associateWith(::WorkChoices)

    private fun queue(name:String, text:String, cleanup:List<String> = emptyList()) {
        check(requests.trySend(Write(name,text,cleanup=cleanup)).isSuccess)
    }

    private fun choice(id:String):String {
        val stored=ChoiceRecord.PREFIX+id
        val raw=read(stored)
        if (raw.isNotEmpty()) {
            val record=ChoiceRecord.decode(JSONObject(raw))
            choices[id]=record
            return record.value.takeUnless { it==LinkedChoices.RESET }.orEmpty()
        }
        val legacy=ChoiceRecord.oldName(id)
        val old=read(legacy)
        val timing=id=="timing.global"
        val text=if (timing) cn.liuguang.cinema.player.EpisodeTiming.migrate(old,read("intro"),read("outro"))
            else ChoiceRecord.fromLegacy(legacy,old)
        if (text.isEmpty()) return ""
        val at=read("link.at."+legacy).toLongOrNull()?.takeIf { it>0 } ?: 1L
        val record=ChoiceRecord(LinkedChoices.canonical(id,text),at)
        choices[id]=record
        queue(stored,record.json().toString(),listOf(legacy,"link.at."+legacy) + if (timing) listOf("intro","outro") else emptyList())
        return record.value
    }

    private fun initial(name:String):String {
        if (name in preferences) return choice(name)
        val work=workChoices[name] ?: return read(name)
        val stored=ChoiceRecord.PREFIX+ChoiceRecord.groups.getValue(name).dropLast(1)
        val raw=read(stored)
        val value=work.load(raw) { read(name) }
        if (raw.isEmpty() && value!="{}") queue(stored,work.encode(),listOf(name))
        return value
    }
    @Synchronized fun string(name: String, fallback: String = ""): String {
        val id=ChoiceRecord.key(name)
        val value=memory.getOrPut(id) {
            try { initial(id) } catch (_: Exception) { errors.value = "无法读取本机加密数据，请核对系统密钥"; "" }
        }
        return ChoiceRecord.forLegacy(name,value).ifEmpty { fallback }
    }

    // Read encrypted legacy settings before entering the history merge. A cold
    // Keystore lookup should not hold the application's lock for the whole batch.
    internal fun warmPreferences() {
        for (id in preferences) string(id)
        for (name in workChoices.keys) string(name)
    }
    @Synchronized internal fun preferenceSnapshot():Map<String,ChoiceRecord> {
        warmPreferences()
        return buildMap {
            putAll(choices)
            for (work in workChoices.values) putAll(work.snapshot())
        }
    }

    private fun applyChoice(id:String, record:ChoiceRecord) {
        choices[id]=record
        val value=record.value.takeUnless { it==LinkedChoices.RESET }.orEmpty()
        queue(ChoiceRecord.PREFIX+id,record.json().toString())
        publish(id,value)
    }
    /** Local fixture changes must not win the next sync by acquiring a newer
     * clock. A debug test can only restore its exact captured value offline. */
    @Synchronized internal fun checkpointForTest(name: String): () -> Unit {
        check(cn.liuguang.cinema.BuildConfig.DEBUG && !flag("link.enabled"))
        val id = ChoiceRecord.key(name)
        check(id in preferences)
        val value = string(id)
        val saved = choices[id]
        return {
            synchronized(this) {
                check(!flag("link.enabled"))
                when {
                    saved == choices[id] -> Unit
                    saved != null -> applyChoice(id,saved)
                    else -> {
                        choices.remove(id)
                        queue(ChoiceRecord.PREFIX+id,"")
                        publish(id,value)
                    }
                }
            }
        }
    }

    private fun saveWork(name:String, work:WorkChoices) {
        queue(ChoiceRecord.PREFIX+ChoiceRecord.groups.getValue(name).dropLast(1),work.encode())
        publish(name,work.localValue())
    }

    /** Recheck clocks inside the same monitor as local gestures. A synced
     * revision never generates a second local edit or a sync notification. */
    @Synchronized internal fun mergePreferences(incoming:Map<String,ChoiceRecord>):Int {
        var applied=0
        val dirty=mutableSetOf<String>()
        for ((id,record) in incoming) {
            if (record.at !in 1..System.currentTimeMillis()+60_000L) continue
            if (id in preferences) {
                string(id)
                val before=choices[id]
                if (before!=null && (before.at>record.at || before==record)) continue
                if (!LinkedChoices.valid(id,record.value)) continue
                applyChoice(id,record)
                applied++
            } else if (LinkedChoices.dynamic(id)) {
                val name=if (id.startsWith(LinkedChoices.ORDER)) ChoiceRecord.ORDERS else ChoiceRecord.SERIES
                string(name)
                if (workChoices.getValue(name).apply(id,record)) {
                    dirty+=name
                    applied++
                }
            }
        }
        for (name in dirty) saveWork(name,workChoices.getValue(name))
        if (applied>0) syncedPreferences.value++
        return applied
    }
    @Synchronized fun put(name: String, value: Any?) {
        val text = value?.toString().orEmpty()
        val id=ChoiceRecord.key(name)
        if (id in preferences) {
            val before=string(id)
            val next=LinkedChoices.canonical(id,ChoiceRecord.fromLegacy(name,text))
            if (before==next) return
            applyChoice(id,ChoiceRecord(next.ifEmpty { LinkedChoices.RESET },ChoiceRecord.next(choices[id]?.at ?: 0)))
            syncChanges.value++
        } else if (name in workChoices) {
            if (string(name)==text) return
            val work=workChoices.getValue(name)
            work.replace(text)
            saveWork(name,work)
            syncChanges.value++
        } else {
            stage(name,text)
            if (name in setOf("history","favorites","repos")) syncChanges.value++
        }
    }
    @Synchronized internal fun stage(name: String, text: String) {
        check(name !in preferences && name !in workChoices)
        if (name == "bili.session" && text.isEmpty()) SiteAccounts.signedOut(this)
        queue(name,text)
        publish(name,text)
    }
    private fun publish(name: String, text:String) {
        val changed = memory.put(name,text) != text
        if (changed) {
            when (name) {
                "private", "dm.cache", "comments.dandan", "comments.dandan.relay" -> commentArchive.invalidate()
                ChoiceRecord.ORDERS -> episodeOrders.invalidate()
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
        internal val preferences = LinkedChoices.keys
    }
    fun flag(name: String, fallback: Boolean = false) = string(name, fallback.toString()).toBoolean()
    fun json(name: String) = JSONObject(string(name, "{}"))
    fun array(name: String) = JSONArray(string(name, "[]"))
    @Synchronized fun update(name: String, action: (JSONObject) -> Unit) = put(name, json(name).also(action))
    fun resume(film: Film, episode: String = ""): Resume = progressIndex().read(film.identity,episode)
    @Synchronized fun record(play: Playback, position: Long, duration: Long, completed: Boolean? = null) {
        if (play.live || position < 0 || play.film.site.startsWith("ephemeral:") || flag("private")) return
        val key = play.film.identity
        val now = System.currentTimeMillis()
        val last = Resume(play.currentLine.name, play.episode.name, position, duration.coerceAtLeast(0),completed).json().put("updated",now)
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
