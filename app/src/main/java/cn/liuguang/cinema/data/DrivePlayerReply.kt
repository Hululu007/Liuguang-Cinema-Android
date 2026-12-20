package cn.liuguang.cinema.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * Some player operations return the provider's single-file envelope unchanged.
 * Decode only well-defined media fields, never scan a directory or an error
 * for a URL. Reading an envelope grants no access to a local account.
 */
internal object DrivePlayerReply {
    class Row(val url: String, val name: String, val metrics: JSONObject)

    private fun JSONArray.onlyObject() = if (length() == 1) optJSONObject(0) else null

    fun matches(row: JSONObject, file: String) = listOf("fid","fs_id","file_id","fileId").all {
        !row.has(it) || row.text(it) == file
    }

    fun successful(row: JSONObject) = successful(row,acceptedStatus=false)

    // PDS token/profile objects use status for the account, not the HTTP
    // envelope. Keep this interpretation out of directory and file replies.
    fun aliIdentity(row: JSONObject) = successful(row,acceptedStatus=row.text("status") == "enabled")

    // Status 1 denotes an available file on these download rows. It is
    // never a success code for an API envelope or an unidentified item.
    fun accepted(provider: Provider, file: String, row: JSONObject, envelope: JSONObject?): Boolean {
        val available = row.text("status") == "1" && (provider == Provider.QUARK || provider == Provider.UC) &&
            envelope != null && envelope.text("code") == "0" && envelope.text("status") == "200" &&
            (envelope.optJSONObject("data") === row || envelope.optJSONArray("data")?.onlyObject() === row) &&
            file.isNotBlank() && row.text("fid") == file && row.opt("download_url") is String &&
            !row.has("data") && !row.has("result") && !row.has("video_list") &&
            Servers.allowDriveCookie(provider,row.text("download_url"))
        return matches(row,file) && successful(row,available)
    }

    private fun successful(row: JSONObject, acceptedStatus: Boolean): Boolean =
        listOf("errno","errorCode").all { row.text(it) in setOf("","0") } &&
            (acceptedStatus || row.text("status").lowercase() in setOf("","0","200","ok","success")) &&
            row.text("code").lowercase() in setOf("","0","200","ok","success") &&
            (!row.has("success") || row.text("success").lowercase() in setOf("true","1")) &&
            listOf("needLogin","needAuth","needPay","parse","jx").all { row.text(it).lowercase() in setOf("","0","false") } &&
            row.text("error").lowercase() in setOf("","0","false") && loginNotice(row) == null

    /** With an API path, accept only the wire format for that exact endpoint.
     * A component may also return an unwrapped data object for local playback.
     */
    fun rows(provider: Provider, file: String, doc: JSONObject, path: String? = null): List<Row> {
        if (file.isBlank() || !matches(doc,file) || !successful(doc)) return emptyList()
        val output = ArrayList<Row>()
        fun append(row: JSONObject, field: String, name: String) {
            val address = row.opt(field) as? String ?: return
            if (address.length !in 1..8192 || '#' in address || address.any(Char::isISOControl) || address.hasSiteMarker() ||
                !address.startsWith("https://",true) || !Net.isPublicEndpoint(address) || !matches(row,file)) return
            output.add(Row(address,name,row))
        }
        when (provider) {
            Provider.BAIDU -> {
                if (path != null && path != "/api/filemetas" || doc.text("errno") != "0") return emptyList()
                val row = doc.optJSONArray("list")?.onlyObject() ?: return emptyList()
                if ((path != null || row.text("fs_id") == file) && successful(row)) append(row,"dlink","原画")
            }
            Provider.QUARK, Provider.UC -> {
                if (path != null && (doc.text("code") != "0" ||
                    doc.has("status") && doc.optInt("status") !in 200..299)) return emptyList()
                val data = when (val raw = doc.opt("data")) {
                    is JSONObject -> raw
                    is JSONArray -> raw.onlyObject() ?: return emptyList()
                    null -> if (path == null) doc else return emptyList()
                    else -> return emptyList()
                }
                if (!accepted(provider,file,data,doc)) return emptyList()
                when {
                    path == "/1/clouddrive/file/download" || path == null && data.has("download_url") -> {
                        if (path != null || data.text("fid") == file) append(data,"download_url","原画")
                    }
                    path == "/1/clouddrive/file/v2/play" || path == null -> {
                        val videos = data.optJSONArray("video_list") ?: return emptyList()
                        for (i in 0 until minOf(32,videos.length())) {
                            val row = videos.optJSONObject(i) ?: continue
                            val info = row.optJSONObject("video_info") ?: continue
                            if (!matches(row,file) || !successful(row) || !successful(info)) continue
                            append(info,"url",row.text("resolution").ifBlank { info.text("resolution") })
                        }
                    }
                    else -> Unit
                }
            }
            Provider.ALI -> {
                if (path != null) return emptyList()
                val preview = doc.optJSONObject("video_preview_play_info") ?: return emptyList()
                if (!matches(preview,file) || !successful(preview)) return emptyList()
                val tasks = preview.optJSONArray("live_transcoding_task_list") ?: return emptyList()
                for (i in 0 until minOf(32,tasks.length())) {
                    val row = tasks.optJSONObject(i) ?: continue
                    if (row.text("status").lowercase() !in setOf("finished","success") ||
                        row.text("code") !in setOf("","0") || row.text("error").isNotBlank()) continue
                    append(row,"url",row.text("template_id"))
                }
            }
            else -> Unit
        }
        return output
    }
}
