package cn.liuguang.cinema.player

import cn.liuguang.cinema.data.*
import java.util.zip.InflaterInputStream
import kotlinx.coroutines.*
import org.json.JSONObject
import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler

/** Per-episode memory window over optional, session-scoped disk entries. Reads only the current
 * segment and one neighbour ahead. A seek cancels outstanding work via collectLatest. */
internal class CommentWindow(private val api: CommentCatalog, val match: CommentMatch,
                            private val words: String, private val rules: String,
                            private val automatic: Boolean = false) {
    private val source = match.source
    private val id = match.episode.id
    val segmented = source==CommentSource.Tencent || source==CommentSource.Iqiyi
    fun prime(cues: List<TimedText.Cue>) {
        require(!segmented)
        retry = false
        cache[0]=cues
        shown=0
    }
    private val cache = linkedMapOf<Int,List<TimedText.Cue>>()
    private var index: List<Pair<Long,String>>? = null
    private var shown = -1
    private var prefetched = -1
    private var retry = false
    private val segment = Regex("[0-9a-zA-Z_-][0-9a-zA-Z_.-]{0,159}")
    init {
        require(when (source) {
            CommentSource.Aiyifan, CommentSource.Renren -> id.matches(Regex("[a-zA-Z0-9_-]{1,96}"))
            CommentSource.Iqiyi -> id.matches(Regex("[0-9]{4,24}"))
            CommentSource.Tencent -> id.matches(Regex("[a-zA-Z0-9_-]{1,48}"))
            else -> id.matches(Regex("[1-9][0-9]{0,19}"))
        })
    }

    private suspend fun parts(): List<Pair<Long,String>> {
        index?.let { return it }
        val rows = when (source) {
            CommentSource.Tencent -> {
                val payload = api.bytes(source,"https://dm.video.qq.com/barrage/base/$id")
                val parts = JSONObject(RepositoryInput.normalizeJson(payload.toString(Charsets.UTF_8))).getJSONObject("segment_index")
                parts.keys().asSequence().take(4096).mapNotNull { k ->
                    val ms = k.toLongOrNull()?.takeIf { it in 0L..86_400_000L } ?: return@mapNotNull null
                    val file = parts.optJSONObject(k)?.text("segment_name") ?: return@mapNotNull null
                    val path = file.split('/',limit = 9)
                    if (file.length <= 240 && path.size <= 8 && path.all(segment::matches)) ms to "https://dm.video.qq.com/barrage/segment/$id/$file" else null
                }.sortedBy { it.first }.distinctBy { it.second }.toList()
            }
            CommentSource.Iqiyi -> List(288) { part ->
                part * 300_000L to "https://cmts.iqiyi.com/bullet/${id.takeLast(4).take(2)}/${id.takeLast(2)}/${id}_300_${part+1}.z"
            }
            CommentSource.Aiyifan,CommentSource.Renren -> listOf(0L to id)
            CommentSource.Bili -> listOf(0L to "https://api.bilibili.com/x/v1/dm/list.so?oid=$id")
            CommentSource.Dandan -> listOf(0L to "https://api.dandanplay.net/api/v2/comment/$id?withRelated=true&chConvert=1")
        }
        if (rows.isEmpty()) throw UserProblem("本集暂时没有可读取的弹幕")
        currentCoroutineContext().ensureActive()
        index = rows
        return rows
    }

    // Batch by timeline bucket instead of recomputing on every playback tick.
    fun slot(position: Long): Long = when (source) {
        CommentSource.Tencent -> position.coerceAtLeast(0L) / 5000
        CommentSource.Iqiyi -> position.coerceAtLeast(0L) / 30000
        // A failed non-segmented fetch must not keep slot 0 forever: the
        // distinct collector will only retry when the slot changes.
        else -> if (retry) 1L + position.coerceAtLeast(0L) / 5000 else 0L
    }

    suspend fun update(position: Long, duration: Long, deliver: (List<TimedText.Cue>) -> Unit) {
        val rows = withContext(Dispatchers.Default) { parts() }
        val current = rows.indexOfLast { it.first <= position }.coerceAtLeast(0)
        val next = current+1
        suspend fun render() {
            val list = (current-1..next).flatMap { cache[it].orEmpty() }
            val visible = withContext(Dispatchers.Default) { list.sortedBy { it.start }.distinctBy { Triple(it.start,it.text,it.mode) } }
            currentCoroutineContext().ensureActive()
            deliver(visible)
            shown = current
        }
        if (cache[current] == null) {
            try {
                cache[current] = withContext(Dispatchers.Default) { fetch(rows[current].second) }
                if (!segmented) retry = false
            } catch (ex: CancellationException) { throw ex }
            catch (ex: Exception) {
                if (!segmented) retry = true
                throw ex
            }
            while (cache.size > 5) cache.remove(cache.keys.maxBy { kotlin.math.abs(it-current) })
        }
        if (shown != current) render()
        val ahead = rows.getOrNull(next)?.first ?: return
        if (cache[next] != null || prefetched == next || duration > 0 && ahead >= duration ||
            ahead-position > (if (source == CommentSource.Iqiyi) 60000 else 24000)) return
        try {
            cache[next] = withContext(Dispatchers.Default) { fetch(rows[next].second) }
            while (cache.size > 5) cache.remove(cache.keys.maxBy { kotlin.math.abs(it-current) })
            render()
        } catch (ex: CancellationException) { throw ex }
        catch (_: Exception) { prefetched = next }
    }

    private suspend fun fetch(url: String): List<TimedText.Cue> {
        val archive=api.archive?.takeIf { (segmented || !automatic) && words.isEmpty() && rules.isEmpty() }
        val key="segment|$source|$id|$url"
        archive?.read(key)?.let { if (it.cues.isNotEmpty()) return it.cues }
        val data = when(source) {
            CommentSource.Aiyifan,CommentSource.Renren -> null
            else -> api.bytes(source,url,if (source == CommentSource.Tencent) 2*1024*1024 else 5*1024*1024)
        }
        val cues = when (source) {
            CommentSource.Aiyifan,CommentSource.Renren -> TimedText.filtered(api.publicComments.comments(source,id),words,rules)
            CommentSource.Iqiyi -> TimedText.filtered(iqiyi(data!!),words,rules)
            CommentSource.Tencent -> TimedText.filtered(tencent(data!!),words,rules)
            CommentSource.Bili -> TimedText.comments(CommentPayload.decode(data!!),words,rules)
            CommentSource.Dandan -> TimedText.comments(RepositoryInput.normalizeJson(data!!.toString(Charsets.UTF_8)),words,rules)
        }
        currentCoroutineContext().ensureActive()
        // Bound both burst density and total text measurement on the background layout worker.
        var bucket = -1L
        var used = 0
        val limited = cues.filter { cue ->
            if (cue.start/1000 != bucket) { bucket = cue.start/1000; used = 0 }
            ++used <= 32
        }
        val bounded=if (limited.size<=12000) limited else List(12000) { i -> limited[i*limited.size/12000] }
        if (bounded.isNotEmpty()) archive?.write(key,CommentArchive.Record(bounded))
        return bounded
    }

    private fun cue(time: Double, color: String, content: String): TimedText.Cue? {
        val text = content.trim().take(120)
        if (!time.isFinite() || time !in 0.0..86_400_000.0 || text.isEmpty()) return null
        val rgb = color.removePrefix("#").removePrefix("0x").takeIf { it.length == 6 }?.toIntOrNull(16) ?: 0xffffff
        return TimedText.Cue(time.toLong(), time.toLong()+8000, text,rgb or -0x1000000)
    }
    private fun tencent(data: ByteArray): List<TimedText.Cue> {
        val doc = JSONObject(RepositoryInput.normalizeJson(data.toString(Charsets.UTF_8)))
        return doc.objects("barrage_list").take(12000).mapNotNull { row ->
            val style = row.text("content_style")
            val color = if (style.startsWith("{") && style.length < 1024)
                runCatching { JSONObject(RepositoryInput.normalizeJson(style)).text("color") }.getOrDefault("") else ""
            cue(row.optDouble("time_offset"),color,row.text("content"))
        }
    }
    private fun iqiyi(data: ByteArray): List<TimedText.Cue> {
        val xml = InflaterInputStream(data.inputStream()).use { it.bounded(6*1024*1024) }.toString(Charsets.UTF_8)
        val cues = ArrayList<TimedText.Cue>()
        CatalogCodec.secureXml(xml, object : DefaultHandler() {
            private var active = false
            private var time = Double.NaN
            private var color = ""
            private var content = ""
            private val value = StringBuilder()
            override fun startElement(uri: String, local: String, name: String, attrs: Attributes) {
                value.setLength(0)
                if (name == "bulletInfo") {
                    active = true
                    time = Double.NaN
                    color = ""
                    content = ""
                }
            }
            override fun characters(chars: CharArray, start: Int, length: Int) {
                if (active && value.length < 512) value.append(chars,start,minOf(512-value.length,length))
            }
            override fun endElement(uri: String, local: String, name: String) {
                if (!active) return
                when (name) {
                    "showTime" -> time = value.toString().trim().toDoubleOrNull() ?: Double.NaN
                    "color" -> color = value.toString().trim()
                    "content" -> content = value.toString()
                    "bulletInfo" -> {
                        if (cues.size < 16000) cue(time*1000,color,content)?.let(cues::add)
                        active = false
                    }
                }
            }
        })
        return cues
    }
}
