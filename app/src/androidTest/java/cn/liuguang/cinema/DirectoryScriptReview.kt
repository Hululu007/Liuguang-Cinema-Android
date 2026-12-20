package cn.liuguang.cinema

import android.content.Context
import android.os.Build
import android.os.Bundle
import cn.liuguang.cinema.catalog.ScriptBundle
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import java.io.File

/** An opt-in, two-pass inspection of UZ entries on the disposable account-free AVD.
 * A descriptor and the exact original bytes are pinned together. Capability hints
 * are descriptive only. Neither inspection nor an unreviewed update may run JS. */
internal class DirectoryScriptReview private constructor(private val pins: Set<String>) {
    val inspectOnly get() = pins.isEmpty()

    suspend fun allow(catalog: Catalog, site: Site, scratch: File, report: (String) -> Unit): Boolean {
        val source = requireNotNull(site.scriptSource).also { require(it.uz && !site.fromPeer) }
        return try {
            withTimeout(45_000L) {
                val sha = catalog.review(site)
                check(pinPattern.matches(sha))
                val file = File(scratch,"directories/$sha")
                check(file.length() in 8L..ScriptBundle.LIMIT.toLong())
                val bytes = file.readBytes()
                check(bytes.sha256() == sha)
                val bundle = ScriptBundle.restore(source,bytes)
                val receipt = "review.uz.1\n${site.hash}\n$sha".sha256()
                val methods = functions.joinToString("") { if (it.containsMatchIn(bundle.entry)) "1" else "0" }
                val features = hints.joinToString("") { if (it.containsMatchIn(bundle.entry)) "1" else "0" }
                val shape = operators.joinToString("") { if (it.containsMatchIn(bundle.entry)) "1" else "0" }
                report("receipt=$receipt bytes=${bytes.size} methods=$methods features=$features shape=$shape")
                if (receipt !in pins) return@withTimeout false
                // Only pinned entries get these bounded hints. Never emit a dynamic key or a value.
                methodShape(bundle.entry, 5, lookups)?.let { report("detailShape=$it") }
                playerShape(bundle.entry)?.let { report("playerShape=$it") }
                // Production verifier and public-network V8 sandbox still apply.
                catalog.trust(site,sha)
                check(catalog.authorized(site))
                true
            }
        } catch (_: TimeoutCancellationException) {
            report("inspection=timeout")
            false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val reason = when {
                e is java.net.UnknownHostException -> if (e.message.orEmpty().let {
                    "非公网" in it || "仅支持公网" in it
                }) "nonpublic" else "dns"
                e is javax.net.ssl.SSLException -> "tls"
                e is java.io.InterruptedIOException -> "timeout"
                e is java.net.ConnectException -> "connect"
                e is java.io.IOException -> "network"
                e !is UserProblem -> "failed"
                "验证、加密" in e.message.orEmpty() -> "protected"
                "登录" in e.message.orEmpty() -> "auth"
                "移除" in e.message.orEmpty() -> "removed"
                "频繁" in e.message.orEmpty() -> "throttled"
                "跳转" in e.message.orEmpty() -> "redirect"
                "公开服务" in e.message.orEmpty() -> "nonpublic"
                "已停用" in e.message.orEmpty() -> "disabled"
                "公开主页" in e.message.orEmpty() -> "home"
                "目录实例" in e.message.orEmpty() -> "instance"
                "开发区段" in e.message.orEmpty() -> "section"
                "目录接口" in e.message.orEmpty() -> "interface"
                "请求" in e.message.orEmpty() || "网络" in e.message.orEmpty() -> "network"
                else -> "unsupported"
            }
            report("inspection=$reason")
            false
        }
    }

    companion object {
        private val pinPattern = Regex("[a-f0-9]{64}")
        private val functions = listOf("getClassList","getSubclassList","getVideoList","getSubclassVideoList",
            "searchVideo","getVideoDetail","getVideoPlayUrl").map { Regex("""\b$it\s*(?:\(|:|=)""") }
        // Stable, closed vocabulary only. No source text, identifiers or argument values leave the AVD.
        private val operators = listOf(
            "getEnv|setEnv","uzTag","goSearch","panUrls","cheerio","CryptoJS","load|parseHTML",
            "map","get|toArray","parent|parents","next|prev","children|siblings","find|filter",
            "querySelector|querySelectorAll","ajax|post","headers","dataType|responseType","sniffer|sniff",
            "verifyCode|captcha","JSON","axios","getClassList|classList","searchVideo|videoSearch","getVideoPlayUrl|playUrl"
        ).map { Regex("""\b(?:$it)\b""", RegexOption.IGNORE_CASE) }
        private val lookups = listOf(
            """\]\s*\.\s*(?:attribs|attrs|attributes)\b""","""\.get\s*\(""","""\.attr\s*\(""",
            """\.prop\s*\(""","""\.data\s*\(""","""\.querySelector(?:All)?\s*\(""","""\.getAttribute\s*\(""",
            """\.data\b""","""\.children\s*\[""","""\.contents\s*\(""","""\.childNodes\b""",
            """\.attribs\b""","""\.attrs\b""","""\.attributes\b""","""\.href\b""","""\.src\b"""
        ).map { Regex(it) }
        private val playerKeys = listOf(
            "sniffer", "isSniffer", "timeout|timeoutMs", "ua|snifferUA|userAgent|user-agent",
            "headers?|referer|referrer", "script|js|inject|injectedJavaScript", "regex|regExp|exclude|match",
            "domain|host|origin|platformUrl", "cookie|authorization|token", "audioUrl", "urls", "priority",
            "name|label|quality|title", "danMu|subtitle|subtitleUrl", "show|isShow|showWebView|visible", "retry|retries|delay"
        ).map { Regex("""\b(?:$it)\b""", RegexOption.IGNORE_CASE) }

        internal fun playerShape(entry: String) = methodShape(entry, 6, playerKeys)

        private fun methodShape(entry: String, index: Int, keys: List<Regex>): String? {
            val start = functions[index].find(entry)?.range?.first ?: return null
            val end = functions.mapNotNull { it.find(entry, start + 1)?.range?.first }.minOrNull() ?: entry.length
            val section = entry.substring(start, minOf(end, start + 48 * 1024))
            return keys.joinToString("") { if (it.containsMatchIn(section)) "1" else "0" }
        }
        private val hints = listOf(
            """\b(?:req|request|fetch)\s*\(""",
            """\b(?:getEnv|setEnv|uzTag|password|authorization|token)\b""",
            """\b(?:cookie|setCookie|getCookie|set-cookie)\b""",
            """\b(?:eval|Function|import|require)\s*\(""",
            """\b(?:document|window|localStorage|sessionStorage|XMLHttpRequest|WebSocket)\b""",
            """\b(?:android|bridge|sendMessage|java|webview|openUrl|openApp)\b""",
            """\b(?:delete|patch|put|upload|saveFile|writeFile)\b""",
            """\b(?:CryptoJS|cheerio|Crypto|base64Decode|md5)\b"""
        ).map { Regex(it,RegexOption.IGNORE_CASE) }

        fun open(app: Context, args: Bundle): DirectoryScriptReview? {
            val mode = args.getString("scriptReview")
            val encoded = args.getString("scriptPins")
            if (mode == null && encoded == null) return null
            check(BuildConfig.DEBUG && Build.HARDWARE == "ranchu" && Build.FINGERPRINT.contains("sdk") &&
                app.packageName == "cn.liuguang.cinema.sitelinkqa.debug" && args.getString("repo") != null &&
                args.getString("liveService") == null && args.getString("componentSha") == null &&
                args.getString("captureComponent") == null && args.getString("window") == null &&
                args.getString("diagnose") == null && args.getString("profile") == null)
            val stored = Vault(app)
            check(stored.array("repos").length() == 0 && Account.read(stored).isEmpty() &&
                !stored.flag("link.enabled") && stored.string("bili.session").isBlank())
            if (mode == "inspect") {
                require(encoded == null && args.getString("decode") == null)
                return DirectoryScriptReview(emptySet())
            }
            require(mode == "verified" && encoded != null && encoded.length <= 65 * 96)
            val pins = encoded.split(',')
            require(pins.size in 1..96 && pins.all(pinPattern::matches) && pins.distinct().size == pins.size)
            return DirectoryScriptReview(pins.toSet())
        }
    }
}
