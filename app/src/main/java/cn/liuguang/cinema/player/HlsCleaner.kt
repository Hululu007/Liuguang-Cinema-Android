package cn.liuguang.cinema.player

import java.time.Instant
import java.time.OffsetDateTime
import kotlin.math.abs
import kotlin.math.roundToLong

/** Only closed, independent VOD playlists are candidates. Absence of a
 * decision always means the parser receives the exact original bytes. */
internal object HlsCleaner {
    private const val DATE="#EXT-X-PROGRAM-DATE-TIME:"
    private const val RANGE="#EXT-X-DATERANGE:"
    private const val MAP="#EXT-X-MAP:"
    private const val SEQ="#EXT-X-MEDIA-SEQUENCE:"
    private const val DISCSEQ="#EXT-X-DISCONTINUITY-SEQUENCE:"
    private const val DISC="#EXT-X-DISCONTINUITY"
    private const val END="#EXT-X-ENDLIST"
    private const val TOLERANCE_US=80_000L
    private val protected=arrayOf("#EXT-X-KEY:", "#EXT-X-SESSION-KEY:", "#EXT-X-BYTERANGE", "#EXT-X-PART",
        "#EXT-X-SKIP:", "#EXT-X-PRELOAD-HINT:", "#EXT-X-SERVER-CONTROL:", "#EXT-X-I-FRAMES-ONLY",
        "#EXT-X-STREAM-INF:", "#EXT-X-I-FRAME-STREAM-INF:", "#EXT-X-MEDIA:", "#EXT-X-RENDITION-REPORT:",
        "#EXT-X-PLAYLIST-TYPE:EVENT", "#EXT-X-START:", "#EXT-X-DEFINE:", "#EXT-X-CONTENT-STEERING:")
    private fun scte(value:String) = value.length in 4..4096 && value.length%2==0 && value.startsWith("0x",true) &&
        value.drop(2).all { it in '0'..'9' || it in 'A'..'F' || it in 'a'..'f' }
    private val seconds=Regex("""\d{1,5}(?:\.\d{1,12})?""")
    private class Part(val info:Int,val uri:Int,val start:Long,val length:Long,val date:Long?,
                       val map:Int,val dateLine:Int,val discont:Int,val scoped:List<Int>)
    private class Range {
        val lines=ArrayList<Int>()
        var from:Long?=null
        var until:Long?=null
        var out=false
        var back=false
        var external=false
        var ambiguous=false
    }

    fun inspect(origin:String,text:String):HlsEdit? {
        if (text.length !in 16..PreparedManifest.MAX_BYTES || END !in text || "#EXTINF:" !in text ||
            "#EXT-X-CUE-OUT" !in text && RANGE !in text && DISC !in text) return null
        if (text.count { it=='\n' }>65_535 || '\u0000' in text) return null
        val lines=text.removePrefix("\uFEFF").split('\n').map { it.removeSuffix("\r") }
        if (lines.first().trim()!="#EXTM3U" || lines.any { it.length>16_384 || '\r' in it }) return null
        if ("#EXT-X-CUE-OUT" !in text && RANGE !in text) return HlsRepeats.inspect(origin,text,lines)
        val omit=BooleanArray(lines.size)
        val parts=ArrayList<Part>()
        val cues=ArrayList<IntRange>()
        val dates=mutableMapOf<String,Range>()
        val scoped=ArrayList<Int>()
        var cue=-1
        var info=-1
        var map=-1
        var dateLine=-1
        var outLine=-1
        var discontinuities=0
        var wall:Long?=null
        var clock=0L
        var duration=0L
        var ended=false
        var sequence=-1
        var discontSequence=-1
        for (i in 1 until lines.size) {
            val line=lines[i].trim()
            if (line.isEmpty()) continue
            if (ended || line=="#EXTM3U" || line[0]=='#' && protected.any(line::startsWith)) return null
            when {
                line==END -> {
                    if (cue>=0 || info>=0 || scoped.isNotEmpty()) return null
                    ended=true
                }
                line.startsWith(SEQ) || line.startsWith(DISCSEQ) -> {
                    if (parts.isNotEmpty() || info>=0 || line.substringAfter(':').toLongOrNull()?.let { it in 0..Long.MAX_VALUE-65536 }!=true) return null
                    if (line.startsWith(SEQ)) {
                        if (sequence>=0) return null
                        sequence=i
                    } else {
                        if (discontSequence>=0) return null
                        discontSequence=i
                    }
                }
                line=="#EXT-X-CUE-OUT" || line.startsWith("#EXT-X-CUE-OUT:") -> {
                    if (cue>=0 || info>=0 || cues.size>=128) return null
                    cue=parts.size
                    omit[i]=true
                    if (outLine>=0) omit[outLine]=true
                }
                line=="#EXT-X-CUE-IN" || line.startsWith("#EXT-X-CUE-IN:") -> {
                    if (cue<0 || cue==parts.size || info>=0) return null
                    cues+=cue until parts.size
                    cue=-1
                    omit[i]=true
                }
                line.startsWith("#EXT-X-CUE-OUT-CONT") -> {
                    if (cue<0) return null
                    omit[i]=true
                }
                line.startsWith(RANGE) -> if (!range(line.substring(RANGE.length),i,dates)) return null
                line.startsWith(MAP) -> {
                    if (line.contains("BYTERANGE",true) || info>=0) return null
                    map=i
                }
                line.startsWith(DATE) -> {
                    wall=instant(line.substring(DATE.length)) ?: return null
                    dateLine=i
                }
                line==DISC -> discontinuities++
                line.startsWith("#EXT-OATCLS-SCTE35:") -> {
                    outLine=i
                    if (cue>=0) omit[i]=true
                }
                line=="#EXT-X-GAP" || line.startsWith("#EXT-X-BITRATE:") -> scoped+=i
                line.startsWith("#EXTINF:") -> {
                    if (info>=0) return null
                    val value=line.substring(8).substringBefore(',').trim()
                    if (!seconds.matches(value)) return null
                    duration=(value.toDouble()*1_000_000).roundToLong()
                    if (duration !in 1000L..86_400_000_000L) return null
                    info=i
                }
                line[0]!='#' -> {
                    if (info<0 || parts.size>=24000) return null
                    parts+=Part(info,i,clock,duration,wall,map,dateLine,discontinuities,scoped.toList())
                    clock+=duration
                    if (clock>7L*86_400_000_000L) return null
                    wall=wall?.plus(duration)
                    scoped.clear()
                    info=-1
                    dateLine=-1
                    outLine=-1
                    discontinuities=0
                }
                line.startsWith("#EXT-X-CUE") -> return null
            }
        }
        if (!ended || parts.isEmpty()) return null
        val removed=BooleanArray(parts.size)
        for (span in cues) removed.fill(true,span.first,span.last+1)
        var external=0
        for (date in dates.values) {
            if (date.ambiguous) continue
            if (date.external && !date.out && !date.back) external++
            else if (date.out && date.back) {
                val span=splice(parts,date.from ?: continue,date.until ?: continue) ?: continue
                removed.fill(true,span.first,span.last+1)
            } else continue
            for (i in date.lines) omit[i]=true
        }
        val count=removed.count { it }
        if (count==parts.size || count==0 && external==0) return null
        val cuts=ArrayList<HlsBreak>()
        for ((i,part) in parts.withIndex()) if (removed[i]) {
            omit[part.info]=true
            omit[part.uri]=true
            for (j in part.scoped) omit[j]=true
            val start=if (i>0 && removed[i-1]) cuts.removeAt(cuts.lastIndex).startMs else ms(part.start)
            cuts+=HlsBreak(start,ms(part.start+part.length))
        }
        val output=if (count==0) lines.filterIndexed { i,_ -> !omit[i] }.joinToString("\n")
            else rewrite(lines,parts,removed,omit,sequence,discontSequence)
        return HlsEdit(output,HlsTimeline(ms(clock),cuts,count,external))
    }

    private fun ms(us:Long)=(us+500L)/1000L
    private fun instant(text:String?):Long? {
        if (text==null || text.length !in 19..48) return null
        val time=try { OffsetDateTime.parse(text).toInstant() } catch (_:java.time.DateTimeException) { return null }
        if (time.epochSecond !in -62_135_596_800L..253_402_300_799L) return null
        return time.epochSecond*1_000_000L + time.nano/1000L
    }

    // Quoted commas in asset links and attribute names embedded in strings
    // must never be mistaken for a second attribute.
    private fun range(text:String,index:Int,dates:MutableMap<String,Range>):Boolean {
        val attrs=HashMap<String,String>()
        var i=0
        while (i<text.length) {
            val end=text.indexOf('=',i)
            if (end<=i || attrs.size>=64) return false
            val key=text.substring(i,end).trim()
            if (key.isEmpty() || key.length>80 || key.any { it !in 'A'..'Z' && it !in '0'..'9' && it!='-' }) return false
            i=end+1
            val quoted=text.getOrNull(i)=='"'
            if (quoted) i++
            val stop=if (quoted) text.indexOf('"',i) else text.indexOf(',',i).let { if (it<0) text.length else it }
            if (stop<0 || attrs.put(key,text.substring(i,stop).trim())!=null) return false
            i=if (quoted) stop+1 else stop
            if (i<text.length && text[i++]!=',') return false
        }
        val id=attrs["ID"]?.takeIf(String::isNotBlank) ?: return true
        if (id !in dates && dates.size>=128) return false
        val event=dates.getOrPut(id) { Range() }
        event.lines+=index
        val from=instant(attrs["START-DATE"])
        val until=instant(attrs["END-DATE"])
        if (from==null && "START-DATE" in attrs || until==null && "END-DATE" in attrs ||
            from!=null && event.from!=null && event.from!=from ||
            until!=null && event.until!=null && event.until!=until) event.ambiguous=true
        if (from!=null) event.from=from
        if (until!=null) event.until=until
        if (scte(attrs["SCTE35-OUT"].orEmpty())) event.out=true
        if (scte(attrs["SCTE35-IN"].orEmpty())) event.back=true
        if (from!=null && attrs["CLASS"]=="com.apple.hls.interstitial" &&
            (!attrs["X-ASSET-URI"].isNullOrBlank() || !attrs["X-ASSET-LIST"].isNullOrBlank())) event.external=true
        return true
    }

    private fun splice(parts:List<Part>,start:Long,end:Long):IntRange? {
        if (end<=start) return null
        val first=parts.indices.singleOrNull { parts[it].date?.let { d -> abs(d-start)<=TOLERANCE_US }==true } ?: return null
        var expected=parts[first].date ?: return null
        for (i in first until parts.size) {
            val segment=parts[i]
            val date=segment.date ?: return null
            if (abs(date-expected)>TOLERANCE_US) return null
            expected=date+segment.length
            if (abs(expected-end)<=TOLERANCE_US) {
                if (i+1<parts.size && abs((parts[i+1].date ?: return null)-end)>TOLERANCE_US) return null
                return first..i
            }
            if (expected>end) return null
        }
        return null
    }

    private fun rewrite(lines:List<String>,parts:List<Part>,removed:BooleanArray,omit:BooleanArray,
                        sequence:Int,discSequence:Int):String {
        val first=removed.indexOf(false)
        var dropped=0
        for (i in 0 until first) dropped+=parts[i].discont
        var map=-1
        var next=0
        return buildString {
            for ((i,raw) in lines.withIndex()) {
                val tag=raw.trim()
                if (tag==DISC || tag.startsWith(MAP) || tag.startsWith(DATE)) continue
                if (next<parts.size && parts[next].info==i) {
                    val part=parts[next]
                    if (!removed[next]) {
                        if (part.discont>0 || next>first && removed[next-1]) appendLine(DISC)
                        if (part.map>=0 && (map<0 || lines[map]!=lines[part.map])) {
                            map=part.map
                            appendLine(lines[map])
                        }
                        if (part.dateLine>=0) appendLine(lines[part.dateLine])
                        else if (next>0 && removed[next-1] && part.date!=null) {
                            append(DATE).appendLine(Instant.ofEpochSecond(part.date/1_000_000,(part.date%1_000_000)*1000))
                        }
                    }
                    next++
                }
                if (omit[i]) continue
                when {
                    i==sequence && first>0 -> append(SEQ).appendLine(tag.substringAfter(':').toLong()+first)
                    i==discSequence && dropped>0 -> append(DISCSEQ).appendLine(tag.substringAfter(':').toLong()+dropped)
                    i<lines.lastIndex || raw.isNotEmpty() -> appendLine(raw)
                }
                if (i==0) {
                    if (first>0 && sequence<0) append(SEQ).appendLine(first)
                    if (dropped>0 && discSequence<0) append(DISCSEQ).appendLine(dropped)
                }
            }
        }
    }
}
