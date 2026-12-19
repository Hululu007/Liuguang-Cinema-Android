package cn.liuguang.cinema.player

import cn.liuguang.cinema.data.*
import kotlin.math.roundToLong
import org.json.JSONObject

internal val Playback.captionKey get() = "$historyKey:$line:$index"

/** Subtitle time is independent of playback speed. Positive delay displays text later. */
internal data class SubtitleTiming(val delayMs: Long = 0L, val speed: Float = 1f) {
    init {
        require(delayMs in -60_000L..60_000L && speed in .8f..1.25f)
    }
    fun stamp(media:Long) = ((media.toDouble()-delayMs)*speed).roundToLong()
    private fun media(stamp:Long) = (stamp/speed.toDouble()).roundToLong()+delayMs
    fun corrected(cues:List<TimedText.Cue>): List<TimedText.Cue> = cues.mapIndexedNotNull { i,cue ->
        val start=media(cue.start).coerceAtLeast(0L)
        val last=if (cue.end==Long.MAX_VALUE) cues.getOrNull(i+1)?.start ?: cue.start+5000L else cue.end
        val end=media(last)
        if (end<=start) null else TimedText.Cue(start,end,cue.text,cue.color)
    }
    companion object {
        val presets=listOf(.95f,.96f,1f,1.04f,1.05f)
        val steps=listOf(-2000L,-500L,-100L,100L,500L,2000L)
    }
}

internal class LoadedCaptions(val key:String, val title:String, val cues:List<TimedText.Cue>) {
    // A short second line ending early must not remove a longer overlapping line.
    // Limit the look-behind for a file with maliciously dense simultaneous events.
    fun active(stamp:Long):String {
        val last=TimedText.indexAt(cues,stamp)
        if (last<0) return ""
        var output=""
        var count=0
        for (i in last downTo maxOf(0,last-63)) {
            val cue=cues[i]
            if (cue.end<=stamp || cue.end==Long.MAX_VALUE && i!=last) continue
            if (cue.text.isBlank() || cue.text==output) continue
            output=if (output.isEmpty()) cue.text else cue.text+"\n"+output
            if (++count==4) break
        }
        return output
    }
}

internal object CaptionFiles {
    const val LIMIT=4*1024*1024
    private val extensions=setOf("srt","ass","ssa","vtt")
    private val tags=setOf("zh","zho","chi","chs","cht","hans","hant","cn","tw","hk","en","eng",
        "ja","jpn","ko","kor","fr","fre","de","ger","es","spa","pt","por","br","ru","rus",
        "it","ita","th","tha","vi","vie","ar","ara","forced","sdh","cc","简","繁","简体","繁体",
        "中文","英文","双语","中字","粤语","中英","简中","繁中")
    private val separators=Regex("[._ +&-]+")
    // Index each legal stem once. Thousands of episodes can share a series prefix.
    fun stems(name:String):List<String> {
        if (!subtitle(name)) return emptyList()
        var stem=name.substringBeforeLast('.').trim().lowercase()
        if (stem.isEmpty() || stem.length>1024) return emptyList()
        val values=mutableListOf(stem)
        repeat(8) {
            val split=stem.indexOfLast { it in "._ +&-" }
            if (split<=0 || stem.substring(split+1) !in tags) return values
            stem=stem.substring(0,split).trimEnd { it in "._ +&-" }
            if (stem.isEmpty()) return values
            values+=stem
        }
        return values
    }
    fun subtitle(name:String)=name.substringAfterLast('.',"").lowercase() in extensions
    fun matches(video:String,name:String):Boolean {
        if (!subtitle(name)) return false
        val stem=video.substringBeforeLast('.').trim().lowercase()
        val other=name.substringBeforeLast('.').trim().lowercase()
        if (stem.isEmpty() || !other.startsWith(stem)) return false
        if (other==stem) return true
        if (other[stem.length] !in "._ +&-") return false
        val suffix=other.drop(stem.length).split(separators).filter { it.isNotBlank() }
        return suffix.isNotEmpty() && suffix.all { it in tags }
    }
    fun <T> siblings(video:String, entries:List<T>, name:(T)->String, id:(T)->String):List<T> =
        entries.asSequence().filter { matches(video,name(it)) }.distinctBy(id)
            .sortedWith(compareBy<T> { name(it).substringBeforeLast('.').length }.thenBy { name(it).lowercase() })
            .take(12).toList()

    fun decode(data:ByteArray):String {
        if (data.size>=2 && ((data[0]==0xff.toByte() && data[1]==0xfe.toByte()) ||
            (data[0]==0xfe.toByte() && data[1]==0xff.toByte()))) return String(data,Charsets.UTF_16)
        val utf8=data.toString(Charsets.UTF_8).removePrefix("\uFEFF")
        return if ('\uFFFD' in utf8) String(data,charset("GB18030")) else utf8
    }
    fun parse(raw:String):List<TimedText.Cue> {
        val text=raw.trimStart('\uFEFF',' ','\n','\t','\r')
        if (!text.startsWith("{")) return TimedText.captions(raw)
        val doc=JSONObject(RepositoryInput.normalizeJson(text))
        return doc.objects("body").take(30_000).mapNotNull { row ->
            val begin=row.optDouble("from",Double.NaN)
            val finish=row.optDouble("to",Double.NaN)
            val value=row.text("content").replace("\u0000","").trim().take(2048)
            if (begin !in 0.0..86400.0 || finish !in 0.0..86400.0 || value.isBlank()) return@mapNotNull null
            val start=(begin*1000).roundToLong()
            val end=(finish*1000).roundToLong()
            if (end<=start) null else TimedText.Cue(start,end,value,-1)
        }.sortedBy { it.start }
    }
}
