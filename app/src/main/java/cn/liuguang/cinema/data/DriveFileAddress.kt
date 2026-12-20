package cn.liuguang.cinema.data

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject

/** Only the host's own, single-file provider exchange can produce this result. */
internal class DriveFileAddress private constructor(
    val provider: Provider,
    val file: String,
    val address: String,
    val preview: Boolean,
    val credentialed: Boolean,
    val cookies: DriveMediaCookies?
) {
    override fun toString() = "DriveFileAddress"

    companion object {
        private val numeric = Regex("[1-9][0-9]{0,23}")
        private val identifier = Regex("[a-zA-Z0-9_-]{1,160}")

        private fun invalid(): Nothing = throw UserProblem("网盘返回的文件与所选文件不符，请刷新目录")
        private fun unavailable(): Nothing = throw UserProblem("网盘未提供可用的播放地址，请检查文件和播放权限")
        private fun refused(row: JSONObject): Nothing {
            fun enabled(key: String) = row.text(key).lowercase() in setOf("1","true")
            throw UserProblem(when {
                enabled("needPay") -> "网盘提示需要付费权限，请在官方客户端确认"
                enabled("needLogin") || enabled("needAuth") || loginNotice(row) != null ->
                    "网盘需要登录或重新授权，请检查账号状态"
                else -> "网盘拒绝了这次播放请求，请检查文件和账号权限"
            })
        }

        private fun decode(type: Provider, file: String, endpoint: String, reply: WebResult,
                           preview: Boolean): DriveFileAddress? {
            if (reply.url != endpoint || reply.code !in 200..299) throw UserProblem("网盘返回了意外的媒体响应")
            val doc = try { JSONObject(reply.text()) } catch (_: org.json.JSONException) {
                throw UserProblem("网盘返回的媒体信息无法读取")
            }
            val baidu = type == Provider.BAIDU
            if (!DrivePlayerReply.matches(doc,file)) invalid()
            if (!DrivePlayerReply.successful(doc) ||
                doc.text(if (baidu) "errno" else "code") != "0") refused(doc)
            val raw = doc.opt(if (baidu) "list" else "data")
            val data = when (raw) {
                is JSONArray -> when (raw.length()) {
                    0 -> return null
                    1 -> raw.optJSONObject(0) ?: invalid()
                    else -> invalid()
                }
                is JSONObject -> if (!baidu) raw else invalid()
                null, JSONObject.NULL -> return null
                else -> invalid()
            }
            if (!DrivePlayerReply.matches(data,file)) invalid()
            if (!DrivePlayerReply.accepted(type,file,data,doc)) refused(data)
            val info = data.optJSONObject("file_info")
            if (info != null && !DrivePlayerReply.matches(info,file)) invalid()
            val verified = if (baidu) data.text("fs_id") == file
                else data.text("fid") == file || info?.text("fid") == file
            val path = endpoint.toHttpUrl().encodedPath
            val rows = DrivePlayerReply.rows(type,file,doc,path)
            // Only an explicitly successful empty download may use the official
            // preview endpoint. Never reinterpret a mismatched file or a denial.
            if (rows.isEmpty()) {
                val key = if (baidu) "dlink" else "download_url"
                if (!preview && (data.isNull(key) || data.opt(key) == "")) return null
                unavailable()
            }
            // A preview can contain several renditions of this same file.
            val selected = if (preview) rows.first() else rows.singleOrNull() ?: invalid()
            val url = selected.url
            val credentialed = verified && Servers.allowDriveCookie(type,url)
            val cookies = if (credentialed) DriveMediaCookies.read(type,reply,url) else null
            return DriveFileAddress(type,file,url,preview,credentialed,cookies)
        }

        suspend fun ali(account: Account,item: RemoteFile,
                        read: suspend (String,JSONObject) -> JSONObject): DriveFileAddress {
            val result = AliPlayback.resolve(account,item,read)
            val checked = AliSpaces.file(account,item.id)
            // Preserve the original account's history after a second space is
            // discovered. Additional drives always keep their qualified keys.
            val history = if (checked.driveId == account.userId) checked.fileId else item.id
            return DriveFileAddress(Provider.ALI,history,result.url,result.preview,false,null)
        }

        suspend fun resolve(type: Provider, item: RemoteFile,
                            request: suspend (String, JSONObject?, Long) -> WebResult): DriveFileAddress {
            val file = item.id
            val baidu = type == Provider.BAIDU
            if (!type.browser || item.directory || !file.matches(if (baidu) numeric else identifier)) invalid()
            val endpoint = if (baidu) urlParams("https://pan.baidu.com/api/filemetas",
                "fsids" to "[$file]", "dlink" to 1, "web" to 1, "app_id" to 250528, "channel" to "chunlei")
                else Servers.uc(type,"download")
            val body = if (baidu) null else JSONObject().put("fids",JSONArray().put(file))
            val reply = Servers.readPlayAddress { seconds -> request(endpoint,body,seconds) }
            decode(type,file,endpoint,reply,false)?.let { return it }
            if (baidu || item.audio || !item.playable()) unavailable()
            currentCoroutineContext().ensureActive()
            val preview = Servers.uc(type,"v2/play")
            val query = JSONObject().put("fid",file).put("resolutions","normal,low,high,super,2k,4k")
                .put("supports","fmp4,m3u8")
            return decode(type,file,preview,request(preview,query,6),true) ?: unavailable()
        }
    }
}
