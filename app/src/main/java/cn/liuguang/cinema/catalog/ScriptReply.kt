package cn.liuguang.cinema.catalog

import cn.liuguang.cinema.data.*
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

/** Project a host-only SiteCookieCall reply a second time. Its native
 * identity fields and the canonical signed URL are private to the host. */
internal object ScriptReply {
    val credential = Regex("""(?i)(?:\b(?:authorization|cookie|password|secret|access_token|refresh_token|token|session|bduss|sessdata|bili_jct|__pus|__puus|w_rid|signature|sign)\s*(?:[:=]|%3[ad])|\bbearer\s+)""")
    private val mediaTypes = setOf("video","media_bangumi","media_ft")
    private val digits = Regex("[0-9]{1,18}")
    private val signed = Regex("-?[0-9]{1,8}")
    private val bvid = Regex("BV[a-zA-Z0-9]{10}")
    private val duration = Regex("[0-9]{1,8}(:[0-9]{1,2}){0,2}")
    private val headers = Headers.Builder().add("Content-Type","application/json; charset=utf-8").build()

    fun project(login: LoginSite, search: Boolean, response: WebResult, original: String, secrets: Set<String>): WebResult {
        if (response.code !in 200..299 || response.bytes.size > 1024*1024 || search && login != LoginSite.BILI)
            throw UserProblem("官方请求未完成，请重试")
        val doc = JSONObject(response.text())
        val result = if (search) searchResult(doc,secrets) else status(login,doc)
        // Only the address the script itself supplied can cross the isolate.
        return WebResult(result.toString().toByteArray(),headers,original,response.code)
    }

    private fun JSONObject.code(field: String): Int? =
        opt(field)?.toString()?.takeIf { signed.matches(it) }?.toIntOrNull()

    private fun status(login: LoginSite, doc: JSONObject): JSONObject {
        val clean = JSONObject()
        val code = doc.code("code")?.also { clean.put("code",it) }
        val status = doc.code("status")?.also { clean.put("status",it) }
        val errno = doc.code("errno")?.also { clean.put("errno",it) }
        val data = doc.optJSONObject("data") ?: doc.optJSONObject("result") ?: doc
        val valid = (!doc.has("code") || code == 0) && (!doc.has("errno") || errno == 0) &&
            (!doc.has("status") || status != null && status in 200..299) &&
            (!data.has("isLogin") || data.opt("isLogin") == true)
        val authenticated = valid && when (login) {
            LoginSite.BILI -> code == 0 && data.opt("isLogin") == true
            LoginSite.BAIDU -> errno == 0 && listOf("uk","uid","user_id").any { data.optLong(it,0L) > 0L }
            LoginSite.UC, LoginSite.QUARK -> (code == 0 || status != null && status in 200..299) &&
                (data.opt("isLogin") == true || listOf("uid","user_id","userId").any {
                    val value = data.opt(it)
                    (value is String || value is Number) && value.toString().isNotBlank() &&
                        value.toString().trim().lowercase() !in setOf("null","-1","0","undefined","deleted")
                })
            else -> false
        }
        return clean.put("data",JSONObject().put("isLogin",authenticated))
    }

    private fun searchResult(doc: JSONObject,secrets: Set<String>): JSONObject {
        val code = doc.code("code") ?: throw UserProblem("哔哩哔哩搜索结果格式有误")
        val out = JSONObject().put("code",code)
        if (code != 0) return out
        val source = doc.optJSONObject("data") ?: return out
        fun text(row: JSONObject, name: String): String? {
            val value = row.opt(name) as? String ?: return null
            return value.takeIf { it.length in 1..512 && it.none(Char::isISOControl) && !it.hasSiteMarker() &&
                !credential.containsMatchIn(it) && secrets.none(it::contains) }
        }
        fun numbers(from: JSONObject,to: JSONObject,vararg fields: String) {
            for (name in fields) {
                val value = from.opt(name)?.toString()?.takeIf { digits.matches(it) } ?: continue
                if (secrets.none(value::contains)) to.put(name,value.toLong())
            }
        }
        val data = JSONObject()
        numbers(source,data,"page","pagesize","numResults","numPages")
        var left = 96
        fun items(rows: JSONArray, groups: Boolean): JSONArray {
            val result = JSONArray()
            for (i in 0 until minOf(96,rows.length())) {
                if (left == 0) break
                val row = rows.optJSONObject(i) ?: continue
                val type = text(row,"result_type")
                if (row.has("result_type") || row.has("data")) {
                    if (!groups || type !in mediaTypes) continue
                    val child = row.optJSONArray("data") ?: continue
                    result.put(JSONObject().put("result_type",type).put("data",items(child,false)))
                    continue
                }
                val info = JSONObject()
                text(row,"type")?.let { if (it in mediaTypes) info.put("type",it) }
                if (row.has("type") && !info.has("type")) continue
                numbers(row,info,"aid","season_id","media_id","season_type","pubdate","play","video_review")
                text(row,"bvid")?.takeIf { bvid.matches(it) }?.let { info.put("bvid",it) }
                if (info.optLong("aid") <= 0L && info.optLong("season_id") <= 0L &&
                    info.optLong("media_id") <= 0L && !info.has("bvid")) continue
                val title = text(row,"title") ?: continue
                if ("://" in title || title.startsWith("//")) continue
                info.put("title",title)
                val length = row.opt("duration")?.toString()
                if (length != null && duration.matches(length) && secrets.none(length::contains)) info.put("duration",length)
                for (key in listOf("pic","cover")) {
                    val picture = text(row,key) ?: continue
                    val image = (if (picture.startsWith("//")) "https:$picture" else picture).toHttpUrlOrNull() ?: continue
                    if (!image.isHttps || image.port != 443 || image.username.isNotEmpty() || image.password.isNotEmpty() ||
                        image.fragment != null || image.query != null ||
                        !(image.host.endsWith(".hdslb.com") || image.host.endsWith(".biliimg.com"))) continue
                    info.put(key,picture)
                }
                result.put(info)
                left--
            }
            return result
        }
        source.optJSONArray("result")?.let { data.put("result",items(it,true)) }
        return out.put("data",data)
    }
}
