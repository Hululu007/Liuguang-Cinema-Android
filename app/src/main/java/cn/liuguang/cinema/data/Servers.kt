package cn.liuguang.cinema.data

import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.*
import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler
import java.net.URI
import java.util.UUID
import kotlinx.coroutines.*

enum class Provider(val label: String, val web: String = "", val realm: String = "") {
    DAV("WebDAV"), JELLY("Jellyfin"), EMBY("Emby"),
    ALI("阿里云盘","https://www.alipan.com/","alipan.com"),
    QUARK("夸克网盘","https://pan.quark.cn/","quark.cn"),
    UC("UC 网盘","https://drive.uc.cn/","uc.cn"),
    BAIDU("百度网盘","https://pan.baidu.com/","baidu.com");
    val server get() = web.isBlank()
    val basic get() = this == DAV
    val browser get() = !server && this != ALI
}
data class Account(val type: Provider, val name: String, val url: String = "", val login: String = "",
                   val secret: String = "", val userId: String = "", val id: String = UUID.randomUUID().toString(),
                   val refreshToken: String = "", val expiresAt: Long = 0L, val aliSpaces: AliDriveSet? = null) {
    internal val aliWeb get() = type == Provider.ALI && refreshToken.isNotEmpty()
    val source get() = "server:$id"
    private fun normalizedUrl() = url.trim().trimEnd('/').lowercase()
    private fun usesDefaultName() = name.trim().isEmpty() || name.trim().equals(type.label, true)

    /** Stable identity used by duplicate detection and legacy-record merging. */
    fun canonicalIdentity(): String {
        val kind = type.name.lowercase()
        return when (type) {
            Provider.DAV -> "$kind|${normalizedUrl()}|${login.trim().lowercase()}"
            Provider.JELLY, Provider.EMBY -> {
                val root = normalizedUrl()
                when {
                    userId.isNotBlank() -> "$kind|$root|${userId.trim().lowercase()}"
                    login.isNotBlank() -> "$kind|$root|login:${login.trim().lowercase()}"
                    else -> "$kind|$root"
                }
            }
            else -> {
                if (userId.isNotBlank()) "$kind|${userId.trim().lowercase()}"
                else {
                    val token = refreshToken.ifBlank { secret }
                    if (token.isNotBlank()) "$kind|token:${token.sha256().take(16)}"
                    else "$kind|name:${name.trim().lowercase()}"
                }
            }
        }
    }

    /** Same account if ids match, or provider identity matches (userId/url/login), including legacy rows. */
    fun sameIdentityAs(other: Account): Boolean {
        if (this === other) return true
        if (type != other.type) return false
        if (type == Provider.ALI) {
            val owner = aliSpaces?.ownerTag.orEmpty()
            val next = other.aliSpaces?.ownerTag.orEmpty()
            if (owner.isNotEmpty() && next.isNotEmpty() && owner != next) return false
            if (userId.isNotBlank() && other.userId.isNotBlank() && userId != other.userId) return false
        }
        if (!type.server && userId.isNotBlank() && other.userId.isNotBlank() &&
            !userId.trim().equals(other.userId.trim(),true)) return false
        if (id.isNotBlank() && id == other.id) return true
        return when (type) {
            Provider.DAV -> normalizedUrl() == other.normalizedUrl() &&
                login.trim().equals(other.login.trim(), true)
            Provider.JELLY, Provider.EMBY -> {
                if (userId.isNotBlank() && other.userId.isNotBlank())
                    normalizedUrl() == other.normalizedUrl() && userId.trim().equals(other.userId.trim(), true)
                else if (userId.isBlank() && other.userId.isBlank())
                    normalizedUrl() == other.normalizedUrl() &&
                        (login.trim().equals(other.login.trim(), true) ||
                            usesDefaultName() && other.usesDefaultName())
                else false
            }
            else -> {
                if (userId.isNotBlank() && other.userId.isNotBlank())
                    userId.trim().equals(other.userId.trim(), true)
                else {
                    val sameSecret = secret.isNotBlank() && secret == other.secret
                    val sameRefresh = refreshToken.isNotBlank() && refreshToken == other.refreshToken
                    // A provider's default label is shared by every user.
                    sameSecret || sameRefresh
                }
            }
        }
    }

    fun json() = JSONObject().put("type",type.name).put("name",name).put("url",url).put("login",login)
        .put("secret",secret).put("userId",userId).put("id",id)
        .apply { if (aliWeb) put("refreshToken",refreshToken).put("expiresAt",expiresAt) }
        .apply { if (type == Provider.ALI && aliSpaces != null) put("aliSpaces",aliSpaces.json()) }
    override fun toString() = type.label
    companion object {
        internal fun merge(existing: Account, incoming: Account): Account {
            if (incoming.type == Provider.ALI && !existing.sameIdentityAs(incoming)) AliSpaces.conflict()
            // Developer and web tokens use different endpoints. A renewal token,
            // expiry and role declaration must come from the very same session.
            val ali = if (incoming.type == Provider.ALI)
                incoming.takeIf { it.secret.isNotBlank() || it.refreshToken.isNotBlank() } ?: existing else null
            return existing.copy(
                secret = ali?.secret ?: incoming.secret.ifBlank { existing.secret },
                refreshToken = ali?.refreshToken ?: incoming.refreshToken.ifBlank { existing.refreshToken },
                expiresAt = ali?.expiresAt ?: if (incoming.expiresAt > 0) incoming.expiresAt else existing.expiresAt,
                aliSpaces = ali?.aliSpaces,
                userId = incoming.userId.trim().ifBlank { existing.userId },
                name = incoming.name.trim().ifBlank { existing.name }
            )
        }

        /** Legacy records can contain blank or colliding ids. Keep the first id
         * to preserve its history. A different owner must never inherit that id. */
        private fun withDistinctId(rows: List<Account>, incoming: Account): Account {
            if (incoming.id.isNotBlank() && rows.none { it.id == incoming.id }) return incoming
            var attempt = 0
            var candidate: String
            do {
                val name = "account|${incoming.type}|${incoming.id}|${incoming.canonicalIdentity()}|${attempt++}"
                candidate = UUID.nameUUIDFromBytes(name.toByteArray()).toString()
            } while (rows.any { it.id == candidate })
            return incoming.copy(id = candidate)
        }

        /** Inserts or updates [incoming] while preserving the existing account id and associated history. */
        fun upsert(list: List<Account>, incoming: Account): List<Account> {
            val out = ArrayList<Account>(list.size + 1)
            var merged: Account? = null
            for (row in list) {
                if (merged == null && row.sameIdentityAs(incoming)) {
                    val next = merge(row, incoming)
                    out.add(next)
                    merged = next
                } else if (merged != null && row.sameIdentityAs(merged)) {
                    continue
                } else {
                    out.add(row)
                }
            }
            if (merged == null) out.add(0,withDistinctId(out,incoming))
            return out
        }

        /** Collapses legacy duplicate rows, keeping the first row's id and filling missing fields. */
        internal fun dedupe(rows: List<Account>): List<Account> {
            val out = ArrayList<Account>(rows.size)
            for (row in rows) {
                val index = out.indexOfFirst { it.sameIdentityAs(row) }
                if (index < 0) {
                    out.add(withDistinctId(out,row))
                } else {
                    val kept = out[index]
                    if (kept.type == Provider.ALI) {
                        val session = if (kept.secret.isBlank() && row.secret.isNotBlank()) row else kept
                        out[index] = session.copy(id=kept.id,userId=kept.userId.ifBlank { row.userId },
                            name=kept.name.ifBlank { row.name })
                        continue
                    }
                    out[index] = kept.copy(
                        secret = kept.secret.ifBlank { row.secret },
                        refreshToken = kept.refreshToken.ifBlank { row.refreshToken },
                        expiresAt = maxOf(kept.expiresAt, row.expiresAt),
                        userId = kept.userId.ifBlank { row.userId },
                        name = kept.name.ifBlank { row.name }
                    )
                }
            }
            return out
        }

        fun read(store: Vault): List<Account> = dedupe(store.array("accounts").objects().mapNotNull { row ->
            val type = Provider.entries.firstOrNull { it.name == row.text("type") } ?: return@mapNotNull null
            val secret = row.text("secret")
            val stored = row.text("userId")
            // Migrate only legacy derived ids. Never replace a provider-assigned owner id.
            val owner = if (type in setOf(Provider.QUARK,Provider.UC) &&
                (stored.isEmpty() || stored.matches(Regex("[0-9a-f]{16}"))))
                driveOwner(secret).ifEmpty { stored } else stored
            Account(type,row.text("name"),row.text("url"),row.text("login"),secret,owner,row.text("id"),
                if (type == Provider.ALI) row.text("refreshToken") else "",row.optLong("expiresAt",0),
                if (type == Provider.ALI) AliSpaces.saved(row) else null)
        })
        fun save(store: Vault, accounts: List<Account>) = synchronized(store) {
            SiteAccounts.signedOut(store,accounts)
            store.put("accounts", JSONArray(accounts.map { it.json() }))
        }
    }
}
data class RemoteFile(val id: String, val name: String, val directory: Boolean = false, val size: Long = 0,
                      val music: Boolean = false, val description: String = "", val picture: String = "") {
    val audio get() = music || name.substringAfterLast('.').lowercase() in setOf(
        "mp3","m4a","wav","flac","aac","opus","ogg","amr","ape","dsf","dff","alac","wma","mka"
    )
}
data class Folder(val items: List<RemoteFile>, val next: String = "")
fun JSONObject.body() = toString().toRequestBody("application/json; charset=utf-8".toMediaType())
fun urlParams(url: String, vararg params: Pair<String, Any?>): String {
    val out = url.toHttpUrl().newBuilder()
    params.forEach { (key, value) -> if (value != null) out.addQueryParameter(key, value.toString()) }
    return out.build().toString()
}

internal data class DriveIdentity(val userId: String, val name: String)

// The web login's mobilekps and session tokens rotate. Use the same long-lived
// owner field as the desktop client, hashed locally and never exported.
internal fun driveOwner(cookie: String): String {
    val uid = cookie.splitToSequence(';').map(String::trim).filter { it.startsWith("__uid=") }
        .map { it.substringAfter('=').trim() }.distinct().singleOrNull()
        ?.takeIf { it.length in 1..512 && it !in setOf("0","-1","null","undefined","deleted") &&
            it.all { c -> c.code in 33..126 } } ?: return ""
    return "uid:" + uid.sha256()
}

/** Extracts a stable Quark/UC identity from account/info data. */
internal fun accountInfoIdentity(raw: JSONObject, fallbackSecret: String): DriveIdentity {
    val data = raw.optJSONObject("data") ?: raw.optJSONObject("result") ?: raw
    val direct = data.text("uid").ifBlank { data.text("open_id") }.ifBlank { data.text("openId") }
        .ifBlank { data.text("user_id") }.ifBlank { data.text("userId") }
    val nickname = data.text("nickname").ifBlank { data.text("nick_name") }.ifBlank { data.text("nickName") }
    val stable = listOf("mobilekps","mobile","email","phone")
        .firstNotNullOfOrNull { key -> data.text(key).takeIf { it.isNotBlank() } }
    val userId = direct.ifBlank { driveOwner(fallbackSecret) }.ifBlank {
        val seed = stable ?: fallbackSecret
        if (seed.isNotBlank()) seed.sha256().take(16) else ""
    }
    return DriveIdentity(userId, nickname)
}

/** Extracts Baidu netdisk uk/display name, falling back to a stable BDUSS hash. */
internal fun baiduIdentity(raw: JSONObject?, fallbackCookie: String): DriveIdentity {
    val data = raw?.optJSONObject("data") ?: raw
    val direct = data?.text("uk").orEmpty().ifBlank { data?.text("uid").orEmpty() }
        .ifBlank { data?.text("user_id").orEmpty() }
    val name = data?.text("netdisk_name").orEmpty().ifBlank { data?.text("baidu_name").orEmpty() }
        .ifBlank { data?.text("username").orEmpty() }
    val userId = direct.ifBlank {
        val bduss = fallbackCookie.split(';').map { it.trim() }
            .firstOrNull { it.startsWith("BDUSS=", ignoreCase = true) }?.substringAfter('=').orEmpty()
        val seed = bduss.ifBlank { fallbackCookie }
        if (seed.isNotBlank()) seed.sha256().take(16) else ""
    }
    return DriveIdentity(userId, name)
}
fun String.domain(name: String) = this == name || endsWith(".$name")
private const val baiduRoot = "https://pan.baidu.com/api/"

/** Numeric preferences may sync. Service keys remain in the local encrypted Vault. */
internal object CloudSettings {
    const val ACCEL = "cloud.accel"
    const val THREADS = "cloud.threads"
    const val CHUNK = "cloud.chunkMb"
    const val PANSOO_KEY = "cloud.panSoo.apiKey"
    const val DEFAULT_ACCEL = true
    const val DEFAULT_THREADS = 3
    const val DEFAULT_CHUNK = 2
    const val MAX_THREADS = 12
    const val MAX_CHUNK_MB = 16

    // Derive the visible choice from the existing pair. Upgrades and settings
    // synchronized from another device never overwrite a custom combination.
    enum class Preset(val title: String, val connections: Int, val sizeMb: Int) {
        CONSERVATIVE("保守",2,1), STABLE("稳定",DEFAULT_THREADS,DEFAULT_CHUNK), FAST("激进",8,4)
    }
    data class Accel(val enabled: Boolean = DEFAULT_ACCEL, val threads: Int = DEFAULT_THREADS, val chunkMb: Int = DEFAULT_CHUNK) {
        val preset get() = Preset.entries.firstOrNull { it.connections == threads && it.sizeMb == chunkMb }
        val connections get() = if (enabled) threads.coerceIn(1,MAX_THREADS) else 1
        val limitBytes get() = chunkMb.coerceIn(1,MAX_CHUNK_MB) * 1024 * 1024
    }
    fun apply(store: Vault, preset: Preset) = synchronized(store) {
        store.put(THREADS,preset.connections)
        store.put(CHUNK,preset.sizeMb)
    }
    fun threads(raw: String?): Int = raw?.toIntOrNull()?.coerceIn(1, MAX_THREADS) ?: DEFAULT_THREADS
    fun chunkMb(raw: String?): Int = raw?.toIntOrNull()?.coerceIn(1, MAX_CHUNK_MB) ?: DEFAULT_CHUNK
    fun parse(enabledRaw: String?, threadsRaw: String?, chunkRaw: String?): Accel =
        Accel(enabledRaw?.lowercase() !in setOf("false", "0"), threads(threadsRaw), chunkMb(chunkRaw))
    fun read(store: Vault): Accel = parse(
        store.string(ACCEL, DEFAULT_ACCEL.toString()),
        store.string(THREADS, DEFAULT_THREADS.toString()),
        store.string(CHUNK, DEFAULT_CHUNK.toString()))
    fun reset(store: Vault) {
        store.put(ACCEL, null)
        store.put(THREADS, null)
        store.put(CHUNK, null)
    }
    fun validPanSooKey(value: String): Boolean =
        value.length in 12..512 && value.all { it.code < 128 && (it.isLetterOrDigit() || it in "-_.") }
    fun panSooConfigured(store: Vault): Boolean = validPanSooKey(store.string(PANSOO_KEY).trim())
    fun savePanSooKey(store: Vault, raw: String): Boolean {
        val key = raw.trim()
        if (!validPanSooKey(key)) return false
        store.put(PANSOO_KEY, key)
        return true
    }
    fun removePanSooKey(store: Vault) { store.put(PANSOO_KEY, null) }
}

/** Keeps the cloud account list as the single local encrypted credential store. */
internal object CloudCredentials {
    private const val DEFAULTS = "account.defaults"

    fun preferred(store: Vault, type: Provider, all: List<Account> = Account.read(store)): Account? {
        val active = store.json(DEFAULTS).optString(type.name)
        return all.firstOrNull { it.type == type && it.id == active } ?: all.firstOrNull { it.type == type }
    }
    fun select(store: Vault, account: Account) = synchronized(store) {
        if (account.type.server || Account.read(store).none { it.id == account.id && it.type == account.type }) return@synchronized
        val defaults = store.json(DEFAULTS)
        if (defaults.optString(account.type.name) != account.id) {
            defaults.put(account.type.name,account.id)
            store.put(DEFAULTS,defaults)
        }
    }
    fun secret(store: Vault, type: Provider): String = preferred(store,type)?.secret.orEmpty()
    fun saved(store: Vault, type: Provider): Boolean = preferred(store,type)?.let {
        it.secret.isNotBlank() || it.refreshToken.isNotBlank()
    } == true
    fun replace(store: Vault, account: Account): Account = synchronized(store) {
        val merged = Account.upsert(Account.read(store),account)
        val updated = merged.first { it.sameIdentityAs(account) }
        Account.save(store,merged)
        select(store,updated)
        updated
    }
    fun remove(store: Vault, type: Provider): Boolean = synchronized(store) {
        val all = Account.read(store)
        val next = all.filterNot { it.type == type }
        if (next.size == all.size) return@synchronized false
        Account.save(store, next)
        store.update(DEFAULTS) { it.remove(type.name) }
        true
    }
}

object Servers {
    private const val QUARK_PC_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) quark-cloud-drive/2.5.20 Chrome/100.0.4896.160 Electron/18.3.5.4-b478491100 Safari/537.36 Channel/pckk_other_ch"
    private const val UC_PC_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) uc-cloud-drive/2.5.20 Chrome/100.0.4896.160 Electron/18.3.5.4-b478491100 Safari/537.36 Channel/pckk_other_ch"
    internal const val BAIDU_DLINK_UA = "pan.baidu.com"
    private const val BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/132.0.0.0 Safari/537.36"

    private fun origin(url: String) = url.toHttpUrl().let { Triple(it.scheme,it.host,it.port) }
    private fun jellyAuth(account: Account) = "MediaBrowser Client=\"LiuguangCinema\", Device=\"Android\", DeviceId=\"${account.id}\", Version=\"3.0\""
    private fun headers(a: Account): Map<String,String> = when (a.type) {
        Provider.DAV -> if (a.login.isNotBlank()) mapOf("Authorization" to Credentials.basic(a.login,a.secret,Charsets.UTF_8)) else emptyMap()
        Provider.JELLY, Provider.EMBY -> mapOf("X-Emby-Token" to a.secret, "Authorization" to jellyAuth(a))
        Provider.ALI -> mapOf("Authorization" to "Bearer ${a.secret}", "Referer" to a.type.web, "Origin" to a.type.web.trimEnd('/'), "User-Agent" to BROWSER_UA)
        Provider.QUARK -> mapOf("Cookie" to a.secret, "Referer" to a.type.web, "Origin" to a.type.web.trimEnd('/'), "User-Agent" to QUARK_PC_UA)
        Provider.UC -> mapOf("Cookie" to a.secret, "Referer" to a.type.web, "Origin" to a.type.web.trimEnd('/'), "User-Agent" to UC_PC_UA)
        Provider.BAIDU -> mapOf("Cookie" to a.secret, "Referer" to a.type.web, "User-Agent" to BROWSER_UA)
    }
    internal fun mappedHeaders(account: Account): Map<String,String> {
        require(account.type.browser)
        return headers(account)
    }
    internal fun mappedMediaHeaders(account: Account): Map<String,String> =
        if (account.type == Provider.BAIDU) mappedHeaders(account) + ("User-Agent" to BAIDU_DLINK_UA)
        else mappedHeaders(account)
    private suspend fun readRaw(url: String, headers: Map<String,String>, value: JSONObject? = null): WebResult =
        Net.read(url, headers, method = if (value != null) "POST" else "GET", body = value?.body(),
            publicOnly = false, follow = true)
    private suspend fun json(url: String, headers: Map<String,String>, value: JSONObject? = null): JSONObject =
        JSONObject(readRaw(url, headers, value).text())
    private suspend fun <T> optional(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
    private fun JSONObject.requireCloud(): JSONObject {
        if (optInt("errno",0) != 0 || optInt("status",200) !in 200..299 || optInt("code",0) != 0)
            throw UserProblem("网盘拒绝了这次请求，请检查登录状态和账户权限")
        return this
    }
    private suspend fun aliReply(account: Account, login: DriveFileLogin?, url: String, body: JSONObject): JSONObject {
        if (account.type != Provider.ALI || account.secret.isBlank()) loginError()
        if (login?.current() == false) AliSpaces.conflict()
        val reply = Net.read(url,headers(account),method="POST",body=body.body(),publicOnly=true,follow=false)
        currentCoroutineContext().ensureActive()
        if (login?.current() == false || reply.url != url || reply.code !in 200..299) AliSpaces.conflict()
        return try { JSONObject(reply.text()) } catch (_: JSONException) { AliSpaces.conflict() }
    }

    private suspend fun aliProfile(account: Account, login: DriveFileLogin?, discover: Boolean = true): Account {
        val verified = AliSpaces.verified(account,aliReply(account,login,AliSession.url(account,"profile"),JSONObject()))
        if (!discover || !AliSpaces.needsPersonalDrives(verified)) return verified
        AliSpaces.cachedDiscovery(verified)?.let { cached ->
            return if (cached.spaces == null) verified else verified.copy(aliSpaces = cached.spaces)
        }
        // Optional discovery cannot take away access to a verified default
        // drive. Qualified references are still checked against the final set.
        val scoped = withTimeoutOrNull(4_000L) {
            optional {
                AliSpaces.personalDrives(verified,aliReply(account,login,AliSession.url(account,"personalDrives"),JSONObject()))
            }
        }
        currentCoroutineContext().ensureActive()
        if (login?.current() == false) AliSpaces.conflict()
        AliSpaces.rememberDiscovery(verified,scoped?.aliSpaces)
        return scoped ?: verified
    }

    suspend fun verify(input: Account, store: Vault? = null): Account {
        if (input.type.server && !input.url.web()) throw UserProblem("请填写完整的服务器地址")
        if (input.type.server && input.url.toHttpUrl().let { it.query != null || it.fragment != null })
            throw UserProblem("服务器地址不能包含请求参数")
        if (input.secret.any(Char::isISOControl)) throw UserProblem("凭据格式异常")
        // An account chosen from the shared vault may have outlasted the
        // original access token. A newly scanned account is verified before save.
        val a = AliSession.active(input,store).copy(url = input.url.trimEnd('/'))
        return when (a.type) {
            Provider.DAV -> { folder(a); a }
            Provider.JELLY,Provider.EMBY -> {
                val reply = json("${a.url}/Users/AuthenticateByName", mapOf("Authorization" to jellyAuth(a),"X-Emby-Authorization" to jellyAuth(a)),
                    JSONObject().put("Username",a.login).put("Pw",a.secret))
                val result = a.copy(userId = reply.getJSONObject("User").getString("Id"), secret = reply.getString("AccessToken"))
                if (result.secret.isBlank() || result.userId.isBlank()) throw UserProblem("媒体服务器未提供会话")
                result
            }
            Provider.ALI -> {
                val login = store?.let { DriveFileLogin.begin(a,it) }
                val scoped = aliProfile(a,login,discover=false)
                // A synthetic multi-space root is not proof of directory access.
                if (a.aliWeb) driveFolder(scoped,path=AliSpaces.root(scoped,scoped.userId)) { url,body ->
                    aliReply(a,login,url,requireNotNull(body))
                }
                if (login?.current() == false) AliSpaces.conflict()
                scoped
            }
            Provider.QUARK, Provider.UC -> {
                val info = optional { json(a.type.web + "account/info", headers(a)) }
                val identity = accountInfoIdentity(info ?: JSONObject(), a.secret)
                val updated = a.copy(
                    userId = if (a.userId.isNotBlank() && info == null) a.userId else identity.userId.ifBlank { a.userId },
                    name = if (a.name.isBlank() || a.name == a.type.label) identity.name.ifBlank { a.name } else a.name)
                folder(updated)
                updated
            }
            Provider.BAIDU -> {
                val info = optional { json("https://pan.baidu.com/rest/2.0/xpan/nas?method=uinfo", headers(a)) }
                val identity = baiduIdentity(info, a.secret)
                val updated = a.copy(
                    userId = identity.userId.ifBlank { a.userId },
                    name = if (a.name.isBlank() || a.name == Provider.BAIDU.label) identity.name.ifBlank { a.name } else a.name)
                folder(updated)
                updated
            }
        }
    }
    suspend fun folder(account: Account, path: String = "", term: String = "", marker: String = "", store: Vault? = null): Folder {
        val a = AliSession.active(account,store)
        if (a.type == Provider.ALI) {
            val login = store?.let { DriveFileLogin.begin(a,it) }
            val scoped = aliProfile(a,login)
            val page = driveFolder(scoped,path,term,marker) { url,body ->
                aliReply(a,login,url,requireNotNull(body))
            }
            if (login?.current() == false) AliSpaces.conflict()
            return page
        }
        val auth = headers(a)
        val page = marker.toIntOrNull()?.coerceIn(1,10000) ?: 1
        return when(a.type) {
            Provider.DAV -> {
                val root = a.url.trimEnd('/') + "/"
                val target = path.ifBlank { root }.trimEnd('/') + "/"
                if (!allowedDav(root, target)) throw UserProblem("目录超出已授权服务器")
                val body = """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:displayname/><d:getcontentlength/><d:resourcetype/></d:prop></d:propfind>"""
                val data = Net.read(target, auth + ("Depth" to "1"), method = "PROPFIND",
                    body = body.toRequestBody("application/xml; charset=utf-8".toMediaType()))
                val files = withContext(Dispatchers.Default) { dav(data.text(), root, target) }
                Folder(files.filter { it.name.contains(term,true) })
            }
            Provider.JELLY,Provider.EMBY -> {
                val url = urlParams("${a.url}/Users/${a.userId}/Items", "ParentId" to path.ifBlank { null },
                    "SearchTerm" to term.ifBlank { null }, "Recursive" to term.isNotEmpty(), "StartIndex" to ((page-1)*100),
                    "Limit" to 100, "SortBy" to "IsFolder,SortName", "SortOrder" to "Descending,Ascending",
                    "Fields" to "Overview,MediaSources,RunTimeTicks", "EnableImages" to false)
                val data = json(url,auth)
                val entries = data.objects("Items").mapNotNull { row ->
                    val id = row.text("Id")
                    if (!id.matches(Regex("[a-zA-Z0-9_-]{1,128}"))) return@mapNotNull null
                    RemoteFile(id,row.text("Name"),row.optBoolean("IsFolder"),
                        row.objects("MediaSources").firstOrNull()?.optLong("Size") ?: 0,
                        row.text("MediaType") == "Audio",row.text("Overview").take(1024))
                }
                Folder(entries, if (data.optInt("TotalRecordCount") > page * 100) (page + 1).toString() else "")
            }
            else -> driveFolder(a,path,term,marker) { url,body -> json(url,auth,body) }
        }
    }

    /** List/search and share pages can report a smaller batch than requested.
     * A pre-transfer check also knows the actual number of unique rows seen. */
    internal fun numberedDrivePage(reply: JSONObject, page: Int, count: Int, limit: Int = 100,
                                    checkedRows: Int? = null): String {
        fun incomplete(): Nothing = throw UserProblem("网盘目录未能完整核对，请在网盘中确认")
        val data = reply.optJSONObject("data")
        val sources = listOfNotNull(data,reply,data?.optJSONObject("metadata"),reply.optJSONObject("metadata"))
        var flag: Boolean? = null
        for (source in sources) for (key in listOf("has_more","hasMore","_has_more")) {
            if (source.isNull(key)) continue
            val value = when (source.text(key).lowercase()) {
                "true","1" -> true
                "false","0" -> false
                else -> if (checkedRows != null) incomplete() else continue
            }
            if (flag == null) flag = value else if (flag != value && checkedRows != null) incomplete()
        }
        fun positive(vararg keys: String, maximum: Long = Long.MAX_VALUE) = sources.firstNotNullOfOrNull { source ->
            keys.firstNotNullOfOrNull { key -> source.text(key).toLongOrNull()?.takeIf { it in 1..maximum } }
        }
        val size = positive("_size","page_size","pageSize",maximum=limit.toLong())?.takeIf { it >= count } ?: limit.toLong()
        val total = positive("_total","total","total_count","totalCount")
        val observed = checkedRows?.toLong() ?: ((page-1)*size + count)
        if (checkedRows != null && (count > limit || total != null &&
            (total < observed || flag != null && flag != (total > observed)))) incomplete()
        val more = flag ?: if (total == null) count >= size else total > observed
        if (!more) return ""
        if (count == 0 || page >= 10_000) return if (checkedRows != null) incomplete() else ""
        return (page+1).toString()
    }
    // The caller owns session renewal and transport. Directory parsing alone
    // must never refresh credentials, select an account or save server data.
    internal suspend fun driveFolder(a: Account, path: String = "", term: String = "", marker: String = "",
                                     read: suspend (String,JSONObject?) -> JSONObject): Folder {
        val page = if (a.type == Provider.ALI || marker.isEmpty()) 1
            else marker.toIntOrNull()?.takeIf { it in 1..10_000 } ?: throw UserProblem("网盘分页无效，请刷新目录")
        return when (a.type) {
            Provider.ALI -> AliDirectory.folder(a,path,term,marker,read)
            Provider.BAIDU -> {
                val url = urlParams(baiduRoot + if (term.isEmpty()) "list" else "search", "web" to 1, "app_id" to 250528,
                    "dir" to if (term.isEmpty()) path.ifBlank { "/" } else "/", "key" to term.ifBlank { null },
                    "recursion" to 1,"page" to page,"num" to 100,"order" to "name","desc" to 0)
                val reply = read(url,null).requireCloud()
                val list = reply.getJSONArray("list")
                val entries = list.objects().map {
                    val dir = it.optInt("isdir") == 1
                    RemoteFile(it.text(if (dir) "path" else "fs_id"), it.text("server_filename"), dir, it.optLong("size"))
                }
                Folder(entries,numberedDrivePage(reply,page,list.length()))
            }
            Provider.UC,Provider.QUARK -> {
                val url = urlParams(uc(a.type,if (term.isEmpty()) "sort" else "search"),
                    "pdir_fid" to if (term.isEmpty()) path.ifBlank { "0" } else null, "q" to term.ifBlank { null },
                    "_page" to page,"_size" to 100,"_sort" to "file_type:asc,file_name:asc")
                val reply = read(url,null).requireCloud()
                val list = reply.getJSONObject("data").getJSONArray("list")
                val entries = list.objects().map {
                    RemoteFile(it.text("fid"),it.text("file_name"),it.optBoolean("dir") || it.optInt("dir") == 1,it.optLong("size"))
                }
                Folder(entries,numberedDrivePage(reply,page,list.length()))
            }
            else -> error("A cloud drive is required")
        }
    }
    internal fun uc(type: Provider, action: String) = if (type == Provider.UC)
        "https://pc-api.uc.cn/1/clouddrive/file/$action?pr=UCBrowser&fr=pc"
        else "https://drive-pc.quark.cn/1/clouddrive/file/$action?pr=ucpro&fr=pc"

    // Only a read-only request for an existing file's stream may be retried.
    // A timeout is not a denial, and a refusal, bad TLS or cancellation must
    // not be retried as a transport failure. Never wrap share/save in this.
    internal suspend fun <T> readPlayAddress(request: suspend (Long) -> T): T {
        currentCoroutineContext().ensureActive()
        return try { request(7) } catch (failure: java.io.IOException) {
            if (failure is javax.net.ssl.SSLException || failure is java.net.ProtocolException) throw failure
            currentCoroutineContext().ensureActive()
            request(6)
        }
    }

    internal fun allowDriveCookie(type: Provider, stream: String): Boolean {
        val url = runCatching { stream.toHttpUrl() }.getOrNull() ?: return false
        if (!url.isHttps || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            url.fragment != null || stream.hasSiteMarker()) return false
        return when (type) {
            Provider.QUARK,Provider.UC -> url.host.domain(type.realm)
            Provider.BAIDU -> url.host.domain("baidu.com") || url.host.domain("baidupcs.com")
            else -> false
        }
    }

    suspend fun play(account: Account, item: RemoteFile, store: Vault): Playback {
        val a = AliSession.active(account,store)
        if (item.directory || item.id.isBlank()) throw UserProblem("请选择媒体文件")
        val credentials = headers(a)
        val login = if (a.type.browser || a.type == Provider.ALI) DriveFileLogin.begin(a,store) else null
        val drive = login?.let { selected ->
            if (a.type == Provider.ALI) return@let DriveFileAddress.ali(aliProfile(a,selected),item) { url,body ->
                aliReply(a,selected,url,body)
            }
            DriveFileAddress.resolve(a.type,item) { endpoint,query,seconds ->
                if (!selected.current()) throw UserProblem("网盘账号已变化，请重新选择文件")
                Net.read(endpoint,credentials,limit=1024*1024,publicOnly=true,follow=false,
                    method=if (query == null) "GET" else "POST",body=query?.body(),
                    timeoutSeconds=seconds,singleAttempt=true)
            }
        }
        val url = when (a.type) {
            Provider.DAV -> item.id.takeIf { allowedDav(a.url + "/", it) } ?: throw UserProblem("链接超出 WebDAV 目录")
            Provider.JELLY,Provider.EMBY -> {
                if (!item.id.matches(Regex("[a-zA-Z0-9_-]{1,128}"))) throw UserProblem("媒体 ID 无效")
                "${a.url}/${if (item.audio) "Audio" else "Videos"}/${item.id}/stream?static=true"
            }
            Provider.ALI -> requireNotNull(drive).address
            Provider.BAIDU,Provider.UC,Provider.QUARK -> requireNotNull(drive).address
        }
        if (!url.web()) throw UserProblem("服务未提供有权播放的媒体地址")
        val stream = if (!a.type.server && url.startsWith("http://")) "https://" + url.removePrefix("http://") else url
        val playHeaders = when (a.type) {
            Provider.DAV, Provider.JELLY, Provider.EMBY ->
                if (origin(stream) == origin(a.url)) credentials else mapOf("Referer" to a.url)
            Provider.ALI -> mapOf("Referer" to a.type.web, "Origin" to a.type.web.trimEnd('/'), "User-Agent" to BROWSER_UA)
            Provider.QUARK,Provider.UC,Provider.BAIDU -> mappedMediaHeaders(a) - "Cookie"
        }
        val film = singleFilm(item.name,stream,a.source,id = drive?.file ?: item.id).copy(remark = if (item.audio) "音乐" else a.name)
        val mark = store.resume(film)
        val playback = Playback(film, start = if (mark.finished) 0L else mark.position, headers = playHeaders, audio = item.audio,
            davRoot = if (a.type == Provider.DAV) a.url else "")
        return if (login != null) DriveMediaAccess.attach(playback,login,requireNotNull(drive)) else playback
    }

    internal fun allowedDav(root: String, url: String): Boolean = runCatching {
        val base = root.toHttpUrl()
        val next = url.toHttpUrl()
        url.web() && origin(root) == origin(url) &&
            next.username.isEmpty() && next.password.isEmpty() && next.fragment == null &&
            next.encodedPath.startsWith(base.encodedPath.trimEnd('/') + "/") &&
            next.pathSegments.none { it == "." || it == ".." || '/' in it || '\\' in it } && next.query == null
    }.getOrDefault(false)
    fun dav(raw: String, root: String, target: String): List<RemoteFile> {
        val files = mutableListOf<RemoteFile>()
        var path = ""
        var title = ""
        var size = 0L
        var directory = false
        val value = StringBuilder()
        CatalogCodec.secureXml(raw, object: DefaultHandler() {
            override fun startElement(uri: String, local: String, tag: String, attrs: Attributes) {
                value.clear()
                when (tag.substringAfter(':').lowercase()) {
                    "response" -> { path = ""; title = ""; size = 0; directory = false }
                    "collection" -> directory = true
                }
            }
            override fun characters(ch: CharArray, start: Int, length: Int) { if (value.length < 8192) value.append(ch,start,length) }
            override fun endElement(uri: String, local: String, tag: String) {
                val text = value.toString().trim()
                when (tag.substringAfter(':').lowercase()) {
                    "href" -> path = target.toHttpUrl().resolve(text)?.toString().orEmpty()
                    "displayname" -> title = text
                    "getcontentlength" -> size = text.toLongOrNull() ?: 0
                    "response" -> if (path.trimEnd('/') != target.trimEnd('/') && allowedDav(root, path) && files.size < 10000) {
                        val name = title.ifBlank { URI(path).path.trimEnd('/').substringAfterLast('/') }
                        files.add(RemoteFile(path,name,directory,size))
                    }
                }
            }
        })
        return files.distinctBy { it.id }.sortedWith(compareByDescending<RemoteFile> { it.directory }.thenBy { it.name.lowercase() })
    }
}
