package cn.liuguang.cinema.data

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/** The access token is for the selected provider API only. Media receives only
 * the signed HTTPS URL and ordinary playback headers through DriveMediaAccess. */
internal object AliPlayback {
    internal class Address(val url: String, val preview: Boolean) {
        override fun toString() = "AliPlayback.Address"
    }

    private fun unavailable(): Nothing = throw UserProblem("阿里云盘未提供可用的播放地址，请检查文件和账号权限")

    private fun verify(row: JSONObject, ref: AliFileRef) {
        val drive = AliSpaces.value(listOf(row),"drive_id","driveId")
        val file = AliSpaces.value(listOf(row),"file_id","fileId")
        if (drive.isNotEmpty() && drive != ref.driveId || file.isNotEmpty() && file != ref.fileId) AliSpaces.invalid()
    }

    private fun checked(reply: JSONObject, ref: AliFileRef): List<JSONObject> {
        val rows = AliSpaces.envelope(reply)
        rows.forEach { row ->
            verify(row,ref)
            for (key in listOf("file_info","fileInfo")) {
                if (row.isNull(key)) continue
                val info = row.optJSONObject(key) ?: AliSpaces.invalid()
                verify(info,ref)
                if (!DrivePlayerReply.successful(info)) unavailable()
            }
        }
        return rows
    }

    private fun address(value: String): String {
        if (value.isBlank() || value.any(Char::isWhitespace) || value.any(Char::isISOControl) || value.hasSiteMarker()) unavailable()
        val target = value.toHttpUrlOrNull() ?: unavailable()
        if (!Net.publicEndpoint(target) || target.fragment != null) unavailable()
        return if (target.isHttps) value else target.newBuilder().scheme("https").build().toString()
    }

    private fun preview(rows: List<JSONObject>, ref: AliFileRef, audio: Boolean): String {
        val keys = if (audio) listOf("audio_play_info","audioPlayInfo")
            else listOf("video_preview_play_info","videoPreviewPlayInfo")
        val info = rows.flatMap { row ->
            keys.mapNotNull { key -> if (row.isNull(key)) null else row.optJSONObject(key) ?: unavailable() }
        }.singleOrNull() ?: unavailable()
        verify(info,ref)
        if (!DrivePlayerReply.successful(info)) unavailable()
        val tasks = (if (audio) listOf("template_list","templateList")
            else listOf("live_transcoding_task_list","liveTranscodingTaskList"))
            .mapNotNull { key -> if (info.isNull(key)) null else info.optJSONArray(key) ?: unavailable() }
            .singleOrNull() ?: unavailable()
        val priority = listOf("QHD","FHD","HD","SD","LD")
        val candidates = mutableListOf<Pair<Int,String>>()
        for (i in 0 until tasks.length()) {
            val task = tasks.optJSONObject(i) ?: continue
            verify(task,ref)
            if (task.text("status").lowercase() !in setOf("","finished","success","ok","200","0")) continue
            val status = if (task.text("status").equals("finished",true))
                JSONObject(task.toString()).apply { remove("status") } else task
            if (!DrivePlayerReply.successful(status)) continue
            val url = AliSpaces.value(listOf(task),"url","download_url","downloadUrl",identifier=false)
            if (url.isEmpty()) continue
            val quality = AliSpaces.value(listOf(task),"template_id","templateId",identifier=false).uppercase()
            candidates += (priority.indexOf(quality).takeIf { it >= 0 } ?: priority.size) to address(url)
        }
        return candidates.minByOrNull { it.first }?.second ?: unavailable()
    }

    /** A single-file response is always checked against both selected identifiers,
     * including when the file metadata or address is wrapped in data. */
    internal fun original(reply: JSONObject, ref: AliFileRef): Address? {
        val rows = checked(reply,ref)
        val url = AliSpaces.value(rows,"url","download_url","downloadUrl",identifier=false)
        if (url.isNotEmpty()) return Address(address(url),false)
        if (rows.none { row ->
                listOf("url","download_url","downloadUrl").any(row::has) ||
                    row.text("success").lowercase() in setOf("1","true") ||
                    row.text("code").lowercase() in setOf("0","200","ok","success")
            }) unavailable()
        return null
    }

    suspend fun resolve(account: Account, item: RemoteFile,
                        read: suspend (String,JSONObject) -> JSONObject): Address {
        if (item.directory) AliSpaces.invalid()
        val ref = AliSpaces.file(account,item.id)
        fun base() = JSONObject().put("drive_id",ref.driveId).put("file_id",ref.fileId)
        currentCoroutineContext().ensureActive()
        val reply = read(AliSession.url(account,"getDownloadUrl"),base().put("expire_sec",14400))
        currentCoroutineContext().ensureActive()
        original(reply,ref)?.let { return it }
        // Only an explicitly successful response without a URL can use the
        // provider's preview of this exact file. Never retry a denial as preview.
        val action = if (item.audio) "getAudioPlayInfo" else "getVideoPreviewPlayInfo"
        val tasks = checked(read(AliSession.url(account,action),base()
            .put("category","live_transcoding").put("get_subtitle_info",true)),ref)
        currentCoroutineContext().ensureActive()
        return Address(preview(tasks,ref,item.audio),true)
    }
}
