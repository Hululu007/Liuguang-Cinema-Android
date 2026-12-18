package cn.liuguang.cinema.data

import java.util.UUID
import java.util.Base64
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/** One instance per code. No credentials are written by the network layer. */
internal class LoginSession(
    val site: LoginSite,
    transport: LoginTransport = officialLogin,
    private val clock: () -> Long = System::currentTimeMillis,
    private val readPng: (ByteArray) -> String = { QrReader.loginPng(it) }
) {
    private val http = LoginHttp(site,transport)
    private var opened = false
    private var consumed = false
    private var expires = 0L
    private var key = ""
    private val aliFields = mutableMapOf<String,String>()
    private val biliRoot = "https://passport.bilibili.com/x/passport-login/web/qrcode/"
    private val baidu = "https://passport.baidu.com/"
    private val bili = "https://www.bilibili.com/"
    private var aliRoot = "https://passport.alipan.com/newlogin/qrcode/"
    private val aliFallback = "https://passport.aliyundrive.com/newlogin/qrcode/"
    private var quarkClientId = "386"
    private val uc get() = site == LoginSite.UC

    private var ucUseGet = false

    private suspend fun ticketRequest(action: String, token: String? = null, clientId: String = if (uc) "381" else quarkClientId): JSONObject {
        val fields = mutableMapOf("client_id" to clientId,"v" to "1.2",
            "request_id" to if (uc) clock().toString() else UUID.randomUUID().toString())
        if (token != null) fields["token"] = token
        if (!uc) return http.json(urlParams("https://uop.quark.cn/cas/ajax/$action",*fields.toList().toTypedArray()))
        val endpoint = "https://api.open.uc.cn/cas/ajax/$action"
        if (ucUseGet) return http.json(urlParams(endpoint, *fields.toList().toTypedArray()), referer = "https://broccoli.uc.cn/")
        return try {
            http.json(endpoint, loginForm(fields), "https://broccoli.uc.cn/")
        } catch (e: java.io.IOException) {
            currentCoroutineContext().ensureActive()
            ucUseGet = true
            http.json(urlParams(endpoint, *fields.toList().toTypedArray()), referer = "https://broccoli.uc.cn/")
        }
    }

    private fun JSONObject.members() = optJSONObject("data")?.optJSONObject("members")
    private fun JSONObject.aliData() = optJSONObject("content")?.optJSONObject("data") ?: loginError()
    private fun JSONObject.biliData() = optJSONObject("data")?.takeIf { optInt("code",-1) == 0 } ?: loginError()

    suspend fun start(): LoginCode {
        check(!opened)
        opened = true
        var lastIo: java.io.IOException? = null
        for (attempt in 0..1) {
            try {
                val code = startOnce()
                currentCoroutineContext().ensureActive()
                expires = clock() + 180_000
                return code
            } catch (e: java.io.IOException) {
                currentCoroutineContext().ensureActive()
                lastIo = e
                if (attempt == 0) delay(320)
            }
        }
        throw lastIo ?: UserProblem("连接登录服务失败，请检查网络后重试")
    }

    private suspend fun startOnce(): LoginCode {
        val code = when (site) {
            LoginSite.BILI -> {
                val data = http.json(biliRoot + "generate",referer=bili).biliData()
                key = data.requireLogin("qrcode_key",256)
                LoginCode.create(site,data.requireLogin("url"),key)
            }
            LoginSite.QUARK,LoginSite.UC -> {
                var doc = ticketRequest("getTokenForQrcodeLogin")
                if (!uc && (doc.text("status") != "2000000" || doc.members()?.text("token").isNullOrBlank())) {
                    quarkClientId = "532"
                    doc = ticketRequest("getTokenForQrcodeLogin", clientId = quarkClientId)
                }
                if (doc.text("status") != "2000000") loginError()
                key = doc.members()?.requireLogin("token") ?: loginError()
                val url = if (uc) urlParams("https://su.uc.cn/1_n0ZCv",
                    "uc_param_str" to "dsdnfrpfbivesscpgimibtbmnijblauputogpintnwktprchmt",
                    "token" to key,"client_id" to "381","uc_biz_str" to "S:custom|C:titlebar_fix")
                else urlParams("https://su.quark.cn/4_eMHBJ","uc_param_str" to "","token" to key,"client_id" to quarkClientId)
                LoginCode.create(site,url,key)
            }
            LoginSite.ALI -> {
                val query = "generate.do?appName=aliyun_drive&fromSite=52&appEntrance=web&isMobile=false&lang=zh_CN&returnUrl=&bizParams=&_bx-v=2.2.3"
                val data = try {
                    http.json(aliRoot + query).aliData()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    aliRoot = aliFallback
                    http.json(aliRoot + query).aliData()
                }
                val address = data.requireLogin("codeContent")
                key = address.toHttpUrlOrNull()?.queryParameter("lgToken") ?: loginError()
                aliFields.putAll(mapOf("t" to data.requireLogin("t"),"ck" to data.requireLogin("ck"),
                    "appName" to "aliyun_drive","appEntrance" to "web","isMobile" to "false","lang" to "zh_CN",
                    "returnUrl" to "","fromSite" to "52","bizParams" to "","navlanguage" to "zh-CN","navPlatform" to "Win32"))
                LoginCode.create(site,address,key)
            }
            LoginSite.BAIDU -> {
                val data = http.json(baidu+"v2/api/getqrcode?lp=pc&tpl=netdisk&apiver=v3&tt=${clock()}")
                key = data.requireLogin("sign")
                val raw = data.requireLogin("imgurl")
                val image = (if (raw.startsWith("https://")) raw else "https://" + raw.trimStart('/'))
                    .toHttpUrlOrNull()?.takeIf { it.host == "passport.baidu.com" && it.encodedPath == "/v2/api/qrcode" &&
                        it.queryParameterValues("sign") == listOf(key) } ?: loginError()
                val bytes = http.load(image.toString()).bytes
                if (bytes.size < 24 || !bytes.copyOfRange(0,8).contentEquals(byteArrayOf(-119,80,78,71,13,10,26,10))) loginError()
                val decoded = withContext(Dispatchers.Default) { runCatching { readPng(bytes) }.getOrDefault("") }
                val address = decoded.takeIf { LoginCode.matches(site, it, key) }
                    ?: urlParams("https://wappass.baidu.com/wp/", "qrlogin" to "1", "sign" to key, "cmd" to "login", "lp" to "pc", "tpl" to "netdisk")
                LoginCode.create(site,address,key,bytes)
            }
        }
        return code
    }

    fun remaining(): Long = (expires - clock()).takeIf { it in 1L..180_000L } ?: 0L

    suspend fun poll(): LoginStep {
        check(opened && !consumed)
        if (remaining() <= 0) codeExpired()
        currentCoroutineContext().ensureActive()
        val step = when (site) {
            LoginSite.ALI -> pollAli()
            LoginSite.BAIDU -> pollBaidu()
            LoginSite.BILI -> pollBili()
            LoginSite.QUARK,LoginSite.UC -> pollTicket()
        }
        currentCoroutineContext().ensureActive()
        if (remaining() <= 0) codeExpired()
        consumed = consumed || step is LoginStep.Drive || step is LoginStep.Bili
        return step
    }

    private suspend fun pollTicket(): LoginStep {
        val payload = ticketRequest("getServiceTicketByQrcodeToken",key)
        when (payload.text("status")) {
            "50004001" -> return LoginStep.Waiting
            "2000001" -> return LoginStep.Scanned
            "2000000" -> Unit
            "50004002","50004003","50004004" -> codeExpired()
            else -> loginError()
        }
        val ticket = payload.members()?.requireLogin("service_ticket") ?: loginError()
        val provider = requireNotNull(site.provider)
        val data = http.json(urlParams(provider.web+"account/info","st" to ticket, "lw" to if (uc) null else "scan"),
            referer=provider.web)
        if (!data.optBoolean("success",!uc) || data.optInt("code",0) != 0) loginError()
        val cookie = http.header(if (uc) "https://pc-api.uc.cn/1/clouddrive/file/sort"
            else "https://drive-pc.quark.cn/1/clouddrive/file/sort")
        if (cookie.isBlank()) loginError()
        val identity = accountInfoIdentity(data, cookie)
        return LoginStep.Drive(Account(provider, identity.name.ifBlank { provider.label },
            secret = cookie, userId = identity.userId))
    }

    private suspend fun pollAli(): LoginStep {
        val data = http.json(aliRoot+"query.do?appName=aliyun_drive&fromSite=52&_bx-v=2.2.3",loginForm(aliFields)).aliData()
        return when (data.text("qrCodeStatus")) {
            "NEW","INIT" -> LoginStep.Waiting
            "SCANNED" -> LoginStep.Scanned
            "CONFIRMED" -> {
                val encoded = data.requireLogin("bizExt",64 * 1024)
                val raw = try { Base64.getDecoder().decode(encoded.replace('-','+').replace('_','/')) }
                    catch (_: IllegalArgumentException) { loginError() }
                val session = parseLoginJson(raw.toString(Charsets.UTF_8)).optJSONObject("pds_login_result") ?: loginError()
                val refreshToken = session.text("refreshToken").ifBlank { session.text("refresh_token") }
                    .takeIf { it.length in 1..8192 && it.none(Char::isISOControl) } ?: loginError()
                val userId = session.text("userId").ifBlank { session.text("user_id") }
                    .ifBlank { session.text("defaultDriveId") }.ifBlank { session.text("default_drive_id") }
                val nickname = session.text("nickName").ifBlank { session.text("nick_name") }
                    .ifBlank { session.text("userName") }.ifBlank { session.text("user_name") }
                LoginStep.Drive(AliSession.exchange(http,refreshToken,clock(),userId,nickname))
            }
            "CANCELED","CANCELLED","EXPIRED","TIMEOUT" -> codeExpired()
            else -> loginError()
        }
    }

    private suspend fun pollBili(): LoginStep {
        val data = http.json(urlParams(biliRoot + "poll","qrcode_key" to key),referer=bili).biliData()
        return when (data.optInt("code",-1)) {
            86101 -> LoginStep.Waiting
            86090 -> LoginStep.Scanned
            0 -> {
                val nav = "https://api.bilibili.com/x/web-interface/nav"
                val session = http.header(nav).split("; ").firstOrNull { it.startsWith("SESSDATA=") }?.substringAfter('=')
                    ?.takeIf { it.isNotBlank() && it.length <= 4096 } ?: loginError()
                val user = http.json(nav,referer=bili).biliData()
                if (!user.optBoolean("isLogin") || user.optLong("mid") <= 0) loginError()
                val vipObj = user.optJSONObject("vip")
                val vipLabel = when (val label = vipObj?.opt("label")) {
                    is JSONObject -> label.text("text")
                    is String -> label.trim()
                    else -> ""
                }
                val profile = BiliClient.Profile(
                    id = user.getLong("mid"),
                    name = user.text("uname").ifBlank { user.text("name") }.ifBlank { "哔哩哔哩用户" },
                    avatar = BiliClient.image(user.text("face").ifBlank { user.text("avatar") }),
                    vip = user.optInt("vipStatus", vipObj?.optInt("status",0) ?: 0) == 1,
                    vipLabel = vipLabel)
                LoginStep.Bili(profile,session)
            }
            86038 -> codeExpired()
            else -> loginError()
        }
    }

    private suspend fun pollBaidu(): LoginStep {
        val root = try { http.json(urlParams(baidu+"channel/unicast","channel_id" to key,
            "tpl" to "netdisk","apiver" to "v3","callback" to "")) }
        catch (_: java.io.InterruptedIOException) {
            currentCoroutineContext().ensureActive()
            return LoginStep.Waiting
        }
        if (root.text("errno") != "0") return LoginStep.Waiting
        val channel = when (val value = root.opt("channel_v")) {
            is String -> if (value.isBlank()) return LoginStep.Waiting else parseLoginJson(value)
            is JSONObject -> value
            else -> return LoginStep.Waiting
        }
        when (channel.text("status")) {
            "0" -> Unit
            "1" -> return LoginStep.Scanned
            "2","3" -> codeExpired()
            else -> return LoginStep.Waiting
        }
        val home = Provider.BAIDU.web + "disk/main"
        val result = http.load(urlParams(baidu+"v3/login/main/qrbdusslogin","bduss" to channel.requireLogin("v"),
            "tpl" to "netdisk","loginVersion" to "v4","qrcode" to 1,"apiver" to "v3",
            "callback" to "bd__cbs__login","u" to home))
        fun authenticated() = http.header(Provider.BAIDU.web).split("; ").any { it.startsWith("BDUSS=") && it.length > 6 }
        if (!authenticated()) {
            http.acceptBaiduSession(parseLoginJson(result.text()).optJSONObject("data")?.optJSONObject("session"))
        }
        if (!authenticated()) loginError()
        http.load(home,landing=true)
        if (!authenticated()) loginError()
        val cookie = http.header(Provider.BAIDU.web)
        val info = try {
            http.json("https://pan.baidu.com/rest/2.0/xpan/nas?method=uinfo",referer=Provider.BAIDU.web)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
        val identity = baiduIdentity(info, cookie)
        return LoginStep.Drive(Account(Provider.BAIDU, identity.name.ifBlank { site.label },
            secret=cookie, userId=identity.userId))
    }
}
