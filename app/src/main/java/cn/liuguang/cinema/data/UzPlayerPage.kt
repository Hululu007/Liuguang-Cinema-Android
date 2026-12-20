package cn.liuguang.cinema.data

import cn.liuguang.cinema.BuildConfig
import cn.liuguang.cinema.catalog.ScriptReply
import cn.liuguang.cinema.catalog.WebSniffer
import cn.liuguang.cinema.player.MediaDocument
import cn.liuguang.cinema.player.MediaDocument.PageIssue
import cn.liuguang.cinema.player.MediaDocumentFailure
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/** One host-owned capability for the currently approved player call. Neither
 * the scope, the digest nor the page response is visible to the script. */
internal class UzPlayerPage(
    private val owner: Site,
    private val rules: List<SniffRule>,
    private val current: () -> Boolean,
    private val read: suspend (Page) -> WebResult = { page ->
        Net.exchange(page.address,headers=page.headers,
            limit=MediaDocument.MAX_PAGE,publicOnly=true,timeoutSeconds=7,follow=false,singleAttempt=true)
    }
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<UzPlayerPage> {
        const val BROWSER_NOTICE = "此播放页指定的浏览器标识不受支持，请切换线路"
        // Entire identifier must match. No arbitrary platform comment, build
        // identifier, extra product, domain, credentials or encoded text.
        private const val VERSION = """[0-9]{1,3}(?:\.[0-9]{1,5}){1,3}"""
        private const val DESKTOP = """Windows NT [0-9]{1,2}\.[0-9](?:; Win64; x64|; WOW64)?|X11; (?:Ubuntu; )?Linux x86_64|Macintosh; Intel Mac OS X [0-9]{1,2}(?:[_.][0-9]{1,2}){1,2}"""
        private const val ANDROID = """Linux; Android [0-9]{1,2}(?:\.[0-9]{1,2}){0,2}(?:; (?:K|Pixel [0-9]{1,2}(?:a| Pro| XL)?|SM-[A-Z][0-9]{3}[A-Z]{0,2}))?"""
        private const val IOS = """(?:iPhone; CPU iPhone|iPad; CPU) OS [0-9]{1,2}(?:_[0-9]{1,2}){1,2} like Mac OS X"""
        private val browser = Regex(
            """Mozilla/5\.0 (?:\((?:$DESKTOP|$ANDROID)\) AppleWebKit/537\.36(?: \(KHTML, like Gecko\))? Chrome/$VERSION(?: Mobile)? Safari/537\.36(?: (?:Edg|EdgA|OPR)/$VERSION)?""" +
                """|\((?:$IOS|$DESKTOP)\) AppleWebKit/605\.1\.15 \(KHTML, like Gecko\) (?:Version|CriOS|FxiOS)/$VERSION(?: Mobile/[0-9]{1,2}[A-Z][0-9]{1,3})? Safari/(?:604\.1|605\.1\.15)""" +
                """|\((?:$DESKTOP|Android [0-9]{1,2}; Mobile); rv:$VERSION\) Gecko/[0-9]{1,8}(?:\.[0-9]{1,2})? Firefox/$VERSION)"""
        )
    }
    class Page(val address: String, agent: String?) {
        val headers = buildMap {
            put("Accept","text/html, application/xhtml+xml")
            if (agent != null) put("User-Agent",agent)
        }
    }
    class Failure(message: String) : UserProblem(message) {
        constructor(issue: PageIssue = PageIssue.PAGEADDRESS, status: Int = 0,
                    debug: Boolean = BuildConfig.DEBUG) : this(
            if (debug) "UZD ${issue.name} H${status.takeIf { it in 100..599 } ?: 0} ${issue.notice}"
            else issue.notice)
    }
    private val used = AtomicBoolean()

    fun accepts(site: Site, home: String): Boolean {
        if (site !== owner || site.fromPeer || site.headers.isNotEmpty() || site.playUrl.isNotBlank()) return false
        val source = site.scriptSource?.uzVideo ?: return false
        // home comes from the checked bundle, not a runtime appConfig or a result field.
        return (source.home.isEmpty() || source.home == home) && UzVideoSource.publicHome(home) &&
            Net.isPublicWeb(home) && current()
    }

    private fun address(raw: String, origin: HttpUrl, status: Int = 0): HttpUrl {
        if (raw.length !in 8..8192 || raw.any(Char::isISOControl) || '\\' in raw ||
            ScriptReply.credential.containsMatchIn(raw)) throw Failure(PageIssue.PAGEADDRESS,status)
        val url = raw.toHttpUrlOrNull() ?: throw Failure(PageIssue.PAGEADDRESS,status)
        if (url.scheme != origin.scheme || url.host != origin.host || url.port != origin.port)
            throw Failure(PageIssue.PAGEORIGIN,status)
        if (!WebSniffer.permittedFrame(origin,raw,rules,publicOnly=true) || url.fragment != null ||
            !Net.publicTarget(url) || CloudShare.parse(raw) != null || BiliWebPage.parse(raw) != null)
            throw Failure(PageIssue.PAGEADDRESS,status)
        return url
    }

    suspend fun resolve(site: Site, home: String, result: String): String {
        if (!result.contains("uzStaticPage")) return result
        val doc = try { JSONObject(result) } catch (_: Exception) { throw Failure() }
        if (!doc.has("uzStaticPage")) return result
        currentCoroutineContext().ensureActive()
        if (!accepts(site,home) || !used.compareAndSet(false,true)) throw Failure(PageIssue.PAGESCOPE)
        if (doc.length() != 1) throw Failure()
        val requested = doc.opt("uzStaticPage")
        val raw: String
        val agent: String?
        when (requested) {
            is String -> {
                raw = requested
                agent = null
            }
            is JSONObject -> {
                if (requested.length() != 2) throw Failure()
                raw = requested.opt("url") as? String ?: throw Failure()
                agent = requested.opt("ua") as? String ?: throw Failure()
                if (agent.length !in 48..256 || agent.any { it !in ' '..'~' } ||
                    ScriptReply.credential.containsMatchIn(agent) || !browser.matches(agent))
                    throw Failure(if (BuildConfig.DEBUG) "UZD SNIFFUA H0 $BROWSER_NOTICE" else BROWSER_NOTICE)
            }
            else -> throw Failure()
        }
        try {
            val origin = home.toHttpUrlOrNull() ?: throw Failure()
            val page = address(raw,origin)
            if (raw.mediaUrl() || !WebSniffer.shouldSniff(page.toString(),rules)) throw Failure()
            currentCoroutineContext().ensureActive()
            if (!current()) throw Failure(PageIssue.PAGESCOPE)
            val response = read(Page(page.toString(),agent))
            currentCoroutineContext().ensureActive()
            if (!current()) throw Failure(PageIssue.PAGESCOPE,response.code)
            val notice = MediaDocument.inspectUzPage(response,page,rules)
            if (notice.target == null) {
                val reason = notice.issue ?: when (notice.kind) {
                    MediaDocumentFailure.Kind.LOGIN -> PageIssue.PAGELOGIN
                    MediaDocumentFailure.Kind.RIGHTS -> PageIssue.PAGERIGHTS
                    MediaDocumentFailure.Kind.EXPIRED -> PageIssue.PAGEEXPIRED
                    else -> PageIssue.PAGETYPE
                }
                throw Failure(reason,response.code)
            }
            val target = address(notice.target,origin,response.code)
            currentCoroutineContext().ensureActive()
            if (!current()) throw Failure(PageIssue.PAGESCOPE,response.code)
            return JSONObject().put("parse",0).put("url",target.toString()).toString()
        } catch (e: CancellationException) { throw e }
        catch (e: Failure) { throw e }
        catch (_: Exception) { throw Failure(PageIssue.PAGEFETCH) }
    }
}
