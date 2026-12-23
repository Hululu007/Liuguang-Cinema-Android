@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema.player

import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.dash.DashMediaSource
import cn.liuguang.cinema.data.*
import org.json.JSONObject

/** Byte indexes from the authorized play response. Only the original CDN
 * supplies the initialization bytes and SIDX segment timeline. */
class VideoIndex private constructor(
    val initialization: String, val index: String, val durationMs: Long,
    val width: Int, val codec: String, val fps: String
) {
    internal companion object {
        private val range = Regex("([0-9]{1,8})-([0-9]{1,8})")
        private val codecs = Regex("(avc1|avc3|hev1|hvc1|av01)\\.[a-zA-Z0-9.]{1,48}")
        private val rate = Regex("[1-9][0-9]{0,5}(/[1-9][0-9]{0,4})?")
        fun from(row: JSONObject, durationMs: Long): VideoIndex? {
            if (durationMs !in 1000L..86_400_000L) return null
            val base = row.optJSONObject("SegmentBase") ?: row.optJSONObject("segment_base") ?: return null
            val init = base.text("Initialization").ifBlank { base.text("initialization") }
            val index = base.text("indexRange").ifBlank { base.text("index_range") }
            val start = range.matchEntire(init)?.groupValues ?: return null
            val bytes = range.matchEntire(index)?.groupValues ?: return null
            val end = bytes[2].toInt()
            if (start[1] != "0" || start[2].toInt() < 15 || bytes[1].toInt() != start[2].toInt()+1 ||
                end-bytes[1].toInt() < 23 || end >= 2*1024*1024) return null
            val codec = row.text("codecs").takeIf(codecs::matches) ?: return null
            val width = row.optInt("width").takeIf { it in 96..16_384 } ?: return null
            val fps = row.text("frame_rate").ifBlank { row.text("frameRate") }.takeIf(rate::matches).orEmpty()
            return VideoIndex(init,index,durationMs,width,codec,fps)
        }
    }
    override fun toString() = "VideoIndex"
}

/** Keep the audio source, decoder, clock and surface attached across video
 * segment changes. Never infer an index for unrelated progressive files. */
internal class IndexedVideo private constructor(val choices: List<StreamChoice>, internal val xml: String) {
    fun idFor(url: String) = choices.indexOfFirst { it.url == url }.takeIf { it >= 0 }?.let { "lgv$it" }
    fun choice(id: String?): StreamChoice? {
        val name = id?.removePrefix("0:") ?: return null
        if (!name.startsWith("lgv")) return null
        val index = name.drop(3).toIntOrNull() ?: return null
        return if (name == "lgv$index") choices.getOrNull(index) else null
    }
    fun source(data: DataSource.Factory, media: MediaItem, retry: StreamRetry): DashMediaSource {
        val entry = "liuguang-local://playback/index.mpd"
        val first = PreparedManifest(entry,MimeTypes.APPLICATION_MPD,xml.toByteArray())
        val presentation = media.buildUpon().setUri(entry).setMimeType(MimeTypes.APPLICATION_MPD).build()
        return DashMediaSource.Factory(first.wrap(data)).setLoadErrorHandlingPolicy(retry).createMediaSource(presentation)
    }
    override fun toString() = "IndexedVideo(${choices.size})"

    companion object {
        fun build(item: Playback, preferOriginalSignal: Boolean = false): IndexedVideo? {
            if (item.biliAccess == null || item.live || item.audio || item.cacheId.isNotBlank() || item.cast != null ||
                !item.publicOnly || item.streamHeaders.isNotEmpty() || item.headers.keys.any { it.equals("cookie",true) } ||
                item.resolvedIndex != item.index || item.streams.size !in 2..32) return null
            val primary = item.streams.singleOrNull { it.url == item.stream } ?: return null
            // Never interleave HDR/DV and SDR samples. Auto may start in an
            // equally detailed SDR group. Explicit native HDR stays untouched.
            val active = if (primary.index == null && !preferOriginalSignal &&
                (primary.name.contains("HDR") || primary.name.contains("杜比视界"))) {
                item.streams.filter { it.index != null && it.height == primary.height }
                    .maxByOrNull { it.fps } ?: return null
            } else primary
            val base = active.index ?: return null
            val rows = item.streams.filter {
                val idx = it.index
                idx != null && idx.durationMs == base.durationMs && it.bps in 1..1_000_000_000 &&
                    idx.codec.substringBefore('.') == base.codec.substringBefore('.') && it.height in 120..16384 &&
                    it.url.length in 10..8192 && it.url.all { ch -> ch.code in 33..126 } &&
                    BiliClient.permittedMedia(it.url)
            }.distinctBy { it.url }
            if (active !in rows || rows.size < 2) return null
            val duration = "PT" + base.durationMs/1000 + "." + (base.durationMs%1000).toString().padStart(3,'0') + "S"
            val xml = buildString {
                append("""<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" minBufferTime="PT1.5S" mediaPresentationDuration="$duration">""")
                append("""<Period start="PT0S"><AdaptationSet contentType="video" mimeType="video/mp4">""")
                rows.forEachIndexed { n, video ->
                    val i = requireNotNull(video.index)
                    fun xmlUrl(value: String) = value.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;")
                    append("""<Representation id="lgv$n" bandwidth="${video.bps}" codecs="${i.codec}" width="${i.width}" height="${video.height}" """)
                    if (i.fps.isNotEmpty()) append("""frameRate="${i.fps}" """)
                    append("""><BaseURL>${xmlUrl(video.url)}</BaseURL>""")
                    video.backupUrls.asSequence()
                        .filter { it != video.url && it.length in 10..8192 && it.all { ch -> ch.code in 33..126 } && BiliClient.permittedMedia(it) }
                        .distinct().take(3)
                        .forEach { backup -> append("""<BaseURL>${xmlUrl(backup)}</BaseURL>""") }
                    append("""<SegmentBase indexRange="${i.index}">""")
                    append("""<Initialization range="${i.initialization}"/></SegmentBase></Representation>""")
                }
                append("</AdaptationSet></Period></MPD>")
            }
            return IndexedVideo(rows,xml)
        }
    }
}
