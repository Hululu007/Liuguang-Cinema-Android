package cn.liuguang.cinema.data

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** Official web login and developer access tokens have different scopes and endpoints. */
internal object AliSession {
    private val refresh = Mutex()
    private const val origin = "https://www.alipan.com/"

    suspend fun exchange(http: LoginHttp, token: String, now: Long,
                         userIdHint: String = "", nameHint: String = ""): Account {
        val response = http.json("https://auth.alipan.com/v2/account/token",
            JSONObject().put("grant_type","refresh_token").put("refresh_token",token).body(),origin)
        val drive = response.text("default_drive_id").ifBlank { response.text("defaultDriveId") }
            .ifBlank { response.text("resource_drive_id") }.ifBlank { response.text("resourceDriveId") }
        // Servers.kt submits Account.userId as drive_id for list/search/getDownloadUrl,
        // and default_drive_id is also a stable unique identity per Aliyun account.
        val uid = drive.ifBlank { response.text("user_id") }.ifBlank { response.text("userId") }
            .ifBlank { userIdHint }
        if (uid.isBlank()) throw UserProblem("阿里云盘没有返回个人空间，请在客户端确认账号")
        val nickname = response.text("nick_name").ifBlank { response.text("nickName") }
            .ifBlank { response.text("user_name") }.ifBlank { response.text("userName") }
            .ifBlank { nameHint }.ifBlank { Provider.ALI.label }
        return Account(Provider.ALI,nickname,userId=uid,secret=response.requireLogin("access_token",8192),
            refreshToken=response.text("refresh_token").ifBlank { response.text("refreshToken") }.ifBlank { token },
            expiresAt=now+response.optLong("expires_in", response.optLong("expiresIn",3600)).coerceIn(60,86400)*1000)
    }

    suspend fun active(account: Account, store: Vault?, transport: LoginTransport = officialLogin): Account {
        if (!account.aliWeb || store == null) return account
        return refresh.withLock {
            val latest = Account.read(store).firstOrNull { it.id == account.id && it.aliWeb }
                ?: throw UserProblem("账号已移除，请重新登录")
            if (latest.expiresAt > System.currentTimeMillis()+45_000) return@withLock latest
            val next = exchange(LoginHttp(LoginSite.ALI,transport),latest.refreshToken,System.currentTimeMillis())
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
