package cn.liuguang.cinema.link

import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

/** Portable data is deliberately smaller than Vault. Never serialize a whole site, session, or player request. */
internal data class PortableLibrary(val rows: List<SyncRow>,val choices: Map<String,String>) {
    val repositories get() = rows.filter { it.scope == REPOS }
    val history get() = rows.count { it.scope == HISTORY }
    val favorites get() = rows.count { it.scope == FAVORITES }
    val size get() = rows.size + choices.size
    val summary get() = "${choices.size} 项偏好 · $history 条历史 · $favorites 条收藏 · ${repositories.size} 个订阅"
    fun filter(mask: Int) = PortableLibrary(rows.filter { it.scope and mask != 0 },
        if (mask and PREFERENCES != 0) choices else emptyMap())

    fun seal(password: CharArray): ByteArray {
        if (size == 0) throw UserProblem("所选范围暂无可备份的数据")
        val data = JSONObject().put("schema",1).put("settings",JSONObject(choices))
            .put("rows",JSONArray(rows.map { it.json() })).toString().toByteArray()
        return try { BackupFile.encrypt(data,password) } finally { data.fill(0) }
    }

    data class Report(val applied: Int, val skipped: Int, val pending: Int)

    /** Read the public configuration only after the user has reviewed the counts and destinations. */
    suspend fun restore(store: Vault, catalog: Catalog): Report = withContext(Dispatchers.IO) {
        val existing = catalog.entries.value.mapTo(mutableSetOf()) { linkAddress(it.origin) }
        val missing = repositories.filterNot { linkAddress(it.id) in existing }.distinctBy { linkAddress(it.id) }
        val imports = mutableListOf<Repository>()
        var used = 0L
        for (group in missing.chunked(3)) {
            if (used >= 24_000_000L) break
            val loaded = group.map { row -> async { readSharedRepository(row) } }.awaitAll()
            for (repo in loaded.filterNotNull()) {
                if (used + repo.catalogBytes > 24_000_000L) continue
                used += repo.catalogBytes
                imports += repo
            }
        }
        ensureActive()
        val added = if (imports.isEmpty()) 0 else catalog.appendLinked(imports,announce = true)
        val allowed = catalog.linkedSites()
        val result = synchronized(store) {
            var applied = added
            var pending = missing.size - added
            var changed = false
            val restore=choices.toMutableMap()
            if ("intro" in restore || "outro" in restore) {
                val old=restore["timing.global"] ?: store.string("timing.global")
                restore["timing.global"]=cn.liuguang.cinema.player.EpisodeTiming.migrate(
                    old,restore.remove("intro").orEmpty(),restore.remove("outro").orEmpty())
            }
            for ((key,value) in restore) {
                if (store.string(key) == value) continue
                store.put(key,value)
                changed = true
                applied++
            }
            if (changed) store.syncedPreferences.value++
            for ((kind,name) in listOf(HISTORY to "history", FAVORITES to "favorites")) {
                val incoming = rows.filter { it.scope == kind }
                if (incoming.isEmpty()) continue
                val current = store.array(name).objects().associateBy { it.text("identity") }.toMutableMap()
                val progress = if (kind == HISTORY) store.json("progress") else JSONObject()
                var updates = 0
                for (row in incoming.sortedByDescending { it.at }) {
                    val site = allowed.incoming(row.site)
                    if (site == null) { pending++; continue }
                    val key = row.copy(site=site.hash).filmId
                    val old = current[key]
                    if (old != null && (kind == FAVORITES || old.optLong("updated",1) >= row.at)) continue
                    // Adding an older archive must not evict existing items at the history limit.
                    if (old == null && kind == HISTORY && current.size >= 300) { pending++; continue }
                    val book = old ?: Film(site.hash,row.id,row.title,publicOnly = site.publicOnly).bookmark().put("identity",key)
                    current[key] = book.put("updated",row.at)
                    if (kind == HISTORY) {
                        val last = Resume(row.line,row.episode,row.position,row.duration).json().put("updated",row.at)
                        progress.put(key,last)
                        if (row.episode.isNotBlank()) {
                            val episodeKey = key + ":" + row.episode.sha256()
                            val prior = progress.optJSONObject(episodeKey)
                            if (prior == null || prior.optLong("updated") < row.at) progress.put(episodeKey,last)
                        }
                    }
                    updates++
                }
                if (updates == 0) continue
                if (kind == HISTORY) {
                    if (progress.length() > 2200) progress.keys().asSequence().filter { ':' in it }
                        .sortedBy { progress.optJSONObject(it)?.optLong("updated") ?: 0 }.take(progress.length() - 2200)
                        .toList().forEach { progress.remove(it) }
                    store.put("progress",progress)
                }
                store.put(name,JSONArray(current.values.sortedByDescending { it.optLong("updated",1) }))
                applied += updates
            }
            Report(applied,size - applied - pending,pending)
        }
        store.flush()
        result
    }

    companion object {
        private val booleans = setOf("motion","next","resume","awake","adaptive","tilt","gestureBoost","gestureLight",
            "subtitlePlain","subtitleAuto","subBold","danmaku","mix","tunnel","aac","weak","faceDown","preload","filter",
            "dm.outline","dm.bold","dm.scroll","dm.top","dm.bottom","dm.colorful","dm.reverse","dm.special","dm.cache","dm.shadow","player.inline")
        private val values = mapOf(
            "size" to setOf("小","中","大"), "optics" to setOf("auto","rest","off"),
            "theme" to Appearance.fixed + "system",
            Appearance.LIGHT to Appearance.lightKeys, Appearance.DARK to Appearance.darkKeys,
            "engine" to setOf("exo","ijk"), "decoder" to setOf("hardware","soft","auto"),
            "render" to setOf("surface","texture"), "aspect" to setOf("0","1","2","3"),
            "routes" to setOf("auto","retry","manual"), "color" to setOf("auto","hdr"),
            "backgroundMode" to setOf("pause","pip","audio"), "buffer" to setOf("1","2","3","4"),
            "speed" to setOf("0.5","0.75","1.0","1.25","1.5","1.75","2.0","2.5","3.0"),
            "seek" to setOf("5","10","15","30"),
            "subTone" to setOf("0","1","2","3"),
            "dm.density" to setOf("0","1","2","3"),
            "dm.color" to setOf("0","1","2","3","4")
        )
        private val fields = booleans + values.keys + (LinkedChoices.keys.filterNot {
            it.startsWith("pc.") || it=="updates.autoCheck" || it=="discovery.suggest" || it=="discovery.popular"
        }) + setOf("intro","outro","scale","danmakuSize","danmakuAlpha","subSize","subAlpha","subBackground","subPosition","dm.advance",
            "dm.speed","dm.area","dm.spacing","dm.stroke","dm.tint")
        private fun valid(key: String, value: String) = when (key) {
            in booleans -> value == "true" || value == "false"
            "intro","outro" -> value.length in 1..3 && value.toIntOrNull() in 0..600
            "dm.area" -> value.length in 2..3 && value.toIntOrNull() in 10..100
            "dm.tint" -> value.length in 1..8 && value.toIntOrNull() in 0..0xffffff
            "scale","subSize","subAlpha","subBackground","subPosition","danmakuSize","dm.speed","dm.spacing","dm.stroke" -> {
                val range = when (key) {
                    "dm.speed" -> cn.liuguang.cinema.player.DanmakuStyle.speeds
                    "dm.spacing" -> cn.liuguang.cinema.player.DanmakuStyle.spacings
                    "dm.stroke" -> cn.liuguang.cinema.player.DanmakuStyle.strokes
                    "scale" -> TextSizes.scale
                    "subSize" -> TextSizes.subtitles
                    "subAlpha" -> .25f..1f
                    "subBackground" -> 0f..1f
                    "subPosition" -> 0f..0.4f
                    else -> TextSizes.comments
                }
                value.length in 1..12 && value.toFloatOrNull()?.let { it.isFinite() && it in range } == true
            }
            "danmakuAlpha" -> value.length in 2..3 && value.toIntOrNull() in 51..255
            "dm.advance" -> value.length in 1..6 && value.toIntOrNull() in -15000..15000
            else -> values[key]?.contains(value) == true || key in LinkedChoices.keys && value!=LinkedChoices.RESET && LinkedChoices.valid(key,value)
        }
        fun capture(store: Vault, catalog: Catalog): PortableLibrary {
            val repos = catalog.entries.value
            val sites = catalog.linkedSites()
            val now = System.currentTimeMillis()
            val out = mutableListOf<SyncRow>()
            repos.asSequence().filter { SyncRow.publicRepository(it.origin) }.take(80).forEach {
                val row = SyncRow(REPOS,linkAddress(it.origin),1,title = it.name)
                if (row.valid(REPOS,now)) out += row
            }
            val prefs = synchronized(store) {
                for ((kind,name) in listOf(HISTORY to "history", FAVORITES to "favorites")) {
                    val progress = if (kind == HISTORY) store.json("progress") else JSONObject()
                    for (entry in store.array(name).objects().take(if (kind == HISTORY) 300 else 2000)) {
                        val linked = sites.outgoing(entry.text("site")) ?: continue
                        val p = Resume.read(progress.optJSONObject(entry.text("identity")))
                        val row = SyncRow(kind,entry.text("vod_id"),entry.optLong("updated",1),entry.text("site"),
                            entry.text("vod_name"),p.line,p.episode,p.position,p.duration)
                        if (row.valid(kind,now) && row.filmId == entry.text("identity")) out += row.copy(site=linked)
                    }
                }
                fields.filter { ChoiceRecord.key(it)==it && it!="intro" && it!="outro" }
                    .associateWith { store.string(it) }.filter { (k,v) -> valid(k,v) }
            }
            return PortableLibrary(out,prefs)
        }
        fun open(bytes: ByteArray,password: CharArray): PortableLibrary {
            val data = BackupFile.decrypt(bytes,password)
            return try { decode(RepositoryInput.normalizeJson(data.toString(Charsets.UTF_8))) }
            catch (_: Exception) { throw UserProblem("备份结构或数据不符合要求，未导入") }
            finally { data.fill(0) }
        }
        internal fun decode(text: String): PortableLibrary {
            val doc = JSONObject(text)
            require(doc.getInt("schema") == 1)
            val raw = doc.getJSONObject("settings")
            val settings = fields.filter(raw::has).associateWith { raw.getString(it) }
            require(settings.size == raw.length() && settings.keys.map(ChoiceRecord.Companion::key).distinct().size==settings.size &&
                settings.all { (k,v) -> valid(k,v) })
            val list = doc.getJSONArray("rows")
            require(list.length() <= 2380)
            val rows = list.objects().map(SyncRow::read)
            val now = System.currentTimeMillis()
            require(list.length() == rows.size && rows.distinctBy { it.key }.size == rows.size)
            require(rows.all { row ->
                row.valid(REPOS or HISTORY or FAVORITES,now) && row.value.isEmpty() &&
                    (row.scope != REPOS || (row.site.isEmpty() && row.line.isEmpty() && row.episode.isEmpty()))
            })
            return PortableLibrary(rows,settings).also {
                require(it.size > 0 && it.history <= 300 && it.favorites <= 2000 && it.repositories.size <= 80)
            }
        }
    }
}

internal suspend fun readSharedRepository(row: SyncRow): Repository? {
    if (row.scope != REPOS || !SyncRow.publicRepository(row.id)) return null
    return try {
        val answer = RepositoryTransport.fetch(row.id,publicOnly = true,timeoutSeconds = 9)
        require(SyncRow.publicRepository(answer.url))
        val config = RepositoryInput.document(RepositoryTransport.content(answer),answer.url)
        val repo = CatalogCodec.repository(row.id,row.title,config,fromPeer = true,address = answer.url)
        repo.takeIf { it.hasContent }
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) { null }
}
