package cn.liuguang.cinema.player

import cn.liuguang.cinema.data.Playback
import cn.liuguang.cinema.data.UserProblem
import cn.liuguang.cinema.data.Vault
import kotlinx.coroutines.*

internal data class CommentPreference(
    val source: String = AUTO,
    val auto: Boolean = true,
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
                auto = v.flag("dm.auto", true),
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
    private val extraLabel = Regex("预告|花絮|先导片|试看|片花|预览|(?i)trailer")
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
        CommentCatalog.number(epName)?.let { return it }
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
        if (item.film.site == "bili") return false
        val rawName = item.film.name.trim()
        if (rawName.isEmpty() || "://" in rawName || rawName.any { it.isISOControl() }) return false
        val clean = title(item)
        if (clean.length !in 1..80 || "://" in clean || clean.any { it.isISOControl() }) return false
        return fromCatalog || item.film.site.startsWith("server:") ||
            item.film.site in setOf("local", "direct", "download", "ephemeral:direct", "ephemeral:magnet")
    }

    private fun normalized(s: String) = s.lowercase().replace(markup, "")
    private fun baseNormalized(s: String) = normalized(s.replace(bracketTag, "").replace(editionSuffix, ""))

    fun choose(shows: List<CommentSeries>, name: String, year: String): List<CommentSeries> {
        val target = normalized(name)
        if (target.isEmpty()) return emptyList()
        val exact = shows.filter { normalized(it.title) == target }
        val pool = if (exact.isNotEmpty()) exact else {
            val baseTarget = baseNormalized(name)
            if (baseTarget.length < 2) emptyList()
            else shows.filter { !extraLabel.containsMatchIn(it.title) && baseNormalized(it.title) == baseTarget }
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
        if (number == null && !single) return null
        if (groups.isEmpty()) return null

        return coroutineScope {
            val tasks = arrayOfNulls<Deferred<Pair<ReadyComments?, Boolean>>>(groups.size)
            fun startGroup(idx: Int): Deferred<Pair<ReadyComments?, Boolean>> {
                tasks[idx]?.let { return it }
                val group = groups[idx]
                val job = async {
                    var hadError = false
                    val hit = withTimeoutOrNull(12_000) {
                        val candidates = api.search(name, group)
                        if (candidates.failures.isNotEmpty()) hadError = true
                        val matchedBySource = choose(candidates.shows, name, item.film.year)
                            .associateBy { it.source }
                        // Evaluate hits strictly in the user-configured order of providers within this group.
                        for (provider in group) {
                            val show = matchedBySource[provider] ?: continue
                            try {
                                val entry = episode(api.episodes(show, number), number, single) ?: continue
                                val match = CommentMatch(show.source, entry, show.title)
                                val window = CommentWindow(api, match, "", "")
                                var cues = emptyList<TimedText.Cue>()
                                window.update(stamp, duration) { cues = it }
                                if (cues.isNotEmpty()) return@withTimeoutOrNull ReadyComments(window, cues)
                            } catch (ex: CancellationException) {
                                throw ex
                            } catch (_: Exception) {
                                hadError = true
                            }
                        }
                        null
                    }
                    if (hit == null && !isActive) hadError = true
                    hit to hadError
                }
                tasks[idx] = job
                return job
            }

            var unavailable = false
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
                        return@coroutineScope result
                    }
                    if (failed) unavailable = true
                }
            } finally {
                tasks.forEach { it?.cancel() }
            }
            if (unavailable) throw UserProblem("部分弹幕源暂时不可用，可稍后重试或手动搜索")
            null
        }
    }
}
