package cn.liuguang.cinema

import cn.liuguang.cinema.data.Film
import java.text.Normalizer
import kotlin.math.abs

/**
 * A score can change display order, never the identity of a work or the source
 * chosen for playback. Keep original names and every result returned by a site.
 * The mutable pronunciation matcher is owned by one background computation.
 */
internal class SearchRelevance(raw:String) {
    private val query=Normalizer.normalize(raw.take(128),Normalizer.Form.NFKC).trim()
    private val literal=searchLetters(query)
    private val year=releaseYear.find(query)?.groupValues?.get(1)?.takeIf { year ->
        searchLetters(query.replace(year,"")).length>=2
    }
    private val genre=kind.find(query)?.value?.trim()?.takeIf { it.length<query.length }
    private val stripped=run {
        var value=query
        year?.let { value=value.replace(it,"") }
        genre?.let { value=value.removeSuffix(it) }
        value=decoration.replace(value,"").trim { it.isWhitespace() || it in "[]【】()-._·:" }
        value.takeIf { searchLetters(it).length>=2 } ?: query
    }
    private val term=fold(stripped)
    private val tokens=parts.split(stripped).map { fold(it) }.filter { it.isNotEmpty() }.distinct().take(6)
    private val pronounce=if (term.length>=2 && term.any { it in 'a'..'z' }) TitlePronunciations.Matcher(term) else null

    fun score(film:Film):Int {
        if (term.isBlank()) return 0
        val title=title(film.name)
        var score=title
        if (score<800) {
            val credits=searchLetters(film.director.take(128)+" "+film.actor.take(384))
            if (term.length>=2 && term in credits) score=maxOf(score,790)
            if (tokens.size>=2) {
                val name=fold(film.name.take(160))
                if (tokens.any { it in name } && tokens.all { it in name || it.length>=2 && it in credits })
                    score=maxOf(score,890)
            }
        }
        if (score==0) return 0
        if (year!=null) score+=when {
            film.year.trim().startsWith(year) -> 185
            film.work.year.isNotEmpty() -> -150
            else -> 0
        }
        if (genre!=null && film.genre.isNotEmpty()) {
            val right=when (genre) {
                "动画","动漫" -> "动画" in film.genre || "动漫" in film.genre
                "电视剧","剧集" -> "剧" in film.genre
                else -> genre in film.genre
            }
            score+=if (right) 90 else -45
        }
        return score
    }

    fun title(name:String):Int {
        if (term.isEmpty()) return 0
        val text=name.take(160)
        if (text.trim().equals(query,true)) return 1500
        val direct=searchLetters(text)
        if (direct==literal) return 1470
        val folded=fold(decoration.replace(text,""))
        if (folded.isEmpty()) return 0
        if (folded==term) return 1400
        if (folded.startsWith(term)) return 1120-minOf(120,(folded.length-term.length)*8)
        val position=folded.indexOf(term)
        if (position>=0) return 920-minOf(120,position*12)
        val phonetic=pronounce?.match(folded) ?: 100
        if (phonetic<10) return 1300-phonetic
        if (phonetic<40) return 1020-phonetic*3
        if (tokens.size>=2 && tokens.all { it in folded }) return 875
        if (phonetic<70) return 855-phonetic
        return similar(term,folded)
    }

    /** Only user-entered words may go back to an already queried site. */
    fun alternate():String? {
        if (query.length !in 2..64 || query.any(Char::isISOControl) ||
            query.contains("://") || query.any { it in "\\/@#=?$%&" } || term.isEmpty()) return null
        val shorter=when {
            stripped!=query -> stripped
            season.containsMatchIn(stripped) -> stripped.replace(season,"").trim()
            tokens.size>=2 && tokens.any { it.length==1 } && tokens.all { it.all(::han) } -> parts.replace(stripped,"")
            tokens.size>=2 && tokens.first().length>=2 -> parts.split(stripped).first()
            stripped.length in 4..9 && stripped.all(::han) -> stripped.dropLast(1)
            else -> query
        }
        return shorter.takeIf { it!=query && it.length in 2..64 && !it.all(Char::isDigit) }
    }

    companion object {
        private val releaseYear=Regex("""(?<![0-9])((?:19|20)[0-9]{2})(?![0-9])""")
        private val kind=Regex("""(?:电影|电视剧|剧集|动画|动漫|综艺|纪录片)$""")
        private val decoration=Regex("""(?i)[\[【(（]\s*(?:4k|8k|hd|fhd|bd|uhd|1080p|720p|高清|超清|蓝光|完整版|国语版?|粤语版?|中字|双语)\s*[\]】)）]\s*$""")
        private val parts=Regex("""[\s·:：,，._\-–—]+""")
        private val season=Regex("""第?([零〇一二三四五六七八九十两0-9]{1,3})(季|部|期|卷)""")
        private const val NUMBERS="零一二三四五六七八九"
        private fun han(c:Char)=c in '\u3400'..'\u9fff'
        private fun fold(text:String):String {
            val words=searchLetters(text)
            if (words.none { it in "季部期卷" }) return words
            return season.replace(words) { match ->
                val raw=match.groupValues[1].replace('两','二').replace('〇','零')
                val n=raw.toIntOrNull() ?: if ('十' in raw) {
                    val high=raw.substringBefore('十').ifBlank { "一" }.singleOrNull()?.let(NUMBERS::indexOf) ?: -1
                    val low=raw.substringAfter('十').ifBlank { "零" }.singleOrNull()?.let(NUMBERS::indexOf) ?: -1
                    if (high in 1..9 && low>=0) high*10+low else null
                } else raw.singleOrNull()?.let(NUMBERS::indexOf)
                if (n!=null && n>0) n.toString()+match.groupValues[2] else match.value
            }
        }

        private fun sameSound(a:Char,b:Char):Boolean = a==b || han(a) && han(b) &&
            Mandarin.index[a.code]?.any { sound -> Mandarin.index[b.code]?.contains(sound)==true }==true

        /** Also used for TV previews. A typo is never an automatic substitution. */
        fun similar(needle:String,name:String):Int {
            if (needle.isEmpty() || name.isEmpty() || needle.length>64 || name.length>128) return 0
            if (needle.length==name.length && needle.length>=2 && needle.all(::han) && name.all(::han) &&
                needle.indices.all { i -> sameSound(needle[i],name[i]) }) return if (needle.length==2 && needle.indices.none { needle[it]==name[it] }) 520 else 940
            if (needle.length<3 || name.length<3) return 0
            if (needle.length<name.length && name.length<=needle.length*3) {
                var i=0
                for (c in name) if (c==needle[i] && ++i==needle.length) return 700-(name.length-needle.length)*6
            }
            val limit=if (needle.length>=7) 2 else 1
            if (abs(name.length-needle.length)>limit || needle.filter(Char::isDigit)!=name.filter(Char::isDigit)) return 0
            if (needle.length>=4 && needle.length==name.length && needle.all(::han) && name.all(::han)) {
                val i=needle.indices.firstOrNull { needle[it]!=name[it] } ?: return 940
                // Restrict a combined typo to one adjacent pair. All other
                // characters must be literal and one swapped character exact.
                if (i+1<needle.length && (needle[i]==name[i+1] || needle[i+1]==name[i]) &&
                    sameSound(needle[i],name[i+1]) && sameSound(needle[i+1],name[i]) &&
                    needle.regionMatches(i+2,name,i+2,name.length-i-2)) return 620
            }
            if (needle.length==3 && needle.first()!=name.first()) return 0
            val cost=edits(needle,name,limit)
            return if (cost<=limit) 665-85*cost else 0
        }

        // Banded optimal string alignment, including adjacent letter transposition.
        private fun edits(a:String,b:String,limit:Int):Int {
            var older=IntArray(b.length+1)
            var previous=IntArray(b.length+1) { it }
            var next=IntArray(b.length+1)
            for (i in 1..a.length) {
                val start=maxOf(1,i-limit)
                val end=minOf(b.length,i+limit)
                next[start-1]=if (start==1) i else limit+1
                if (end<b.length) next[end+1]=limit+1
                var best=limit+1
                for (j in start..end) {
                    val subst=previous[j-1]+if (a[i-1]==b[j-1]) 0 else 1
                    var cost=minOf(previous[j]+1,next[j-1]+1,subst)
                    if (i>1 && j>1 && a[i-2]==b[j-1] && a[i-1]==b[j-2]) cost=minOf(cost,older[j-2]+1)
                    next[j]=cost
                    best=minOf(best,cost)
                }
                if (best>limit) return limit+1
                val reuse=older
                older=previous
                previous=next
                next=reuse
            }
            return previous[b.length]
        }
    }
}
