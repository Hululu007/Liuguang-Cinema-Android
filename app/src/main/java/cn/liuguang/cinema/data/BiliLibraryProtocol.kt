package cn.liuguang.cinema.data

import org.json.JSONObject

/** Only Bilibili's own media IDs can cross the account/library boundary.
 * Repository labels, guessed episode names and linked progress are not proof. */
internal object BiliLibraryProtocol {
    private val bv = Regex("BV[0-9a-zA-Z]{10}")
    private val av = Regex("av[1-9][0-9]{0,18}")
    private val code = Regex("[0-9a-fA-F]{32}")
    private const val LIMIT_SECONDS = 7L*24*60*60

    fun csrf(header: String) = header.split(';').map(String::trim)
        .filter { it.startsWith("bili_jct=") }.singleOrNull()?.substringAfter('=')
        ?.takeIf { it.matches(code) }.orEmpty()

    fun ugc(id: String) = id.matches(bv) || id.matches(av) && id.drop(2).toLongOrNull() != null

    fun discoveryRequest(region: Category,term: String,order: Int,duration: Int,videoOnly: Boolean): CatalogRequest {
        val text = term.trim().take(128)
        if (text.isEmpty()) return CatalogRequest("category",region.id)
        if (ugc(text) || text.matches(Regex("(?:ss|ep)[1-9][0-9]{0,18}")) && text.drop(2).toLongOrNull() != null)
            return CatalogRequest("detail",text)
        return CatalogRequest("search",text,filters=mapOf(
            "scope" to if (videoOnly) "video" else "all",
            "order" to (listOf("totalrank","click","pubdate","dm","stow").getOrNull(order) ?: "totalrank"),
            "duration" to (if (duration in 0..4) duration.toString() else "0")))
    }

    data class Settings(val read: Boolean = false,val folder: Long = 0,val history: Boolean = false,
                        val canWrite: Boolean = false)

    fun settings(record: JSONObject, account: String, privateMode: Boolean): Settings {
        if (account.isBlank() || privateMode) return Settings()
        if (record.text("tag") != account) return Settings(read=true)
        val proof = record.text("proof").matches(code)
        val read = record.optBoolean("read",true)
        return Settings(read,if (proof && read) record.optLong("folder").coerceAtLeast(0) else 0,
            proof && read && record.optBoolean("history"),proof)
    }

    fun favoriteAid(id: String,detail: JSONObject): Long? {
        val aid = detail.optLong("aid").takeIf { it > 0 } ?: return null
        return aid.takeIf { ugc(id) && if (id.startsWith("av")) "av$it" == id else detail.text("bvid") == id }
    }

    data class Cursor(val max: Long,val at: Long,val business: String)
    data class Entry(val film: Film,val at: Long,val resume: Resume? = null,
                     val cid: Long = 0,val ep: Long = 0,val aid: Long = 0) {
        // Only an aid supplied alongside a valid BV by the official endpoint
        // proves equivalence. Never fold one episode into a whole season.
        val alias: String? = if (film.id.startsWith("BV") && aid > 0)
            Film("bili","av$aid","").identity else null
        fun forEpisode(film: Film,episode: String): Resume? {
            val mark = resume ?: return null
            if (film.site != "bili" || this.film.identity != film.identity && film.identity != alias) return null
            if (film.lines.isEmpty()) return mark.takeIf { episode.isBlank() }
            // A multipart video's part titles may repeat or be renamed.
            val part = film.lines.flatMap { it.episodes }.singleOrNull { entry ->
                val split = entry.url.split(':')
                split.size == 4 && split.first() == "bili" &&
                    (cid > 0 || ep > 0) && (cid <= 0 || split[2].toLongOrNull() == cid) &&
                    (aid <= 0 || split[1].toLongOrNull() == aid) &&
                    (ep <= 0 || split[3].toLongOrNull() == ep)
            } ?: return null
            if (episode.isNotEmpty() && part.name != episode ||
                film.lines.sumOf { line -> line.episodes.count { it.name == part.name } } != 1) return null
            return mark.copy(episode=part.name)
        }
    }
    data class Page(val entries: List<Entry>,val next: Cursor? = null)
    private fun timestamp(second: Long) = if (second in 1..32_503_680_000L) second*1000 else 0L
    fun history(data: JSONObject): Page {
        val source = data.optJSONArray("list") ?: throw UserProblem("哔哩哔哩未返回观看记录")
        val rows = source.objects().take(100).mapNotNull { row ->
            val history = row.optJSONObject("history") ?: return@mapNotNull null
            val kind = history.text("business")
            val oid = history.optLong("oid")
            val ep = history.optLong("epid")
            val id = when (kind) {
                "archive" -> history.text("bvid").takeIf { bv.matches(it) }
                    ?: if (oid > 0L) "av$oid" else null
                // history.oid is the underlying video aid, not the season ID.
                "pgc" -> {
                    val uri = runCatching { BiliWebPage.parse(row.text("uri")) }.getOrNull()
                    val season = row.optLong("season_id").takeIf { it > 0 } ?: history.optLong("season_id")
                    val officialSeason = uri?.id?.takeIf { it.startsWith("ss") }
                    when {
                        officialSeason != null && season > 0 && officialSeason != "ss$season" -> null
                        uri?.id?.startsWith("ep") == true && ep > 0 && uri.id != "ep$ep" -> null
                        officialSeason != null -> officialSeason
                        season > 0 -> "ss$season"
                        ep > 0 -> "ep$ep"
                        else -> null
                    }
                }
                else -> null
            } ?: return@mapNotNull null
            val title = row.text("title").take(512).takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val at = timestamp(row.optLong("view_at"))
            if (at == 0L) return@mapNotNull null
            val part = history.text("part").ifBlank { row.text("show_title") }.take(256)
            val duration = row.optLong("duration").coerceIn(0L,LIMIT_SECONDS)
            val progress = row.optLong("progress")
            if (progress !in -1L..LIMIT_SECONDS) return@mapNotNull null
            val finished = progress == -1L || duration > 0 && progress >= duration
            val mark = Resume("哔哩哔哩",part,1000L*(if (finished) duration else progress),duration*1000,finished)
            val page = if (kind == "archive") "video/$id" else "bangumi/play/$id"
            val film = Film("bili",id,title,BiliClient.image(row.text("cover")),actor=row.text("author_name").take(128),
                remark=part,webPage="https://www.bilibili.com/$page")
            Entry(film,at,mark,history.optLong("cid"),if (kind == "pgc") ep else 0L,oid)
        }
        val next = data.optJSONObject("cursor")?.let {
            val business = it.text("business")
            val max = it.optLong("max")
            val at = it.optLong("view_at")
            if (source.length() == 0 || max <= 0L || timestamp(at) == 0L ||
                business !in setOf("archive","pgc","")) null else Cursor(max,at,business)
        }
        return Page(rows,next)
    }

    fun favorites(data: JSONObject): List<Entry> {
        if (!data.has("medias") || data.optJSONArray("medias") == null && !data.isNull("medias"))
            throw UserProblem("哔哩哔哩未返回收藏列表")
        val visible = data.objects("medias").take(100).filter { !it.has("type") || it.optInt("type") == 2 }
        return visible.mapNotNull { row ->
            val film = BiliClient.favorite(row) ?: return@mapNotNull null
            Entry(film,timestamp(row.optLong("fav_time")),aid=row.optLong("id"))
        }
    }

    /** Never replace newer local marks, and never persist incoming items via
     * Vault.record or toggleFavorite. Those are outbound user actions. */
    fun merge(base: List<Film>,remote: Collection<Entry>,localTime: (Film) -> Long): List<Film> {
        if (remote.isEmpty()) return base
        val existing = base.associate { it.identity to localTime(it) }
        val times = mutableMapOf<String,Long>()
        val additional = mutableListOf<Film>()
        for (entry in remote) {
            val id = entry.film.identity
            val local = if (id !in existing) entry.alias?.takeIf { it in existing } ?: id else id
            if (local !in existing && local !in times) additional.add(entry.film)
            times[local] = maxOf(entry.at,times[local] ?: 0L)
        }
        return (base + additional).distinctBy { it.identity }.sortedByDescending { film ->
            maxOf(existing[film.identity] ?: 0L,times[film.identity] ?: 0L)
        }
    }

    data class Report(val aid: Long,val cid: Long,val seconds: Long)

    /** Called under the Vault lock. An episode change during the throttle
     * window must not discard the preceding episode's last observed position. */
    class Reports {
        private val waiting = linkedMapOf<Pair<Long,Long>,Report>()
        private var latest: Report? = null
        fun offer(report: Report) {
            val key = report.aid to report.cid
            if (waiting[key] == report) return
            waiting.remove(key)
            if (report != latest) waiting[key] = report
        }
        fun take(): Report? {
            val key = waiting.keys.firstOrNull() ?: return null
            return waiting.remove(key).also { latest = it }
        }
        fun isEmpty() = waiting.isEmpty()
    }

    fun progress(play: Playback, position: Long, duration: Long, completed: Boolean?, revision: Long): Report? {
        val access = play.biliAccess ?: return null
        if (play.film.site != "bili" || !ugc(play.film.id) || play.live || play.cacheId.isNotEmpty() ||
            play.stream.isBlank() || play.cast != null || play.resolvedIndex != play.index || play.audio ||
            !access.signedIn || !access.allowed || access.owner != null || access.revision != revision ||
            position < 1000L || position/1000 == play.start/1000 ||
            duration !in 1000L..LIMIT_SECONDS*1000 || position > duration + 2000) return null
        val raw = play.film.lines.getOrNull(play.line)?.episodes?.getOrNull(play.index)?.url ?: return null
        if (raw != access.episodeId) return null
        val parts = raw.split(':')
        if (parts.size != 4 || parts.first() != "bili" || parts[3] != "0") return null
        val aid = parts[1].toLongOrNull()?.takeIf { it > 0 } ?: return null
        val cid = parts[2].toLongOrNull()?.takeIf { it > 0 } ?: return null
        if (play.film.id.startsWith("av") && play.film.id.drop(2) != aid.toString()) return null
        return Report(aid,cid,if (completed == true && position >= duration - 3000) -1L else minOf(duration,position)/1000)
    }
}
