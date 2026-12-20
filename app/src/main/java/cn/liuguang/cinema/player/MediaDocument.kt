package cn.liuguang.cinema.player

import cn.liuguang.cinema.catalog.WebSniffer
import cn.liuguang.cinema.data.*
import okhttp3.HttpUrl
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

/** A verified document received in place of media. Keep the HTTP body,
 * headers, address and provider text out of exceptions and diagnostics. */
internal class MediaDocumentFailure(val kind: Kind) : IOException(kind.notice) {
    enum class Kind(val notice: String) {
        PAGE("线路返回了网页，未找到可直接播放的媒体，请切换线路"),
        DATA("线路返回了接口数据，未提供可直接播放的媒体，请刷新详情或切换线路"),
        LOGIN("播放页面要求登录或验证，请在官方服务确认后重试"),
        RIGHTS("播放页面限制了访问，请在官方服务确认账号和播放权益"),
        EXPIRED("播放信息已失效，请刷新详情后重试")
    }
    companion object {
        fun find(error: Throwable) = generateSequence(error) { it.cause }.take(12)
            .filterIsInstance<MediaDocumentFailure>().firstOrNull()
    }
}

/** A passive check on the root GET. Only a single explicitly declared
 * media element can supply a link. No script evaluation, guessing through
 * page text, parser request, origin replay or credential forwarding. */
internal object MediaDocument {
    const val MAX_PAGE = 96 * 1024
    private val html = Regex("""(?i)^(?:<!doctype\s+html\b|<(?:html|head|body|title|video|audio|form)(?:\s|>))""")
    private val wrapper = Regex("""(?i)^<(?:script|meta|main|link|div|p|h1|iframe)(?:\s|>)""")
    private val access = Regex("""(?i)(?:^|/)(?:login|signin|sign-in|authorize|oauth|qrcode|captcha|challenge)(?:[/.]|$)""")
    private val requiresLogin = Regex("""(?i)请先登录|登录后(?:观看|播放)|需要登录|扫码登录|身份验证|访问验证|安全验证|验证码|人机验证|captcha|(?:sign[\s-]?in|log[\s-]?in)\s+required|please\s+(?:login|sign in)""")
    private val restricted = Regex("""(?i)付费观看|需要会员|会员专享|开通会员|购买后|试看结束|版权限制|无权|没有权限|拒绝访问|禁止访问|不可播放|限制播放|access denied|forbidden|subscription required|payment required""")
    private val expired = Regex("""(?i)已过期|已失效|链接失效|expired|not found""")
    private val safeHeaders = setOf("user-agent","accept","accept-language")
    /** Host observations only. Do not populate these from an extension error,
     * element attribute, text sample, redirect destination or exception. */
    enum class PageIssue(val notice: String) {
        PAGESCOPE("站点授权或播放会话已变化，请重新打开分集"),
        PAGEADDRESS("播放页或媒体地址不符合当前站点的读取条件，请切换线路"),
        PAGEORIGIN("播放页和媒体须与已授权主页同源，请切换线路"),
        PAGEFETCH("未能在时限和大小限制内读取播放页，请重试或切换线路"),
        PAGEHTTP("播放页未正常响应，请稍后重试或切换线路"),
        PAGEREDIRECT("播放页要求跳转，已停止自动读取，请切换线路"),
        PAGEBODY("播放页内容不完整或包含不支持的响应头，请切换线路"),
        PAGETYPE("线路没有返回可识别的静态播放网页，请切换线路"),
        PAGELOGIN(MediaDocumentFailure.Kind.LOGIN.notice),
        PAGERIGHTS(MediaDocumentFailure.Kind.RIGHTS.notice),
        PAGEEXPIRED(MediaDocumentFailure.Kind.EXPIRED.notice),
        PAGEFORM("播放页包含表单，已停止自动读取，请在原站确认或切换线路"),
        PAGEFRAME("播放页包含嵌入网页，无法安全选取媒体，请切换线路"),
        PAGENOPLAYER("播放页没有静态音视频元素，请切换线路"),
        PAGESCRIPT("播放页包含脚本但没有静态音视频元素，请切换线路"),
        PAGEPLAYERS("播放页包含多个播放器，无法确定所选分集，请切换线路"),
        PAGENOSOURCE("播放器没有声明静态媒体地址，请切换线路"),
        PAGESOURCES("播放器声明了多个媒体地址，无法自动选择，请切换线路"),
        PAGEMEDIA("播放器声明的媒体类型或地址不受支持，请切换线路")
    }

    class Notice(val kind: MediaDocumentFailure.Kind, val target: String? = null, val issue: PageIssue? = null)

    fun permitsPage(item: Playback): Boolean = !item.live && item.siteMedia == null && item.driveMedia == null && item.biliAccess == null &&
        item.cloudSource.isBlank() && item.davRoot.isEmpty() && item.cast == null && item.cacheId.isEmpty() &&
        item.audioStream.isBlank() && item.manifest == null && item.liveTiers.isEmpty() &&
        Net.isPublicEndpoint(item.episode.url) && CloudShare.parse(item.episode.url) == null

    fun pageHeaders(item: Playback): Map<String,String> = item.headers.filterKeys { it.lowercase() in safeHeaders }

    private fun restriction(text: String): MediaDocumentFailure.Kind? = when {
        requiresLogin.containsMatchIn(text) -> MediaDocumentFailure.Kind.LOGIN
        restricted.containsMatchIn(text) -> MediaDocumentFailure.Kind.RIGHTS
        expired.containsMatchIn(text) -> MediaDocumentFailure.Kind.EXPIRED
        else -> null
    }

    private fun content(bytes: ByteArray): String = String(bytes,Charsets.UTF_8)
        .trimStart('\uFEFF','\r','\n',' ','\t')

    private fun htmlStart(text: String,mime: String): Boolean {
        val rest = if (text.startsWith("<!--")) text.substringAfter("-->","").trimStart() else text
        return html.containsMatchIn(rest) || mime in setOf("html","xhtml+xml") && wrapper.containsMatchIn(rest)
    }

    // Only inspect root GET responses. The caller has already checked
    // status and range. A file extension or Content-Type alone is not proof.
    fun inspect(result: Response, prefix: ByteArray, root: HttpUrl, rules: List<SniffRule>,
                allowLink: Boolean): Notice? {
        val last = result.request.url
        if (!Net.publicEndpoint(root) || !Net.publicEndpoint(last)) return null
        val head = content(prefix)
        if (head.isEmpty() || '\u0000' in head) return null
        val json = head.startsWith('{') || head.startsWith('[')
        if (!json && !htmlStart(head,result.body?.contentType()?.subtype.orEmpty())) return null
        val sample = result.peekBody(MAX_PAGE + 1L).bytes()
        val text = content(sample)
        if ('\u0000' in text) return null
        if (access.containsMatchIn(last.encodedPath)) return Notice(MediaDocumentFailure.Kind.LOGIN)
        val fullResponse = when (result.code) {
            200 -> result.header("Content-Range") == null
            206 -> try {
                val slice = CloudByteRange.from(result)
                slice.first == 0L && slice.length == slice.total && slice.total == sample.size.toLong()
            } catch (_: IOException) { false }
            else -> false
        }
        val complete = fullResponse && sample.size <= MAX_PAGE && result.body?.contentLength()?.let {
            it < 0 || it == sample.size.toLong()
        } == true
        if (json) {
            if (!complete) return null
            val body = try {
                val bounded = RepositoryInput.normalizeJson(text)
                if (head.startsWith('[')) { JSONArray(bounded); JSONObject() } else JSONObject(bounded)
            } catch (_: org.json.JSONException) { return null }
            catch (_: UserProblem) { return null }
            val status = listOf("code","status","errno","errorCode").map { body.text(it) }
            val message = listOf("msg","message","error","reason").joinToString(" ") { body.text(it).take(2048) }
            return Notice(when {
                "401" in status || listOf("needLogin","needAuth").any {
                    body.optBoolean(it) || body.text(it) == "1"
                } -> MediaDocumentFailure.Kind.LOGIN
                "403" in status || "451" in status -> MediaDocumentFailure.Kind.RIGHTS
                "404" in status || "410" in status -> MediaDocumentFailure.Kind.EXPIRED
                else -> restriction(message) ?: MediaDocumentFailure.Kind.DATA
            })
        }

        return inspectPage(text,root,last,rules,complete,allowLink)
    }

    /** The UZ bridge may request one complete, static HTML document from its
     * approved origin. No WebView, navigation, response replay or JS execution. */
    internal fun inspectUzPage(result: WebResult, root: HttpUrl, rules: List<SniffRule>): Notice {
        fun blocked(issue: PageIssue) = Notice(MediaDocumentFailure.Kind.PAGE,issue=issue)
        when (result.code) {
            401 -> return blocked(PageIssue.PAGELOGIN)
            403,451 -> return blocked(PageIssue.PAGERIGHTS)
            404,410 -> return blocked(PageIssue.PAGEEXPIRED)
            in 300..399 -> return blocked(PageIssue.PAGEREDIRECT)
            200 -> Unit
            else -> return blocked(PageIssue.PAGEHTTP)
        }
        if (result.url != root.toString() || !Net.publicTarget(root)) return blocked(PageIssue.PAGEADDRESS)
        if (result.headers["Location"] != null || result.headers["Refresh"] != null) return blocked(PageIssue.PAGEREDIRECT)
        if (result.headers["WWW-Authenticate"] != null) return blocked(PageIssue.PAGELOGIN)
        if (result.bytes.size !in 1..MAX_PAGE || result.headers["Content-Range"] != null ||
            result.headers["Content-Disposition"] != null) return blocked(PageIssue.PAGEBODY)
        val lengths = result.headers.values("Content-Length")
        if (lengths.isNotEmpty() && (lengths.singleOrNull()?.toLongOrNull() != result.bytes.size.toLong() ||
            result.headers["Transfer-Encoding"] != null)) return blocked(PageIssue.PAGEBODY)
        if (result.headers.values("Content-Encoding").any { !it.equals("identity",true) }) return blocked(PageIssue.PAGEBODY)
        val types = result.headers.values("Content-Type")
        val type = types.singleOrNull()?.substringBefore(';')?.trim()?.lowercase()
        if (types.isNotEmpty() && type != "text/html" && type != "application/xhtml+xml") return blocked(PageIssue.PAGETYPE)
        val text = content(result.bytes)
        if ('\u0000' in text || !htmlStart(text,type.orEmpty().substringAfter('/'))) return blocked(PageIssue.PAGETYPE)
        return inspectPage(text,root,root,rules,complete=true,allowLink=true,staticSource=true)
    }

    private fun inspectPage(text: String,root: HttpUrl,last: HttpUrl,rules: List<SniffRule>,
                            complete: Boolean,allowLink: Boolean,staticSource: Boolean = false): Notice {
        val page = Jsoup.parse(text)
        if (page.selectFirst("input[type=password],input[autocomplete=one-time-code]") != null)
            return Notice(MediaDocumentFailure.Kind.LOGIN)
        val visible = page.title() + " " + page.body().text()
        restriction(visible)?.let { return Notice(it) }
        fun failed(issue: PageIssue) = Notice(MediaDocumentFailure.Kind.PAGE,issue=if (staticSource) issue else null)
        val origin = root.toString()
        if (!complete || !allowLink || origin.mediaUrl() ||
            root.isHttps && !last.isHttps || access.containsMatchIn(root.encodedPath) ||
            !WebSniffer.shouldSniff(origin,rules)) return failed(PageIssue.PAGEADDRESS)
        val obstacle = page.selectFirst("base[href],form,iframe,meta[http-equiv=refresh]")
        if (obstacle != null) return failed(when (obstacle.normalName()) {
            "form" -> PageIssue.PAGEFORM
            "iframe" -> PageIssue.PAGEFRAME
            "meta" -> PageIssue.PAGEREDIRECT
            else -> PageIssue.PAGEADDRESS
        })
        val players = page.select("video,audio")
        if (players.isEmpty()) return failed(if (staticSource && page.selectFirst("script") != null)
            PageIssue.PAGESCRIPT else PageIssue.PAGENOPLAYER)
        val player = players.singleOrNull() ?: return failed(PageIssue.PAGEPLAYERS)
        val sources = listOf(player) + player.select("source")
        if (staticSource && sources.any { tag ->
            val type = tag.attr("type").substringBefore(';').trim().lowercase()
            type.isNotEmpty() && !type.startsWith("video/") && !type.startsWith("audio/") &&
                type !in setOf("application/x-mpegurl","application/vnd.apple.mpegurl","application/dash+xml")
        }) return failed(PageIssue.PAGEMEDIA)
        val candidates = sources.flatMap { tag ->
            listOf("src","data-src").mapNotNull { key -> tag.attr(key).trim().takeIf { it.isNotBlank() } }
        }.distinct()
        val source = candidates.singleOrNull() ?: return failed(if (candidates.isEmpty())
            PageIssue.PAGENOSOURCE else PageIssue.PAGESOURCES)
        if (source.length > 16384 || source.any(Char::isISOControl) || '\\' in source) return failed(PageIssue.PAGEMEDIA)
        val target = last.resolve(source) ?: return failed(PageIssue.PAGEMEDIA)
        val url = target.toString()
        if (target == last || target == root || last.isHttps && !target.isHttps || target.fragment != null ||
            target.username.isNotEmpty() || target.password.isNotEmpty() || access.containsMatchIn(target.encodedPath) ||
            url.hasSiteMarker() || !url.mediaUrl() || !WebSniffer.publicElement(url,rules)) return failed(PageIssue.PAGEMEDIA)
        return Notice(MediaDocumentFailure.Kind.PAGE,url)
    }
}

/** Keep a candidate in memory on the current attempt only. Verify the
 * original item, site identity and grant again before handing it back. */
internal class DocumentSession private constructor(
    private val item: Playback, private val owner: Catalog, private val site: Site,
    private val revision: Long, private val rules: List<SniffRule>
) {
    private val link = AtomicReference<String?>()

    fun inspect(result: Response, prefix: ByteArray, root: HttpUrl) {
        val allowed = !site.fromPeer && item.headers.keys.none {
            it.lowercase() in setOf("cookie","authorization","x-emby-token","proxy-authorization")
        }
        val notice = MediaDocument.inspect(result,prefix,root,rules,allowed) ?: return
        link.set(notice.target)
        throw MediaDocumentFailure(notice.kind)
    }

    fun takePage(current: Playback): Playback? {
        if (current !== item || revision != owner.playbackRevision || owner.find(site.hash) !== site ||
            !owner.authorized(site)) return null
        val target = link.getAndSet(null) ?: return null
        if (item.streams.any { it.url == target } || target in item.streamHeaders) return null
        val headers = MediaDocument.pageHeaders(item)
        val updated = item.streams.map { choice ->
            if (choice.url == item.episode.url) choice.copy(url=target,index=null) else choice
        }
        val byQuality = if (updated.isEmpty()) emptyMap() else
            item.streamHeaders - item.episode.url + (target to headers)
        return item.copy(stream=target,resolvedIndex=item.index,publicOnly=true,headers=headers,
            streams=updated,streamHeaders=byQuality,manifest=null)
    }

    companion object {
        fun create(item: Playback,owner: Catalog): DocumentSession? {
            if (!MediaDocument.permitsPage(item)) return null
            val site = owner.find(item.film.site) ?: return null
            if (site.bili || !owner.authorized(site) || owner.ownsPlaybackProxy(item.episode.url,site.hash)) return null
            return DocumentSession(item,owner,site,owner.playbackRevision,owner.repositoryFor(site)?.rules.orEmpty())
        }
    }
}
