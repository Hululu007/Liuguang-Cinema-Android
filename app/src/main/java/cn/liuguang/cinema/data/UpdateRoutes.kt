package cn.liuguang.cinema.data

import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import okhttp3.Response

internal data class UpdateRoute(
    val title: String, val url: String, val mirror: Boolean, val rangeSize: Long = 0, val score: Long = 0
)

/** Use a small, bounded sample. A fast HTML error page or an ignored Range isn't a segmented route. */
internal class UpdateRoutes(private val http: UpdateHttp) {
    suspend fun rank(offer: UpdateOffer, directOnly: Boolean): List<UpdateRoute> = coroutineScope {
        val official = direct(offer)
        val candidates = if (directOnly) listOf(official) else ReleaseSource.mirrors.mapIndexed { i,host ->
            UpdateRoute("国内加速 ${'A'+i}","https://$host/${offer.url}",true)
        } + official
        val out = Channel<UpdateRoute?>(candidates.size)
        val tasks = candidates.map { route ->
            launch(Dispatchers.IO) {
                val start = System.nanoTime()
                val limit = minOf(offer.size.takeIf { it > 0 } ?: PROBE,PROBE)
                val result = try {
                    http.get(route.url,0L until limit) { response ->
                        val total = when (response.code) {
                            206 -> range(response,0L until limit,offer.size)
                            200 -> { checkFull(response,offer.size); 0L }
                            else -> throw IOException("Probe ${response.code}")
                        }
                        val source = response.body!!.source()
                        if (!source.request(limit) || source.readByte().toInt() != 80 || source.readByte().toInt() != 75)
                            throw IOException("Not an APK")
                        route.copy(rangeSize = total,score=limit*1_000_000_000L / (System.nanoTime()-start).coerceAtLeast(1L))
                    }
                } catch (ex: CancellationException) { throw ex } catch (_: Exception) { null }
                out.trySend(result)
            }
        }
        val ranked = mutableListOf<UpdateRoute>()
        try {
            withTimeoutOrNull(5000L) {
                var first = 0L
                for (i in candidates.indices) {
                    val result = out.receive() ?: continue
                    ranked.add(result)
                    if (first == 0L) first = System.nanoTime()
                    val ranges = ranked.count { it.rangeSize > 0 }
                    if (ranges >= 3 || ranges >= 2 && System.nanoTime()-first >= 900_000_000L) break
                }
            }
        } finally { tasks.forEach { it.cancel() }; out.close() }
        ranked.sortWith(compareByDescending<UpdateRoute> { it.rangeSize > 0 }.thenByDescending { it.score })
        if (ranked.none { !it.mirror }) ranked.add(official)
        ranked
    }

    companion object {
        private const val PROBE = 64L * 1024
        private val partial = Regex("""bytes (\d{1,10})-(\d{1,10})/(\d{1,10})""",RegexOption.IGNORE_CASE)
        fun direct(offer: UpdateOffer) = UpdateRoute("GitHub 直连",offer.url,false)

        fun range(response: Response, bytes: LongRange, expected: Long): Long {
            val fields = partial.matchEntire(response.header("Content-Range").orEmpty())?.groupValues
                ?: throw IOException("Missing Content-Range")
            val size = fields[3].toLong()
            val length = response.body!!.contentLength()
            if (response.code != 206 || fields[1].toLong()!=bytes.first || fields[2].toLong()!=bytes.last ||
                size !in (bytes.last+1)..ReleaseSource.MAX || expected>0 && size != expected ||
                length>=0 && length!=bytes.last-bytes.first+1) throw IOException("Incorrect byte range")
            return size
        }

        fun checkFull(response: Response, expected: Long): Long {
            val size = response.body!!.contentLength()
            if (response.code != 200 || response.header("Content-Range") != null || size > ReleaseSource.MAX ||
                size == 0L || size > 0 && expected > 0 && size != expected)
                throw IOException("Incorrect APK length")
            return if (expected>0) expected else size.coerceAtLeast(0)
        }
    }
}
