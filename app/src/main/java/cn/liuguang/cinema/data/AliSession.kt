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
internal class AliGrant private constructor(val refresh: String, val spaces: AliDriveSet, val nickname: String) {
    val drive get() = spaces.first()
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
            val results = AliSpaces.envelope(envelope).flatMap { layer ->
                listOf("pds_login_result","pdsLoginResult").mapNotNull { if (layer.isNull(it)) null else layer.opt(it) }
            }
            val session = when (val pds = results.singleOrNull()) {
                is JSONObject -> pds
                is String -> try { JSONObject(pds) } catch (_: org.json.JSONException) { malformed() }
                else -> malformed()
            }
            val rows = AliSpaces.envelope(session,identity=true)
            val token = AliSpaces.value(rows,"refreshToken","refresh_token",identifier=false)
                .takeIf { it.length in 1..8192 && it.all { c -> c in '!'..'~' } }
                ?: throw UserProblem("阿里云盘已确认，但未返回续期凭据，请重新授权")
            val name = session.text("nickName").ifBlank { session.text("nick_name") }
                .ifBlank { session.text("userName") }.ifBlank { session.text("user_name") }
            return AliGrant(token,AliSpaces.declarations(rows),name)
        }
    }
}

/** Official web login and developer access tokens have different scopes and endpoints. */
internal object AliSession {
    private val refresh = Mutex()
    private const val origin = "https://www.alipan.com/"

    suspend fun exchange(http: LoginHttp, token: String, now: Long,
                         userIdHint: String = "", nameHint: String = "", spaceHint: AliDriveSet? = null,
                         fallback: () -> Unit = {}): Account {
        require(token.length in 1..8192 && token.all { it in '!'..'~' })
        suspend fun request(host: String): JSONObject {
            val reply = http.json("https://$host/v2/account/token",
                JSONObject().put("grant_type","refresh_token").put("refresh_token",token).body(),origin)
            if (listOfNotNull(reply,reply.optJSONObject("data")).all {
                    it.text("access_token").isBlank() && it.text("accessToken").isBlank()
                })
                throw UserProblem("阿里云盘未签发访问凭据，请重新授权")
            return reply
        }
        val response = try { request("auth.alipan.com") }
        catch (error: Exception) {
            if (error is CancellationException || (error !is UserProblem && error !is IOException)) throw error
            currentCoroutineContext().ensureActive()
            fallback()
            request("auth.aliyundrive.com")
        }
        val rows = AliSpaces.envelope(response,identity=true)
        val roles = AliSpaces.combine(spaceHint,AliSpaces.declarations(rows))
        val uid = userIdHint.ifEmpty { roles.first() }
        if (uid.isBlank()) throw UserProblem("阿里云盘没有返回个人空间，请在客户端确认账号")
        if (!AliSpaces.valid(uid) || roles.first().isNotEmpty() && uid !in roles.ids()) AliSpaces.conflict()
        val profile = rows.last()
        val nickname = profile.text("nick_name").ifBlank { profile.text("nickName") }
            .ifBlank { profile.text("user_name") }.ifBlank { profile.text("userName") }
            .ifBlank { nameHint }.ifBlank { Provider.ALI.label }
        fun credential(value: String) = value.takeIf { it.length in 1..8192 && it.all { c -> c in '!'..'~' } }
            ?: throw UserProblem("阿里云盘返回的凭据不可用，请重新授权")
        val expiry = AliSpaces.value(rows,"expires_in","expiresIn")
        val seconds = if (expiry.isEmpty()) 3600L else expiry.toLongOrNull()?.takeIf { it > 0 }?.coerceAtMost(86400)
            ?: throw UserProblem("阿里云盘访问凭据已失效，请重新授权")
        return Account(Provider.ALI,nickname,userId=uid,aliSpaces=roles.takeIf { it.first().isNotEmpty() },
            secret=credential(AliSpaces.value(rows,"access_token","accessToken",identifier=false)),
            refreshToken=credential(AliSpaces.value(rows,"refresh_token","refreshToken",identifier=false).ifBlank { token }),
            expiresAt=now+seconds*1000)
    }

    suspend fun active(account: Account, store: Vault?, transport: LoginTransport = officialLogin): Account {
        if (account.type != Provider.ALI || store == null) return account
        return refresh.withLock {
            val (latest,revision) = synchronized(store) {
                val saved = Account.read(store).singleOrNull { it.type == Provider.ALI && it.id == account.id }
                    ?: throw UserProblem("账号已移除，请重新登录")
                saved to store.driveRevision.value
            }
            if (latest.aliWeb != account.aliWeb || latest.userId != account.userId ||
                !latest.sameIdentityAs(account)) AliSpaces.conflict()
            if (!latest.aliWeb || latest.expiresAt > System.currentTimeMillis()+45_000) return@withLock latest
            val next = exchange(LoginHttp(LoginSite.ALI,transport),latest.refreshToken,System.currentTimeMillis(),latest.userId,
                spaceHint=latest.aliSpaces?.forRenewal(latest.userId))
            currentCoroutineContext().ensureActive()
            if (next.userId != latest.userId) throw UserProblem("云盘空间已变更，请重新登录")
            val renewed = latest.copy(secret=next.secret,refreshToken=next.refreshToken,expiresAt=next.expiresAt,
                aliSpaces=next.aliSpaces)
            synchronized(store) {
                val saved = Account.read(store)
                if (saved.none { it == latest }) throw UserProblem("账号已变更，请重试")
                // A live account may already have consumed its renewal token.
                // Persist the replacement only for that untouched row, but never
                // deliver the old operation to a newly selected account.
                val changed = store.driveRevision.value != revision
                Account.save(store,saved.map { if (it.id == latest.id) renewed else it })
                if (changed) throw UserProblem("账号选择已变更，请重新打开目录")
            }
            renewed
        }
    }

    fun url(account: Account, action: String): String {
        require(account.type == Provider.ALI)
        return if (account.aliWeb) when (action) {
            "profile" -> "https://api.alipan.com/v2/user/get"
            "personalDrives" -> "https://api.alipan.com/v2/drive/list_my_drives"
            "list","search" -> "https://api.alipan.com/adrive/v3/file/$action"
            "getDownloadUrl" -> "https://api.alipan.com/v2/file/get_download_url"
            "getAudioPlayInfo" -> "https://api.alipan.com/v2/file/get_audio_play_info"
            "getVideoPreviewPlayInfo" -> "https://api.alipan.com/v2/file/get_video_preview_play_info"
            else -> loginError()
        } else if (action == "personalDrives") loginError()
        else if (action == "profile") "https://openapi.alipan.com/adrive/v1.0/user/getDriveInfo"
        else "https://openapi.alipan.com/adrive/v1.0/openFile/$action"
    }
}
