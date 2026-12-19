package cn.liuguang.cinema.data

import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject

/** Maps presentation positions to the original site indexes. Never move the records
 * used by resolved streams, episode selection, downloads or cross-device playback. */
internal class EpisodeOrder internal constructor(
    val indices: List<Int>,
    val enabled: Boolean = false,
    val pinned: List<Int> = emptyList()
) {
    private val positions = if (enabled) IntArray(indices.size).apply {
        this@EpisodeOrder.indices.forEachIndexed { position, original -> this[original] = position }
    } else null

    fun position(index: Int) = positions?.getOrNull(index) ?: index
    fun neighbor(index: Int, delta: Int): Int? =
        if (index !in indices.indices) null else indices.getOrNull(position(index) + delta)
}

private data class EpisodeNumber(val season: Int, val episode: Int)
private fun String.partNumber(): EpisodeNumber? {
    if (!startsWith("episode:")) return null
    return EpisodeNumber(substringAfter(':').substringBefore(':').toInt(),substringAfterLast(':').toInt())
}

/** Per-line cache, discarded with the film. The default path does not parse the titles. */
internal class EpisodeIndex(private val episodes: List<Episode>) {
    val original by lazy { EpisodeOrder(episodes.indices.toList()) }
    private val keys by lazy { episodes.map { episodeKey(it.name) } }
    private val numbers by lazy { keys.map { it.partNumber() } }
    private val sorted by lazy {
        // Stable ties for multiple languages/encodes. Keep unidentified files and extras
        // in their supplied order at the end. Never infer a part from a release year.
        original.indices.sortedWith(compareBy<Int> { numbers[it]?.season ?: Int.MAX_VALUE }
            .thenBy { numbers[it]?.episode ?: Int.MAX_VALUE })
    }
    private val tokens by lazy {
        val count = keys.groupingBy { it }.eachCount()
        val seen = HashMap<String,Int>()
        keys.mapIndexed { index,key ->
            val label = if (count[key] == 1) key else key + "\u0000" + episodes[index].name.trim()
            val serial = seen[label] ?: 0
            seen[label] = serial + 1
            (label + "\u0000" + serial).sha256()
        }
    }

    fun matchNumber(indices: List<Int>, number: Int): List<Int> {
        val exact = indices.filter { numbers[it]?.episode == number }
        if (exact.isNotEmpty()) return exact
        // A positional fallback is useful for named tracks but must not substitute
        // another numbered episode when the requested number is missing.
        val index = indices.getOrNull(number - 1) ?: return emptyList()
        return if (numbers[index] == null) listOf(index) else emptyList()
    }

    fun encode(requested: List<Int>): String = requested.asSequence().distinct()
        .filter { it in episodes.indices }.joinToString(",") { tokens[it] }

    @Volatile private var cached: Pair<String, EpisodeOrder>? = null
    fun arrange(code: String?): EpisodeOrder {
        if (code == null) return original
        cached?.takeIf { it.first == code }?.let { return it.second }
        val pins = if (code.isEmpty()) emptyList() else {
            val lookup = tokens.withIndex().associate { it.value to it.index }
            code.splitToSequence(',').mapNotNull { lookup[it] }.distinct().toList()
        }
        val indices = if (pins.isEmpty()) sorted else {
            val leading = pins.toHashSet()
            pins + sorted.filterNot { it in leading }
        }
        return EpisodeOrder(indices,true,pins).also { cached = code to it }
    }
}

private const val ORDER_KEY = ChoiceRecord.ORDERS

/** A work opts in once. Hand-picked positions are scoped to a particular line.
 * The local encrypted record contains digests only, never names, URLs or credentials. */
internal class EpisodeOrders(private val vault: Vault) {
    private val saved=VaultIndex(vault,{ vault.string(ORDER_KEY,"{}") },::JSONObject)
    internal fun invalidate() {
        saved.invalidate()
        revision.value++
    }
    val revision = MutableStateFlow(0)

    fun get(film: Film, index: Int): EpisodeOrder {
        val line = film.lines[index]
        if (line.episodes.size < 2) return line.episodeIndex.original
        val entry = saved.get().optJSONObject(film.identity)
        return line.episodeIndex.arrange(entry?.optString(film.lineKey(index),""))
    }

    fun save(film: Film, index: Int, code: String?) {
        vault.update(ORDER_KEY) { it.recordOrder(film,index,code) }
    }
}

internal fun Film.lineKey(index: Int): String {
    val line = lines[index]
    val occurrence = (0 until index).count { lines[it].name == line.name }
    return (line.name + "\u0000" + occurrence).sha256()
}

internal fun JSONObject.recordOrder(film: Film, index: Int, code: String?) {
    if (code == null) {
        remove(film.identity)
        return
    }
    val entry = optJSONObject(film.identity) ?: JSONObject()
    val key = film.lineKey(index)
    if (code.isEmpty()) entry.remove(key) else entry.put(key,code)
    put(film.identity,entry)
}
