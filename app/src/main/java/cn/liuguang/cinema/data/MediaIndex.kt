package cn.liuguang.cinema.data

import org.json.JSONArray
import org.json.JSONObject

/** One immutable value per vault and input version. Read the raw string under
 * the vault lock, but don't hold it while parsing long paired histories. */
internal class VaultIndex<T : Any>(
    private val owner: Any, private val raw: () -> String, private val parse: (String) -> T
) {
    private var generation = 0L
    private var value: T? = null

    fun invalidate() = synchronized(owner) {
        generation++
        value = null
    }

    fun get(): T {
        while (true) {
            val version: Long
            val input: String
            synchronized(owner) {
                value?.let { return it }
                version = generation
                input = raw()
            }
            val result = parse(input)
            synchronized(owner) {
                // An account switch, clear or link import can race a slow parse.
                value?.let { return it }
                if (generation == version) {
                    value = result
                    return result
                }
            }
        }
    }
}

internal class ProgressIndex(source: String) {
    private class Mark(val resume: Resume,val updated: Long)
    private val marks = buildMap {
        val rows = JSONObject(source)
        for (key in rows.keys()) {
            val record = rows.optJSONObject(key) ?: continue
            put(key,Mark(Resume.read(record),record.optLong("updated")))
        }
    }

    // Only populate aliases for an actual non-exact episode lookup. Ambiguous
    // names have no safe fallback; the source's exact key still wins.
    private val aliases by lazy {
        val byFilm = mutableMapOf<String,MutableMap<String,Resume?>>()
        for ((key,mark) in marks) {
            if (':' !in key) continue
            val episodes = byFilm.getOrPut(key.substringBefore(':')) { mutableMapOf() }
            val name = episodeKey(mark.resume.episode)
            episodes[name] = if (episodes.containsKey(name)) null else mark.resume
        }
        byFilm
    }

    fun updated(identity: String) = marks[identity]?.updated ?: 0L
    fun read(identity: String,episode: String = ""): Resume {
        if (episode.isEmpty()) return marks[identity]?.resume ?: Resume()
        val prefix = "$identity:"
        marks[prefix + episode.sha256()]?.let { return it.resume }
        return aliases[identity]?.get(episodeKey(episode)) ?: Resume()
    }
}

internal class SavedFilms(source: String) {
    val size: Int
    private val ids: Set<String>
    init {
        val rows = JSONArray(source)
        size = rows.length()
        ids = buildSet { for (i in 0 until rows.length()) rows.optJSONObject(i)?.let { add(it.text("identity")) } }
    }
    // Don't pin a second JSON tree for the whole session or instantiate
    // every favourite for the star on a single poster.
    val films: List<Film> by lazy {
        java.util.Collections.unmodifiableList(JSONArray(source).objects().mapNotNull(DetailIdentity::bookmark))
    }
    fun contains(identity: String) = identity in ids
}
