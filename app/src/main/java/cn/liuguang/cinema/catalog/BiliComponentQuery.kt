package cn.liuguang.cinema.catalog

import cn.liuguang.cinema.data.BiliApi
import cn.liuguang.cinema.data.BiliClient
import cn.liuguang.cinema.data.BiliDirectory
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Reconstruct only the public search submitted by the user for this call.
 * A component cannot choose another query, account, page, callback or API. */
internal class BiliComponentQuery private constructor(private val path: String,
                                                     private val fields: Map<String,String>) {
    fun address(key: String, seconds: Long): String =
        BiliClient.api + path + "?" + BiliDirectory.webQuery(key,fields,seconds)

    companion object {
        fun parse(method: String, address: String, body: ByteArray?, keyword: String, page: Int): BiliComponentQuery? {
            if (method != "GET" || body != null || address.length > 4096 || page !in 1..10000 ||
                keyword.length !in 1..128 || keyword.isBlank() || keyword.any(Char::isISOControl) ||
                !BiliApi.official(address)) return null
            val url = address.toHttpUrlOrNull() ?: return null
            if (url.querySize > 32 || url.queryParameterNames.size != url.querySize ||
                url.queryParameter("keyword") != keyword ||
                (url.queryParameter("page") ?: "1") != page.toString()) return null
            val path = when (url.encodedPath) {
                "/x/web-interface/search/type", "/x/web-interface/wbi/search/type" -> "/x/web-interface/wbi/search/type"
                "/x/web-interface/search/all/v2", "/x/web-interface/wbi/search/all/v2" -> "/x/web-interface/wbi/search/all/v2"
                else -> return null
            }
            val args = linkedMapOf("keyword" to keyword, "page" to page.toString())
            if (path.endsWith("/type")) {
                val type = url.queryParameter("search_type") ?: "video"
                if (type !in setOf("video","media_bangumi","media_ft")) return null
                args["search_type"] = type
                val order = url.queryParameter("order")?.ifEmpty { null } ?: "totalrank"
                val duration = url.queryParameter("duration") ?: "0"
                if (order !in setOf("totalrank","click","pubdate","dm","stow","scores") ||
                    duration !in setOf("0","1","2","3","4")) return null
                args["order"] = order
                args["duration"] = duration
            }
            return BiliComponentQuery(path,args)
        }
    }
}
