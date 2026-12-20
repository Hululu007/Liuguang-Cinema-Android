package cn.liuguang.cinema.data

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/** Materialize only the same structural fields accepted by the catalogue.
 * Never inspect arbitrary strings inside a card, option, command or episode. */
internal object CatalogContainers {
    val lists = listOf("list","data","result","videos","vod_list","search_list")
    val categories = listOf("class","classes","type_list")
    private val envelopes = listOf("data","result")
    private val fields = lists + categories + listOf("filters","vod","vod_play_list")
    const val DEPTH = 4

    fun rows(doc: JSONObject): JSONArray? = lists.firstNotNullOfOrNull { doc.optJSONArray(it) }

    fun expand(doc: JSONObject): JSONObject {
        var remaining = 512 * 1024
        var current = doc
        for (level in 0..DEPTH) {
            for (key in fields) {
                val value = current.opt(key) as? String ?: continue
                if (value.length !in 2..remaining) continue
                val text = value.trim()
                val objectField = key in envelopes || key == "filters" || key == "vod"
                if (!(key != "vod" && text.startsWith('[') && text.endsWith(']')) &&
                    !(objectField && text.startsWith('{') && text.endsWith('}'))) continue
                remaining -= value.length
                val parsed = try {
                    val tokens = JSONTokener(RepositoryInput.normalizeJson(text))
                    tokens.nextValue().takeIf { tokens.nextClean() == '\u0000' }
                } catch (_: UserProblem) { null } catch (_: JSONException) { null }
                if (parsed is JSONObject && objectField || parsed is JSONArray && key != "vod")
                    current.put(key, parsed)
            }
            // An explicit list, including [], wins over nested metadata.
            if (rows(current) != null) break
            current = current.optJSONObject("data") ?: current.optJSONObject("result") ?: break
        }
        return doc
    }
}
