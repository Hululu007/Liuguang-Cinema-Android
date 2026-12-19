package cn.liuguang.cinema.player

import cn.liuguang.cinema.data.Playback
import cn.liuguang.cinema.data.episodeKey
import cn.liuguang.cinema.data.UserProblem
import cn.liuguang.cinema.data.Vault
import kotlinx.coroutines.*

internal data class CommentPreference(
    val source: String = AUTO,
    val order: String = orders.first(),
    val aggregate: List<CommentSource> = providers,
    val aggregateOrder: List<CommentSource> = providers
) {
    fun groups(hasAccount: Boolean): List<List<CommentSource>> {
        val sequence = if (source == AUTO) order.split(',') else listOf(source)
        return sequence.mapNotNull {
            when (it) {
                BILI -> listOf(CommentSource.Bili)
                AGGREGATE -> aggregate.takeIf(List<CommentSource>::isNotEmpty)
                DANDAN -> if (hasAccount) listOf(CommentSource.Dandan) else null
                else -> null
            }
        }
    }
    companion object {
        const val AUTO = "auto"
        const val BILI = "bilibili"
        const val AGGREGATE = "aggregate"
        const val DANDAN = "dandanplay"
        const val ORIGINAL = "origin"
        const val AGGREGATE_ORDER_KEY = "dm.aggregate.order"
        val choices = linkedMapOf(
            AUTO to "智能匹配", DANDAN to "弹弹play", BILI to "哔哩哔哩",
            AGGREGATE to "其他聚合", ORIGINAL to "来源自带 / 本地文件"
        )
        val providers = listOf(CommentSource.Tencent, CommentSource.Iqiyi, CommentSource.Aiyifan, CommentSource.Renren)
        val orders = listOf(
            "bilibili,aggregate,dandanplay", "bilibili,dandanplay,aggregate",
            "aggregate,bilibili,dandanplay", "aggregate,dandanplay,bilibili",
            "dandanplay,bilibili,aggregate", "dandanplay,aggregate,bilibili"
        )
        fun describe(order: String) = order.split(',').joinToString(" → ") { choices.getValue(it) }
        fun switch(source: CommentSource) = "dm.provider." + source.name.lowercase()
        fun parseAggregateOrder(raw: String): List<CommentSource> {
            val out = ArrayList<CommentSource>(providers.size)
            if (raw.isNotBlank()) {
                for (part in raw.split(',')) {
                    val key = part.trim().lowercase()
                    val match = providers.firstOrNull { it.name.lowercase() == key }
                    if (match != null && match !in out) out += match
                }
            }
            for (p in providers) if (p !in out) out += p
            return out
        }
        fun encodeAggregateOrder(list: List<CommentSource>): String =
            parseAggregateOrder(list.joinToString(",") { it.name.lowercase() }).joinToString(",") { it.name.lowercase() }
        fun read(v: Vault): CommentPreference {
            val orderedProviders = parseAggregateOrder(v.string(AGGREGATE_ORDER_KEY))
            return CommentPreference(
                source = v.string("dm.source").takeIf { it in choices } ?: AUTO,
                order = v.string("dm.order").takeIf { it in orders } ?: orders.first(),
                aggregate = orderedProviders.filter { v.flag(switch(it), true) },
                aggregateOrder = orderedProviders
            )
        }
    }
}

/** Owned by the playback UI. Reserve before opening a URI or starting HTTP,
 * so an older response cannot displace a later choice, even on A → B → A. */
internal class CommentLoads {
    private var generation = 0L
    private var manual = false
    fun invalidate() { generation++; manual = false }
    fun begin(automatic: Boolean): Long? {
        if (automatic && manual) return null
        manual = !automatic
        return ++generation
    }
    fun valid(ticket: Long, key: String, active: String?) = ticket == generation && key == active
    fun finish(ticket: Long) { if (ticket == generation) manual = false }
    fun importing() = manual
}

/** Process-local failure isolation for automatic queries. Manual retries always bypass it. */
internal class CommentHealth(private val clock: ()->Long = { System.nanoTime()/1_000_000L }) {
    private val failures=IntArray(CommentSource.entries.size)
    private val until=LongArray(failures.size)
    @Synchronized fun cooling(source: CommentSource): Boolean {
        val i=source.ordinal
        if (failures[i]<3) return false
        if (clock()<until[i]) return true
        failures[i]=0
        return false
    }
    @Synchronized fun record(source: CommentSource, failed: Boolean) {
        val i=source.ordinal
        if (!failed) failures[i]=0
        else if (++failures[i]>=3) until[i]=clock()+180_000L
    }
}

internal data class ReadyComments(val window: CommentWindow, val cues: List<TimedText.Cue>)

/** Desktop-parity online comment matching with hedged priority order.
 * Never sends a stream URL, local file path, or account credentials. */
internal object CommentMatcher {
    private const val HEDGE_DELAY_MS = 800L
    private val mediaExtension = Regex(
        """(?i)\.(mp4|avi|mkv|ts|mts|m2ts|mov|flv|f4v|webm|m4v|rmvb|rm|wmv|asf|divx|vob|mpg|mpeg|3gp|ogv|iso|m3u8)$"""
    )
    private val bracketTag = Regex("""[\[【(（][^\]】)）]{1,40}[\]】)）]""")
    private val releaseNoise = Regex(
        """(?i)\b(?:2160p|1080p|720p|480p|4k|8k|hdr10\+?|hdr|dv|dolby[\s._-]*vision|web[\s._-]*dl|webrip|bluray|bdrip|remux|hevc|h\.?265|x265|h\.?264|x264|10bit|aac|dts|atmos|hq|hd|uhd)\b.*$"""
    )
    private val episodeSuffix = Regex("""(?i)(?:[\s._-]+(?:s\d{1,2}e\d{1,4}|ep?\.?\s*\d{1,4}|第\s*\d{1,4}\s*[集话期章]))(?:[\s._-].*)?$""")
    private val embeddedEpisode = Regex("""(?i)(?:s\d{1,2}e0*(\d{1,4})|(?<![a-z])ep?\.?\s*0*(\d{1,4})(?![a-z0-9])|第\s*0*(\d{1,4})\s*[集话期章])""")
    private val editionSuffix = Regex("""(?i)(?:第[一二三四五六七八九十0-9]+季|国语版?|粤语版?|台配版?|中字|未删减版?|加长版?|蓝光|高清|4k)$""")
    private val extraLabel = Regex("预告|花絮|先导片|试看|片花|预览|番外|彩蛋|特典|(?i)trailer")
    private val combined = Regex("""\d\s*(?:至|~|&|和|-)\s*(?:第|[Ee][Pp]?)?\s*\d|连播|合集""")
    private val markup = Regex("""[\s·:：_\-–—，,。!！()（）]+""")

    fun title(item: Playback): String {
        val raw = item.film.name.substringAfterLast('/').substringAfterLast('\\')
            .substringBefore('?').substringBefore('#').trim()
        if (raw.isEmpty() || "://" in raw) return raw.take(80)
        val noExt = raw.replace(mediaExtension, "").trim()
        val cleaned = noExt
            .replace(bracketTag, " ")
            .replace(episodeSuffix, "")
            .replace(releaseNoise, "")
            .replace(Regex("""[._]+"""), " ")
            .replace(Regex("""\s{2,}"""), " ")
            .trim()
        return cleaned.ifBlank { noExt }.take(80)
    }

    fun episodeNumber(item: Playback): Int? {
        val epName = item.episode.name.takeUnless { it == item.film.name }.orEmpty()
        if (extraLabel.containsMatchIn(epName) || combined.containsMatchIn(epName)) return null
        val marker=episodeKey(epName)
        if (marker.startsWith("episode:")) return marker.substringAfterLast(':').toIntOrNull()?.takeIf { it>0 }
        CommentCatalog.number(epName)?.takeUnless { it in 1900..2099 || it in setOf(1080,1440,2160,4320) }?.let { return it }
        for (candidate in listOf(epName, item.episode.name, item.film.name)) {
            if (candidate.isBlank()) continue
            val m = embeddedEpisode.find(candidate) ?: continue
            val num = (1..3).firstNotNullOfOrNull { m.groupValues.getOrNull(it)?.toIntOrNull() }
                ?.takeIf { it > 0 }
            if (num != null) return num
        }
        return null
    }

    fun maySend(item: Playback, privateMode: Boolean, fromCatalog: Boolean): Boolean {
        if (privateMode || item.audio || item.live || item.cast != null) return false
        if (item.film.site == "bili" || item.biliAccess!=null) return false
        val rawName = item.film.name.trim()
        if (rawName.isEmpty() || "://" in rawName || rawName.any { it.isISOControl() }) return false
        val clean = title(item)
        if (clean.length !in 1..80 || "://" in clean || clean.any { it.isISOControl() }) return false
        return fromCatalog || item.film.site.startsWith("server:") ||
            item.film.site in setOf("local", "direct", "download", "ephemeral:direct", "ephemeral:magnet")
    }

    private fun normalized(s: String) = s.lowercase().replace(markup, "")
    private fun baseNormalized(s: String) = normalized(s.replace(bracketTag, "").replace(editionSuffix, ""))

    fun choose(shows: List<CommentSeries>, name: String, year: String, edition:CommentEdition?=null): List<CommentSeries> {
        val target = normalized(name)
        if (target.isEmpty()) return emptyList()
        val eligible=if (edition==null) shows else shows.filter(edition::accepts)
        val exact = eligible.filter { normalized(it.title) == target }
        val pool = if (exact.isNotEmpty()) exact else {
            val baseTarget = baseNormalized(name)
            if (baseTarget.length < 2) emptyList()
            else eligible.filter { !extraLabel.containsMatchIn(it.title) && baseNormalized(it.title) == baseTarget }
        }
        if (pool.isEmpty()) return emptyList()
        val y = year.takeIf { it.matches(Regex("[12][0-9]{3}")) }
        val known = pool.map { it.year }.filter { it.matches(Regex("[12][0-9]{3}")) }.distinct()
        if (y == null && known.size > 1) return emptyList()
        val valid = when {
            y == null || known.isEmpty() -> pool
            y !in known -> emptyList()
            else -> pool.filter { it.year == y }
        }
        return valid.groupBy { it.source }.values.mapNotNull { it.singleOrNull() }
    }

    fun episode(entries: List<CommentEpisode>, number: Int?, single: Boolean): CommentEpisode? {
        if (number != null) return entries.singleOrNull { it.number == number }
        if (!single) return null
        return entries.singleOrNull()
            ?: entries.filterNot { extraLabel.containsMatchIn(it.title) }.singleOrNull()
    }

    suspend fun match(
        api: CommentCatalog,
        item: Playback,
        groups: List<List<CommentSource>>,
        stamp: Long,
        duration: Long,
        searching: (String) -> Unit
    ): ReadyComments? {
        val name = title(item)
        if (name.isBlank() || name.contains("://") || item.film.name.contains("://")) return null
        val number = episodeNumber(item)
        val single = item.currentLine.episodes.size <= 1
        if (number == null && (!single || extraLabel.containsMatchIn(item.episode.name))) return null
        if (groups.isEmpty()) return null

        val edition=CommentEdition(item)
        val route="match|"+listOf(edition.cacheKey,item.historyKey,name,number,single,groups).joinToString("\u0000")
        var priorFailed=false
        api.archive?.read(route)?.let { record ->
            if (record.miss) return null
            val source=record.source
            if (source!=null && groups.any { source in it }) {
                try {
                    val saved=CommentMatch(source,CommentEpisode(record.id,item.episode.name,number),name)
                    val window=CommentWindow(api,saved,"","",automatic=true)
                    if (!window.segmented && record.cues.isNotEmpty()) {
                        window.prime(record.cues)
                        return ReadyComments(window,record.cues)
                    }
                    var cues=emptyList<TimedText.Cue>()
                    withTimeoutOrNull(8_000L) { window.update(stamp,duration) { cues=it } }
                    if (cues.isNotEmpty()) return ReadyComments(window,cues)
                    priorFailed=true
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { priorFailed=true }
            }
        }
        suspend fun lookup(source: CommentSource): Pair<ReadyComments?,Boolean> {
            if (api.health?.cooling(source)==true) return null to true
            var complete=false
            val hit=try {
                withTimeoutOrNull(8_000L) {
                    val result=api.search(name,listOf(source))
                    if (result.failures.isNotEmpty()) return@withTimeoutOrNull null
                    val candidate=choose(result.shows,name,edition.year,edition).singleOrNull()
                    val show=candidate?.let { api.forMatching(it,number) }?.takeIf(edition::accepts)
                    val entry=show?.let { episode(it.embedded,number,single) }
                    if (show!=null && entry!=null && edition.compatibleLength(entry,duration)) {
                        val window=CommentWindow(api,CommentMatch(source,entry,show.title),"","",automatic=true)
                        var cues=emptyList<TimedText.Cue>()
                        window.update(stamp,duration) { cues=it }
                        if (cues.isNotEmpty()) return@withTimeoutOrNull ReadyComments(window,cues)
                        // An empty slice does not establish that the rest of the episode is empty.
                        if (window.segmented) return@withTimeoutOrNull null
                    }
                    complete=true
                    null
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { null }
            currentCoroutineContext().ensureActive()
            val failed=hit==null && !complete
            api.health?.record(source,failed)
            return hit to failed
        }
        return coroutineScope {
            val tasks = arrayOfNulls<Deferred<Pair<ReadyComments?, Boolean>>>(groups.size)
            fun startGroup(idx: Int): Deferred<Pair<ReadyComments?, Boolean>> {
                tasks[idx]?.let { return it }
                val job = async {
                    val lookups=groups[idx].distinct().map { async { lookup(it) } }
                    var failed=false
                    try {
                        // Independent budgets prevent a stalled provider from erasing faster replies.
                        // Await in configured order, even when lower priority results are already ready.
                        for (pending in lookups) {
                            val (result,error)=pending.await()
                            if (result!=null) return@async result to failed
                            if (error) failed=true
                        }
                        null to failed
                    } finally { lookups.forEach { it.cancel() } }
                }
                tasks[idx] = job
                return job
            }

            var unavailable = priorFailed
            try {
                for (i in groups.indices) {
                    ensureActive()
                    searching(groups[i].joinToString("、") { it.label })
                    val currentTask = startGroup(i)
                    // Desktop-style hedged lookup: if source i hasn't finished after 800ms,
                    // speculatively warm source i+1 while still strictly preferring source i's result.
                    if (i + 1 < groups.size && !currentTask.isCompleted) {
                        withTimeoutOrNull(HEDGE_DELAY_MS) { currentTask.join() }
                        if (!currentTask.isCompleted && isActive) startGroup(i + 1)
                    }
                    val (result, failed) = currentTask.await()
                    ensureActive()
                    if (result != null) {
                        tasks.forEach { it?.cancel() }
                        val match=result.window.match
                        val snapshot=if (result.window.segmented) emptyList() else result.cues
                        api.archive?.write(route,CommentArchive.Record(snapshot,match.source,match.episode.id))
                        return@coroutineScope result
                    }
                    if (failed) unavailable = true
                }
            } finally {
                tasks.forEach { it?.cancel() }
            }
            if (unavailable) throw UserProblem("部分弹幕源暂时不可用，可稍后重试或手动搜索")
            api.archive?.write(route,CommentArchive.Record())
            null
        }
    }
}
