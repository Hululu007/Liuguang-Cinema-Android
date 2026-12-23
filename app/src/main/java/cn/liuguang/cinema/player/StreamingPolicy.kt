@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema.player

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.*
import androidx.media3.datasource.cache.*
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.*
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import java.io.File
import java.util.UUID
import javax.net.ssl.SSLException

data class PlaybackOptions(
    val engine: String = "exo", val decoder: String = "hardware", val rendering: String = "surface",
    val ratio: Int = 0, val background: String = "pause", val mix: Boolean = false, val tunnel: Boolean = false,
    val aac: Boolean = false, val multiplier: Int = 2, val weakNetwork: Boolean = true, val agent: String = "",
    val routes: String = "auto", val preload: Boolean = true, val adaptive: Boolean = true, val color: String = "auto",
    val clarity: Boolean = false, val restoreColor: Boolean = false, val cleanHls:Boolean = true
) {
    val surface get() = rendering == "surface" || color == "hdr" || tunnel && decoder != "soft" && engine == "exo"
    companion object {
        fun read(store: Vault) = PlaybackOptions(store.string("engine","exo"),store.string("decoder","hardware"),
            store.string("render","surface"),store.string("aspect").toIntOrNull()?.coerceIn(0,3) ?: 0,
            store.string("backgroundMode","pip"),store.flag("mix"),store.flag("tunnel"),store.flag("aac"),
            store.string("buffer").toIntOrNull()?.coerceIn(1,4) ?: 2,store.flag("weak",true),
            store.string("ua").takeIf { it.length <= 300 && it.all { c -> c.code in 32..126 } }.orEmpty(),
            store.string("routes","auto"),store.flag("preload", true),store.flag("adaptive",true),store.string("color","auto"),store.flag("clarity"),store.flag("restoreColor"),
            store.flag(HlsPlayback.KEY,true))
    }
}
data class BufferPlan(val min: Int, val max: Int, val start: Int, val resume: Int,
                      val bytes: Int, val fraction: Float, val back: Int, val ceiling: Int = bytes,
                      val live: Boolean = false) {
    val weak get() = fraction < .7f
    // The bundled IJK AVOptions reject values outside 100–5000 ms and 15 MiB.
    // Its high-water marks wake the reader and are not EXO's target buffer time.
    data class NativeQueue(val bytes: Int, val first: Int, val next: Int, val last: Int)
    fun ijkQueue(factor: Int): NativeQueue {
        val step = factor.coerceIn(1,4) - 1
        val first = start.coerceIn(100,5000)
        val next = (minOf(resume,4100) + step * 170).coerceIn(first,5000)
        val last = (next + if (live) 600 + step * 110 else 980 + step * 190).coerceAtMost(5000)
        return NativeQueue(bytes.coerceAtMost(15 * 1024 * 1024),first,next,last)
    }
    fun loadControl(): LoadControl {
        val base = DefaultLoadControl.Builder()
            .setBufferDurationsMsForStreaming(min, max, start, resume)
            .setBufferDurationsMsForLocalPlayback(2500, 16000, 180, 380)
            .setTargetBufferBytes(ceiling).setPrioritizeTimeOverSizeThresholds(!live && back > 0)
            .setBackBuffer(back,back > 0).build()
        return if (live) base else StreamLoadControl(this,base)
    }
    internal fun selector(context: Context, options: PlaybackOptions,
                          videoSwitch: VideoSwitch? = null): DefaultTrackSelector {
        val selector = DefaultTrackSelector(context, AdaptiveVideo.Factory(this,videoSwitch?.control ?: AdaptiveVideo.Control()))
        val builder = selector.buildUponParameters().setTunnelingEnabled(options.tunnel && options.decoder != "soft" && options.surface)
            // Keep adaptive steps on a compatible decoder. A manual choice can still switch codecs.
            .setAllowVideoMixedMimeTypeAdaptiveness(false)
            .setAllowVideoNonSeamlessAdaptiveness(false)
            .setAllowVideoMixedDecoderSupportAdaptiveness(false)
            .setAllowAudioMixedMimeTypeAdaptiveness(true)
            .setForceHighestSupportedBitrate(!options.adaptive)
        if (options.aac) builder.setPreferredAudioMimeType(MimeTypes.AUDIO_AAC)
        selector.setParameters(builder)
        return selector
    }
    companion object {
        fun plan(factor: Int, live: Boolean, weak: Boolean, lowRam: Boolean, heap: Int): BufferPlan {
            val multiple = factor.coerceIn(1,4)
            val limit = (heap / (if (lowRam) 7 else 3)).coerceIn(8,if (lowRam) 64 else 128)
            val bytes = minOf(limit, (if (live) 8 else 22) * multiple) * 1024 * 1024
            // With a 60 Mbps source even six seconds of compressed history can exhaust
            // the old 44 MiB budget. On non-low-RAM VOD keep a bounded keyframe back buffer.
            val ceiling = if (live || lowRam) bytes else minOf(limit,44 * multiple) * 1024 * 1024
            val back = if (live || lowRam) 0 else (15_000 * minOf(multiple,2)).coerceAtMost(30_000)
            val max = if (live) 9000 * multiple else (if (weak) 43000 else 29000) * multiple
            val min = minOf(max, (if (live) 3500 else if (weak) 21000 else 12000) * multiple)
            return BufferPlan(min,max,
                if (live) { if (weak) 1700 else 720 } else if (weak) 2450 else 1000,
                if (live) { if (weak) 3100 else 1650 } else if (weak) 6500 else 2950,
                bytes,if (weak) .57f else .76f,back,ceiling,live)
        }
        fun choose(context: Context, options: PlaybackOptions, live: Boolean): BufferPlan {
            // Link capabilities describe a radio, not the media origin. Every
            // source starts with the same fast plan. LinkGuard needs evidence.
            val ram = context.getSystemService(ActivityManager::class.java)
            return plan(options.multiplier,live,false,ram.isLowRamDevice,ram.memoryClass)
        }
    }
}

/** Only transient transfer failures are retried. Refusals, bad certificates and cancellation are terminal. */
class StreamRetry(private val underPressure: () -> Boolean) : DefaultLoadErrorHandlingPolicy(3) {
    constructor(weak: Boolean) : this({ weak })
    override fun getMinimumLoadableRetryCount(dataType: Int) = if (underPressure()) 6 else 3
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val ex = loadErrorInfo.exception
        if (loadErrorInfo.errorCount > if (underPressure()) 6 else 3) return C.TIME_UNSET
        val status = (ex as? HttpDataSource.InvalidResponseCodeException)?.responseCode
        if (status != null && status !in setOf(408, 429, 500, 502, 503, 504)) return C.TIME_UNSET
        if (generateSequence<Throwable>(ex) { it.cause }.take(12).any { it is SSLException ||
                it is CancellationException || it is cn.liuguang.cinema.data.DiscProblem || it is MediaDocumentFailure ||
                it is java.io.InterruptedIOException && it !is java.net.SocketTimeoutException }) return C.TIME_UNSET
        if (super.getRetryDelayMsFor(loadErrorInfo) == C.TIME_UNSET) return C.TIME_UNSET
        return minOf(5600L, 350L shl (loadErrorInfo.errorCount - 1).coerceIn(0,4))
    }
}

/** Separate, bounded replay cache for public VOD files. Manifest, live and authenticated traffic stay out. */
object WarmCache {
    private lateinit var cache: SimpleCache
    private val process = UUID.randomUUID().toString()
    private val extensions = Regex("""(?i)\.(mp4|mkv|webm|mov|mp3|m4a|flac|ogg|aac|wav|m4v)$""")
    private val safeHeaders = setOf("user-agent","referer","origin","accept-language","accept")
    private val credentialQuery = Regex("""(?i)(?:^|[?&])(?:cookie|sessdata|bduss|access_token|refresh_token|lg_site|__puus|__pus|auth|authorization|secret|password)=""")
    fun eligible(item: Playback) = item.siteMedia == null && item.driveMedia == null && item.cloudSource.isEmpty() &&
        item.manifestMime() == null && !item.live && item.cast == null && item.cacheId.isBlank() && item.episode.url.web() &&
        !item.film.site.startsWith("server:") && !item.episode.url.contains('@') &&
        !item.film.site.startsWith("ephemeral:") &&
        !credentialQuery.containsMatchIn(item.episode.url) &&
        item.headers.keys.all { it.lowercase() in safeHeaders } &&
        item.headers.values.none { it.hasSiteMarker() } &&
        extensions.containsMatchIn(item.episode.url.substringBefore('#').substringBefore('?'))
    @Synchronized private fun disk(context: Context): SimpleCache {
        if (!::cache.isInitialized) {
            val dir = File(context.cacheDir,"preload")
            val size = minOf(384L * 1024 * 1024,context.cacheDir.usableSpace / 10)
            cache = SimpleCache(dir,LeastRecentlyUsedCacheEvictor(size),StandaloneDatabaseProvider(context))
        }
        return cache
    }
    internal fun bytes(context: Context) = disk(context).cacheSpace
    internal suspend fun clear(context: Context) = withContext(Dispatchers.IO) {
        val target = disk(context)
        for (key in target.keys.toList()) {
            ensureActive()
            if (PlaybackService.instance.value?.current != null) throw UserProblem("请先结束播放再清理预存")
            target.removeResource(key)
        }
        target.cacheSpace
    }
    internal fun source(context: Context, play: Playback, userAgent: String, probe: ManifestProbe?): CacheDataSource.Factory =
        CacheDataSource.Factory().setCache(disk(context))
            .setCacheKeyFactory { spec ->
                val referer = play.headers.entries.firstOrNull { it.key.equals("referer",true) }?.value.orEmpty().lowercase()
                listOf(process,play.film.site,play.publicOnly.toString(),spec.uri.toString(),userAgent,referer)
                    .joinToString("\u0000").sha256()
            }
            .setUpstreamDataSourceFactory(MediaNetwork.source(play,userAgent,probe=probe))
            // A progressive-looking redirect may carry expiring segment URLs. The
            // interceptor has already seen the response when the cache opens its sink.
            .apply {
                if (probe != null) {
                    val sink = CacheDataSink.Factory().setCache(disk(context))
                    setCacheWriteDataSinkFactory {
                        object : DataSink {
                            private var target: DataSink? = null
                            override fun open(spec: DataSpec) {
                                if (!probe.transientBody) {
                                    target = sink.createDataSink()
                                    target!!.open(spec)
                                }
                            }
                            override fun write(buffer: ByteArray,offset: Int,length: Int) {
                                target?.write(buffer,offset,length)
                            }
                            override fun close() { try { target?.close() } finally { target=null } }
                        }
                    }
                }
            }
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    internal fun unmetered(context: Context): Boolean {
        return try {
            val network = context.getSystemService(ConnectivityManager::class.java) ?: return false
            val caps = network.getNetworkCapabilities(network.activeNetwork)
            !network.isActiveNetworkMetered && caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true
        } catch (_: SecurityException) { false }
    }
    suspend fun preload(context: Context, play: Playback, options: PlaybackOptions, bytes: Long, reserveChecked: Boolean = false) = withContext(Dispatchers.IO) {
        if (!eligible(play) || !options.preload || options.weakNetwork && !reserveChecked || bytes !in 1..8L * 1024 * 1024 ||
            !unmetered(context) || context.cacheDir.usableSpace < 512L * 1024 * 1024) return@withContext false
        // A successful 200 document must never warm the media byte cache.
        val probe = ManifestProbe.forItem(play,runCatching { CinemaData.catalog }.getOrNull())
        val data = source(context,play,options.agent,probe).createDataSource()
        val spec = DataSpec.Builder().setUri(play.episode.url.toUri()).setPosition(0)
            .setLength(bytes).build()
        val owner = currentCoroutineContext()
        // CacheWriter can retry a rejected bounded range as an open-ended request.
        // A speculative read must never turn into an entire multi-gigabyte episode.
        runInterruptible {
            val block = ByteArray(64*1024)
            var left = bytes
            try {
                data.open(spec)
                if (probe?.transientBody == true) return@runInterruptible false
                while (left > 0) {
                    owner.ensureActive()
                    val read = data.read(block,0,minOf(left,block.size.toLong()).toInt())
                    if (read == C.RESULT_END_OF_INPUT) break
                    if (read <= 0) return@runInterruptible false
                    left -= read
                }
                left < bytes
            } catch (error: java.io.IOException) {
                if (MediaDocumentFailure.find(error) == null) throw error
                false
            } finally { data.close() }
        }
    }
}
