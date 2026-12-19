package cn.liuguang.cinema

import java.text.Normalizer
import java.util.Locale
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Shared, immutable after first use. Never construct all pronunciations of a film title.
 * Each character refers to one tiny shared array of syllables in the bundled Unihan table. */
internal class Mandarin private constructor() {
    private val bmp = arrayOfNulls<Array<String>>(0xA000)
    private val extra = HashMap<Int,Array<String>>()

    operator fun get(code: Int): Array<String>? = if (code in bmp.indices) bmp[code] else extra[code]

    companion object {
        val index: Mandarin by lazy {
            val table = Mandarin()
            val stream = Mandarin::class.java.getResourceAsStream("/cinema/mandarin.tsv")
            stream?.bufferedReader(Charsets.UTF_8)?.useLines { rows ->
                for (row in rows) {
                    val boundary = row.indexOf('\t')
                    if (boundary < 1) continue
                    val readings = row.substring(0,boundary).split(',').toTypedArray()
                    var i = boundary+1
                    while (i < row.length) {
                        val code = row.codePointAt(i)
                        if (code in table.bmp.indices) table.bmp[code] = readings else table.extra[code] = readings
                        i += Character.charCount(code)
                    }
                }
            }
            table
        }
    }
}

internal fun searchLetters(text: String): String {
    val normalized = Normalizer.normalize(text.lowercase(Locale.ROOT),Normalizer.Form.NFKD)
        .replace("u\u0308","v").replace("u:","v")
    return buildString(normalized.length) {
        var i = 0
        while (i < normalized.length) {
            val cp = normalized.codePointAt(i)
            if (Character.isLetterOrDigit(cp) || cp in 0x20000..0x3347f) appendCodePoint(cp)
            i += Character.charCount(cp)
        }
    }
}

internal data class TvPrediction(val title: String, val rank: Int, val exact: Boolean)

/** Consume either a literal, one initial or a full syllable at each character.
 * The last syllable may be incomplete while typing. Only complete, anchored
 * matches can replace a remote query without a separate confirmation. */
internal class TitlePronunciations(names: Sequence<String>) {
    private class Title(val text: String,val folded: String)
    private val titles = names.map { it.trim() }
        .filter { it.length in 1..128 && !it.contains("://") && it.none(Char::isISOControl) }
        .distinctBy { it.lowercase(Locale.ROOT) }.take(2400)
        .map { Title(it,searchLetters(it)) }.toList()

    internal class Matcher(val term: String) {
        private val tones get() = Mandarin.index
        private val length = term.length
        private var current = IntArray(length+1)
        private var next = IntArray(length+1)

        fun match(name: String): Int {
            if (term == name) return 0
            if (name.startsWith(term)) return 10
            var best = if (name.contains(term)) 32 else NONE
            if (term.none { it in 'a'..'z' } || name.all { it.code < 128 }) return best
            current.fill(NONE)
            var index = 0
            while (index < name.length) {
                val cp = name.codePointAt(index)
                val width = Character.charCount(cp)
                val after = index+width
                val options = if (cp < 128) null else tones[cp]
                // Reset the start at each boundary for a contiguous interior match.
                // Interior matches never outrank a prefix and cannot auto-submit.
                current[0] = if (index == 0) 1 else 40
                next.fill(NONE)
                for (pos in 0 until length) {
                    val score = current[pos]
                    if (score == NONE) continue
                    if (term.codePointAt(pos) == cp) next[pos+width] = minOf(next[pos+width],score)
                    if (options == null) continue
                    for (i in options.indices) {
                        val word = options[i]
                        if (word[0] != term[pos]) continue
                        val weight = score or (if (i == 0) 0 else 2)
                        next[pos+1] = minOf(next[pos+1],weight or 4)
                        if (term.startsWith(word,pos)) {
                            next[pos+word.length] = minOf(next[pos+word.length],weight)
                        } else if (length-pos > 1 && length-pos < word.length &&
                            term.regionMatches(pos,word,0,length-pos)) {
                            best = minOf(best,weight+20)
                        }
                    }
                }
                if (next[length] != NONE)
                    best = minOf(best,next[length] + if (after == name.length) 0 else 10)
                val tmp = current
                current = next
                next = tmp
                index = after
            }
            return best
        }
    }

    suspend fun predict(query: String,limit: Int = 9): List<TvPrediction> {
        val text = searchLetters(query.trim().take(128))
        if (text.isEmpty()) return emptyList()
        val matcher = Matcher(text)
        val context = currentCoroutineContext()
        val results = mutableListOf<TvPrediction>()
        for ((i,title) in titles.withIndex()) {
            if (i % 32 == 0) context.ensureActive()
            val score = matcher.match(title.folded)
            if (score < NONE) results += TvPrediction(title.text,score,score < 10)
            else if (text.length>=2) {
                val near=SearchRelevance.similar(text,title.folded)
                if (near>=530) results+=TvPrediction(title.text,if (near>=900) 28 else if (near>=630) 64 else 76,false)
            }
        }
        // The source order (recent searches, current catalog, library, remote hints)
        // breaks ties of the same rank and length.
        return results.sortedWith(compareBy<TvPrediction> { it.rank }.thenBy { it.title.length }).take(limit)
    }

    companion object {
        private const val NONE = 100
    }
}

// Some TV IMEs emit full-width Latin letters. Use the same normalization for
// deciding whether to wait for the index and for committing a complete match.
internal fun mayBePinyin(raw: String): Boolean =
    raw.any { it in 'a'..'z' || it in 'A'..'Z' } || searchLetters(raw).any { it in 'a'..'z' }

internal fun tvSearchTerm(raw: String,matches: List<TvPrediction>): String {
    val value = raw.trim()
    if (value.length < 2 || !mayBePinyin(value)) return value
    val top = matches.firstOrNull() ?: return value
    if (!top.exact || top.rank == 0 || matches.drop(1).any { it.exact && it.rank != 0 }) return value
    return top.title
}
