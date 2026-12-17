package cn.liuguang.cinema.data

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal enum class LoginSite(val provider: Provider?, val clientName: String) {
    ALI(Provider.ALI,"阿里云盘"),
    QUARK(Provider.QUARK,"夸克"),
    UC(Provider.UC,"UC 浏览器"),
    BAIDU(Provider.BAIDU,"百度网盘"),
    BILI(null,"哔哩哔哩");

    val label get() = provider?.label ?: clientName

    fun owns(host: String) = when (this) {
        ALI -> host in setOf("passport.aliyundrive.com","passport.alipan.com","auth.alipan.com","auth.aliyundrive.com","api.alipan.com")
        QUARK -> host in setOf("uop.quark.cn","pan.quark.cn","drive-pc.quark.cn","drive.quark.cn","su.quark.cn","b.quark.cn")
        UC -> host in setOf("api.open.uc.cn","drive.uc.cn","pc-api.uc.cn","su.uc.cn","broccoli.uc.cn")
        BAIDU -> host in setOf("passport.baidu.com","pan.baidu.com","wappass.baidu.com")
        BILI -> host in setOf("passport.bilibili.com","api.bilibili.com","account.bilibili.com")
    }

    companion object {
        fun of(provider: Provider) = entries.single { it.provider == provider }
    }
}

/** No public constructor or string representation containing a one-use login code.
 * Hand-off always uses the same challenge the service is currently polling. */
internal class LoginCode private constructor(val site: LoginSite, val content: String, val png: ByteArray?) {
    companion object {
        fun create(site: LoginSite, value: String, key: String, png: ByteArray? = null): LoginCode {
            val valid = matches(site,value,key)
            if (!valid && (png == null || site != LoginSite.BAIDU)) loginError()
            return LoginCode(site,if (valid) value else "",png)
        }

        internal fun matches(site: LoginSite, value: String, key: String): Boolean {
            if (key.isBlank() || value.length !in 12..1600 || !value.startsWith("https://") ||
                value.any { it !in '!'..'~' || it == '\\' } || '@' in value.substringBefore('?')) return false
            val url = value.toHttpUrlOrNull() ?: return false
            if (!url.isHttps || !Net.publicTarget(url) || url.fragment != null ||
                url.encodedPath.contains('%') || url.querySize != url.queryParameterNames.size) return false
            val params = url.queryParameterNames
            fun has(name: String) = url.queryParameter(name) == key
            return when (site) {
                LoginSite.ALI -> url.host in setOf("passport.aliyundrive.com","passport.alipan.com") && url.encodedPath == "/qrcodeCheck.htm" &&
                    has("lgToken") && params.all { it in setOf("lgToken","_from","appName","fromSite","bizParams","lang","isMobile","returnUrl") }
                LoginSite.QUARK -> (
                    (url.host == "su.quark.cn" && url.encodedPath == "/4_eMHBJ") ||
                    (url.host == "b.quark.cn" && url.encodedPath.startsWith("/apps/") && url.encodedPath.contains("/routes/"))
                ) && has("token") && url.queryParameter("client_id") in setOf("386","532") &&
                    params.all { it in setOf("uc_param_str","token","client_id","uc_biz_str") }
                LoginSite.UC -> (
                    (url.host == "su.uc.cn" && url.encodedPath == "/1_n0ZCv") ||
                    (url.host == "broccoli.uc.cn" && url.encodedPath.startsWith("/apps/") && url.encodedPath.contains("/routes/"))
                ) && has("token") && url.queryParameter("client_id") == "381" &&
                    params.all { it in setOf("uc_param_str","token","client_id","uc_biz_str") }
                LoginSite.BAIDU -> url.host in setOf("wappass.baidu.com","passport.baidu.com") &&
                    url.encodedPath in setOf("/wp/","/wp","/v2/","/v2/api/qrlogin") && has("sign") &&
                    params.all { it in setOf("qrlogin","t","error","sign","cmd","lp","tpl","adapter","local","qrloginfrom","gid","apiver","u","v","from") }
                LoginSite.BILI -> url.host in setOf("account.bilibili.com","passport.bilibili.com") &&
                    url.encodedPath in setOf("/h5/account-h5/auth/scan-web","/h5-app/passport/login/scan") &&
                    has("qrcode_key") && params.all { it in setOf("navhide","qrcode_key","from","callback","spm_id_from","source") } &&
                    url.queryParameter("callback").orEmpty().let { cb -> cb.isEmpty() || cb == "close" ||
                        cb.toHttpUrlOrNull()?.let { it.host.domain("bilibili.com") && it.isHttps && Net.publicTarget(it) } == true }
            }
        }
    }
}

internal sealed interface LoginStep {
    data object Waiting : LoginStep
    data object Scanned : LoginStep
    class Drive(val account: Account) : LoginStep
    class Bili(val profile: BiliClient.Profile, val session: String) : LoginStep
}
internal fun codeExpired(): Nothing = throw UserProblem("二维码已失效，请刷新")
