@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.view.SurfaceView
import android.view.ViewGroup
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import cn.liuguang.cinema.player.BufferPlan
import cn.liuguang.cinema.player.StreamRetry
import cn.liuguang.cinema.player.PlaybackOptions
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cn.liuguang.cinema.data.Catalog
import cn.liuguang.cinema.data.Playback
import cn.liuguang.cinema.player.MediaNetwork
import cn.liuguang.cinema.player.manifestMime
import kotlinx.coroutines.*
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.buffer

/** Only the disposable guest installation. Do not open a WebView, confirm
 * anything, write viewing history, or log payloads or the resolved address. */
internal object CatalogDecoder {
    /** Capture pauses in reads vs. pauses between reads without duplicating
     * a request, retaining audio, ICY titles, device data or addresses. */
    private class IcyReadProbe {
        @Volatile private var attached = false
        @Volatile private var bytes = 0L
        @Volatile private var waiting = -1L
        @Volatile private var last = -1L
        @Volatile private var maxRead = 0L
        @Volatile private var maxIdle = 0L
        @Volatile private var br = 0
        private val pauses = java.util.concurrent.ConcurrentLinkedQueue<String>()
        private fun now() = android.os.SystemClock.elapsedRealtime()

        fun observe(response: okhttp3.Response): okhttp3.Response {
            val body = response.body ?: return response
            attached = true
            br = response.header("icy-br")?.toIntOrNull()?.takeIf { it in 8..2048 } ?: 0
            val stream = object : okio.ForwardingSource(body.source()) {
                override fun read(sink: okio.Buffer,byteCount: Long): Long {
                    val from = now()
                    if (last >= 0) maxIdle = maxOf(maxIdle,from-last)
                    waiting = from
                    val n = super.read(sink,byteCount)
                    val to = now()
                    last = to
                    waiting = -1
                    val dt = to - from
                    if (dt >= 450 && pauses.size < 8) pauses.add("${bytes/1024}k_$dt")
                    maxRead = maxOf(maxRead,dt)
                    if (n > 0) bytes += n
                    return n
                }
            }
            return response.newBuilder().body(stream.buffer().asResponseBody(body.contentType(),body.contentLength())).build()
        }

        fun summary(): String {
            if (!attached) return ""
            val pending = waiting.takeIf { it >= 0 }?.let { now()-it } ?: 0L
            return " radioKbps=$br bytes=$bytes readMs=$maxRead pendingMs=$pending idleMs=$maxIdle gaps=${pauses.joinToString(",")}"
        }
    }

    data class Result(val summary: String, val anotherLine: Boolean = false)

    suspend fun probe(catalog: Catalog, item: Playback, sampleMs: Long = 1150L) = withContext(Dispatchers.Main) {
        val host = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
            .filterIsInstance<MainActivity>().singleOrNull() ?: return@withContext Result("skip=foreground")
        check(BuildConfig.DEBUG && inventoryGuest(host.packageName))
        val net = host.getSystemService(ConnectivityManager::class.java)
        if (net.getNetworkCapabilities(net.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true)
            return@withContext Result("skip=metered")
        val start = android.os.SystemClock.elapsedRealtime()
        val playback = item.copy(publicOnly=true)
        // Observe the player's own first response, never repeat a signed request
        // or emit the address, content, headers or decoder exception text.
        val shape = java.util.concurrent.atomic.AtomicReference("")
        val statuses = java.util.concurrent.ConcurrentLinkedQueue<Int>()
        val timeline = FlvClockProbe()
        val radio = IcyReadProbe()
        var currentItem = playback
        var probe = cn.liuguang.cinema.player.ManifestProbe.forItem(currentItem,catalog)
        var document = "none"
        var followed = false
        val redirects = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val trace = okhttp3.Interceptor { chain ->
            val res = chain.proceed(chain.request())
            val headersAt = android.os.SystemClock.elapsedRealtime()-start
            if (statuses.size < 8) statuses.add(res.code)
            if (res.isRedirect && redirects.size < 6) {
                val from = chain.request().url
                val next = res.header("Location")?.let(from::resolve)
                redirects.add(when {
                    next==null -> "missing"
                    !cn.liuguang.cinema.data.Net.publicEndpoint(next) -> "scoped"
                    from.isHttps && !next.isHttps -> "downgrade"
                    next.isHttps && !from.isHttps -> "upgrade"
                    else -> "sameScheme"
                })
            }
            if (!res.isRedirect && shape.get().isEmpty()) {
                // Leave the first radio byte to the production timeout and
                // extractor. A diagnostic peek here would wait for its own timeout.
                val isRadio = cn.liuguang.cinema.player.IcyStream.matches(res)
                val headSample = runCatching { if (isRadio) byteArrayOf() else res.peekBody(128).bytes() }
                val bytes = headSample.getOrDefault(byteArrayOf())
                val head = bytes.decodeToString().trimStart('\uFEFF','\n','\r',' ','\t')
                val kind = when {
                    isRadio -> "radio"
                    head.startsWith("#EXTM3U") -> "hls"
                    head.startsWith("<MPD") || head.contains("<MPD ") -> "dash"
                    head.startsWith("<") -> "markup"
                    head.startsWith("{") || head.startsWith("[") -> "json"
                    bytes.size >= 8 && bytes.decodeToString(4,8) in listOf("ftyp","moov","mdat") -> "mp4"
                    head.startsWith("FLV") -> "flv"
                    head.startsWith("ID3") -> "id3"
                    head.startsWith("OggS") -> "ogg"
                    head.startsWith("fLaC") -> "flac"
                    bytes.size >= 2 && bytes[0].toInt() == -1 && bytes[1].toInt().and(0xf6)==0xf0 -> "adts"
                    bytes.size >= 2 && bytes[0].toInt() == -1 && bytes[1].toInt().and(0xe0)==0xe0 -> "mpegAudio"
                    headSample.isFailure -> "io"
                    bytes.isEmpty() -> "empty"
                    else -> "other"
                }
                val root = chain.request()
                val size = when (res.body?.contentLength()) {
                    0L -> "zero"
                    -1L,null -> "unknown"
                    in 1L..512L -> "short"
                    else -> "data"
                }
                val bodyAt = if (isRadio) -1L else android.os.SystemClock.elapsedRealtime()-start
                val content = res.body?.contentType()?.subtype?.takeIf { it in setOf("mp3","mpeg","aac","aacp","mp4","flac","ogg","webm","octet-stream") } ?: "other"
                val icy = res.header("icy-metaint") != null || res.header("icy-br") != null
                shape.compareAndSet("","http=${res.code} kind=$kind size=$size referer=${root.header("Referer") != null} range=${root.header("Range") != null} headersAt=$headersAt bodyAt=$bodyAt mime=$content icy=$icy")
            }
            when {
                sampleMs < 8000 || res.code != 200 -> res
                shape.get().contains("kind=flv") -> timeline.inspect(res)
                shape.get().contains("icy=true") -> radio.observe(res)
                else -> res
            }
        }
        val http = MediaNetwork.sourceForCatalog(playback,catalog,probe=probe,ranges=trace)
        val view = SurfaceView(host)
        host.addContentView(view,ViewGroup.LayoutParams(520,300))
        val options = PlaybackOptions()
        val plan = BufferPlan.choose(host,options,playback.live)
        val factory = DefaultMediaSourceFactory(http).setLoadErrorHandlingPolicy(StreamRetry(plan.weak))
        val loadControl = plan.loadControl()
        val player = ExoPlayer.Builder(host)
            .setLoadControl(loadControl).setTrackSelector(plan.selector(host,options))
            .build()
        try {
            player.volume = 0f
            player.setVideoSurfaceView(view)
            val media = MediaItem.Builder().setUri(playback.episode.url).setMimeType(playback.manifestMime()).build()
            val video = factory.createMediaSource(media)
            player.setMediaSource(if (playback.audioStream.isBlank()) video else
                MergingMediaSource(video,factory.createMediaSource(MediaItem.fromUri(playback.audioStream))))
            player.prepare()
            player.play()
            var replayed = false
            fun hasAudioOnly() = player.currentTracks.groups.let { groups ->
                groups.none { it.type == androidx.media3.common.C.TRACK_TYPE_VIDEO } &&
                    groups.any { it.type == androidx.media3.common.C.TRACK_TYPE_AUDIO && it.isSelected }
            }
            // A live source can start hours into a timebase. Require progress
            // while actually playing. A PTS jump or a new source cannot count.
            var advanced = 0L
            var playingSince = -1L
            var previous = 0L
            var moving = 0L
            var mediaElapsed = 0L
            var interrupted = 0L
            var stalls = 0
            var jumps = 0
            var started = false
            var initial = -1L
            var peakBuffer = 0L
            var lastFrameAt = -1L
            var lastAudioAt = -1L
            var lastVideoCount = 0
            var lastAudioCount = 0
            fun videoFresh() = sampleMs < 8000 || (lastFrameAt >= 0 && advanced-lastFrameAt < 1500)
            fun audioFresh() = sampleMs < 8000 || (lastAudioAt >= 0 && advanced-lastAudioAt < 1500)
            var lastPoll = start
            val observed = withTimeoutOrNull(22_000 + sampleMs - 1150L) {
                while (player.playbackState != Player.STATE_ENDED) {
                    val clock = android.os.SystemClock.elapsedRealtime()
                    val position = player.currentPosition
                    if (player.isPlaying) {
                        started = true
                        if (initial < 0) initial = clock-start
                        peakBuffer = maxOf(peakBuffer,player.totalBufferedDuration)
                        if (playingSince >= 0L) {
                            val diff = position-previous
                            val elapsed = clock-playingSince
                            moving += elapsed
                            // Some live streams report many identical positions
                            // then one larger increment. Bound total progress by
                            // wall time, and exclude discontinuities entirely.
                            if (diff in 0..elapsed+1000) mediaElapsed += diff else jumps++
                            advanced = minOf(mediaElapsed,moving)
                        }
                        playingSince = clock
                    } else {
                        if (started) {
                            if (playingSince >= 0L) stalls++
                            interrupted += clock-lastPoll
                        }
                        playingSince = -1L
                    }
                    lastPoll = clock
                    previous = position
                    val v = player.videoDecoderCounters?.renderedOutputBufferCount ?: 0
                    val a = player.audioDecoderCounters?.renderedOutputBufferCount ?: 0
                    if (v > lastVideoCount) lastFrameAt = advanced
                    if (a > lastAudioCount) lastAudioAt = advanced
                    lastVideoCount = v
                    lastAudioCount = a
                    if (advanced >= sampleMs && v >= 6) break
                    if (advanced >= maxOf(sampleMs,1300L) && (player.audioDecoderCounters?.renderedOutputBufferCount ?: 0) >= 12 &&
                        hasAudioOnly()) break
                    val error = player.playerError
                    if (error != null) {
                        val failure = cn.liuguang.cinema.player.MediaDocumentFailure.find(error)
                        if (failure != null) {
                            document = failure.kind.name
                            if (followed || started) break
                            currentItem = probe?.takePage(currentItem) ?: break
                            followed = true
                            probe = cn.liuguang.cinema.player.ManifestProbe.forItem(currentItem,catalog)
                            shape.set("")
                        } else {
                            val seed = probe?.take(currentItem.episode.url,error.errorCode) ?: break
                            currentItem = currentItem.copy(manifest=seed)
                            probe = null
                            replayed = true
                        }
                        val next = MediaNetwork.sourceForCatalog(currentItem,catalog,ranges=trace,probe=probe)
                        player.setMediaSource(DefaultMediaSourceFactory(next)
                            .setLoadErrorHandlingPolicy(StreamRetry(plan.weak)).createMediaSource(
                            media.buildUpon().setUri(currentItem.episode.url).setMimeType(currentItem.manifestMime()).build()))
                        playingSince = -1L
                        advanced = 0L
                        lastFrameAt = -1L
                        lastAudioAt = -1L
                        lastVideoCount = 0
                        lastAudioCount = 0
                        moving = 0L
                        mediaElapsed = 0L
                        started = false
                        player.prepare()
                        player.play()
                    }
                    delay(80)
                }
                true
            }
            val frames = player.videoDecoderCounters?.renderedOutputBufferCount ?: 0
            val audio = player.audioDecoderCounters?.renderedOutputBufferCount ?: 0
            val error = player.playerError?.errorCodeName ?: if (observed == null) "TIMEOUT" else "none"
            val status = when {
                error != "none" || advanced < sampleMs -> "failed"
                frames >= 6 && videoFresh() && (player.audioFormat == null || audioFresh()) -> "ok"
                frames == 0 && audio >= 12 && audioFresh() && hasAudioOnly() -> "audio"
                else -> "failed"
            }
            val causes = generateSequence<Throwable>(player.playerError) { it.cause }.take(5)
                .map { it.javaClass.simpleName.filter { c -> c.isLetter() }.take(48) }.joinToString(",")
            val elapsed = android.os.SystemClock.elapsedRealtime()-start
            val statusCode = generateSequence<Throwable>(player.playerError) { it.cause }.take(5)
                .filterIsInstance<androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException>()
                .firstOrNull()?.responseCode ?: 0
            Result("decode=$status frames=$frames audio=$audio pos=$advanced ms=$elapsed error=$error type=$causes ${shape.get()} failedHttp=$statusCode replayed=$replayed document=$document followed=$followed codes=${statuses.joinToString(",")} running=$moving timeline=$mediaElapsed stalls=$stalls waited=$interrupted jumps=$jumps dropped=${player.videoDecoderCounters?.droppedBufferCount ?: 0}${timeline.summary()} live=${playback.live} start=${initial} peak=$peakBuffer videoTail=$lastFrameAt audioTail=$lastAudioAt${radio.summary()} icyReserve=${(loadControl as? cn.liuguang.cinema.player.StreamLoadControl)?.radio == true} redirect=${redirects.joinToString(",")}",
                status == "failed" && (statusCode == 404 || statusCode == 410 ||
                    statusCode == 0 && error in setOf("TIMEOUT","ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT")))
        } finally {
            player.clearVideoSurfaceView(view)
            player.release()
            (view.parent as? ViewGroup)?.removeView(view)
        }
    }
}
