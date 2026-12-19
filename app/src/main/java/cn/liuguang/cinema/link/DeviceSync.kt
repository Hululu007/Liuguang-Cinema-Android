package cn.liuguang.cinema.link

import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One instance per authenticated session. Settings are compared under the same lock as UI writes. */
internal class DeviceSync(private val store: Vault, private val catalog: Catalog, private val peer: Peer,
                          private val status: MutableStateFlow<String>) : SyncEndpoint {
    override val scopes = scope(store)
    override val changes = store.syncChanges
    private var newSites = false
    private var deliveredCursor: String? = null
    private var deliveredMask = 0
    override fun negotiated(mask: Int) {
        status.value = when {
            scopes == 0 -> "选择要同步的类别"
            mask == 0 -> "请在电脑端也开启对应类别"
            else -> "连接成功，准备同步"
        }
    }
    override fun delivered() {
        synchronized(store) {
            verify(deliveredMask)
            deliveredCursor?.let { next ->
                if (store.string("link.sendCursor") != next) store.put("link.sendCursor", next.ifEmpty { null })
            }
            deliveredCursor = null
        }
        if (newSites) {
            newSites = false
            catalog.generation.value++
        }
    }

    private fun verify(mask: Int) {
        if (!store.flag("link.enabled") || Peer.read(store.json("link.peer"))?.key != peer.key ||
            scope(store) and mask != mask) throw CancellationException("同步范围已更改")
    }
    override suspend fun accept(request: JSONObject, scopes: Int): JSONObject {
        deliveredCursor = null
        deliveredMask = scopes
        verify(scopes)
        status.value = "正在核对两台设备的记录…"
        try {
            val items = request.getJSONArray("rows")
            require(items.length() <= MAX_ROWS)
            val now = System.currentTimeMillis()
            val clock = request.getLong("clock")
            // Do not let a badly set clock turn an older remote revision into a future edit.
            require(clock in now - 60_000..now + 60_000)
            val remote = items.objects().map(SyncRow::read).filter { it.valid(scopes,now) }
                .groupBy { it.key }.mapValues { it.value.maxBy(SyncRow::at) }
            val seen = store.json("link.seen")
            val known = catalog.entries.value.map { it.origin }.toSet()
            val missing = remote.values.filter { it.scope == REPOS && it.id !in known && !seen.has(it.identity) }
            val selected = rotateRows(missing,store.string("link.importCursor"),3)
            // Save the attempted cursor before I/O: failed roots and catalog-triggered
            // reconnects must not keep the same first three subscriptions forever.
            if (selected.isNotEmpty()) store.put("link.importCursor",selected.last().identity)
            val imports = coroutineScope {
                selected.map { async { readSharedRepository(it) } }.awaitAll().filterNotNull()
            }
            verify(scopes)
            currentCoroutineContext().ensureActive()
            val added = if (imports.isEmpty()) 0 else catalog.appendLinked(imports)
            newSites = newSites || added > 0
            val candidateSites = catalog.sites().map { it.hash }.toSet()
            val repos = catalog.entries.value
            val result = synchronized(store) {
                verify(scopes)
                merge(scopes, remote, seen, candidateSites, repos, added, missing.size - added,
                    sendRows = !request.optBoolean("skipReplyRows"))
            }
            store.flush()
            verify(scopes)
            val time = SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date())
            val pending = result.getInt("deferred")
            status.value = "$time · 本机更新 ${result.getInt("applied")} 条" +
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

    private fun merge(mask: Int, remote: Map<String,SyncRow>, seen: JSONObject, sites: Set<String>,
                      repos: List<Repository>, added: Int, skipped: Int, sendRows: Boolean): JSONObject {
        val now = System.currentTimeMillis()
        val candidates = mutableListOf<SyncRow>()
        var excluded = 0
        var pending = skipped
        var applied = added
        var prefs = false
        var remember = false
        fun mark(row: SyncRow) {
            if (seen.optLong(row.identity) >= row.at) return
            seen.put(row.identity,row.at)
            remember = true
        }
        fun send(row: SyncRow) {
            if (!sendRows) return
            if (row.valid(mask,now)) {
                if (row.scope != PREFERENCES) mark(row)
                if (row.at > (remote[row.key]?.at ?: 0)) candidates += row
            } else if (row.at > 0) excluded++
        }
        if (mask and REPOS != 0) repos.filter { SyncRow.publicRepository(it.origin) }.forEach {
            send(SyncRow(REPOS,it.origin,1,title = it.name))
        }
        if (mask and PREFERENCES != 0) {
            for (name in Vault.preferences) {
                val saved = store.string(name)
                val local = if (name == "scale" && saved.isNotEmpty())
                    saved.toFloatOrNull()?.let { "%.4f".format(Locale.ROOT,it).trimEnd('0').trimEnd('.') }.orEmpty() else saved
                val at = if (local.isEmpty()) 0L else store.string("link.at.$name").toLongOrNull() ?: 1L
                val row = SyncRow(PREFERENCES,name,at,value = local)
                val other = remote[row.key]
                if (other != null && (other.at > at || other.at == at && other.value != local)) {
                    store.stage(name,other.value)
                    store.stage("link.at.$name",other.at.toString())
                    applied++
                    prefs = true
                } else send(row)
            }
        }
        if (prefs) store.syncedPreferences.value++
        for ((kind, name) in listOf(HISTORY to "history", FAVORITES to "favorites")) {
            if (mask and kind == 0) continue
            val bookmarks = store.array(name).objects().associateBy { it.text("identity") }.toMutableMap()
            val progress = if (kind == HISTORY) store.json("progress") else JSONObject()
            var changed = false
            remote.values.filter { it.scope == kind }.forEach { row ->
                if (row.site !in sites) { pending++; return@forEach }
                val key = row.filmId
                val current = bookmarks[key]
                if (current == null && seen.optLong(row.identity) >= row.at) return@forEach
                if (current != null && (kind == FAVORITES || current.optLong("updated",1) >= row.at)) return@forEach
                val item = current ?: Film(row.site,row.id,row.title).bookmark().put("identity",key)
                bookmarks[key] = item.put("updated",row.at)
                if (kind == HISTORY) {
                    val last = Resume(row.line,row.episode,row.position,row.duration).json().put("updated",row.at)
                    progress.put(key,last)
                    if (row.episode.isNotBlank()) progress.put(key + ":" + row.episode.sha256(),last)
                }
                mark(row)
                changed = true
                applied++
            }
            val list = bookmarks.values.sortedByDescending { it.optLong("updated",1) }
            if (changed) {
                if (kind == HISTORY) {
                    if (progress.length() > 2200) progress.keys().asSequence().toList()
                        .sortedBy { progress.optJSONObject(it)?.optLong("updated") ?: 0 }
                        .take(progress.length()-2200).forEach { progress.remove(it) }
                    store.stage("progress",progress.toString())
                }
                store.stage(name,JSONArray(if (kind == HISTORY) list.take(300) else list).toString())
            }
            if (sendRows) list.filter { it.text("site") in sites }.forEach { item ->
                val p = Resume.read(progress.optJSONObject(item.text("identity")))
                send(SyncRow(kind,item.text("vod_id"),item.optLong("updated",1),item.text("site"),item.text("vod_name"),
                    p.line,p.episode,p.position,p.duration))
            }
        }
        if (remember) {
            if (seen.length() > 1600) seen.keys().asSequence().toList().sortedBy { seen.optLong(it) }
                .take(seen.length() - 1400).forEach { seen.remove(it) }
            store.stage("link.seen",seen.toString())
        }
        val cursor = store.string("link.sendCursor").takeIf { it.startsWith("$mask:") }?.substringAfter(':').orEmpty()
        val batch = batchRows(candidates,cursor)
        if (sendRows) deliveredCursor = if (batch.remaining == 0) "" else "$mask:${batch.nextCursor}"
        return JSONObject().put("rows",JSONArray(batch.rows.map { it.json() })).put("applied",applied).put("deferred",pending)
            .put("paged",true).put("remaining",batch.remaining).put("excluded",excluded)
    }

    companion object {
        fun scope(store: Vault) = (store.string("link.scopes").toIntOrNull() ?: 0) and
            (if (store.flag("private")) ALL xor HISTORY else ALL)
    }
}
