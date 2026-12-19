@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema.player

import androidx.media3.exoplayer.hls.playlist.*
import androidx.media3.exoplayer.upstream.ParsingLoadable
import cn.liuguang.cinema.data.Playback
import cn.liuguang.cinema.data.web
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.IOException
import java.io.SequenceInputStream

/** Bound to a single MediaSource. This only sees manifest reads, after all
 * existing transport checks. No rewriting of segment/key or download requests. */
internal class HlsPlayback(
    val enabled:Boolean,
    private val historyMs:Long,
    private val notify:(HlsTimeline)->Unit
) : HlsPlaylistParserFactory {
    private val standard=DefaultHlsPlaylistParserFactory()
    @Volatile private var applied:HlsTimeline?=null
    @Volatile private var passthrough=false

    fun initialPosition(position:Long) = applied?.resume(position,historyMs,enabled) ?: position
    override fun createPlaylistParser():ParsingLoadable.Parser<HlsPlaylist> =
        observing(standard.createPlaylistParser())

    override fun createPlaylistParser(multivariantPlaylist:HlsMultivariantPlaylist,previousMediaPlaylist:HlsMediaPlaylist?):ParsingLoadable.Parser<HlsPlaylist> {
        val parser=standard.createPlaylistParser(multivariantPlaylist,previousMediaPlaylist)
        // Different renditions can carry different ad marker sets. A partial
        // cut would break adaptive switching, so keep their common clock.
        if (previousMediaPlaylist!=null || passthrough || multivariantPlaylist.variants.size!=1 ||
            multivariantPlaylist.audios.isNotEmpty() || multivariantPlaylist.videos.isNotEmpty() ||
            multivariantPlaylist.subtitles.isNotEmpty() || multivariantPlaylist.sessionKeyDrmInitData.isNotEmpty())
            return parser
        return observing(parser)
    }

    private fun observing(parser:ParsingLoadable.Parser<HlsPlaylist>) = ParsingLoadable.Parser<HlsPlaylist> { uri, input ->
        if (passthrough || !enabled && historyMs<=0) return@Parser parser.parse(uri,input)
        val bytes=read(input)
        if (bytes.size>PreparedManifest.MAX_BYTES) {
            passthrough=true
            return@Parser parser.parse(uri,SequenceInputStream(ByteArrayInputStream(bytes),input))
        }
        val text=String(bytes,Charsets.UTF_8)
        if ("#EXT-X-STREAM-INF:" in text) {
            if ("#EXT-X-MEDIA:" in text || "#EXT-X-SESSION-KEY:" in text || "#EXT-X-I-FRAME-STREAM-INF:" in text)
                passthrough=true
            return@Parser parser.parse(uri,ByteArrayInputStream(bytes))
        }
        // Never reinterpret a rolling stream when a later refresh gets ENDLIST.
        passthrough=true
        val edit=if ('\uFFFD' in text) null else try { HlsCleaner.inspect(uri.toString(),text) }
            catch (_:IllegalArgumentException) { null }
            catch (_:ArithmeticException) { null }
        if (edit==null) return@Parser parser.parse(uri,ByteArrayInputStream(bytes))
        val timeline=edit.timeline
        val cleaned=if (enabled && timeline.breaks>0) try {
            val result=parser.parse(uri,ByteArrayInputStream(edit.playlist.toByteArray()))
            (result as? HlsMediaPlaylist)?.takeIf {
                it.hasEndTag && it.segments.isNotEmpty() && it.protectionSchemes==null &&
                    kotlin.math.abs(it.durationUs/1000L-timeline.cleanMs)<=100L
            }
        } catch (_:IOException) { null }
          catch (_:RuntimeException) { null }
        else null
        if (enabled && timeline.breaks>0 && cleaned==null) return@Parser parser.parse(uri,ByteArrayInputStream(bytes))
        val result=cleaned ?: parser.parse(uri,ByteArrayInputStream(bytes))
        if (result is HlsMediaPlaylist && result.hasEndTag) {
            applied=timeline
            if (enabled) notify(timeline)
        }
        result
    }

    companion object {
        const val KEY="playback.cleanHls"
        fun eligible(item:Playback) = !item.live && item.cacheId.isBlank() && item.cast==null && !item.audio &&
            item.episode.url.web() && item.audioStreams.isEmpty() && item.audioStream.isBlank() && item.subtitle.isBlank() &&
            item.film.sidecar.isBlank() && item.film.localSubtitles.isEmpty() && item.driveSubtitles.isEmpty()

        /** Read one byte past the cap so oversized lists can be replayed
         * losslessly to Media3 without allocating an unbounded copy. */
        internal fun read(input:InputStream):ByteArray {
            val buffer=ByteArray(16*1024)
            val out=ByteArrayOutputStream(buffer.size)
            val cap=PreparedManifest.MAX_BYTES+1
            while (out.size()<cap) {
                if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
                val n=input.read(buffer,0,minOf(cap-out.size(),buffer.size))
                if (n<0) break
                if (n==0) throw IOException("读取播放清单中断")
                out.write(buffer,0,n)
            }
            return out.toByteArray()
        }
    }
}
