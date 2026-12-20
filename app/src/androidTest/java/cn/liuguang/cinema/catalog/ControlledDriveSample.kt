package cn.liuguang.cinema.catalog

import cn.liuguang.cinema.data.*
import com.github.catvod.spider.PersonalMedia
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject

/** Never walk personal directories. A per-run sample uses account search or
 * the explicitly selected root, never the generic discovery mode. */
internal object ControlledDriveSample {
    // The host constructs a list/search or single-file request from its existing
    // provider adapters. No redirects, refresh calls, writes or cookie updates.
    suspend fun exchange(login: LoginSite, url: String, body: ByteArray?, active: () -> Boolean,
                         readSecret: () -> String, status: (Int) -> Unit, selected: SiteCookiePolicy.Target? = null): WebResult {
        val provider = requireNotNull(login.provider)
        currentCoroutineContext().ensureActive()
        check(active())
        val address = url.toHttpUrl()
        check(address.isHttps && address.port == 443 && address.fragment == null &&
            address.username.isEmpty() && address.password.isEmpty())
        val endpoint = address.host + address.encodedPath
        check(when (login) {
            LoginSite.ALI -> body != null && endpoint in setOf(
                "api.alipan.com/adrive/v3/file/list","api.alipan.com/adrive/v3/file/search",
                "api.alipan.com/v2/user/get","openapi.alipan.com/adrive/v1.0/user/getDriveInfo",
                "api.alipan.com/v2/drive/list_my_drives",
                "api.alipan.com/v2/file/get_download_url","openapi.alipan.com/adrive/v1.0/openFile/list",
                "openapi.alipan.com/adrive/v1.0/openFile/search","openapi.alipan.com/adrive/v1.0/openFile/getDownloadUrl")
            LoginSite.BAIDU -> body == null && endpoint in setOf(
                "pan.baidu.com/api/list","pan.baidu.com/api/search","pan.baidu.com/api/filemetas")
            LoginSite.UC, LoginSite.QUARK -> {
                val host = if (login == LoginSite.UC) "pc-api.uc.cn" else "drive-pc.quark.cn"
                address.host == host && if (body == null) address.encodedPath in setOf(
                    "/1/clouddrive/file/sort","/1/clouddrive/file/search")
                else address.encodedPath == "/1/clouddrive/file/download"
            }
            else -> false
        })
        val media = address.encodedPath.substringAfterLast('/') in setOf("filemetas","download","get_download_url","getDownloadUrl")
        if (media) {
            check(selected != null && selected.playback && selected.url == url && selected.body.contentEquals(body))
        }
        val secret = readSecret()
        check(secret.isNotBlank() && !secret.hasSiteMarker())
        val headers = if (login == LoginSite.ALI) mapOf("Authorization" to "Bearer $secret",
            "Referer" to provider.web,"Origin" to provider.web.trimEnd('/'))
        else Servers.mappedHeaders(Account(provider,"",secret=secret))
        status(0)
        val result = Net.exchange(url,if (body == null) "GET" else "POST",
            if (body == null) headers else headers + ("Content-Type" to "application/json"),
            body,limit=2*1024*1024,publicOnly=true,follow=false,singleAttempt=true)
        status(result.code)
        currentCoroutineContext().ensureActive()
        check(active() && result.url == url && result.code in 200..299)
        return result
    }

    private const val MAX_BYTES = 268_435_456L
    private const val MAX_PAGES = 4
    private val runId = Regex("[a-f0-9]{12}")
    class Exact private constructor(val filename: String,val bytes: Long?) {
        companion object {
            fun from(id: String,bytes: String? = null): Exact {
                require(id.matches(runId)) { "Invalid QA sample selector" }
                val size = if (bytes == null) null else {
                    require(bytes.matches(Regex("[1-9][0-9]{0,8}"))) { "Invalid QA sample size" }
                    bytes.toLong().also { require(it in 1..MAX_BYTES) { "Invalid QA sample size" } }
                }
                return Exact("Liuguang-QA-video-$id.mp4",size)
            }
        }
    }
    class Match(val file: String? = null,val issue: String = "",val bytes: Long = 0L)
    private class Incomplete : Exception()

    enum class Path { ALL, HOST, SHARED, LINKED }
    fun path(raw: String?, provider: Provider, exact: Exact?): Path {
        val chosen = Path.entries.singleOrNull { it.name == (raw ?: "ALL") } ?: error("Invalid QA path")
        require(chosen != Path.LINKED || provider.browser) { "Unsupported delegated service" }
        require(exact?.bytes != null || exact == null && chosen == Path.ALL) { "Exact sample and size required" }
        return chosen
    }

    /** Only report state categories. No profile, service message, account or file data. */
    fun issue(doc: JSONObject, aliIdentity: Boolean = false): String? {
        for (row in listOfNotNull(doc,doc.optJSONObject("data"))) {
            val codes = listOf("errno","code","errorCode","error_code","status").map { row.text(it).lowercase() }
            fun enabled(vararg keys: String) = keys.any { row.text(it).lowercase() in setOf("1","true") }
            if (enabled("needPay","need_pay")) return "payment-required"
            if (codes.any { it in setOf("401","accesstokenexpired","accesstokeninvalid","invalidaccesstoken") } ||
                enabled("needLogin","need_login")) return "session-required"
            if (codes.any { it == "429" }) return "rate-limited"
            val accepted = if (aliIdentity) DrivePlayerReply.aliIdentity(row) else DrivePlayerReply.successful(row)
            if (!accepted || enabled("need_auth") || row.text("error_code") !in setOf("","0"))
                return "provider-denied"
        }
        return null
    }
    private val name = Regex(
        """(?i)(?:(?:liuguang|流光影院)[ _.-]*)?(?:qa[ _.-]*video|sample(?:[ _.-]*video)?|test(?:[ _.-]*video)?|测试(?:视频|片)|样片|演示视频|big[ _.-]*buck[ _.-]*bunny|sintel|tears[ _.-]*of[ _.-]*steel)(?:[ _.-]*(?:[0-9]{1,4}p?|[248]k|h26[45]|av1|vp9)){0,3}\.(?:mp4|m4v|webm|mkv|mov)"""
    )
    fun eligible(provider: Provider, row: RemoteFile, exact: Exact? = null): Boolean {
        if (row.directory || row.audio || row.size !in 1L..MAX_BYTES || row.name.length !in 5..96) return false
        if (exact == null) {
            if (!row.name.matches(name)) return false
        } else if (row.name != exact.filename || exact.bytes != null && row.size != exact.bytes) return false
        return when (provider) {
            Provider.BAIDU -> row.id.matches(Regex("[1-9][0-9]{0,23}"))
            Provider.QUARK, Provider.UC, Provider.ALI -> row.id.matches(Regex("[a-zA-Z0-9_-]{1,160}"))
            else -> false
        }
    }

    /** Folder adapters trim user-facing labels. Check the underlying exact
     * name and identifier as well. A duplicate or unfinished page invalidates
     * the complete selection, including an otherwise good first match. */
    suspend fun findExact(owner: Account, exact: Exact, root: Boolean = false, page: (Int) -> Unit = {},
                          space: (Int,String) -> Unit = { _,_ -> },
                          read: suspend (String,JSONObject?) -> JSONObject): Match {
        require(exact.bytes != null) { "Lookup requires the expected QA sample size" }
        val drives = if (owner.type == Provider.ALI) AliSpaces.ids(owner) else listOf("")
        var match: Match? = null
        var populated = false
        for ((index,drive) in drives.withIndex()) {
            space(index+1,"reading")
            val result = try { findInSpace(owner,drive,exact,root,page,read) }
                catch (_: Incomplete) { Match(issue="exact-incomplete") }
            space(index+1,result.issue.ifEmpty { "exact-match" })
            if (result.file != null) {
                if (match != null) return Match(issue="exact-ambiguous")
                match = result
            } else when (result.issue) {
                "exact-empty" -> Unit
                "exact-not-found" -> populated = true
                else -> return result
            }
        }
        return match ?: Match(issue=if (populated) "exact-not-found" else "exact-empty")
    }

    private suspend fun findInSpace(owner: Account,drive: String,exact: Exact,root: Boolean,page: (Int) -> Unit,
                                    read: suspend (String,JSONObject?) -> JSONObject): Match {
        val path = if (owner.type == Provider.ALI) AliSpaces.root(owner,drive) else ""
        var marker = ""
        var selected: RemoteFile? = null
        var nonempty = false
        val seen = hashSetOf<String>()
        val (names,idKey) = when (owner.type) {
            Provider.ALI -> listOf("name","file_name","fileName") to "file_id"
            Provider.BAIDU -> listOf("server_filename") to "fs_id"
            Provider.QUARK,Provider.UC -> listOf("file_name") to "fid"
            else -> error("Unsupported QA service")
        }
        val seenTokens = hashSetOf<String>()
        var observed = 0
        repeat(MAX_PAGES) { index ->
            if (!seen.add(marker)) return Match(issue="exact-incomplete")
            page(index+1)
            var originals = emptyList<JSONObject>()
            var continuation: String? = null
            val result = Servers.driveFolder(owner,path=path,term=if (root) "" else exact.filename,marker=marker) { url,body ->
                val doc = read(url,body)
                check(issue(doc) == null)
                check(when (owner.type) {
                    Provider.BAIDU -> doc.text("errno") == "0"
                    Provider.QUARK,Provider.UC -> doc.text("code") == "0"
                    else -> true
                })
                val raw = when (owner.type) {
                    Provider.ALI -> doc.optJSONArray("items") ?: doc.optJSONObject("data")?.optJSONArray("items")
                    Provider.BAIDU -> doc.optJSONArray("list")
                    else -> doc.optJSONObject("data")?.optJSONArray("list")
                } ?: error("Missing drive result list")
                originals = raw.objects()
                check(originals.size == raw.length())
                nonempty = nonempty || raw.length() > 0
                observed += raw.length()
                if (owner.type == Provider.ALI) {
                    val layers = AliSpaces.envelope(doc)
                    val token = AliSpaces.value(layers,"next_marker","nextMarker",identifier=false)
                    if (token.isNotEmpty() && !seenTokens.add(token)) throw Incomplete()
                    if (token.isEmpty() && layers.any { row ->
                            listOf("has_more","hasMore").any { row.text(it).lowercase() in setOf("true","1") }
                        }) throw Incomplete()
                } else {
                    continuation = try { Servers.numberedDrivePage(doc,index+1,raw.length(),checkedRows=observed) }
                        catch (_: UserProblem) { throw Incomplete() }
                }
                doc
            }
            if (originals.size != result.items.size) return Match(issue="exact-incomplete")
            for ((position,row) in result.items.withIndex()) {
                val raw = originals[position]
                if (names.none { raw.opt(it) == exact.filename }) continue
                if (names.any { raw.has(it) && raw.opt(it) != exact.filename }) return Match(issue="exact-metadata")
                if (selected != null) return Match(issue="exact-ambiguous")
                if (row.size != exact.bytes || raw.opt("size")?.toString() != exact.bytes.toString())
                    return Match(issue="exact-size")
                if (owner.type == Provider.ALI && raw.has("type") && raw.opt("type") != "file" ||
                    owner.type == Provider.BAIDU && raw.has("isdir") && raw.text("isdir") !in setOf("0","false"))
                    return Match(issue="exact-metadata")
                if (owner.type == Provider.ALI) {
                    val ref = AliSpaces.file(owner,row.id)
                    val keys = listOf(idKey,"fileId").filter { !raw.isNull(it) }
                    if (ref.driveId != drive || keys.isEmpty() || keys.any { raw.opt(it)?.toString() != ref.fileId } ||
                        !eligible(owner.type,row.copy(id=ref.fileId),exact)) return Match(issue="exact-metadata")
                } else if (raw.opt(idKey)?.toString() != row.id || !eligible(owner.type,row,exact))
                    return Match(issue="exact-metadata")
                selected = row
            }
            if (continuation != null && continuation != result.next) return Match(issue="exact-incomplete")
            if (result.next.isEmpty()) {
                val verified = selected ?: return Match(issue=if (nonempty) "exact-not-found" else "exact-empty")
                return Match(file=verified.id,bytes=verified.size)
            }
            marker = result.next
        }
        return Match(issue="exact-incomplete")
    }

    suspend fun find(owner: Account, spider: PersonalMedia, rootRead: () -> Unit): String? {
        for (term in listOf("","测试视频","样片","sample","test","Big Buck Bunny")) {
            val folder = Servers.driveFolder(owner,term=term) { url,body ->
                val response = spider.exchange(url,body?.toString()?.toByteArray())
                JSONObject(response.text()).also { check(DrivePlayerReply.successful(it)) }
            }
            if (term.isEmpty()) rootRead()
            val file = folder.items.filter { eligible(owner.type,it) }.minByOrNull { it.size }?.id
            if (file != null) return file
            if (term.isEmpty() && folder.items.isEmpty() && folder.next.isEmpty()) break
        }
        return null
    }

    fun target(owner: Account, file: String): SiteCookiePolicy.Target {
        val login = LoginSite.of(owner.type)
        return when (login) {
            LoginSite.ALI -> {
                val ref = AliSpaces.file(owner,file)
                val body = JSONObject().put("drive_id",ref.driveId).put("file_id",ref.fileId).put("expire_sec",900)
                SiteCookiePolicy.Target(AliSession.url(owner,"getDownloadUrl"),body.toString().toByteArray(),true)
            }
            LoginSite.BAIDU -> requireNotNull(SiteCookiePolicy.target(login,"GET",
                urlParams("https://pan.baidu.com/api/filemetas","fsids" to "[$file]"),null,true,file))
            LoginSite.UC, LoginSite.QUARK -> {
                val host = if (login == LoginSite.UC) "pc-api.uc.cn" else "drive-pc.quark.cn"
                val body = JSONObject().put("fids",JSONArray().put(file)).toString().toByteArray()
                requireNotNull(SiteCookiePolicy.target(login,"POST","https://$host/1/clouddrive/file/download",body,true,file))
            }
            else -> error("Unsupported service")
        }
    }
}
