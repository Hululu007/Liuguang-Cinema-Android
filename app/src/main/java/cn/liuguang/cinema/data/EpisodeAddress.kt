package cn.liuguang.cinema.data

import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import java.net.URLEncoder

/** Native TVBox HTTP requests. Only a direct media result is consumed, never a remote parser or script. */
internal object EpisodeAddress {
    fun needsLookup(site: Site?, episode: String): Boolean = site != null &&
        ((site.t4 && site.directApi.isNotEmpty() && !episode.mediaUrl()) || site.playUrl.isNotBlank())

    private fun rawPrefix(site: Site): String = site.playUrl.trim().let {
        if (it.startsWith("json:",true)) it.substring(5) else it
    }

    fun endpoint(site: Site, line: String, id: String): String {
        if (id.isBlank() || id.length > 8192 || id.any(Char::isISOControl) || line.length > 256)
            throw UserProblem("分集标识无效")
        val prefix = rawPrefix(site)
        if (prefix.isNotBlank()) {
            val escaped = URLEncoder.encode(id, "UTF-8").replace("+","%20")
            val base = if (prefix.startsWith("/") || prefix.startsWith(".")) absolute(site.directApi,prefix) else prefix
            val address = when {
                base.contains("{url}") -> base.replace("{url}",escaped)
                base.endsWith("=") || base.endsWith("/") -> base + escaped
                else -> throw UserProblem("未识别播放前缀，请选择直连线路")
            }
            if (!address.web() || address.toHttpUrl().fragment != null) throw UserProblem("不支持此播放前缀")
            return address
        }
        if (!site.t4 || !site.directApi.web()) throw UserProblem("该线路没有可请求的播放地址")
        val builder = site.directApi.toHttpUrl().newBuilder().setQueryParameter("play",id).setQueryParameter("flag",line)
        if (site.type == 4 && site.ext != null && site.ext != JSONObject.NULL) builder.setQueryParameter("extend",site.ext.toString())
        return builder.build().toString()
    }

    fun result(site: Site, request: Playback, from: String, text: String): Playback {
        val value = text.trim()
        val doc = when {
            value.web() -> JSONObject().put("url",value)
            value.startsWith("{") -> JSONObject(RepositoryInput.normalizeJson(value))
            else -> throw UserProblem("线路未返回直连媒体，可尝试其他线路")
        }
        val data = doc.optJSONObject("data") ?: doc
        if (listOf(doc,data).any { row -> listOf("jx","parse").any { row.text(it).lowercase() !in setOf("","0","false") } })
            throw UserProblem("该线路需要额外解析，请切换直连线路")
        val restricted=site.publicOnly || request.publicOnly || request.film.publicOnly
        val choices=ArrayList<StreamChoice>()
        fun add(label:String,source:String) {
            val raw=source.trim()
            if(raw.length !in 1..16384 || raw.any(Char::isISOControl)) return
            val url=if(raw.startsWith("/") || raw.startsWith("./") || raw.startsWith("../")) absolute(from,raw) else raw
            if (!url.web() || url.length>16384 || restricted && !Net.isPublicWeb(url) || choices.any { it.url==url }) return
            val title=label.trim().takeIf { it.length in 1..48 && it.none(Char::isISOControl) && !it.contains("://") }
                ?: "画质 ${choices.size+1}"
            choices+=StreamChoice(title,url)
        }
        fun entry(row:JSONObject) {
            if(listOf("jx","parse").any { row.text(it).lowercase() !in setOf("","0","false") }) return
            val name=row.text("name").ifBlank { row.text("title") }.ifBlank { row.text("quality") }
            add(name,row.text("url").ifBlank { row.text("play_url") })
        }
        fun labelOrAddress(value:String)=value.web() || value.startsWith("/") || value.startsWith("./") || value.startsWith("../")
        val media=listOf("url","play_url","urls").firstNotNullOfOrNull { key ->
            data.opt(key)?.takeUnless { it==JSONObject.NULL || it is String && it.isBlank() }
        }
        when (media) {
            is String->add("",media)
            is JSONObject->if(media.has("url") || media.has("play_url")) entry(media) else {
                media.keys().asSequence().take(32).forEach { key->(media.opt(key) as? String)?.let { add(key,it) } }
            }
            is org.json.JSONArray->{
                var i=0
                while(i<minOf(64,media.length()) && choices.size<32) {
                    when(val value=media.opt(i++)) {
                        is JSONObject->entry(value)
                        is String->{
                            val next=media.opt(i) as? String
                            if(labelOrAddress(value)) add("",value)
                            else if(next!=null && labelOrAddress(next) && !value.contains("://")) {
                                add(value,next)
                                i++
                            }
                        }
                    }
                }
            }
        }
        val url=choices.firstOrNull()?.url ?: throw UserProblem("线路未给出可用的网络媒体地址")
        val headers = data.optJSONObject("header") ?: data.optJSONObject("headers") ?:
            data.text("header").takeIf { it.length in 2..4096 && it.startsWith("{") }
                ?.let { JSONObject(RepositoryInput.normalizeJson(it)) }
        val permitted = site.copy(header = headers).headers.filterValues { it.length <= 1024 }
        return request.copy(stream = url,resolvedIndex = request.index,headers = site.headers + permitted,
            publicOnly = restricted,streams=if(choices.size>1) choices else emptyList())
    }
}

internal suspend fun Catalog.preparePlayback(request: Playback): Playback {
    if (request.live || request.cacheId.isNotEmpty()) return request
    val site = find(request.film.site) ?: run {
        val hash = request.film.site
        if (hash.length == 64 && hash.all { it in '0'..'9' || it in 'a'..'f' }) throw UserProblem("仓库已更新，请重新选择片源")
        return request
    }
    if (!authorized(site)) throw UserProblem("站点授权已变化，请重新确认")
    val id = request.episode.url
    val publicOnly = site.publicOnly || request.publicOnly || request.film.publicOnly
    if (request.stream.isNotEmpty() && request.resolvedIndex == request.index) {
        if (publicOnly && !Net.isPublicWeb(id)) throw UserProblem("此站点没有返回公开媒体地址")
        return request.copy(publicOnly = publicOnly)
    }
    if (!EpisodeAddress.needsLookup(site,id)) {
        if (publicOnly && !Net.isPublicWeb(id)) throw UserProblem("此站点没有返回公开媒体地址，请切换线路")
        return request.copy(headers = site.headers,publicOnly = publicOnly)
    }
    val resolved = withContext(Dispatchers.IO) {
        val url = EpisodeAddress.endpoint(site,request.currentLine.name,id)
        val answer = Net.read(url, site.headers,limit = 512 * 1024,publicOnly = publicOnly,timeoutSeconds = 12)
        val stream = EpisodeAddress.result(site,request,answer.url,answer.catalogText())
        if (publicOnly && !Net.isPublicWeb(stream.episode.url)) throw UserProblem("此站点没有返回公开媒体地址")
        stream.copy(publicOnly = publicOnly)
    }
    currentCoroutineContext().ensureActive()
    if (find(site.hash) !== site || !authorized(site)) throw UserProblem("仓库或授权已变化，请重新选择片源")
    return resolved
}
