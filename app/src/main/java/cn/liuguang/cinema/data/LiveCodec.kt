package cn.liuguang.cinema.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.zip.GZIPInputStream

object LiveCodec {
    private val pair = Regex("""([\w-]+)\s*=\s*"([^"]*)"""")
    private fun String.attrs() = pair.findAll(this).associate { it.groupValues[1].lowercase() to it.groupValues[2] }
    data class Listing(val channels: List<Channel>, val guide: String)
    fun parse(raw: String, origin: String = ""): Listing {
        var group = "全部频道"
        var info = emptyMap<String, String>()
        var defaults = emptyMap<String, String>()
        var name = ""
        val rows = linkedMapOf<Pair<String, String>, Channel>()
        fun add(title: String, value: String) {
            val id = title.trim().take(160)
            if (id.isEmpty() || rows.size > 20000) return
            val urls = value.split('#').map { absolute(origin, it.substringBefore('$').trim()) }
                .filter { it.web() || it.startsWith("rtsp://") }.distinct().take(32)
            if (urls.isEmpty()) return
            val titleGroup = (info["group-title"] ?: group).take(100)
            val key = titleGroup to id
            val current = rows[key]
            rows[key] = if (current == null) Channel(titleGroup, id, urls, info["tvg-logo"].orEmpty(),
                info["tvg-id"].orEmpty().ifBlank { info["tvg-name"].orEmpty() },
                info["catchup-source"] ?: defaults["catchup-source"].orEmpty())
            else current.copy(urls = (current.urls + urls).distinct().take(32))
        }
        raw.trimStart('\uFEFF').lineSequence().forEach { line ->
            val text = line.trim()
            when {
                text.isEmpty() -> Unit
                text.startsWith("#EXTM3U", true) -> defaults = text.attrs()
                text.startsWith("#EXTINF:", true) -> {
                    info = text.attrs()
                    name = text.substringAfterLast(',', "").ifBlank { info["tvg-name"].orEmpty() }
                }
                text.startsWith("#EXTGRP:", true) -> group = text.substringAfter(':').trim()
                text.startsWith("#") -> Unit
                name.isNotEmpty() -> { add(name, text); info = emptyMap(); name = "" }
                text.contains(',') -> {
                    val title = text.substringBefore(',')
                    val value = text.substringAfter(',').trim()
                    if (value.startsWith("#genre#", true)) group = title.trim() else add(title, value)
                }
            }
        }
        if (rows.isEmpty()) throw UserProblem("没有读到可播放频道，请核对 M3U 或 TXT 列表")
        return Listing(rows.values.toList(), absolute(origin, (defaults["x-tvg-url"] ?: defaults["url-tvg"]).orEmpty().substringBefore(',')))
    }
    suspend fun channels(source: LiveSource): Listing = withContext(Dispatchers.IO) {
        val input = source.inline.ifBlank { Net.read(source.url, limit = 10_485_760, publicOnly = source.fromPeer).catalogText(10_485_760) }
        val listing = parse(input, source.url)
        if (!source.fromPeer) listing else {
            val safe = listing.channels.mapNotNull { channel ->
                val urls = channel.urls.filter { Net.isPublicWeb(it) }
                if (urls.isEmpty()) null else channel.copy(urls = urls, logo = channel.logo.takeIf(Net::isPublicWeb).orEmpty(),
                    fromPeer = true)
            }
            if (safe.isEmpty()) throw UserProblem("同步仓库里没有公开的直播地址")
            listing.copy(channels = safe)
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
        return full.takeIf { it.web() && (!channel.fromPeer || Net.isPublicWeb(it)) }
    }
    fun playback(channel: Channel, index: Int = 0, broadcast: Broadcast? = null): Playback {
        val film = Film("live", channel.key, channel.name, channel.logo, remark = channel.group, publicOnly = channel.fromPeer, lines =
            channel.urls.mapIndexed { i, url -> Line("线路 ${i + 1}", listOf(Episode(channel.name, url))) })
        return Playback(film, line = index, live = true, publicOnly = channel.fromPeer, broadcast = broadcast, stationIndex = broadcast?.stations?.indexOf(channel) ?: -1)
    }
    fun tune(current: Playback, target: Int): Playback? {
        if (!current.live || current.stations.isEmpty()) return null
        val channel = current.stations.getOrNull(target) ?: return null
        return playback(channel, broadcast = current.broadcast)
    }
}
