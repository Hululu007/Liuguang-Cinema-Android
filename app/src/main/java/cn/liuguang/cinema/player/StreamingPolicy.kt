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
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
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
    val aac: Boolean = false, val multiplier: Int = 2, val weakNetwork: Boolean = false, val agent: String = "",
    val routes: String = "auto", val preload: Boolean = true, val adaptive: Boolean = true, val color: String = "auto"
) {
    val surface get() = rendering == "surface" || color == "hdr" || tunnel && decoder != "soft" && engine == "exo"
    companion object {
        fun read(store: Vault) = PlaybackOptions(store.string("engine","exo"),store.string("decoder","hardware"),
            store.string("render","surface"),store.string("aspect").toIntOrNull()?.coerceIn(0,3) ?: 0,
            store.string("backgroundMode","pip"),store.flag("mix"),store.flag("tunnel"),store.flag("aac"),
            store.string("buffer").toIntOrNull()?.coerceIn(1,4) ?: 2,store.flag("weak"),
            store.string("ua").takeIf { it.length <= 300 && it.all { c -> c.code in 32..126 } }.orEmpty(),
            store.string("routes","auto"),store.flag("preload", true),store.flag("adaptive",true),store.string("color","auto"))
    }
}
data class BufferPlan(val min: Int, val max: Int, val start: Int, val resume: Int,
                      val bytes: Int, val fraction: Float, val back: Int) {
    fun loadControl() = DefaultLoadControl.Builder()
        .setBufferDurationsMsForStreaming(min, max, start, resume)
        .setBufferDurationsMsForLocalPlayback(2500, 16000, 180, 380)
        .setTargetBufferBytes(bytes).setPrioritizeTimeOverSizeThresholds(false)
        .setBackBuffer(back,false).build()
    fun selector(context: Context, options: PlaybackOptions): DefaultTrackSelector {
        val adaptive = AdaptiveTrackSelection.Factory(if (fraction < .7f) 14000 else 9800,
            if (fraction < .7f) 20000 else 24500, if (fraction < .7f) 18500 else 25000, fraction)
        val selector = DefaultTrackSelector(context, adaptive)
        val builder = selector.buildUponParameters().setTunnelingEnabled(options.tunnel && options.decoder != "soft" && options.surface)
            .setAllowVideoMixedMimeTypeAdaptiveness(true)
            .setAllowVideoNonSeamlessAdaptiveness(true)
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
            val limit = (heap / (if (lowRam) 7 else 4)).coerceIn(8,96)
            val bytes = minOf(limit, (if (live) 8 else 22) * multiple) * 1024 * 1024
            val max = if (live) 9000 * multiple else (if (weak) 43000 else 29000) * multiple
            val min = minOf(max, (if (live) 3500 else if (weak) 21000 else 12000) * multiple)
            return BufferPlan(min,max,
                if (live) { if (weak) 1700 else 720 } else if (weak) 2450 else 1000,
                if (live) { if (weak) 3100 else 1650 } else if (weak) 6500 else 2950,
                bytes,if (weak) .57f else .76f,if (live || lowRam) 0 else minOf(12000,multiple * 3000))
        }
        fun choose(context: Context, options: PlaybackOptions, live: Boolean): BufferPlan {
            val ram = context.getSystemService(ActivityManager::class.java)
            val network = context.getSystemService(ConnectivityManager::class.java)
            val kbps = network.getNetworkCapabilities(network.activeNetwork)?.linkDownstreamBandwidthKbps ?: 0
            return plan(options.multiplier,live,options.weakNetwork || kbps in 1..2600,ram.isLowRamDevice,ram.memoryClass)
        }
    }
}

/** Only transient transfer failures are retried. Refusals, bad certificates and cancellation are terminal. */
class StreamRetry(private val weak: Boolean) : DefaultLoadErrorHandlingPolicy(if (weak) 6 else 3) {
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val ex = loadErrorInfo.exception
        if (loadErrorInfo.errorCount > if (weak) 6 else 3) return C.TIME_UNSET
        val status = (ex as? HttpDataSource.InvalidResponseCodeException)?.responseCode
        if (status != null && status !in setOf(408, 429, 500, 502, 503, 504)) return C.TIME_UNSET
        if (generateSequence<Throwable>(ex) { it.cause }.take(12).any { it is SSLException || it is CancellationException || it is cn.liuguang.cinema.data.DiscProblem }) return C.TIME_UNSET
        if (super.getRetryDelayMsFor(loadErrorInfo) == C.TIME_UNSET) return C.TIME_UNSET
        return minOf(5600L, 350L shl (loadErrorInfo.errorCount - 1).coerceIn(0,4))
    }
}

/** Separate, bounded replay cache for public VOD files. Manifest, live and authenticated traffic stay out. */
object WarmCache {
    private lateinit var cache: SimpleCache
    private val process = UUID.randomUUID().toString()
    private val extensions = Regex("""(?i)\.(mp4|mkv|webm|mov|mp3|m4a|flac|ogg|aac|wav|m4v)$""")
    fun eligible(item: Playback) = !item.live && item.cacheId.isBlank() && item.episode.url.web() &&
        item.headers.isEmpty() && !item.film.site.startsWith("ephemeral:") && !item.episode.url.contains('?') &&
        !item.episode.url.contains('#') && extensions.containsMatchIn(item.episode.url)
    @Synchronized private fun disk(context: Context): SimpleCache {
        if (!::cache.isInitialized) {
            val dir = File(context.cacheDir,"preload")
            val size = minOf(192L * 1024 * 1024,context.cacheDir.usableSpace / 12)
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
    fun source(context: Context, play: Playback, userAgent: String): CacheDataSource.Factory =
        CacheDataSource.Factory().setCache(disk(context))
            .setCacheKeyFactory { spec -> (process + play.film.site + spec.uri + userAgent).sha256() }
            .setUpstreamDataSourceFactory(MediaNetwork.source(play,userAgent))
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    suspend fun preload(context: Context, play: Playback, options: PlaybackOptions) = withContext(Dispatchers.IO) {
        val network = context.getSystemService(ConnectivityManager::class.java)
        val caps = network.getNetworkCapabilities(network.activeNetwork)
        if (!eligible(play) || !options.preload || network.isActiveNetworkMetered ||
            caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true ||
            context.cacheDir.usableSpace < 512L * 1024 * 1024) return@withContext false
        val data = source(context,play,options.agent).createDataSource()
        val spec = DataSpec.Builder().setUri(play.episode.url.toUri()).setPosition(0)
            .setLength(1024L * 1024 * options.multiplier.coerceAtMost(3)).build()
        val writer = CacheWriter(data,spec,null,null)
        val stop = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { writer.cancel() }
        }
        try { runInterruptible { writer.cache() }; true }
        finally { stop.cancel() }
    }
}
