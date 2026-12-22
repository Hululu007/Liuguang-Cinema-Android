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
    internal val historyChanges = MutableStateFlow(0L)
    val syncedPreferences = MutableStateFlow(0L)
    private val memory = mutableMapOf<String, String>()
    val errors = MutableStateFlow("")
    val revision = MutableStateFlow(0L)
    internal val preferenceRevision = MutableStateFlow(0L)
    internal val syncRevision = MutableStateFlow(0L)
    // Stopping the transport need not discard an already accepted local seek.
    // A grant change, unpair or private session does invalidate pending work.
    @Volatile internal var historyGrantRevision = 0L
        private set
    internal val roomRevision = MutableStateFlow(0L)
    internal val libraryRevision = MutableStateFlow(0L)
    internal val biliLibrary = BiliMediaLibrary(this,io)
    // One in-memory authority per vault. Temporary QA profiles, signed-in
    // profiles and private guests must not borrow each other's proof.
    internal val biliDirectory by lazy { BiliDirectory() }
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
    internal val driveCredentialRevision = MutableStateFlow(0L)
    val biliRevision = MutableStateFlow(0L)
    // Covers every input to a directory account bridge, including a brief switch
    // to private mode. A call started before a revoke must never become live again.
    internal val siteAccountRevision = MutableStateFlow(0L)
    internal fun loginRevision(site: LoginSite) =
        if (site == LoginSite.BILI) biliRevision.value else driveCredentialRevision.value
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
                    if (cleanup.isNotEmpty()) {
                        val committed = read(name) == value
                        if (name == BiliVaultRecord.KEY) check(committed)
                        if (committed) cleanup.forEach { file(it).delete() }
                    }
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
            id in BiliVaultRecord.fields -> BiliVaultRecord.KEY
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
        if (id == BiliVaultRecord.KEY) return fallback
        if (id in BiliVaultRecord.fields && id !in memory) biliSnapshot()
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
            if (name == "favorites" || name == "repos") syncChanges.value++
        }
    }
    @Synchronized internal fun stage(name: String, text: String) {
        check(name !in preferences && name !in workChoices && name != BiliVaultRecord.KEY)
        if (name in BiliVaultRecord.fields) {
            if (name == BiliVaultRecord.SESSION && text.isEmpty()) SiteAccounts.signedOut(this)
            replaceBili(biliSnapshot().withField(name,text))
            return
        }
        queue(name,text)
        publish(name,text)
    }
    private fun biliSnapshot(): BiliVaultRecord {
        if (BiliVaultRecord.SESSION in memory) return BiliVaultRecord(
            memory.getValue(BiliVaultRecord.PROFILE), memory.getValue(BiliVaultRecord.SESSION),
            memory.getValue(BiliVaultRecord.SYNC))
        val value = try {
            BiliVaultRecord.read(read(BiliVaultRecord.KEY)) { field ->
                try { read(field) } catch (_: Exception) {
                    // A broken optional legacy sync field cannot discard a valid login.
                    errors.value = "无法读取本机加密数据，请核对系统密钥"
                    ""
                }
            }
        }
        catch (_: Exception) {
            errors.value = "无法读取本机加密数据，请核对系统密钥"
            BiliVaultRecord()
        }
        cacheBili(value)
        return value
    }
    private fun cacheBili(value: BiliVaultRecord) {
        memory[BiliVaultRecord.PROFILE] = value.profile
        memory[BiliVaultRecord.SESSION] = value.session
        memory[BiliVaultRecord.SYNC] = value.sync
    }
    @Synchronized internal fun signOutBili() {
        SiteAccounts.signedOut(this)
        replaceBili(BiliVaultRecord())
    }
    @Synchronized internal fun replaceBili(value: BiliVaultRecord) {
        val before = biliSnapshot()
        // Even logout leaves an authenticated empty record. An interrupted
        // legacy cleanup must never resurrect the old login after a restart.
        queue(BiliVaultRecord.KEY,value.encode(),BiliVaultRecord.fields)
        cacheBili(value)
        if (value.session != before.session)
            announce(BiliVaultRecord.SESSION,value.session,before.session)
        if (value.profile != before.profile)
            announce(BiliVaultRecord.PROFILE,value.profile,before.profile,value.changedOwner(before))
        if (value.sync != before.sync)
            announce(BiliVaultRecord.SYNC,value.sync,before.sync)
    }
    private fun publish(name: String, text: String) {
        announce(name,text,memory.put(name,text))
    }
    private fun announce(name: String, text: String, previous: String?, biliOwnerChanged: Boolean = false) {
        val changed = previous != text
        val accountsChanged = name == "accounts" && !sameAccountMembership(previous.orEmpty(),text)
        val defaultsChanged = name == "account.defaults" && !sameAccountDefaults(previous.orEmpty(),text)
        val accountAccessChanged = accountsChanged || defaultsChanged
        if (changed) {
            if (name == "private" || name == "bili.session" || name == "bili.sync" || biliOwnerChanged)
                biliLibrary.invalidate()
            if (name == "link.scopes" || name == "link.enabled" || name == "private") syncRevision.value++
            if (name == "link.scopes" || name == "private" || name == "link.peer" && text.isEmpty())
                historyGrantRevision++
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
        if (changed && (name == "bili.session" || name == "private" || biliOwnerChanged)) biliDirectory.clearSession()
        if (changed && biliOwnerChanged) {
            BiliClient.clearCache()
            biliRevision.value++
            siteAccountRevision.value++
        }
        if (changed) when (name) {
            "bili.session" -> biliRevision.value++
        }
        if (changed && (name == "accounts" || name == "account.defaults")) {
            driveCredentialRevision.value++
        }
        if (changed && accountAccessChanged) {
            AliSpaces.clearDiscoveryCache()
            driveRevision.value++
        }
        if (changed && (name == "bili.session" || accountAccessChanged || name == "private" ||
            name == SiteAccounts.KEY || name.startsWith("local.siteOriginal."))) {
            siteAccountRevision.value++
        }
        if (changed) when (name) {
            "history", "favorites", "downloads", "accounts", "bili.session", "bili.profile", "private" ->
                roomRevision.value++
        }
        if (changed && name !in setOf("progress", "history", "favorites", "resume")) preferenceRevision.value++
        revision.value++
    }
    companion object {
        private const val IV_BYTES = 12
        private const val TAG_BYTES = 16
        internal val preferences = LinkedChoices.keys
        private fun membership(raw: String): List<String>? {
            if (raw.isBlank()) return emptyList()
            val rows = runCatching { JSONArray(raw) }.getOrNull() ?: return null
            return rows.objects().map { "${it.text("type")}:${it.text("id")}" }
        }
        private fun defaults(raw: String): Map<String,String>? {
            if (raw.isBlank()) return emptyMap()
            val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
            return obj.keys().asSequence().associateWith { key ->
                if (obj.isNull(key)) "" else obj.optString(key)
            }
        }
        internal fun sameAccountMembership(previous: String, next: String): Boolean {
            if (previous == next) return true
            val before = membership(previous) ?: return false
            val after = membership(next) ?: return false
            return before == after
        }
        internal fun sameAccountDefaults(previous: String, next: String): Boolean {
            if (previous == next) return true
            val before = defaults(previous) ?: return false
            val after = defaults(next) ?: return false
            return before == after
        }
    }
    fun flag(name: String, fallback: Boolean = false) = string(name, fallback.toString()).toBoolean()
    fun json(name: String) = JSONObject(string(name, "{}"))
    fun array(name: String) = JSONArray(string(name, "[]"))
    @Synchronized fun update(name: String, action: (JSONObject) -> Unit) = put(name, json(name).also(action))
    fun resume(film: Film, episode: String = ""): Resume {
        val progress = progressIndex()
        if (film.site == "bili") biliLibrary.resume(film,episode,progress.updated(film.identity))?.let { return it }
        return progress.read(film.identity,episode)
    }
    // Local saves and linked updates share the same retention rules. A late
    // but visible work must retain its resume point even at the global limit.
    internal fun trimProgress(progress: JSONObject, history: List<JSONObject>, changed: Set<String>) {
        if (progress.length() <= 30) return
        fun updated(key: String) = progress.optJSONObject(key)?.optLong("updated") ?: 0L
        fun currentEpisode(key: String) = progress.optJSONObject(key)?.text("episode")
            ?.takeIf { it.isNotEmpty() }?.let { key + ":" + it.sha256() }
        val episodes = progress.keys().asSequence().filter { ':' in it && it.substringBefore(':') in changed }
            .groupBy { it.substringBefore(':') }
        for ((key,marks) in episodes) if (marks.size > 30) {
            val current = currentEpisode(key)
            marks.sortedWith(compareByDescending<String> { it == current }.thenByDescending(::updated))
                .drop(30).forEach(progress::remove)
        }
        if (progress.length() > 2200) {
            val visible = history.mapTo(mutableSetOf()) { it.text("identity") }
            val keep = visible.toMutableSet()
            visible.mapNotNullTo(keep,::currentEpisode)
            // A stale key for a work outside the history window must not
            // displace a visible series' episodes just because it is newer.
            progress.keys().asSequence().filterNot { it in keep }
                .sortedWith(compareBy<String> { it.substringBefore(':') in visible }.thenBy(::updated))
                .take(progress.length() - 2200).toList().forEach(progress::remove)
        }
    }
    @Synchronized fun record(play: Playback, position: Long, duration: Long, completed: Boolean? = null) {
        if (play.live || position < 0 || play.film.site.startsWith("ephemeral:") || flag("private")) return
        val key = play.film.identity
        val progress = json("progress")
        val now = ChoiceRecord.next(progress.optJSONObject(key)?.optLong("updated") ?: 0L)
        val last = Resume(play.currentLine.name, play.episode.name, position, duration.coerceAtLeast(0),completed).json().put("updated",now)
        val history = listOf(play.film.bookmark().put("identity", key).put("updated",now)) +
            array("history").objects().filterNot { it.text("identity") == key }.take(299)
        progress.put(key, last).put(play.historyKey, last)
        trimProgress(progress,history,setOf(key))
        put("progress",progress)
        put("history", JSONArray(history))
        // Remote progress uses stage(), never this local playback signal.
        if (play.film.site == "bili") biliLibrary.played(play,position,duration,completed)
        if (play.film.site.length == 64 && cn.liuguang.cinema.link.SyncRow.portableId(play.film.id)) historyChanges.value++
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
        val adding = !items.removeAll { it.text("identity") == film.identity }
        if (adding)
            items.add(0, film.bookmark().put("identity", film.identity).put("updated",System.currentTimeMillis()))
        put("favorites", JSONArray(items))
        if (adding && film.site == "bili") biliLibrary.added(film)
    }
    fun bookmarked(name: String) = if (name == "history" || name == "favorites") savedFilms(name).films
        else array(name).objects().mapNotNull(DetailIdentity::bookmark)
}

object CinemaData {
    lateinit var vault: Vault
        private set
    lateinit var catalog: Catalog
        private set
    val ready: Boolean get() = ::catalog.isInitialized
    @Synchronized internal fun localVault(context: Context): Vault {
        if (!::vault.isInitialized) vault = Vault(context.applicationContext)
        return vault
    }
    @Synchronized fun initialize(context: Context) {
        if (ready) return
        val app = context.applicationContext
        localVault(app)
        Net.lookup.configure(vault.string(PublicLookup.KEY))
        CoverArt.installImageLoader(app)
        catalog = Catalog(app, vault)
    }
}
