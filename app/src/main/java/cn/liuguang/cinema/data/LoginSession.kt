package cn.liuguang.cinema.data

import java.util.UUID
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/** Finite status codes only. Never include a raw challenge, account, response or exception message. */
internal enum class AliPhase {
    QUERY, WAITING, SCANNED, SCAN_PENDING, CONFIRMED, DECODE, SIGNED_IN, RENEW, RENEW_FALLBACK, ACCESS,
    VERIFY, SAVE, SAVED, CANCELLED, EXPIRED, UNRECOGNIZED
}

/** One instance per code. No credentials are written by the network layer. */
internal class LoginSession(
    val site: LoginSite,
    private val transport: LoginTransport = officialLogin,
    private val clock: () -> Long = System::currentTimeMillis,
    private val readPng: (ByteArray) -> String = { QrReader.loginPng(it) }
) {
    private var visitorSource: suspend () -> BiliDirectory.Credentials? = { BiliDirectory.reusableVisitor() }

    constructor(
        site: LoginSite,
        transport: LoginTransport = officialLogin,
        clock: () -> Long = System::currentTimeMillis,
        readPng: (ByteArray) -> String = { QrReader.loginPng(it) },
        visitorSource: suspend () -> BiliDirectory.Credentials?
    ) : this(site, transport, clock, readPng) {
        this.visitorSource = visitorSource
    }
    private val http = LoginHttp(site,transport)
    private var opened = false
    private var consumed = false
    private var expires = 0L
    private var key = ""
    private val aliFields = mutableMapOf<String,String>()
    private val biliRoot = "https://passport.bilibili.com/x/passport-login/web/qrcode/"
    private val baidu = "https://passport.baidu.com/"
    private val bili = "https://www.bilibili.com/"
    var onAliPhase: (AliPhase) -> Unit = {}
    private var aliPhase: AliPhase? = null
    private var pendingAli: AliGrant? = null
    private var missingAliStates = 0
    val checkingAliConfirmation get() = aliPhase == AliPhase.UNRECOGNIZED
    private fun phase(next: AliPhase) {
        if (next == aliPhase) return
        aliPhase = next
        onAliPhase(next)
    }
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
                // The image came from the exact official HTTPS endpoint for this challenge.
                // A synthesized deep link is not the encoded ticket. Never pair the two.
                if (decoded.isNotEmpty()) {
                    val target = decoded.toHttpUrlOrNull() ?: loginError()
                    if (!target.isHttps || target.port != 443 || !site.owns(target.host) ||
                        target.username.isNotEmpty() || target.password.isNotEmpty() ||
                        target.queryParameterValues("sign") != listOf(key)) loginError()
                }
                LoginCode.create(site,decoded,key,bytes)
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
        consumed = consumed || step is LoginStep.Drive || step is LoginStep.Bili || step is LoginStep.BiliChallenge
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
        // The confirmation response may be one-use. Retry a transient exchange in
        // this session without polling an already-consumed code or saving the grant.
        val grant = pendingAli ?: run {
            if (aliPhase == null) phase(AliPhase.QUERY)
            val data = http.json(aliRoot+"query.do?appName=aliyun_drive&fromSite=52&_bx-v=2.2.3",loginForm(aliFields)).aliData()
            val status = data.text("qrCodeStatus").uppercase()
            if (status.isNotEmpty()) missingAliStates = 0
            when (status) {
                "NEW","INIT" -> { phase(AliPhase.WAITING); return LoginStep.Waiting }
                "SCANNED" -> { phase(AliPhase.SCANNED); return LoginStep.Scanned }
                "SCANED","SCAN","WAIT_CONFIRM","WAITING_CONFIRM" -> {
                    phase(AliPhase.SCAN_PENDING)
                    return LoginStep.Scanned
                }
                "CONFIRMED" -> {
                    phase(AliPhase.CONFIRMED)
                    val payload = data.text("bizExt")
                    if (payload.isEmpty()) throw UserProblem("阿里云盘已确认，但没有返回授权数据，请重新授权")
                    phase(AliPhase.DECODE)
                    AliGrant.read(payload).also {
                        phase(AliPhase.SIGNED_IN)
                        pendingAli = it
                    }
                }
                "CANCELED","CANCELLED","REJECTED","DENIED" -> {
                    phase(AliPhase.CANCELLED)
                    throw UserProblem("授权已取消，可重新授权")
                }
                "EXPIRED","TIMEOUT","INVALID" -> { phase(AliPhase.EXPIRED); codeExpired() }
                "ERROR","FAIL","FAILED" -> throw UserProblem("阿里云盘授权失败，请重新授权")
                else -> {
                    // The desktop client keeps polling through intermediate states.
                    // Never treat one as proof. Only CONFIRMED may lead to verification.
                    phase(AliPhase.UNRECOGNIZED)
                    if ((status.isEmpty() && ++missingAliStates > 3) ||
                        (status.isNotEmpty() && !status.matches(Regex("[A-Z0-9_-]{1,48}"))))
                        throw UserProblem("阿里云盘未返回有效的确认状态，请重新授权")
                    return LoginStep.Waiting
                }
            }
        }
        phase(AliPhase.RENEW)
        val account = AliSession.exchange(http,grant.refresh,clock(),grant.drive,grant.nickname,grant.spaces) {
            phase(AliPhase.RENEW_FALLBACK)
        }
        pendingAli = null
        phase(AliPhase.ACCESS)
        return LoginStep.Drive(account)
    }

    private suspend fun pollBili(): LoginStep {
        val data = http.json(urlParams(biliRoot + "poll","qrcode_key" to key),referer=bili).biliData()
        return when (data.optInt("code",-1)) {
            86101 -> LoginStep.Waiting
            86090 -> LoginStep.Scanned
            0 -> {
                val nav = "https://api.bilibili.com/x/web-interface/nav"
                val session = BiliDirectory.cookieValue(http.header(nav),"SESSDATA")
                    ?.takeIf { it.length in 1..4096 && it.all { c -> c in '!'..'~' && c != ';' } } ?: loginError()
                val reuse = runCatching { visitorSource() }.getOrNull()
                var reply: JSONObject? = null
                var visitor: BiliDirectory.Credentials? = null
                if (reuse != null) {
                    // Include the existing buvid/visitor ticket on the very first
                    // post-login nav request to avoid the usual -352 challenge.
                    val merged = BiliDirectory.loginVisitor(session,http.header(nav),
                        BiliClient.BROWSER_UA,null,reuse)
                    if (merged != null) {
                        try {
                            val request = okhttp3.Request.Builder().url(nav)
                                .header("Referer",bili).header("Origin","https://www.bilibili.com")
                                .header("User-Agent",BiliClient.BROWSER_UA)
                                .header("Cookie",merged.cookie).build()
                            val (redirect, result) = transport.exchange(request)
                            currentCoroutineContext().ensureActive()
                            if (!redirect) {
                                reply = parseLoginJson(result.text())
                                visitor = merged
                            }
                        } catch (cancel: CancellationException) { throw cancel }
                        catch (_: Exception) { reply = null }
                    }
                }
                val navReply = reply ?: http.json(nav,referer=bili)
                val user = try {
                    BiliClient.data(navReply)
                } catch (_: BiliVerificationNeeded) {
                    val candidate = PendingBiliLogin(session,BiliLibraryProtocol.csrf(http.header(nav)))
                    http.clear()
                    return LoginStep.BiliChallenge(candidate)
                }
                if (!user.optBoolean("isLogin") || user.optLong("mid") <= 0) loginError()
                val profile = BiliClient.parseNavProfile(user)
                val raw = http.header(nav)
                val proof = visitor ?: BiliDirectory.loginVisitor(session,raw,BiliClient.BROWSER_UA,navReply,reuse)
                val step = LoginStep.Bili(profile,session,BiliLibraryProtocol.csrf(raw),proof)
                http.clear()
                step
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
