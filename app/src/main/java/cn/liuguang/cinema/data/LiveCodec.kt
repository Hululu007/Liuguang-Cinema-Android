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

    suspend fun channels(source: LiveSource): Listing = withContext(Dispatchers.IO) {
        val headers = requestHeaders(source)
        val listing = if (source.inline.isBlank()) {
            if (source.url.hasSiteMarker()) throw UserProblem("直播列表地址无效，请检查链接")
            val result = Net.read(source.url,headers,limit = 10_485_760,publicOnly = source.publicOnly)
            parse(result.catalogText(10_485_760),result.url)
        } else parse(source.inline,source.baseUrl)
        if (!source.publicOnly) {
            if (headers.isEmpty()) listing else listing.copy(channels = listing.channels.map {
                it.copy(userAgent = headers["User-Agent"].orEmpty())
            })
        } else {
            val safe = listing.channels.mapNotNull { channel ->
                val urls = channel.urls.filter { Net.isPublicWeb(it) }
                if (urls.isEmpty()) null else channel.copy(urls = urls, logo = channel.logo.takeIf(Net::isPublicWeb).orEmpty(),
                    lineNames = channel.lineNames.filterKeys { it in urls },fromPeer = true)
            }
            if (safe.isEmpty()) throw UserProblem("列表里没有公开的直播地址")
            listing.copy(channels = safe,guide = listing.guide.takeIf(Net::isPublicWeb).orEmpty())
        }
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
    fun guide(text: String): List<Programme> {
        val entries = ArrayList<Programme>()
        var channel = ""
        var start = -1L
        var end = -1L
        val title = StringBuilder()
        var collect = false
        CatalogCodec.secureXml(text, object: DefaultHandler() {
            override fun startElement(uri: String, local: String, tag: String, attrs: Attributes) {
                when(tag) {
                    "programme" -> {
                        channel = attrs.getValue("channel").orEmpty()
                        start = date(attrs.getValue("start"))
                        end = date(attrs.getValue("stop"))
                        title.clear()
                    }
                    "title" -> collect = title.isEmpty()
                }
            }
            override fun characters(ch: CharArray, first: Int, count: Int) { if (collect && title.length < 512) title.append(ch, first, count) }
            override fun endElement(uri: String, local: String, tag: String) {
                if (tag == "title") collect = false
                if (tag == "programme" && title.isNotBlank() && channel.isNotBlank() && start >= 0 && end > start && entries.size < 160000)
                    entries.add(Programme(channel, title.toString().trim(), start, end))
            }
        })
        return entries.sortedBy { it.start }
    }
    suspend fun guideFrom(url: String, fromPeer: Boolean = false): List<Programme> = withContext(Dispatchers.IO) {
        if (url.hasSiteMarker()) throw UserProblem("节目单地址无效，请检查链接")
        val bytes = Net.read(url, limit = 16 * 1024 * 1024,publicOnly = fromPeer).bytes
        val raw = if (bytes.size > 2 && bytes[0] == 31.toByte() && bytes[1] == 0x8b.toByte())
            GZIPInputStream(bytes.inputStream()).use { it.bounded(32 * 1024 * 1024) } else bytes
        guide(String(raw, Charsets.UTF_8))
    }
    fun replay(channel: Channel, programme: Programme, now: Long): String? {
        if (channel.replay.isBlank() || programme.start >= now || programme.end <= programme.start) return null
        val zone = ZoneId.systemDefault()
        fun display(ms: Long) = Instant.ofEpochMilli(ms).atZone(zone).format(stamp)
        val params = mapOf("utc" to programme.start / 1000, "utcend" to programme.end / 1000,
            "start" to programme.start / 1000, "end" to programme.end / 1000, "duration" to (programme.end - programme.start) / 1000,
            "lutc" to now / 1000, "timestamp" to now / 1000, "offset" to (now - programme.start) / 1000,
            "starttime" to display(programme.start), "endtime" to display(programme.end))
        var out = channel.replay
        for ((key, value) in params) out = out.replace("\${$key}", value.toString()).replace("{$key}", value.toString())
        if (out.contains('{') || out == channel.replay) return null
        val full = if (out.startsWith("&") || out.startsWith("?")) channel.urls.first() + out else absolute(channel.urls.first(), out)
        return full.takeIf { it.web() && !it.hasSiteMarker() && (!channel.fromPeer || Net.isPublicWeb(it)) }
    }
    fun playback(channel: Channel, index: Int = 0, broadcast: Broadcast? = null): Playback {
        val film = Film("live", channel.key, channel.name, channel.logo, remark = channel.group, publicOnly = channel.fromPeer, lines =
            channel.urls.mapIndexed { i, url -> Line(channel.lineName(i), listOf(Episode(channel.name, url))) })
        val headers = if (!channel.fromPeer && channel.userAgent.isNotBlank()) mapOf("User-Agent" to channel.userAgent) else emptyMap()
        return Playback(film, line = index, live = true, headers = headers, publicOnly = channel.fromPeer, broadcast = broadcast, stationIndex = broadcast?.stations?.indexOf(channel) ?: -1)
    }
    fun tune(current: Playback, target: Int): Playback? {
        if (!current.live || current.stations.isEmpty()) return null
        val channel = current.stations.getOrNull(target) ?: return null
        return playback(channel, broadcast = current.broadcast)
    }
}
