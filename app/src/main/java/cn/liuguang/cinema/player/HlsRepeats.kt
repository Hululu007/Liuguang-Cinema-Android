package cn.liuguang.cinema.player

import cn.liuguang.cinema.data.sha256
import java.math.BigDecimal
import kotlin.math.roundToLong
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Same reviewed, ordered path/duration fingerprints as HlsRepeatFilter.cs.
 * A different host, signed token, edit, duration or part order never qualifies. */
internal object HlsRepeats {
    private const val boundary = "#EXT-X-DISCONTINUITY"
    private val verified=mapOf(
        ("bf.modujx15.com" to 9) to "80d974b513db88e1cbc6ce99672d10cda7d3bbc9b3433181ab8dccea96add5c7",
        ("play.modujx16.com" to 9) to "5e17e40cc2c18461c7af533a6ed572e0e35bb39d19bdd245f1d0199ab08ad536",
        ("play.modujx17.com" to 6) to "f3a6d5737390170a1ff86d42f2982efc5932d126c63ef02a63dc6155d9af5077",
    )
    private data class Part(val url:HttpUrl,val seconds:Double)
    private fun known(parts:List<Part>):Boolean {
        val host=parts.first().url.host
        val expected=verified[host to parts.size] ?: return false
        if (parts.any { it.url.host!=host }) return false
        val text=parts.joinToString("\n") { it.url.encodedPath+" "+BigDecimal.valueOf(it.seconds).stripTrailingZeros().toPlainString() }
        return text.sha256()==expected
    }
    private fun HttpUrl.clear() = isHttps && port==443 && username.isEmpty() && password.isEmpty() &&
        fragment==null && query==null && host!="localhost" && !host.endsWith(".localhost") &&
        !host.startsWith("127.") && !host.contains(':')
    private val decimal=Regex("""[0-9]{1,3}(?:\.[0-9]{1,12})?""")
    private val header=setOf("#EXT-X-PLAYLIST-TYPE:VOD","#EXT-X-INDEPENDENT-SEGMENTS","#EXT-X-ALLOW-CACHE:YES","#EXT-X-ALLOW-CACHE:NO")
    fun inspect(origin:String, original:String, lines:List<String>):HlsEdit? {
        val base=origin.toHttpUrlOrNull()?.takeIf { it.clear() } ?: return null
        val cuts=ArrayList<IntRange>()
        val spans=ArrayList<HlsBreak>()
        val pattern=ArrayList<Part>()
        val run=ArrayList<Part>()
        var marker=-1
        var groupMain=false
        var ended=false
        var duration=0.0
        var elapsed=0.0
        var start=0.0
        var directory:HttpUrl?=null
        for (index in 1 until lines.size) {
            val line=lines[index].trim()
            if (line.isEmpty()) continue
            if (ended) return null
            when {
                line==boundary || line=="#EXT-X-ENDLIST" -> {
                    ended=line!=boundary
                    if (duration!=0.0 || directory==null || !ended && !groupMain && run.isEmpty()) return null
                    if (run.isNotEmpty()) {
                        if (cuts.size>=64 || elapsed-start !in 1.0..60.0 || marker<0) return null
                        if (pattern.isEmpty()) pattern.addAll(run) else if (pattern!=run) return null
                        cuts+=marker..(if (ended) index-1 else index)
                        spans+=HlsBreak((start*1000).roundToLong(),(elapsed*1000).roundToLong())
                        run.clear()
                    }
                    marker=index
                    start=elapsed
                    groupMain=false
                }
                line.startsWith("#EXTINF:") -> {
                    if (duration!=0.0 || !line.endsWith(',')) return null
                    val number=line.substring(8,line.length-1)
                    if (!decimal.matches(number)) return null
                    duration=number.toDoubleOrNull() ?: return null
                    if (duration<=0.0 || duration>120.0) return null
                }
                line.startsWith('#') -> {
                    if (duration==0.0 && line=="#EXT-X-KEY:METHOD=NONE") continue
                    if (duration==0.0 && directory==null && (line in header || line.startsWith("#EXT-X-VERSION:") ||
                        line.startsWith("#EXT-X-TARGETDURATION:") || line.startsWith("#EXT-X-MEDIA-SEQUENCE:"))) continue
                    return null
                }
                else -> {
                    if (duration==0.0 || line.length>2048 || '\\' in line || line.any { it.isISOControl() }) return null
                    val url=base.resolve(line)?.takeIf { it.clear() && it.encodedPath.endsWith(".ts",true) } ?: return null
                    val folder=url.resolve(".") ?: return null
                    if (directory==null) directory=folder
                    if (folder==directory) {
                        if (run.isNotEmpty()) return null
                        groupMain=true
                    } else {
                        if (groupMain || marker<0 || run.size>=24 || cuts.lastOrNull()?.last==marker ||
                            run.isNotEmpty() && run.first().url.resolve(".")!=folder) return null
                        run+=Part(url,duration)
                    }
                    elapsed+=duration
                    duration=0.0
                }
            }
        }
        if (!ended || cuts.size<2 || elapsed !in 30.0..86400.0 || pattern.sumOf { it.seconds }*cuts.size>elapsed/4) return null
        val ms=(elapsed*1000).roundToLong()
        if (!known(pattern)) return HlsEdit(original,HlsTimeline(ms,emptyList(),0,suggestions=spans))
        val drop=BooleanArray(lines.size)
        for (cut in cuts) drop.fill(true,cut.first,cut.last+1)
        return HlsEdit(lines.filterIndexed { i,_ -> !drop[i] }.joinToString("\n"),
            HlsTimeline(ms,spans,pattern.size*cuts.size))
    }
}
