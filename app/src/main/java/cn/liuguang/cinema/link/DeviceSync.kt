package cn.liuguang.cinema.link

import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One instance per authenticated session. Settings are compared under the same lock as UI writes. */
internal class DeviceSync(private val store: Vault, private val catalog: Catalog, private val peer: Peer,
                          private val status: MutableStateFlow<String>,
                          private val requests: StateFlow<Long> = MutableStateFlow(0L)) : SyncEndpoint {
    private val revision = store.syncRevision.value
    private val accountRevision = store.siteAccountRevision.value
    private val biliRevision = store.biliRevision.value
    private val privacy by lazy { LinkedPrivacy(store.linkSensitiveValues()) }
    private fun sensitive(row: SyncRow) = row.scope == HISTORY && row.confidential(privacy)
    private val catalogRevision = catalog.generation.value
    override val options = active(store)
    private lateinit var grant: SyncGrant
    val activeScopes get() = grant.scopes
    val progressEnabled get() = grant.progress && grant.history
    val sendingProgress get() = progressEnabled && grant.send
    private val historyAtStart = store.historyChanges.value
    private val progressRequests = MutableStateFlow(0L)
    fun requestProgress() {
        if (grant.history && (grant.progress || grant.scopes == HISTORY)) progressRequests.update { it + 1 }
    }
    override val progressChanges get() = combine(store.historyChanges,progressRequests) { edits, requests ->
        requests + if (grant.history && grant.send) edits - historyAtStart else 0L
    }.filter { it > 0L }.distinctUntilChanged()
    override val changes get() = if (grant.send) combine(store.syncChanges, requests) { a, b -> a + b } else requests
    private var newSites = false
    private var deliveredCursor: String? = null
    private var sentDigests = emptyList<Pair<String,Long>>()
    private var sentStatus = ""
    override fun negotiated(agreement: SyncGrant) {
        check(!::grant.isInitialized)
        require(agreement.scopes and options.scopes == agreement.scopes &&
            agreement.direction.bits and options.direction.bits == agreement.direction.bits &&
            (!agreement.progress || agreement.history && !agreement.legacy) &&
            (!agreement.legacy || !agreement.enabled || agreement.direction == SyncDirection.BOTH))
        grant = agreement
        status.value = when {
            options.direction == SyncDirection.NONE -> "请选择同步方向"
            options.scopes == 0 -> "选择要同步的类别"
            grant.legacy && grant.direction == SyncDirection.NONE -> "电脑版本不支持单向同步，请更新电脑应用。目录仍可使用。"
            grant.direction == SyncDirection.NONE -> "两端没有共同允许的方向，已暂停同步。请核对两端设置。"
            grant.scopes == 0 -> "请在电脑上也开启对应类别"
            else -> grant.direction.title + " · 准备同步"
        }
    }
    override fun delivered() {
        synchronized(store) {
            checkCurrent()
            if (sentDigests.isNotEmpty()) {
                val seen = store.json("link.seen")
                var changed = false
                for ((id,at) in sentDigests) if (seen.optLong(id) < at) {
                    seen.put(id,at)
                    changed = true
                }
                if (changed) saveSeen(seen)
                sentDigests = emptyList()
            }
            deliveredCursor?.let { next ->
                if (store.string("link.sendCursor") != next) store.put("link.sendCursor", next.ifEmpty { null })
            }
            deliveredCursor = null
            if (sentStatus.isNotEmpty()) status.value = sentStatus
            sentStatus = ""
        }
        if (newSites) {
            newSites = false
            catalog.generation.value++
        }
    }

    private fun saveSeen(seen: JSONObject) {
        if (seen.length() > 1600) seen.keys().asSequence().toList().sortedBy { seen.optLong(it) }
            .take(seen.length() - 1400).forEach { seen.remove(it) }
        store.stage("link.seen",seen.toString())
    }

    override fun checkCurrent(): Unit = synchronized(store) {
        val current = Peer.read(store.json("link.peer"))
        if (!store.flag("link.enabled") || current == null || current.key != peer.key || current.pin != peer.pin ||
            revision != store.syncRevision.value || accountRevision != store.siteAccountRevision.value ||
            biliRevision != store.biliRevision.value || catalogRevision != catalog.generation.value || options != active(store))
            throw CancellationException("同步授权已更改")
    }
    override suspend fun accept(request: JSONObject): JSONObject {
        deliveredCursor = null
        sentDigests = emptyList()
        sentStatus = ""
        checkCurrent()
        val scopes = grant.checkRequest(request)
        val recent = request.opt("progress") == true
        val label = grant.direction.title
        if (!recent) status.value = "$label · 正在核对…"
        try {
            val items = request.getJSONArray("rows")
            val now = System.currentTimeMillis()
            val clock = request.getLong("clock")
            // Do not let a badly set clock turn an older remote revision into a future edit.
            require(clock in now - 60_000..now + 60_000)
            val remote = items.objects().map(SyncRow::read).filter { it.valid(scopes,now) && !sensitive(it) }
                .groupBy { it.key }.mapValues { it.value.maxBy(SyncRow::at) }
            val seen = store.json("link.seen")
            val known = catalog.entries.value.mapTo(mutableSetOf()) { linkAddress(it.origin) }
            val missing = remote.values.filter { it.scope == REPOS && linkAddress(it.id) !in known && !seen.has(it.identity) }
            val selected = rotateRows(missing,store.string("link.importCursor"),3)
            // Save the attempted cursor before I/O: failed roots and catalog-triggered
            // reconnects must not keep the same first three subscriptions forever.
            if (selected.isNotEmpty()) synchronized(store) {
                checkCurrent()
                store.put("link.importCursor",selected.last().identity)
            }
            val imports = coroutineScope {
                selected.map { async { readSharedRepository(it) } }.awaitAll().filterNotNull()
            }
            checkCurrent()
            currentCoroutineContext().ensureActive()
            val added = if (imports.isEmpty()) 0 else catalog.appendLinked(imports, authorize = ::checkCurrent)
            newSites = newSites || added > 0
            val candidateSites = catalog.linkedSites()
            val repos = catalog.entries.value
            if (scopes and PREFERENCES != 0) store.warmPreferences()
            val context = currentCoroutineContext()
            val result = synchronized(store) {
                context.ensureActive()
                checkCurrent()
                merge(scopes, remote, seen, candidateSites, repos, added, missing.size - added,
                    sendRows = grant.send && !request.optBoolean("skipReplyRows"), recent = recent)
            }
            store.flush()
            checkCurrent()
            if (recent) return result
            val time = SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date())
            val pending = result.getInt("deferred")
            sentStatus = "$label · $time" +
                (if (grant.receive) " · 本机更新 ${result.getInt("applied")} 条" else " · 已发送 ${result.getJSONArray("rows").length()} 条") +
                (if (pending > 0) " · $pending 条等待仓库、网络或容量恢复" else "") +
                (if (result.getInt("remaining") > 0) " · ${result.getInt("remaining")} 条待后续分批核对" else "") +
                (if (result.getInt("excluded") > 0) " · ${result.getInt("excluded")} 条不符合安全同步范围" else "")
            return result
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            status.value = "同步未完成，请检查两台设备的时间与存储空间，将自动重试"
            throw e
        }
    }

    private fun merge(mask: Int, remote: Map<String,SyncRow>, seen: JSONObject, sites: LinkedSiteIndex,
                      repos: List<Repository>, added: Int, skipped: Int, sendRows: Boolean, recent: Boolean): JSONObject {
        val now = System.currentTimeMillis()
        val candidates = mutableListOf<SyncRow>()
        var excluded = 0
        var pending = skipped
        var applied = added
        var remember = false
        fun mark(row: SyncRow) {
            if (seen.optLong(row.identity) >= row.at) return
            seen.put(row.identity,row.at)
            remember = true
        }
        fun send(row: SyncRow) {
            if (!sendRows) return
            if (recent && row.at <= seen.optLong(row.identity)) return
            if (row.valid(mask,now) && !sensitive(row)) {
                if (row.at > (remote[row.key]?.at ?: 0)) candidates += row
            } else if (row.at > 0) excluded++
        }
        if (mask and REPOS != 0) {
            val present = repos.mapTo(mutableSetOf()) { linkAddress(it.origin) }
            remote.values.filter { it.scope == REPOS && linkAddress(it.id) in present }.forEach(::mark)
            if (sendRows) repos.filter { SyncRow.publicRepository(it.origin) }.forEach {
                send(SyncRow(REPOS,linkAddress(it.origin),1,title = it.name))
            }
        }
        if (mask and PREFERENCES != 0) {
            val incoming=remote.values.asSequence().filter { it.scope==PREFERENCES }
                .associate { it.id to ChoiceRecord(it.value,it.at) }
            if (incoming.isNotEmpty()) applied+=store.mergePreferences(incoming)
            if (sendRows) for ((id,record) in store.preferenceSnapshot()) {
                send(SyncRow(PREFERENCES,id,record.at,value=record.value))
            }
        }
        for ((kind, name) in listOf(HISTORY to "history", FAVORITES to "favorites")) {
            if (mask and kind == 0) continue
            val bookmarks = store.array(name).objects().associateBy { it.text("identity") }.toMutableMap()
            val progress = if (kind == HISTORY) store.json("progress") else JSONObject()
            val edits = mutableMapOf<String,SyncRow>()
            remote.values.filter { it.scope == kind }.forEach { row ->
                val site = sites.incoming(row.site)
                if (site == null) { pending++; return@forEach }
                val key = row.copy(site=site.hash).filmId
                val current = bookmarks[key]
                if (current == null && seen.optLong(row.identity) >= row.at) return@forEach
                if (current != null && (kind == FAVORITES || current.optLong("updated",1) >= row.at)) {
                    if (current.optLong("updated",1) == row.at) mark(row)
                    return@forEach
                }
                val item = current ?: Film(site.hash,row.id,row.title,publicOnly = site.publicOnly).bookmark().put("identity",key)
                if (site.publicOnly) item.put("publicOnly",true)
                bookmarks[key] = item.put("updated",row.at)
                edits[key] = row
            }
            val ordered = bookmarks.values.sortedByDescending { it.optLong("updated",1) }
            val list = if (kind == HISTORY) ordered.take(300) else ordered
            val changed = mutableSetOf<String>()
            for (item in list) {
                val key = item.text("identity")
                val row = edits.remove(key) ?: continue
                if (kind == HISTORY) {
                    val last = Resume(row.line,row.episode,row.position,row.duration).json().put("updated",row.at)
                    progress.put(key,last)
                    if (row.episode.isNotBlank()) {
                        val episode = key + ":" + row.episode.sha256()
                        if ((progress.optJSONObject(episode)?.optLong("updated") ?: 0) < row.at) progress.put(episode,last)
                    }
                }
                mark(row)
                changed += key
                applied++
            }
            // Count only retained rows. A late page of older history must not create
            // hidden progress, advance the revision, or be reported as a successful save.
            pending += edits.size
            if (changed.isNotEmpty()) {
                if (kind == HISTORY) {
                    store.trimProgress(progress,list,changed)
                    store.stage("progress",progress.toString())
                }
                store.stage(name,JSONArray(list).toString())
            }
            if (sendRows) list.forEach { item ->
                val linked = sites.outgoing(item.text("site")) ?: return@forEach
                val p = Resume.read(progress.optJSONObject(item.text("identity")))
                send(SyncRow(kind,item.text("vod_id"),item.optLong("updated",1),linked,item.text("vod_name"),
                    p.line,p.episode,p.position,p.duration))
            }
        }
        if (remember) saveSeen(seen)
        val prefix = "$mask:${grant.direction.bits}:"
        val cursor = store.string("link.sendCursor").takeIf { it.startsWith(prefix) }?.removePrefix(prefix).orEmpty()
        // A progress exchange must not consume a page of an ordinary library sync.
        val batch = if (recent) SyncPage(candidates.sortedByDescending { it.at }.take(RECENT_ROWS),0)
            else batchRows(candidates,cursor)
        if (!recent && sendRows) deliveredCursor = if (batch.remaining == 0) "" else prefix + batch.nextCursor
        sentDigests = batch.rows.filter { it.scope != PREFERENCES }.map { it.identity to it.at }
        return JSONObject().put("rows",JSONArray(batch.rows.map { it.json() })).put("applied",applied).put("deferred",pending)
            .put("paged",true).put("remaining",batch.remaining).put("excluded",excluded)
    }

    companion object {
        fun selected(store: Vault) = SyncOptions.selected(store.string("link.scopes"),store.string("link.peer").isNotEmpty())
        private fun active(store: Vault) = synchronized(store) {
            val local = selected(store)
            if (store.flag("private")) local.copy(scopes = local.scopes and HISTORY.inv()) else local
        }
        fun scope(store: Vault) = active(store).scopes
        fun update(store: Vault, edit: (SyncOptions) -> SyncOptions) = synchronized(store) {
            val from = selected(store)
            val to = edit(from)
            if (to != from && to.direction != SyncDirection.NONE) {
                store.put("link.scopes", to.encode())
                store.put("link.importCursor", null)
                store.put("link.sendCursor", null)
            }
        }
    }
}
