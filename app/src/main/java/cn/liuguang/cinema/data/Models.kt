package cn.liuguang.cinema.data

import org.json.JSONArray
import org.json.JSONObject
import okio.utf8Size
import java.net.URI
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.security.MessageDigest
import java.util.Locale
import cn.liuguang.cinema.catalog.XbpqEngine
import cn.liuguang.cinema.catalog.settingsDirectory

fun JSONObject.text(key: String, fallback: String = ""): String =
    if (isNull(key)) fallback else optString(key, fallback).trim()
fun JSONObject.objects(key: String): List<JSONObject> = optJSONArray(key)?.objects().orEmpty()
fun JSONArray.objects(): List<JSONObject> = (0 until length()).mapNotNull(::optJSONObject)
fun JSONArray.strings(): List<String> = (0 until length()).map { optString(it) }.filter(String::isNotBlank)
fun ByteArray.hex() = toHexString()
fun String.sha256() = MessageDigest.getInstance("SHA-256").digest(toByteArray()).hex()
fun ByteArray.sha256() = MessageDigest.getInstance("SHA-256").digest(this).hex()
fun String.web(): Boolean = runCatching {
    val uri = URI(this)
    if (uri.scheme?.lowercase() !in setOf("http","https") || uri.rawAuthority.isNullOrBlank() ||
        '@' in uri.rawAuthority || any { it.isISOControl() || it.isWhitespace() || it == '\\' }) return false
    // java.net.URI can classify a valid internationalized domain as a registry authority
    // with no host. Use the same IDN mapping as the HTTP client, never accept user info.
    if (uri.rawAuthority.any { it.code > 127 }) {
        '%' !in uri.rawAuthority && toHttpUrlOrNull()?.let {
            it.username.isEmpty() && it.password.isEmpty() && URI(it.toString()).host != null
        } == true
    } else !uri.host.isNullOrEmpty() && uri.userInfo == null && uri.port <= 65535
}.getOrDefault(false)
fun absolute(origin: String, raw: String): String {
    val value = raw.trim()
    if (value.isEmpty()) return ""
    return runCatching {
        val resolved = URI(origin).resolve(value)
        if (resolved.rawAuthority?.any { it.code > 127 } == true && resolved.toString().web())
            resolved.toString().toHttpUrlOrNull()?.toString() ?: value
        else resolved.toASCIIString()
    }.getOrDefault(value)
}
fun String.label(): String = runCatching {
    val uri = URI(this)
    uri.host ?: uri.rawAuthority?.substringBefore(':')?.takeIf { web() }
}.getOrNull() ?: "本地文件"
private val mediaPath = Regex(
    """(?i)(?:\.(m3u8?|mpd|ism|m4[av]|mov|webm|mkv|mp[34]|flac|ape|ogg|aac|ts|m2ts|mts|wav|opus|flv|f4v|wmv|rmvb|rm|mpg|mpeg|vob|3gp2?|ogv|asf|divx|avi|wma|alac|dsf|dff|mka|iso)$)"""
)
fun String.mediaUrl(): Boolean {
    if (startsWith("rtsp://",true) || startsWith("rtmp://",true) || startsWith("rtmps://",true)) return true
    return web() && mediaPath.containsMatchIn(URI(this).rawPath.orEmpty())
}
fun formatTime(milliseconds: Long): String {
    val total = milliseconds.coerceAtLeast(0) / 1000
    return if (total < 3600) "%02d:%02d".format(Locale.ROOT, total / 60, total % 60)
    else "%d:%02d:%02d".format(Locale.ROOT, total / 3600, total / 60 % 60, total % 60)
}

data class Site(
    val source: String,
    val key: String,
    val name: String,
    val type: Int,
    val api: String,
    val jar: String = "",
    val ext: Any? = null,
    val header: Any? = null,
    val playUrl: String = "",
    val searchable: Boolean = true,
    val filterable: Boolean = true,
    val changeable: Boolean = true,
    val fromPeer: Boolean = false,
    val categories: List<String> = emptyList(),
    internal val repositoryBase: String = "",
    val playerType: Int = 0,
    val click: String = "",
    val timeout: Int = 0,
    internal val declaredJarAddress: String = ""
) {
    val hash by lazy { digest(source) }
    internal val linkJar by lazy { linkedBinary(jar,declaredJarAddress) }
    internal val linkHash by lazy {
        val origin = linkAddress(source)
        val endpoint = linkAddress(api)
        if (origin == source && endpoint == api && linkJar == jar) hash else digest(origin,endpoint,linkJar)
    }
    internal val scriptSource by lazy { ScriptSource.resolve(this) }
    val script get() = scriptSource != null
    internal val directoryId by lazy {
        val code = scriptSource?.let { "script." + it.identity } ?: jar.ifBlank { hash }.sha256()
        "directory." + source.sha256() + "." + code
    }

    val isSpider get() = type == 3 && api.startsWith("csp_")
    val xbpq get() = type == 3 && XbpqEngine.matches(api)
    val curated by lazy { CuratedDirectory.supports(this) }
    internal val protocol by lazy { DirectoryProtocol.classify(type,api) }
    internal val recommendationShelf get() = protocol == DirectoryProtocol.Shelf
    internal val wallpaperDirectory get() = !fromPeer && protocol == DirectoryProtocol.Wallpaper
    // Some repositories default every entry to searchable, including settings and push commands.
    // FishDrive can also search a signed-in media library.
    internal val offersSearch get() = searchable && hostTool() == SiteTool.None &&
        (!settingsDirectory || protocol == DirectoryProtocol.Library)
    internal val ownRecommendations get() = recommendationShelf || settingsDirectory || type == 3 && name.contains("片单")
    val bili by lazy { BiliDirectory.supports(this) }
    val builtIn get() = hostTool() != SiteTool.None || curated || bili || xbpq || directApi.isNotEmpty()
    val publicOnly get() = fromPeer || script || isSpider && directApi.isBlank() && !xbpq
    val t4 get() = type == 4 || type == 3 && api.lowercase() in setOf("csp_t4","csp_t4guard","csp_hbcms10cat","csp_cms10","csp_maccms10")
    val directApi: String by lazy {
        when {
            script -> ""
            api.web() -> api
            t4 || isSpider && api.lowercase() in setOf("csp_appys","csp_cms","csp_xml","csp_json") -> when (ext) {
                is String -> ext.trim().takeIf(String::web).orEmpty()
                is JSONObject -> listOf("url","api","siteUrl","site_url","host","endpoint").asSequence()
                    .map(ext::text).firstOrNull(String::web).orEmpty()
                else -> ""
            }
            else -> ""
        }
    }
    val headers: Map<String, String> get() {
        val obj = when (header) {
            is JSONObject -> header
            is String -> header.trim().takeIf { it.length in 2..8192 && it.startsWith("{") }
                ?.let { runCatching { JSONObject(RepositoryInput.normalizeJson(it)) }.getOrNull() }
            else -> null
        } ?: return emptyMap()
        if (obj.length() > 64) return emptyMap()
        val out = linkedMapOf<String, String>()
        for (key in obj.keys()) {
            if (!key.matches(headerName)) continue
            val value = obj.optString(key)
            if (value.length !in 1..4096 || value.any { it.isISOControl() || it == '\r' || it == '\n' }) continue
            out[key] = value
        }
        return out
    }

    /** Lengths are UTF-8 byte counts. Object keys are ordinal, arrays retain their declared order. */
    fun digest(repository: String, endpoint: String = api, binary: String = jar): String {
        val out = StringBuilder("LGC1")
        fun field(text: String) { out.append(text.toByteArray().size).append(':').append(text) }
        fun append(x: Any?) {
            when (x) {
                is JSONObject -> {
                    out.append('{')
                    x.keys().asSequence().sorted().forEach { field(it); append(x.opt(it)) }
                    out.append('}')
                }
                is JSONArray -> { out.append('['); repeat(x.length()) { append(x.opt(it)) }; out.append(']') }
                is String -> { out.append('s'); field(x) }
                is Boolean -> out.append(if (x) 't' else 'f')
                is Number -> { out.append('n'); field(x.toString()) }
                else -> out.append('-')
            }
        }
        listOf(repository, key.trim(), type.toString(), endpoint.trim(), binary.trim(), playUrl.trim()).forEach(::field)
        append(ext)
        append(header)
        return out.toString().sha256()
    }
}

internal enum class SiteTool { None, Push, Cloud, Server, Files }

internal fun Site.hostTool(): SiteTool {
    if (fromPeer) return SiteTool.None
    // Never import connection parameters into the account manager. A configured
    // catalog owns its own library. Empty shortcuts can use existing local accounts.
    val bare = ext == null || ext == JSONObject.NULL || ext is String && ext.isBlank() ||
        ext is JSONObject && ext.length()==0 || ext is JSONArray && ext.length()==0
    protocol.provider?.let {
        if (!bare || playUrl.isNotBlank() || categories.isNotEmpty()) return SiteTool.None
        return if (it.server) SiteTool.Server else SiteTool.Cloud
    }
    return when (protocol) {
        DirectoryProtocol.Push -> SiteTool.Push
        DirectoryProtocol.Cloud -> SiteTool.Cloud
        DirectoryProtocol.Files -> if (bare) SiteTool.Files else SiteTool.None
        else -> SiteTool.None
    }
}

private val headerName = Regex("[A-Za-z0-9!#$%&'*+.^_`|~-]{1,128}")

/** TVBox JSON parse rule (type 1/2/3) declared by a repository. */
data class ParseItem(val name: String = "", val type: Int = 0, val url: String = "", val ext: Any? = null)

/** TVBox web sniff rule. */
data class SniffRule(
    val hosts: List<String> = emptyList(),
    val regex: List<String> = emptyList(),
    val exclude: List<String> = emptyList(),
    val script: String = ""
)

data class Repository(val origin: String, val name: String, val raw: JSONObject, val sites: List<Site>, val lives: List<LiveSource>,
                      val fromPeer: Boolean = false, val base: String = origin, val backup: String = "",
                      val automatic: Boolean = false, val usingBackup: Boolean = false,
                      val updated: Long = System.currentTimeMillis(), val attempted: Long = updated,
                      val nested: Boolean = false,
                      val parses: List<ParseItem> = emptyList(),
                      val flags: List<String> = emptyList(),
                      val rules: List<SniffRule> = emptyList(),
                      val ads: List<String> = emptyList()) {
    // Discovered URLs retain the public network boundary across refreshes and restarts.
    val publicOrigin get() = fromPeer || nested
    internal val uzModules by lazy { SubscriptionManifest.moduleNames(raw) }
    // Parsed documents do not mutate. A refresh gets a new repository and size.
    // Count encoded bytes without allocating another byte array on every import.
    internal val catalogBytes by lazy { raw.toString().utf8Size() }
    internal val hasContent get() = sites.isNotEmpty() || lives.isNotEmpty() || uzModules.isNotEmpty()
    val id by lazy { origin.sha256() }
    fun json() = JSONObject().put("origin",origin).put("name",name).put("config",raw).put("fromPeer",fromPeer)
        .put("base",base).put("backup",backup).put("automatic",automatic).put("usingBackup",usingBackup)
        .put("updated",updated).put("attempted",attempted).put("nested",nested)

    companion object {
        fun restore(row: JSONObject) = CatalogCodec.repository(row.text("origin"),row.text("name"),row.getJSONObject("config"),
            row.optBoolean("fromPeer"),row.text("base",row.text("origin"))).copy(
            backup = row.text("backup"),automatic = row.optBoolean("automatic"),usingBackup = row.optBoolean("usingBackup"),
            updated = row.optLong("updated"),attempted = row.optLong("attempted"),nested = row.optBoolean("nested"))
    }
}

data class CatalogRequest(val op: String, val value: String = "", val page: Int = 1, val filters: Map<String, String> = emptyMap()) {
    init {
        require(op in setOf("home", "category", "search", "detail"))
        require(page in 1..100000 && value.length <= 65536 && filters.size <= 32)
    }
}
data class Category(val id: String, val name: String)
data class Choice(val name: String, val value: String)
data class Filter(val key: String, val label: String, val options: List<Choice>)
data class CatalogPage(
    val categories: List<Category> = emptyList(),
    val films: List<Film> = emptyList(),
    val page: Int = 1, val pages: Int = 1,
    val filters: JSONObject? = null,
    // Only a flag for the visible phone page. No provider message or UI
    // command can enter history, linked results or another component.
    internal val extensionNotice: Boolean = false
) {
    fun filtersFor(category: String) = filters?.objects(category)?.map { row ->
        Filter(row.text("key"), row.text("name"), row.objects("value").map { Choice(it.text("n"), it.text("v")) })
    }.orEmpty()
    fun wire(detail: Boolean, site: Site? = null, search: Boolean = false,
             episodeAddress: ((Film, Int, Int) -> String)? = null,
             interactionAddress: ((Film) -> String?)? = null,
             browseRow: ((Film) -> JSONObject?)? = null): JSONObject {
        // Search may carry complete episode lists. Keep room for the directory itself,
        // and fall back to fetching details when an entry is partial or too large.
        var remaining = 256 * 1024
        val allowLookup = site != null && EpisodeAddress.needsLookup(site, "episode")
        var issued = 0
        val rows = films.mapNotNull { film ->
            if (film.isCatalogAction && interactionAddress == null) return@mapNotNull null
            // Project a read-only card before the legacy folder-as-menu adapter.
            // Episode handles are always issued against the original phone film.
            val projected = browseRow?.invoke(film)
            if (projected != null && projected.length() == 0) return@mapNotNull null
            if (projected?.has("vod_tag") == true) return@mapNotNull projected
            if (film.localShelfTitle) return@mapNotNull null
            val action = interactionAddress?.invoke(film)
            if (film.isCatalogAction && action == null) return@mapNotNull null
            // Descriptions and cover URLs can contain the actual command or a private QR code.
            if (action != null) return@mapNotNull JSONObject().put("vod_name",film.name.take(256))
                .put("vod_id",action).put("vod_tag","action")
            val row = projected ?: film.wire(false)
            val inline = search && remaining > 0 && film.lines.size in 1..64 &&
                film.lines.any { it.episodes.size >= 2 } && film.lines.sumOf { it.episodes.size } <= 512
            if (detail || inline) {
                val count = film.lines.take(64).sumOf { it.episodes.size.coerceAtMost(5000) }
                if (episodeAddress != null) {
                    // Never evict an earlier episode of the very frame still being constructed.
                    if (count > cn.liuguang.cinema.link.LinkedPlayback.LIMIT - issued) {
                        if (detail) throw UserProblem("large")
                        return@mapNotNull row
                    }
                    issued += count
                }
                val fields = film.linkedEpisodes(allowLookup, complete = !detail, episodeAddress)
                if (fields != null) {
                    val bytes = if (detail) 0 else fields.toString().toByteArray().size
                    if (bytes <= remaining) {
                        row.put("vod_play_from", fields.getString("vod_play_from"))
                        row.put("vod_play_url", fields.getString("vod_play_url"))
                        remaining -= bytes
                    }
                }
            }
            row
        }
        return JSONObject().put("page", page).put("pagecount", pages)
            .put("class", JSONArray(categories.map { JSONObject().put("type_id", it.id).put("type_name", it.name) }))
            .put("list", JSONArray(rows)).put("filters", filters)
    }
}

private val directoryId = Regex("[A-Za-z0-9_~-][A-Za-z0-9_~.=-]{0,511}")
private fun Film.linkedEpisodes(allowLookup: Boolean, complete: Boolean,
                                episodeAddress: ((Film, Int, Int) -> String)? = null): JSONObject? {
    val groups = ArrayList<String>()
    val names = ArrayList<String>()
    for ((lineIndex,line) in lines.take(64).withIndex()) {
        if (line.name.length !in 1..256 || line.name.any { it.isISOControl() || it == '$' }) {
            if (complete) return null
            continue
        }
        val episodes = ArrayList<String>()
        for ((episodeIndex,part) in line.episodes.take(5000).withIndex()) {
            val id = part.url
            val address = when {
                episodeAddress != null -> episodeAddress(this,lineIndex,episodeIndex).takeIf { it.isNotEmpty() }
                allowLookup && directoryId.matches(id) -> "lgc-id:" + id
                id.length <= 16384 && '#' !in id && '$' !in id && '|' !in id &&
                    id.mediaUrl() && Net.isPublicWeb(id) -> id
                else -> null
            }
            if (address == null || part.name.length > 256 || part.name.any(Char::isISOControl)) {
                if (complete) return null
                continue
            }
            episodes.add(part.name.replace("$", "").replace("#", "") + "$" + address)
        }
        if (episodes.isEmpty()) {
            if (complete) return null
            continue
        }
        names.add(line.name)
        groups.add(episodes.joinToString("#"))
    }
    if (groups.isEmpty()) return null
    return JSONObject().put("vod_play_from", names.joinToString("$$$"))
        .put("vod_play_url", groups.joinToString("$$$"))
}

data class Episode(val name: String, val url: String, internal val publicPart: Int = 0)
data class Line(val name: String, val episodes: List<Episode>) {
    internal val episodeIndex by lazy(LazyThreadSafetyMode.PUBLICATION) { EpisodeIndex(episodes) }
    // Build once when a user switches lines or restores progress. -1 denotes ambiguity.
    private val positions by lazy(LazyThreadSafetyMode.PUBLICATION) {
        val result = HashMap<String,Int>()
        for ((index,episode) in episodes.withIndex()) {
            val key = episodeKey(episode.name)
            if (result.put(key,index) != null) result[key] = -1
        }
        result
    }
    internal fun uniqueEpisode(key: String) = positions[key]?.takeIf { it >= 0 }
}

internal const val LOCAL_SHELF = "local-shelf:"

data class Film(
    val site: String, val id: String, val name: String, val picture: String = "", val wide: String = "",
    val remark: String = "", val year: String = "", val area: String = "", val score: String = "",
    val actor: String = "", val director: String = "", val description: String = "",
    val lines: List<Line> = emptyList(), val lyrics: String = "", val webPage: String = "", val sidecar: String = "",
    val publicOnly: Boolean = false, val vodTag: String = "", val genre: String = "",
    // Local detail identity for a file inside a folder or a verified canonical share.
    // Only a selected folder file starts with an empty marker. Never accepted from a site.
    val folderDetailKey: String? = null,
    val catalogAction: CatalogAction? = null, val directoryIcon: DirectoryIcon? = null,
    val artHints: CoverArt.Hints? = null,
    val localSubtitles: Map<String,String> = emptyMap()
) {
    internal val isCatalogAction get() = catalogAction != null || vodTag.equals("action",true) ||
        id.trimStart().startsWith("{") && id.contains("actionId")
    internal val isCatalogFolder get() = vodTag.equals("folder",true) && !isCatalogAction
    internal val localShelfTitle get() = id.startsWith(LOCAL_SHELF) && id.length == LOCAL_SHELF.length+64
    val identity by lazy(LazyThreadSafetyMode.PUBLICATION) {
        val prefix = when {
            isCatalogFolder -> "folder\u0000"
            isCatalogAction -> "action\u0000"
            else -> ""
        }
        (site + "\u0000" + prefix + id).sha256()
    }
    internal val work by lazy(LazyThreadSafetyMode.PUBLICATION) { WorkMatch(this) }
    val subtitle get() = listOf(year, area, remark).filter(String::isNotBlank).distinct().joinToString(" · ")
    fun wire(detail: Boolean): JSONObject {
        val out = JSONObject().put("vod_id", id).put("vod_name", name).put("vod_pic", CoverArt.wireUrl(picture))
            .put("vod_pic_slide", CoverArt.wireUrl(wide)).put("vod_remarks", remark).put("vod_year", year).put("vod_area", area)
            .put("vod_score", score).put("vod_actor", actor).put("vod_director", director).put("vod_content", description)
        if (genre.isNotBlank()) out.put("type_name",genre)
        if (detail) linkedEpisodes(allowLookup = false, complete = false)?.let {
            out.put("vod_play_from", it.getString("vod_play_from")).put("vod_play_url", it.getString("vod_play_url"))
        }
        return out
    }
    // History stores an identity, never a temporary stream address or an HTTP header.
    fun bookmark() = wire(false).put("site", site).put("web", webPage).also {
        if (publicOnly) it.put("publicOnly",true)
        folderDetailKey?.takeIf { key -> key.length == 64 }?.let { key -> it.put("folderDetailKey",key) }
        if (site == "local") {
            it.put("sidecar", sidecar).put("vod_lyrics", lyrics)
            if (localSubtitles.isNotEmpty()) it.put("localSubtitles",JSONObject(localSubtitles))
        }
    }
}

private val editionLabel = Regex("""[\[【（(](?:4K|8K|HD|BD|UHD|FHD|1080P|720P|高清|超清|蓝光|完整版)[\]】）)]$""", RegexOption.IGNORE_CASE)
private val titleSeparator = Regex("""[\s\p{P}\p{S}]""")
private val directorSeparator = Regex("""[,，;/、；|]+""")
private val nameSpace = Regex("""\s+""")
internal fun workTitle(name: String): String = java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFKC)
    .trim().replace(editionLabel, "").lowercase(Locale.ROOT).replace(titleSeparator, "")

/** Shared by search groups, source switching and detail validation. Missing
 * metadata is an unknown, never proof that two conflicting releases match. */
internal class WorkMatch(film: Film) {
    val title = workTitle(film.name)
    val year = film.year.trim().takeIf { it.length == 4 && it.all { digit -> digit in '0'..'9' } }.orEmpty()
    val region = film.area.trim()
        .replace("中国大陆","大陆").replace("中国内地","大陆").replace("内地","大陆")
        .replace("中国香港","香港").replace("中国台湾","台湾").let {
            when (it) {
                "中国" -> "大陆"
                "港剧" -> "香港"
                "台剧" -> "台湾"
                "日剧","日漫" -> "日本"
                "韩剧" -> "韩国"
                else -> it
            }
        }
    val directors = if (film.director.isBlank()) emptySet() else film.director.split(directorSeparator)
        .map { it.trim().lowercase(Locale.ROOT).replace(nameSpace," ") }.filter(String::isNotEmpty).toSet()

    fun conflict(other:WorkMatch):String? = when {
        title.isEmpty() || title!=other.title -> "片名"
        year.isNotEmpty() && other.year.isNotEmpty() && year!=other.year -> "年份"
        region.isNotEmpty() && other.region.isNotEmpty() && region!=other.region -> "地区"
        directors.isNotEmpty() && other.directors.isNotEmpty() && directors.none { it in other.directors } -> "导演"
        else -> null
    }
    fun matches(other: WorkMatch) = conflict(other)==null
}

fun Film.sameWorkAs(other: Film): Boolean = work.matches(other.work)


data class Resume(val line: String = "", val episode: String = "", val position: Long = 0L, val duration: Long = 0L,
                  val completed: Boolean? = null) {
    val finished get() = completed ?: (position > 0L && duration > 0L && position >= maxOf((duration - 3000L).toDouble(), duration * .95))
    val resumePosition get() = position.coerceAtLeast(0L).let {
        if (duration > 0L && it >= duration) duration - minOf(1000L, duration / 2) else it
    }
    val progress get() = if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f
    fun json() = JSONObject().put("line", line).put("episode", episode).put("position", position).put("duration", duration)
        .also { row -> completed?.let { row.put("completed",it) } }
    companion object {
        fun read(obj: JSONObject?) = if (obj == null) Resume() else Resume(obj.text("line"), obj.text("episode"), obj.optLong("position"), obj.optLong("duration"),
            if (obj.has("completed")) obj.optBoolean("completed") else null)
    }
}

data class LiveSource(
    val name: String, val url: String, val epg: String = "", val inline: String = "", val fromPeer: Boolean = false,
    val header: Any? = null, val playerType: Int = 0, val ua: String = "", val api: String = "", val ext: Any? = null,
    val baseUrl: String = url, internal val wrappedList: Boolean = false
) {
    val publicOnly get() = fromPeer || wrappedList
    val key by lazy(LazyThreadSafetyMode.PUBLICATION) {
        (name + url + inline + if (inline.isNotEmpty() && baseUrl != url) "\u0000" + baseUrl else "").sha256()
    }
}
data class Channel(val group: String, val name: String, val urls: List<String>, val logo: String = "", val tvgId: String = "", val replay: String = "", val fromPeer: Boolean = false,
                   val lineNames: Map<String,String> = emptyMap(), val userAgent: String = "") {
    val key by lazy(LazyThreadSafetyMode.PUBLICATION) { (group + "\u0000" + name).sha256() }
    fun lineName(index: Int) = lineNames[urls[index]] ?: "线路 ${index+1}"
}
data class Programme(val channel: String, val title: String, val start: Long, val end: Long)
/** A guide is a snapshot for the current broadcast. Keep it out of the history and avoid hashing thousands of rows on each recomposition. */
class Broadcast(val stations: List<Channel>, val source: String, val guide: Map<String, List<Programme>>) {
    fun at(i: Int, now: Long): Programme? {
        val channel = stations.getOrNull(i) ?: return null
        val rows = guide[channel.tvgId] ?: guide[channel.name] ?: return null
        return rows.firstOrNull { now in it.start until it.end }
    }
}
data class StreamChoice(val name: String, val url: String, val bps: Long = 0, val height: Int = 0, val fps: Float = 0f,
                       internal val index: cn.liuguang.cinema.player.VideoIndex? = null,
                       val backupUrls: List<String> = emptyList())

data class Playback(
    val film: Film, val line: Int = 0, val index: Int = 0, val start: Long = 0, val live: Boolean = false,
    val headers: Map<String, String> = emptyMap(), val subtitle: String = "", val audio: Boolean = false,
    val danmaku: String = "", val cacheId: String = "", val stream: String = "", val resolvedIndex: Int = -1,
    val cachedTracks: List<Triple<Int,Int,Int>> = emptyList(),
    val broadcast: Broadcast? = null, val stationIndex: Int = -1,
    val queue: MusicQueue? = null,
    val publicOnly: Boolean = false, val cast: CastStart? = null,
    val streams: List<StreamChoice> = emptyList(),
    val audioStream: String = "", val audioStreams: List<StreamChoice> = emptyList(),
    val streamHeaders: Map<String, Map<String, String>> = emptyMap(),
    val manifest: cn.liuguang.cinema.player.PreparedManifest? = null,
    /** Failed lines are scoped to this one automatic playback attempt. */
    internal val unavailableLines: Set<Int> = emptySet(),
    internal val liveTiers: List<LiveTier> = emptyList(),
    internal val driveSubtitles: List<RemoteFile> = emptyList(),
    internal val biliAccess: BiliAccess? = null,
    /** Nonzero only when start came from a saved clock, never an explicit seek. */
    internal val savedDuration: Long = 0L,
    /** Transient personal drive origin for a verified catalog episode. */
    internal val cloudSource: String = "",
    /** In-process only. Bound to one official response and the selected local episode. */
    internal val siteMedia: SiteMediaAccess? = null,
    /** Only a verified file opened from Servers.play can authorize WebDAV range reads. */
    internal val davRoot: String = "",
    /** In-process authorization for one user-selected personal drive file. */
    internal val driveMedia: DriveMediaAccess? = null
) {
    val stations get() = broadcast?.stations.orEmpty()
    val broadcastSource get() = broadcast?.source.orEmpty()
    val discImage get() = !live && !audio && cast==null && cacheId.isEmpty() &&
        (film.site=="local" && film.remark=="光盘镜像" ||
            film.site.startsWith("server:") && film.name.endsWith(".iso",true) && episode.url.web() ||
            episode.url.substringBefore('?').substringBefore('#').endsWith(".iso",true) &&
                (episode.url.web() || film.site=="local"))
    fun selectEpisode(line: Int, index: Int, start: Long = 0L) =
        copy(line = line, index = index, start = start, savedDuration = 0L, subtitle = "", driveSubtitles = emptyList(), biliAccess = null, danmaku = "", stream = "", resolvedIndex = -1,
            live = live && liveTiers.isEmpty(), liveTiers = emptyList(),
            headers = if (liveTiers.isEmpty() && biliAccess == null && siteMedia == null && driveMedia == null && cloudSource.isEmpty() && davRoot.isEmpty()) headers else emptyMap(),
            cloudSource = "", siteMedia = null, davRoot = "", driveMedia = null,
            cacheId = "", cachedTracks = emptyList(), streams = emptyList(), audioStream = "", audioStreams = emptyList(), streamHeaders = emptyMap(), manifest = null,
            unavailableLines = emptySet())
    val currentLine get() = film.lines[line]
    val episode get() = currentLine.episodes[index].let { if (index == resolvedIndex && stream.isNotEmpty()) it.copy(url = stream) else it }
    val title get() = if (episode.name.isBlank() || episode.name == film.name) film.name else "${film.name} · ${episode.name}"
    val historyKey by lazy(LazyThreadSafetyMode.PUBLICATION) { film.identity + ":" + episode.name.sha256() }
}
fun singleFilm(name: String, url: String, site: String = "local", picture: String = "", id: String = url): Film =
    Film(site, id, name, picture, lines = listOf(Line("原画", listOf(Episode(name, url)))))

fun Throwable.forUser(): String = when (this) {
    is java.io.InterruptedIOException -> "请求超时，请检查网络后重试"
    is java.net.UnknownHostException -> "找不到服务器，请检查网络或地址"
    is javax.net.ssl.SSLException -> "连接证书无法验证，请核对地址"
    is SecurityException -> "此操作没有获得授权，请重新选择文件或来源"
    is UserProblem -> message ?: "读取失败"
    is org.json.JSONException -> "返回内容格式不正确，请核对来源"
    else -> "这次没有读取成功，请重试或更换来源"
}
open class UserProblem(message: String) : Exception(message)
