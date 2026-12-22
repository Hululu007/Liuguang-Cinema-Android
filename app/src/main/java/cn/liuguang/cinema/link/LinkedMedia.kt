package cn.liuguang.cinema.link

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.CloudByteRange
import cn.liuguang.cinema.player.CloudRangeProxy
import cn.liuguang.cinema.player.MediaNetwork
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.IOException
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/** One relay per authenticated connection. The peer may select an issued
 * episode and byte positions, never a URL, file, header, verb or callback.
 * Keep the data plane on the authenticated stream. No additional listener. */
internal class LinkedMedia(
    val catalog: Catalog,
    private val now: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    private val generation = catalog.generation.value
    private val permits = Semaphore(2)
    private class Track(val site: Site, val item: Playback, val revision: Long, val version: CloudRangeProxy.Probe,
                        val destination: String, var touched: Long)
    private class Block(val version: CloudRangeProxy.Probe, val destination: String, val bytes: ByteArray)
    private val tickets = linkedMapOf<String,Track>()

    fun available(site: Site): Boolean = generation == catalog.generation.value && catalog.relayShared(site)

    private fun verify(site: Site, item: Playback, revision: Long) {
        catalog.checkShared(site)
        if (revision != catalog.playbackRevision || !available(site) || item.film.site != site.hash || item.siteMedia?.usable(catalog) == false)
            throw UserProblem("expired")
    }

    // Refreshing a listing invalidates every old stream. It need not disable
    // the grant on this connection for a newly resolved episode.
    suspend fun start(site: Site, playback: Playback, revision: Long): JSONObject = permits.withPermit {
        verify(site,playback,revision)
        val url = playback.episode.url
        val origin = url.toHttpUrlOrNull() ?: throw UserProblem("media")
        if (playback.cast != null || playback.live || playback.discImage || playback.cacheId.isNotBlank() ||
            playback.davRoot.isNotEmpty() || playback.driveMedia != null || playback.film.site.startsWith("server:") ||
            playback.audioStream.isNotBlank() || playback.manifest != null || origin.fragment != null ||
            origin.username.isNotEmpty() || origin.password.isNotEmpty() || url.hasSiteMarker() ||
            !Net.isPublicEndpoint(url) && !catalog.ownsPlaybackProxy(origin,site.hash)) throw UserProblem("media")
        // Always constrain the relay to the public network and this site's
        // own transport, even for a site imported locally on the phone.
        val item = playback.copy(publicOnly=true)
        val first = load(item,0,OPEN,null)
        if (!recognize(first.bytes)) throw UserProblem("media")
        currentCoroutineContext().ensureActive()
        verify(site,item,revision)
        val key = UUID.randomUUID().toString().replace("-","")
        val track = Track(site,item,revision,first.version,first.destination,now())
        synchronized(tickets) {
            tickets.entries.removeAll { it.value.revision != revision || track.touched - it.value.touched !in 0 until LinkedPlayback.LIFETIME }
            while (tickets.size >= 3) tickets.remove(tickets.keys.first())
            tickets[key] = track
        }
        Packet(this@LinkedMedia,track,key,0,first.bytes,track.version.size)
    }

    suspend fun read(site: Site, key: String, fields: Map<String,String>): JSONObject = permits.withPermit {
        val (offset,count) = window(fields)
        val track = synchronized(tickets) {
            tickets[key]?.takeIf { it.site === site && now() - it.touched in 0 until LinkedPlayback.LIFETIME }
        } ?: throw UserProblem("expired")
        verify(site,track.item,track.revision)
        val versionSize = requireNotNull(track.version.size)
        if (offset + count > versionSize) throw UserProblem("unsupported")
        val part = try { load(track.item,offset,count,track) }
        catch (_: StaleMedia) {
            invalidate(key,track)
            throw UserProblem("expired")
        }
        currentCoroutineContext().ensureActive()
        verify(site,track.item,track.revision)
        val total = part.version.size ?: -1L
        if (!consistentBlock(offset,count,versionSize,total,part.bytes.size)) {
            invalidate(key,track)
            if (total != versionSize) throw UserProblem("expired")
            throw UserProblem("media")
        }
        synchronized(tickets) {
            if (tickets[key] !== track) throw UserProblem("expired")
            track.touched = now()
        }
        Packet(this@LinkedMedia,track,key,offset,part.bytes,null)
    }

    private fun invalidate(key: String, track: Track) {
        synchronized(tickets) { if (tickets[key] === track) tickets.remove(key) }
    }

    /** A shortened/replaced file invalidates the whole range handle immediately. */
    private class StaleMedia : java.net.ProtocolException("Stale media")

    // Only a locally constructed, unchanged media envelope may bypass the
    // general metadata text scanner. A component's JSON never has this type.
    private class Packet(val sender: LinkedMedia, val track: Track, val key: String,
                         val start: Long, bytes: ByteArray, val total: Long?) : JSONObject() {
        private val encoded = Base64.getEncoder().encodeToString(bytes)
        init {
            put("mediaRange",key)
            put("offset",start)
            put("bytes",encoded)
            if (total != null) put("size",total)
        }
        fun intact() = length() == (if (total == null) 3 else 4) &&
            opt("mediaRange") == key && opt("offset") == start &&
            opt("bytes") === encoded && (total == null || opt("size") == total)
    }

    fun validatedPacket(site: Site, value: JSONObject): Boolean {
        if (value !is Packet) return false
        if (value.sender !== this || value.track.site !== site || !value.intact() ||
            synchronized(tickets) { tickets[value.key] !== value.track }) throw UserProblem("expired")
        verify(site,value.track.item,value.track.revision)
        return true
    }

    private suspend fun load(item: Playback, offset: Long, count: Int, previous: Track?): Block {
        val last = offset + count - 1
        val input = Request.Builder().url(item.episode.url).header("Range","bytes=$offset-$last")
            .header("Accept-Encoding","identity").header("User-Agent",MediaNetwork.effectiveUserAgent(emptyMap(),""))
            .apply { previous?.version?.validator?.let { header("If-Range",it) } }.build()
        val http = MediaNetwork.catalogHttp(item,catalog,probe=okhttp3.Interceptor { chain ->
            val response = chain.proceed(chain.request())
            try {
                if (previous != null && response.code == 416) throw StaleMedia()
                val span = CloudByteRange.from(response)
                val type = response.header("Content-Type").orEmpty().substringBefore(';').trim().lowercase()
                if (previous != null && span.total != previous.version.size) throw StaleMedia()
                if (span.first != offset || span.last != minOf(last,span.total-1) || span.total !in 16..MAX_SIZE ||
                    type.startsWith("text/") || listOf("json","html","xml","mpegurl","javascript").any(type::contains))
                    throw java.net.ProtocolException("Unexpected media range")
                previous?.version?.verify(response,span.total)
                response
            } catch (e: Exception) {
                response.close()
                throw if (e is IOException) e else IOException("Invalid media range")
            }
        })
        val call: Call = http.newCall(input)
        call.timeout().timeout(17,TimeUnit.SECONDS)
        val (redirect,result) = try { Net.run { call.fetch(count) } }
            catch (ex: StaleMedia) { throw ex }
            catch (_: java.net.ProtocolException) { throw UserProblem("media") }
        val total = result.headers["Content-Range"]?.substringAfterLast('/')?.toLongOrNull()
            ?: throw UserProblem("media")
        if (previous != null) {
            if (redirect || !consistentBlock(offset,count,previous.version.size ?: -1L,total,result.bytes.size))
                throw StaleMedia()
        } else if (redirect || total < offset ||
            result.bytes.size.toLong() != minOf(total-offset,count.toLong())) throw UserProblem("media")
        val version = CloudRangeProxy.Probe(size=total,partial=true,etag=result.headers["ETag"],
            modified=result.headers["Last-Modified"])
        val destination = result.url.sha256()
        if (previous != null && (previous.version.validator != version.validator ||
            version.validator == null && previous.destination != destination)) throw StaleMedia()
        return Block(version,destination,result.bytes)
    }

    companion object {
        const val OPEN = 64 * 1024
        const val LIMIT = 384 * 1024
        const val MAX_SIZE = 8L * 1024 * 1024 * 1024 * 1024
        internal fun consistentBlock(offset: Long, count: Int, versionSize: Long,
                                     total: Long, bytes: Int): Boolean =
            offset >= 0L && count > 0 && versionSize >= count && offset <= versionSize - count &&
                total == versionSize && bytes == count
        fun window(fields: Map<String,String>): Pair<Long,Int> {
            fun number(name: String): Long {
                val raw = fields[name] ?: throw UserProblem("unsupported")
                return raw.toLongOrNull()?.takeIf { it.toString() == raw } ?: throw UserProblem("unsupported")
            }
            val offset = number("offset")
            val count = number("length")
            if (fields.size != 2 || offset !in 0 until MAX_SIZE || count !in 1..LIMIT.toLong() ||
                offset + count > MAX_SIZE) throw UserProblem("unsupported")
            return offset to count.toInt()
        }

        // Avoid handing HTML, JSON, local playlists or scripts to a media
        // demuxer. Require a known single-file media container on both ends.
        fun recognize(bytes: ByteArray): Boolean {
            if (bytes.size < 16) return false
            fun word(index: Int, value: String) = value.indices.all { bytes[index+it].toInt() == value[it].code }
            fun at(index: Int) = bytes[index].toInt() and 255
            return word(4,"ftyp") && at(0)==0 || word(0,"RIFF") && (word(8,"WAVE") || word(8,"AVI ")) ||
                word(0,"OggS") || word(0,"fLaC") || word(0,"ID3") || word(0,"FLV") ||
                at(0)==0x1a && at(1)==0x45 && at(2)==0xdf && at(3)==0xa3 ||
                bytes.size >= 377 && at(0)==0x47 && at(188)==0x47 && at(376)==0x47
        }
    }
}
