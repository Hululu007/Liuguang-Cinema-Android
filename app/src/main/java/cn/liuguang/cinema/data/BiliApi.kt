package cn.liuguang.cinema.data

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/** Read only the official API. Repository descriptors and arbitrary redirect
 * destinations must never receive the headers assembled for a local account. */
internal object BiliApi {
    fun official(address: String): Boolean {
        val url = address.takeIf { it.web() }?.toHttpUrlOrNull() ?: return false
        return url.isHttps && url.host == "api.bilibili.com" && url.port == 443 &&
            url.username.isEmpty() && url.password.isEmpty() && url.fragment == null
    }

    suspend fun read(address: String, headers: Map<String, String>, limit: Int = 6 * 1024 * 1024,
                     timeoutSeconds: Long = 23): WebResult {
        require(official(address))
        return checkStatus(Net.exchange(address,headers=headers,limit=limit,publicOnly=true,
            timeoutSeconds=timeoutSeconds,follow=false))
    }

    // A 403 alone can be an entitlement refusal. A site error page or
    // arbitrary JSON from a spider must never launch the official verifier.
    fun checkStatus(result: WebResult): WebResult {
        require(official(result.url))
        if (result.code == 412 || isVerificationPage(result)) throw BiliVerificationNeeded()
        if (result.code in 200..299) return result
        if (result.code in 400..499 && result.bytes.size <= 64 * 1024) {
            val doc = runCatching { JSONObject(result.text()) }.getOrNull()
            if (doc != null && BiliDirectory.requiresVerification(doc)) throw BiliVerificationNeeded()
        }
        throw UserProblem("哔哩哔哩请求未完成（HTTP ${result.code}）")
    }

    // Some official API gateways label the interactive page as JSON. Read a
    // bounded prefix only for markup and never render or follow that response.
    private fun isVerificationPage(result: WebResult): Boolean {
        if (result.code !in 200..299 && result.code !in 400..499) return false
        val bytes = result.bytes
        var start = if (bytes.size >= 3 && bytes[0] == 0xef.toByte() && bytes[1] == 0xbb.toByte() &&
            bytes[2] == 0xbf.toByte()) 3 else 0
        while (start < minOf(bytes.size,1024) && bytes[start].toInt().toChar().isWhitespace()) start++
        if (start >= bytes.size || bytes[start].toInt() != '<'.code) return false
        val page = org.jsoup.Jsoup.parse(String(bytes,start,minOf(bytes.size-start,96*1024),Charsets.UTF_8))
        val title = page.title() + " " + page.selectFirst("h1")?.text().orEmpty()
        return listOf("安全验证","人机验证","访问验证","请完成验证","Security Check","Verify you are human")
            .any { title.contains(it,ignoreCase=true) } ||
            page.selectFirst("#geetest_panel, .geetest_panel, form input[name=v_voucher], form input[name=geetest_validate]") != null
    }

    /** Reuse only a proof for the session the caller has already selected.
     * Never add a second login cookie or join an unverified website session. */
    fun headers(store: Vault, session: String, personal: Boolean): Map<String, String> {
        if (!personal) return BiliClient.browserHeaders
        check(session.length <= 4096 && session.none { it == ';' || it !in '!'..'~' })
        val proof = synchronized(store) {
            if (store.flag("private") || store.string("bili.session") != session)
                throw UserProblem("账号或隐私设置已变化，请重新打开")
            store.biliDirectory.verifiedCredentials(session)
        }
        return when {
            proof != null -> BiliClient.browserHeaders + mapOf("Cookie" to proof.cookie,"User-Agent" to proof.userAgent)
            session.isEmpty() -> BiliClient.browserHeaders
            else -> BiliClient.browserHeaders + ("Cookie" to "SESSDATA=$session")
        }
    }
}
