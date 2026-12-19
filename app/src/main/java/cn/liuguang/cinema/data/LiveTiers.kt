package cn.liuguang.cinema.data

import cn.liuguang.cinema.catalog.needsWindow

/** A catalog live quality points into the original directory, not a transport URL. */
@ConsistentCopyVisibility
data class LiveTier internal constructor(val name: String, val line: Int, val index: Int, val bps: Long,
                                        internal val height: Int = 0, internal val fps: Int = 0) {
    internal fun selected(item: Playback) = line==item.line && index==item.index

    // A directory label can disagree with the actual advertised bandwidth or
    // decode load. Never infer a lower cost from the name against measured units.
    internal fun allowsDownshift(to: LiveTier): Boolean {
        if (bps>0 && to.bps>=bps) return false
        if (height==0 || to.height==0) return true
        if (to.height>height) return false
        return fps==0 || to.fps==0 || to.height.toLong()*to.height*to.fps <= height.toLong()*height*fps
    }
}

// Accept the two orthogonal arrangements used by live directories. The caller
// already validated an owned, non-peer FLV response. No ordinary episode, site
// name, empty row or loose substring match is evidence of a switchable rendition.
private val tierName = Regex("""(?i)^(原画|蓝光|超清|高清|标清|流畅)(?:(?:\s*(\d{1,2}(?:\.\d{1,2})?)\s*M(?:bps)?)|(?:\s*(2160|1440|1080|720|540|480|360)P(24|25|30|50|60|90|120)?))?$""")
private val mirrorName = Regex("""^线路\s*(?:[0-9]{1,4}|[一二三四五六七八九十])$""")
private val grades = listOf("原画","蓝光","超清","高清","标清","流畅")

private fun List<LiveTier>.ranked(): List<LiveTier>? {
    if (size !in 2..16) return null
    val parsed = map { item ->
        if (item.name.length !in 1..32) return null
        val match = tierName.matchEntire(item.name.trim()) ?: return null
        val rate = match.groupValues[2].toDoubleOrNull()?.let { (it*1_000_000).toLong() } ?: 0L
        if (match.groupValues[2].isNotEmpty() && rate<=0) return null
        grades.indexOf(match.groupValues[1]) to item.copy(bps=rate,
            height=match.groupValues[3].toIntOrNull() ?: 0, fps=match.groupValues[4].toIntOrNull() ?: 0)
    }
    // Do not assume two editions of an equal grade are interchangeable.
    for (same in parsed.groupBy({ it.first },{ it.second }).values) {
        if (same.size==1) continue
        if (same.all { it.bps>0 } && same.distinctBy { it.bps }.size==same.size) continue
        if (same.any { it.height==0 }) return null
        for (atHeight in same.groupBy { it.height }.values) {
            if (atHeight.size>1 && (atHeight.any { it.fps==0 } || atHeight.distinctBy { it.fps }.size!=atHeight.size))
                return null
        }
    }
    return parsed.sortedWith(compareBy<Pair<Int,LiveTier>> { it.first }.thenByDescending { it.second.bps }
        .thenByDescending { it.second.height }.thenByDescending { it.second.fps }).map { it.second }
}

internal fun Playback.withLiveTiers(): Playback {
    if (live || audio || cast!=null || cacheId.isNotBlank() || streams.isNotEmpty() || audioStream.isNotBlank() ||
        film.lines.size !in 1..16 || film.lines.getOrNull(line)?.episodes?.getOrNull(index)==null) return this
    val row = currentLine.episodes
    if (row.size !in 1..16) return this
    val names = row.map { it.name.trim() }
    if (names.distinct().size != names.size) return this
    val tiers = if (names.all { it.length<=16 && mirrorName.matches(it) }) {
        // Each row is a quality. Hold the exact mirror and its position fixed.
        if (film.lines.any { other -> other.episodes.size != row.size ||
            other.episodes.indices.any { other.episodes[it].name.trim() != names[it] } }) return this
        film.lines.mapIndexed { i,l -> LiveTier(l.name,i,index,0L) }
    } else {
        // Each column is a quality. Never switch rows or infer from unrelated titles.
        row.mapIndexed { i,ep -> LiveTier(ep.name,line,i,0L) }
    }.ranked() ?: return this
    if (tiers.any { film.lines[it.line].episodes[it.index].url.isBlank() }) return this
    return copy(live=true,start=0,liveTiers=tiers)
}

/** Resolve only the requested quality. Directory permissions and response type
 * must still match when the handoff completes. Do not inherit an old ticket. */
internal suspend fun Catalog.prepareLiveTier(item: Playback, tier: LiveTier): Playback? {
    if (!item.live || tier !in item.liveTiers || tier.selected(item) ||
        !ownsPlaybackProxy(item.episode.url,item.film.site)) return null
    val site = find(item.film.site) ?: return null
    val epoch = playbackRevision
    if (site.fromPeer || !authorized(site) || site.needsWindow("player",item.film.lines[tier.line].name)) return null
    val next = item.selectEpisode(tier.line,tier.index).copy(headers=site.headers)
    val ready = preparePlayback(next)
    if (epoch!=playbackRevision || find(site.hash)!==site || !authorized(site)) return null
    return ready.takeIf { it.live && it.liveTiers==item.liveTiers && tier.selected(it) &&
        ownsPlaybackProxy(it.episode.url,site.hash) }
}

/** A continuous transport may only report bandwidth on close. Do not use a
 * stale throughput sample or infer headroom from a producer's fixed bitrate.
 * React only after playback began. A new selection owns a new pressure window. */
internal class LivePressure {
    private var previous = -1L
    private var current = -1L
    private var retryAfter = 0L

    fun stall(now: Long) {
        previous = current
        current = now
    }

    fun reset() {
        previous = -1L
        current = -1L
        retryAfter = 0L
    }

    fun lower(item: Playback,now: Long,waiting: Boolean,remaining: Long): LiveTier? {
        if (!waiting || current < 0 || now < retryAfter || remaining > 1500) return null
        if (now-current < 2800 && (previous < 0 || current-previous !in 1..18_000)) return null
        val at = item.liveTiers.indexOfFirst { it.selected(item) }
        if (at < 0) return null
        val from = item.liveTiers[at]
        val tier = item.liveTiers.asSequence().drop(at+1).firstOrNull(from::allowsDownshift) ?: return null
        previous = -1L
        current = -1L
        retryAfter = now + 12_000
        return tier
    }
}
