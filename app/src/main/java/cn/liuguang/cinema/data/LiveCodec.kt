package cn.liuguang.cinema.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.zip.GZIPInputStream

object LiveCodec {
    data class Listing(val channels: List<Channel>, val guide: String)
    fun parse(raw: String, origin: String = ""): Listing = LivePlaylist(origin).parse(raw)

    internal fun requestHeaders(source: LiveSource): Map<String,String> {
        if (source.publicOnly) return emptyMap()
        val header = source.header as? org.json.JSONObject
        val agent = source.ua.ifBlank {
            val field = header?.keys()?.asSequence()?.firstOrNull { it.equals("User-Agent",true) }
            if (field != null) (header?.opt(field) as? String).orEmpty() else ""
        }.trim()
        if (agent.length !in 1..512 || agent.any { it.code !in 32..126 } || agent.hasSiteMarker()) return emptyMap()
        return mapOf("User-Agent" to agent)
    }

    private data class CacheEntry<T>(val value: T, val expiresAt: Long)
    private val channelCache = LinkedHashMap<String, CacheEntry<Listing>>(16, .75f, true)
    private val guideCache = LinkedHashMap<String, CacheEntry<Map<String, List<Programme>>>>(12, .75f, true)
    private val cacheLock = Any()

    internal fun clearCache() = synchronized(cacheLock) {
        channelCache.clear()
        guideCache.clear()
    }

    internal fun normalizeChannelKey(raw: String): String {
        if (raw.isBlank()) return ""
        val compact = buildString(raw.length) {
            for (ch in raw.lowercase()) {
                if (ch.isLetterOrDigit() || ch in '\u4e00'..'\u9fff') append(ch)
            }
        }
        return compact
    }

    private fun stripQualitySuffix(key: String): String =
        key.replace(Regex("(?:4k|8k|uhd|fhd|hd|sd|超清|高清|标清|综合|卫视高清)$"), "").ifEmpty { key }

    internal fun programmesFor(epg: Map<String, List<Programme>>, channel: Channel): List<Programme> {
        if (epg.isEmpty()) return emptyList()
        epg[channel.tvgId]?.let { return it }
        epg[channel.name]?.let { return it }
        val normId = normalizeChannelKey(channel.tvgId)
        if (normId.isNotEmpty()) {
            epg["~$normId"]?.let { return it }
            epg["~${stripQualitySuffix(normId)}"]?.let { return it }
        }
        val normName = normalizeChannelKey(channel.name)
        if (normName.isNotEmpty()) {
            epg["~$normName"]?.let { return it }
            epg["~${stripQualitySuffix(normName)}"]?.let { return it }
        }
        return emptyList()
    }

    suspend fun channels(source: LiveSource, bypassCache: Boolean = false): Listing = withContext(Dispatchers.IO) {
        val now = System.nanoTime() / 1_000_000L
        val cacheKey = "${source.key}|${source.publicOnly}|${source.ua}"
        if (!bypassCache && source.inline.isBlank()) {
            synchronized(cacheLock) {
                channelCache[cacheKey]?.takeIf { it.expiresAt > now }?.let { return@withContext it.value }
            }
        }
        val headers = requestHeaders(source)
        val listing = if (source.inline.isBlank()) {
            if (source.url.hasSiteMarker()) throw UserProblem("直播列表地址无效，请检查链接")
            if (!source.publicOnly && LocalRepositoryStorage.isManagedFile(source.url)) {
                val bytes = LocalRepositoryStorage.readBytes(source.url, 10_485_760)
                parse(RepositoryInput.text(bytes, "", 10_485_760), source.url)
            } else {
                val result = Net.read(source.url,headers,limit = 10_485_760,publicOnly = source.publicOnly)
                parse(result.catalogText(10_485_760),result.url)
            }
        } else parse(source.inline,source.baseUrl)
        val resolved = if (!source.publicOnly) {
            if (headers.isEmpty()) listing else listing.copy(channels = listing.channels.map {
                it.copy(userAgent = it.userAgent.ifBlank { headers["User-Agent"].orEmpty() })
            })
        } else {
            val safe = listing.channels.mapNotNull { channel ->
                val urls = channel.urls.filter { Net.isPublicWeb(it) }
                if (urls.isEmpty()) null else channel.copy(urls = urls, logo = channel.logo.takeIf(Net::isPublicWeb).orEmpty(),
                    lineNames = channel.lineNames.filterKeys { it in urls }, userAgent = "", fromPeer = true)
            }
            if (safe.isEmpty()) throw UserProblem("列表里没有公开的直播地址")
            listing.copy(channels = safe,guide = listing.guide.takeIf(Net::isPublicWeb).orEmpty())
        }
        if (source.inline.isBlank()) {
            synchronized(cacheLock) {
                channelCache[cacheKey] = CacheEntry(resolved, now + 300_000L)
                while (channelCache.size > 12) channelCache.remove(channelCache.keys.first())
            }
        }
        resolved
    }
    private val offset = DateTimeFormatter.ofPattern("yyyyMMddHHmmss XX")
    private val stamp = DateTimeFormatter.ofPattern("yyyyMMddHHmmss")
    private fun date(raw: String?): Long {
        if (raw.isNullOrBlank()) return -1
        return runCatching {
            if (raw.length >= 19) OffsetDateTime.parse(raw.trim(), offset).toInstant().toEpochMilli()
            else LocalDateTime.parse(raw.trim(), stamp).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        }.getOrDefault(-1)
    }
    private data class ParsedGuide(val entries: List<Programme>, val aliases: Map<String, Set<String>>)
    private fun parseGuideDocument(text: String): ParsedGuide {
        val entries = ArrayList<Programme>()
        val aliases = HashMap<String, MutableSet<String>>()
        var channel = ""
        var defChannelId = ""
        var start = -1L
        var end = -1L
        val title = StringBuilder()
        val displayName = StringBuilder()
        var collectTitle = false
        var collectDisplay = false
        CatalogCodec.secureXml(text, object: DefaultHandler() {
            override fun startElement(uri: String, local: String, tag: String, attrs: Attributes) {
                when(tag) {
                    "channel" -> {
                        defChannelId = attrs.getValue("id").orEmpty().trim()
                        displayName.clear()
                    }
                    "display-name" -> if (defChannelId.isNotEmpty()) {
                        displayName.clear()
                        collectDisplay = true
                    }
                    "programme" -> {
                        channel = attrs.getValue("channel").orEmpty().trim()
                        start = date(attrs.getValue("start"))
                        end = date(attrs.getValue("stop"))
                        title.clear()
                    }
                    "title" -> collectTitle = title.isEmpty()
                }
            }
            override fun characters(ch: CharArray, first: Int, count: Int) {
                if (collectTitle && title.length < 512) title.append(ch, first, count)
                if (collectDisplay && displayName.length < 256) displayName.append(ch, first, count)
            }
            override fun endElement(uri: String, local: String, tag: String) {
                if (tag == "display-name") {
                    collectDisplay = false
                    val alias = displayName.toString().trim()
                    if (defChannelId.isNotEmpty() && alias.isNotEmpty() && aliases.size < 40000) {
                        aliases.getOrPut(defChannelId) { LinkedHashSet() }.add(alias)
                    }
                }
                if (tag == "channel") defChannelId = ""
                if (tag == "title") collectTitle = false
                if (tag == "programme" && title.isNotBlank() && channel.isNotBlank() && start >= 0 && end > start && entries.size < 160000)
                    entries.add(Programme(channel, title.toString().trim(), start, end))
            }
        })
        return ParsedGuide(entries.sortedBy { it.start }, aliases)
    }
    fun guide(text: String): List<Programme> = parseGuideDocument(text).entries
    fun guideIndex(text: String): Map<String, List<Programme>> {
        val parsed = parseGuideDocument(text)
        val byId = parsed.entries.groupBy { it.channel }
        val index = HashMap<String, List<Programme>>(byId.size * 3)
        for ((id, list) in byId) {
            index[id] = list
            val normId = normalizeChannelKey(id)
            if (normId.isNotEmpty()) {
                index.putIfAbsent("~$normId", list)
                index.putIfAbsent("~${stripQualitySuffix(normId)}", list)
            }
            parsed.aliases[id]?.forEach { alias ->
                index.putIfAbsent(alias, list)
                val normAlias = normalizeChannelKey(alias)
                if (normAlias.isNotEmpty()) {
                    index.putIfAbsent("~$normAlias", list)
                    index.putIfAbsent("~${stripQualitySuffix(normAlias)}", list)
                }
            }
        }
        return index
    }
    suspend fun guideFrom(url: String, fromPeer: Boolean = false): List<Programme> = withContext(Dispatchers.IO) {
        if (url.hasSiteMarker()) throw UserProblem("节目单地址无效，请检查链接")
        val bytes = Net.read(url, limit = 16 * 1024 * 1024,publicOnly = fromPeer).bytes
        val raw = if (bytes.size > 2 && bytes[0] == 31.toByte() && bytes[1] == 0x8b.toByte())
            GZIPInputStream(bytes.inputStream()).use { it.bounded(32 * 1024 * 1024) } else bytes
        guide(String(raw, Charsets.UTF_8))
    }
    suspend fun guideIndexFrom(url: String, fromPeer: Boolean = false, bypassCache: Boolean = false): Map<String, List<Programme>> = withContext(Dispatchers.IO) {
        if (url.hasSiteMarker()) throw UserProblem("节目单地址无效，请检查链接")
        val now = System.nanoTime() / 1_000_000L
        val cacheKey = "$url|$fromPeer"
        if (!bypassCache) {
            synchronized(cacheLock) {
                guideCache[cacheKey]?.takeIf { it.expiresAt > now }?.let { return@withContext it.value }
            }
        }
        val bytes = Net.read(url, limit = 16 * 1024 * 1024,publicOnly = fromPeer).bytes
        val raw = if (bytes.size > 2 && bytes[0] == 31.toByte() && bytes[1] == 0x8b.toByte())
            GZIPInputStream(bytes.inputStream()).use { it.bounded(32 * 1024 * 1024) } else bytes
        val built = withContext(Dispatchers.Default) { guideIndex(String(raw, Charsets.UTF_8)) }
        synchronized(cacheLock) {
            guideCache[cacheKey] = CacheEntry(built, now + 900_000L)
            while (guideCache.size > 8) guideCache.remove(guideCache.keys.first())
        }
        built
    }
    private val customCatchup = Regex("""\$\{\(([be])\)([^}]+)\}""")
    fun replay(channel: Channel, programme: Programme, now: Long): String? {
        if (channel.replay.isBlank() || programme.start >= now || programme.end <= programme.start) return null
        val zone = ZoneId.systemDefault()
        fun display(ms: Long) = Instant.ofEpochMilli(ms).atZone(zone).format(stamp)
        val params = mapOf("utc" to programme.start / 1000, "utcend" to programme.end / 1000,
            "start" to programme.start / 1000, "end" to programme.end / 1000, "duration" to (programme.end - programme.start) / 1000,
            "lutc" to now / 1000, "timestamp" to now / 1000, "offset" to (now - programme.start) / 1000,
            "starttime" to display(programme.start), "endtime" to display(programme.end))
        var out = customCatchup.replace(channel.replay) { match ->
            val ms = if (match.groupValues[1] == "b") programme.start else programme.end
            val pattern = match.groupValues[2].trim()
            runCatching { Instant.ofEpochMilli(ms).atZone(zone).format(DateTimeFormatter.ofPattern(pattern)) }
                .getOrDefault(match.value)
        }
        for ((key, value) in params) out = out.replace("\${$key}", value.toString()).replace("{$key}", value.toString())
        if (out.contains('{') || out == channel.replay) return null
        val full = if (out.startsWith("&") || out.startsWith("?")) channel.urls.first() + out else absolute(channel.urls.first(), out)
        return full.takeIf { it.web() && !it.hasSiteMarker() && (!channel.fromPeer || Net.isPublicWeb(it)) }
    }
    fun playback(channel: Channel, index: Int = 0, broadcast: Broadcast? = null): Playback {
        val safeIndex = index.coerceIn(0, (channel.urls.size - 1).coerceAtLeast(0))
        val film = Film("live", channel.key, channel.name, channel.logo, remark = channel.group, publicOnly = channel.fromPeer, lines =
            channel.urls.mapIndexed { i, url -> Line(channel.lineName(i), listOf(Episode(channel.name, url))) })
        val headers = if (!channel.fromPeer && channel.userAgent.isNotBlank()) mapOf("User-Agent" to channel.userAgent) else emptyMap()
        return Playback(film, line = safeIndex, live = true, headers = headers, publicOnly = channel.fromPeer, broadcast = broadcast, stationIndex = broadcast?.stations?.indexOf(channel) ?: -1)
    }
    fun tune(current: Playback, target: Int): Playback? {
        if (!current.live || current.stations.isEmpty()) return null
        val channel = current.stations.getOrNull(target) ?: return null
        val preferredName = current.film.lines.getOrNull(current.line)?.name.orEmpty()
        val matchedLine = if (preferredName.isNotBlank() && channel.urls.size > 1) {
            channel.urls.indices.firstOrNull { channel.lineName(it) == preferredName } ?: 0
        } else 0
        return playback(channel, matchedLine, broadcast = current.broadcast)
    }
}
