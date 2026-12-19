package cn.liuguang.cinema.data

import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** A short-lived proof bound to one confirmed first-party login, with no printable data class. */
internal class AliGrant private constructor(val refresh: String, val drive: String, val nickname: String) {
    companion object {
        fun read(value: String): AliGrant {
            fun malformed(): Nothing = throw UserProblem("阿里云盘已确认，但登录信息格式不完整，请重新授权")
            if (value.length !in 1..65_536) malformed()
            val envelope = try {
                // Some responses use MIME line breaks or unpadded URL-safe Base64.
                val raw = if (value.startsWith('{')) value else {
                    val encoded = value.filterNot { it == ' ' || it == '\t' || it == '\r' || it == '\n' }
                        .replace('-','+').replace('_','/')
                    Base64.getDecoder().decode(encoded).toString(Charsets.UTF_8)
                }
                JSONObject(raw.trim().trimStart('\uFEFF'))
            } catch (_: IllegalArgumentException) { malformed() }
              catch (_: org.json.JSONException) { malformed() }
            val session = when (val pds = envelope.opt("pds_login_result") ?: envelope.opt("pdsLoginResult")) {
                is JSONObject -> pds
                is String -> try { JSONObject(pds) } catch (_: org.json.JSONException) { malformed() }
                else -> malformed()
            }
            val token = (session.opt("refreshToken") as? String).orEmpty()
                .ifBlank { (session.opt("refresh_token") as? String).orEmpty() }
                .takeIf { it.length in 1..8192 && it.all { c -> c in '!'..'~' } }
                ?: throw UserProblem("阿里云盘已确认，但未返回续期凭据，请重新授权")
            val drive = session.text("defaultDriveId").ifBlank { session.text("default_drive_id") }
                .ifBlank { session.text("resourceDriveId") }.ifBlank { session.text("resource_drive_id") }
            val name = session.text("nickName").ifBlank { session.text("nick_name") }
                .ifBlank { session.text("userName") }.ifBlank { session.text("user_name") }
            return AliGrant(token,drive,name)
        }
    }
}

/** Official web login and developer access tokens have different scopes and endpoints. */
internal object AliSession {
    private val refresh = Mutex()
    private const val origin = "https://www.alipan.com/"

    suspend fun exchange(http: LoginHttp, token: String, now: Long,
                         userIdHint: String = "", nameHint: String = "", fallback: () -> Unit = {}): Account {
        require(token.length in 1..8192 && token.all { it in '!'..'~' })
        suspend fun request(host: String): JSONObject {
            val reply = http.json("https://$host/v2/account/token",
                JSONObject().put("grant_type","refresh_token").put("refresh_token",token).body(),origin)
            val data = reply.optJSONObject("data") ?: reply
            if (data.text("access_token").isBlank() && data.text("accessToken").isBlank())
                throw UserProblem("阿里云盘未签发访问凭据，请重新授权")
            return data
        }
        val response = try { request("auth.alipan.com") }
        catch (error: Exception) {
            if (error is CancellationException || (error !is UserProblem && error !is IOException)) throw error
            currentCoroutineContext().ensureActive()
            fallback()
            request("auth.aliyundrive.com")
        }
        val drive = response.text("default_drive_id").ifBlank { response.text("defaultDriveId") }
            .ifBlank { response.text("resource_drive_id") }.ifBlank { response.text("resourceDriveId") }
        // Servers.kt submits Account.userId as drive_id for list/search/getDownloadUrl,
        // and default_drive_id is also a stable unique identity per Aliyun account.
        val uid = drive.ifBlank { userIdHint }
        if (uid.isBlank()) throw UserProblem("阿里云盘没有返回个人空间，请在客户端确认账号")
        val nickname = response.text("nick_name").ifBlank { response.text("nickName") }
            .ifBlank { response.text("user_name") }.ifBlank { response.text("userName") }
            .ifBlank { nameHint }.ifBlank { Provider.ALI.label }
        fun credential(value: String) = value.takeIf { it.length in 1..8192 && it.all { c -> c in '!'..'~' } }
            ?: throw UserProblem("阿里云盘返回的凭据不可用，请重新授权")
        return Account(Provider.ALI,nickname,userId=uid,
            secret=credential(response.text("access_token").ifBlank { response.text("accessToken") }),
            refreshToken=credential(response.text("refresh_token").ifBlank { response.text("refreshToken") }.ifBlank { token }),
            expiresAt=now+response.optLong("expires_in", response.optLong("expiresIn",3600)).coerceIn(60,86400)*1000)
    }

    suspend fun active(account: Account, store: Vault?, transport: LoginTransport = officialLogin): Account {
        if (!account.aliWeb || store == null) return account
        return refresh.withLock {
            val latest = Account.read(store).firstOrNull { it.id == account.id && it.aliWeb }
                ?: throw UserProblem("账号已移除，请重新登录")
            if (latest.expiresAt > System.currentTimeMillis()+45_000) return@withLock latest
            val next = exchange(LoginHttp(LoginSite.ALI,transport),latest.refreshToken,System.currentTimeMillis(),latest.userId)
            currentCoroutineContext().ensureActive()
            if (next.userId != latest.userId) throw UserProblem("云盘空间已变更，请重新登录")
            val renewed = latest.copy(secret=next.secret,refreshToken=next.refreshToken,expiresAt=next.expiresAt)
            synchronized(store) {
                val saved = Account.read(store)
                if (saved.none { it == latest }) throw UserProblem("账号已变更，请重试")
                Account.save(store,saved.map { if (it.id == latest.id) renewed else it })
            }
            renewed
        }
    }

    fun url(account: Account, action: String): String {
        require(account.type == Provider.ALI)
        return if (account.aliWeb) when (action) {
            "list","search" -> "https://api.alipan.com/adrive/v3/file/$action"
            "getDownloadUrl" -> "https://api.alipan.com/v2/file/get_download_url"
            else -> loginError()
        } else "https://openapi.alipan.com/adrive/v1.0/openFile/$action"
    }
}
