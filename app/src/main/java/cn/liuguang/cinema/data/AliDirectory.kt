package cn.liuguang.cinema.data

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

/** Multi-drive search advances each provider cursor independently. A completed
 * drive is not restarted when another drive still has a continuation. */
internal object AliDirectory {
    private const val PREFIX = "ali-pages."
    private fun invalid(): Nothing = throw UserProblem("阿里云盘目录分页已变化，请刷新目录")
    private fun cursor(value: String): String {
        if (value.length > 4096 || value.any(Char::isISOControl) || value.isNotEmpty() && value.isBlank()) invalid()
        return value
    }

    private fun markers(raw: String, key: String, count: Int): List<String?> {
        if (raw.isEmpty()) return List(count) { "" }
        if (key.isEmpty()) {
            if (raw.startsWith(PREFIX)) invalid()
            return listOf(cursor(raw))
        }
        if (!raw.startsWith(PREFIX) || raw.length > 80_000) invalid()
        val document = try { JSONObject(raw.removePrefix(PREFIX)) } catch (_: org.json.JSONException) { invalid() }
        val pages = document.optJSONArray("next") ?: invalid()
        if (document.opt("scope") != key || pages.length() != count) invalid()
        return List(count) { index ->
            if (pages.isNull(index)) null
            else cursor(pages.opt(index) as? String ?: invalid()).ifEmpty { invalid() }
        }.also { if (it.all { value -> value == null }) invalid() }
    }

    private fun continuation(next: List<String?>, key: String): String {
        if (next.all { it == null }) return ""
        if (key.isEmpty()) return next.single().orEmpty()
        val pages = JSONArray()
        next.forEach { pages.put(it ?: JSONObject.NULL) }
        return PREFIX + JSONObject().put("scope",key).put("next",pages).toString()
    }

    private fun next(layers: List<JSONObject>, current: String): String? {
        val values = layers.flatMap { row ->
            listOf("next_marker","nextMarker").mapNotNull { name ->
                if (row.isNull(name)) null else cursor(row.opt(name) as? String ?: invalid())
            }
        }.distinct()
        if (values.size > 1) invalid()
        val token = values.firstOrNull()?.takeIf(String::isNotEmpty)
        if (token == current) invalid()
        if (token == null && layers.any { row ->
                listOf("has_more","hasMore").any { row.text(it).lowercase() in setOf("true","1") }
            }) invalid()
        return token
    }

    private fun locations(row: JSONObject, drive: String, parent: String?) {
        val scope = AliSpaces.value(listOf(row),"drive_id","driveId")
        if (scope.isNotEmpty() && scope != drive) AliSpaces.invalid()
        val folder = AliSpaces.value(listOf(row),"parent_file_id","parentFileId")
        if (parent != null && folder.isNotEmpty() && folder != parent) AliSpaces.invalid()
    }

    internal suspend fun folder(account: Account, path: String, term: String, marker: String,
                                read: suspend (String,JSONObject?) -> JSONObject): Folder {
        val spaces = AliSpaces.ids(account)
        val top = path.isEmpty() || path == "root"
        val multi = spaces.size > 1
        val searching = term.isNotEmpty()
        if (top && multi && !searching) {
            if (marker.isNotEmpty()) invalid()
            return Folder(spaces.map { drive ->
                RemoteFile(AliSpaces.root(account,drive), AliSpaces.label(account,drive), directory=true)
            })
        }
        val query = term.replace("\\","").replace("\"","").trim()
        if (searching && (query.isEmpty() || query.any(Char::isISOControl))) throw UserProblem("请输入有效的搜索内容")
        val location = AliSpaces.folder(account,path)
        val drives = if (searching && top) spaces else listOf(location.driveId)
        val key = if (!multi) "" else (drives.map { AliSpaces.root(account,it) } + path + term).joinToString("\u0000").sha256()
        val incoming = markers(marker,key,drives.size)
        val offered = MutableList<String?>(drives.size) { null }
        val found = linkedMapOf<String,RemoteFile>()
        for ((index,drive) in drives.withIndex()) {
            val token = incoming[index] ?: continue
            currentCoroutineContext().ensureActive()
            val body = JSONObject().put("drive_id",drive).put("limit",100).put("marker",token)
            if (searching) body.put("query","name match \"$query\"")
            else body.put("parent_file_id",location.fileId)
            val reply = read(AliSession.url(account,if (searching) "search" else "list"),body)
            currentCoroutineContext().ensureActive()
            val layers = AliSpaces.envelope(reply)
            val parent = if (searching) null else location.fileId
            layers.forEach { locations(it,drive,parent) }
            val items = layers.singleOrNull { it.has("items") }?.optJSONArray("items")
                ?: throw UserProblem("阿里云盘未返回文件目录，请检查授权")
            offered[index] = next(layers,token)
            for (i in 0 until items.length()) {
                val row = items.optJSONObject(i) ?: AliSpaces.invalid()
                locations(row,drive,parent)
                val id = AliSpaces.value(listOf(row),"file_id","fileId")
                val name = AliSpaces.value(listOf(row),"name","file_name","fileName",identifier=false)
                if (name.isBlank()) AliSpaces.invalid()
                val remote = RemoteFile(AliSpaces.entry(account,drive,id),name,row.text("type") == "folder",
                    row.optLong("size"),description=if (multi && searching) AliSpaces.label(account,drive) else "")
                val previous = found.put(remote.id,remote)
                if (previous != null && previous != remote) AliSpaces.invalid()
            }
        }
        return Folder(found.values.toList(),continuation(offered,key))
    }
}
