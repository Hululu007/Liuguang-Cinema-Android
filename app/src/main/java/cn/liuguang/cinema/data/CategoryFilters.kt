package cn.liuguang.cinema.data

import org.json.JSONArray
import org.json.JSONObject

/** A flat array has meaning only on the specific category request that
 * returned it. Home, search and detail cannot nominate a category for it. */
internal fun JSONObject.categoryFilters(category: String): JSONObject? {
    optJSONObject("filters")?.let { return it }
    if (category.isBlank() || category.length > 65536 || category.any(Char::isISOControl)) return null
    val raw = optJSONArray("filters") ?: return null
    if (raw.length() > 32) return null
    val keys = mutableSetOf<String>()
    val groups = JSONArray()
    var remaining = 1024
    for (index in 0 until raw.length()) {
        val item = raw.optJSONObject(index) ?: return null
        val key = (item.opt("key") as? String)?.trim() ?: return null
        if (key.length !in 1..128 || key.any(Char::isISOControl) || !keys.add(key)) return null
        val values = item.optJSONArray("value") ?: return null
        if (values.length() > remaining) return null
        remaining -= values.length()
        val choices = JSONArray()
        for (i in 0 until values.length()) {
            val row = values.optJSONObject(i) ?: return null
            val short = row.has("n") || row.has("v")
            val name = (row.opt(if (short) "n" else "name") as? String)?.trim() ?: return null
            val id = row.opt(if (short) "v" else "value")
            if (id !is String && id !is Number && id !is Boolean) return null
            val value = id.toString()
            if (name.length !in 1..256 || name.any(Char::isISOControl) ||
                value.length > 2048 || value.any(Char::isISOControl)) return null
            choices.put(JSONObject().put("n",name).put("v",value))
        }
        val label = (item.opt("name") as? String)?.trim().orEmpty().ifBlank { key }
        if (label.length > 256 || label.any(Char::isISOControl)) return null
        groups.put(JSONObject().put("key",key).put("name",label).put("value",choices))
    }
    return JSONObject().put(category,groups)
}

/**
 * Some catalogues first expose filters when a category is opened. Keep the
 * cached home immutable and never let one response overwrite its neighbours.
 * The category response itself retains its filters for linked clients.
 */
internal fun CatalogPage.withCategoryFilters(category: String, result: CatalogPage): CatalogPage {
    if (category.isBlank() || this === result) return this
    val groups = result.filters?.optJSONArray(category) ?: return this
    if (groups === filters?.optJSONArray(category)) return this
    if (groups.length() > 32) return this
    val keys = mutableSetOf<String>()
    for (index in 0 until groups.length()) {
        val group = groups.optJSONObject(index) ?: return this
        val key = group.text("key")
        val values = group.optJSONArray("value") ?: return this
        if (key.length !in 1..128 || key.any(Char::isISOControl) || !keys.add(key)) return this
        for (i in 0 until values.length()) {
            val choice = values.optJSONObject(i) ?: return this
            val value = choice.text("v")
            if (choice.isNull("v") || choice.text("n").isBlank() ||
                value.length > 2048 || value.any(Char::isISOControl)) return this
        }
    }
    val merged = JSONObject()
    filters?.let { previous -> previous.keys().forEach { key ->
        if (key != category) merged.put(key,previous.opt(key))
    } }
    return copy(filters=merged.put(category,groups))
}
