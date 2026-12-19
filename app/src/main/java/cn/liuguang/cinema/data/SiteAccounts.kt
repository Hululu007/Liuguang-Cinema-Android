package cn.liuguang.cinema.data

import cn.liuguang.cinema.catalog.componentId
import cn.liuguang.cinema.catalog.requiresDirectory
import cn.liuguang.cinema.ui.BiliSessionCheck
import cn.liuguang.cinema.ui.CredentialsInput
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.util.UUID

internal enum class SiteAccess { NATIVE, LINKED, RECEIVE, DETACHED, CHANGED }

/** The stored relation is between one local site definition, the approved
 * archive bytes, a provider and a specific account. Never sync or back it up. */
internal class SiteAccounts(private val store: Vault) {
    companion object {
        const val KEY = "local.siteAccounts.v1"
        private const val LIMIT = 256
        // A logout must outlive a future sign-in with the same provider ID.
        // Keep the explicit local block instead of exposing a stale private
        // cookie when the bridge is no longer linked to the previous owner.
        fun signedOut(store: Vault, remainingDrives: List<Account>? = null) = synchronized(store) {
            if (store.string(KEY).isEmpty()) return@synchronized
            val keep = remainingDrives?.mapTo(hashSetOf(),::identity)
            val entries = store.json(KEY)
            var changed = false
            for (name in entries.keys()) {
                val row = entries.optJSONObject(name) ?: continue
                val owner = row.text("owner")
                val bili = name.endsWith(".${LoginSite.BILI.name}")
                if (owner.isEmpty() || bili != (keep == null) || keep?.contains(owner) == true) continue
                row.put("off",true).put("owner","").put("id",UUID.randomUUID().toString())
                changed = true
            }
            if (changed) store.put(KEY,entries)
        }
        internal fun eligible(site: Site) = !site.fromPeer && site.isSpider && !site.script && site.requiresDirectory
        private fun key(site: Site, login: LoginSite) = site.hash + "." + login.name
        private fun identity(account: Account) = (account.id + ":" + account.canonicalIdentity()).sha256()
        fun alias(key: String): LoginSite? {
            if (key.length !in 6..32 || !key.matches(Regex("[A-Za-z0-9._-]+"))) return null
            return when (key.lowercase().replace(Regex("[._-]"),"")) {
                "quarkcookie","cookiequark","quarkpancookie" -> LoginSite.QUARK
                "uccookie","cookieuc","ucpancookie" -> LoginSite.UC
                "baiducookie","cookiebaidu","baidupancookie","bdcookie" -> LoginSite.BAIDU
                "bilicookie","bilibilicookie","cookiebili","cookiebilibili" -> LoginSite.BILI
                else -> null
            }
        }
        fun valid(login: LoginSite, input: String): Boolean {
            if (input.length !in 1..4096 || input.any { it.code !in 32..126 } || !CredentialsInput.valid(login,input)) return false
            val names = input.removePrefix("Cookie:").split(';').filter { it.substringAfter('=',"").isNotBlank() }
                .map { it.substringBefore('=').trim() }
            return when (login) {
                LoginSite.BILI -> "SESSDATA" in names
                LoginSite.QUARK, LoginSite.UC -> "__puus" in names || "__pus" in names
                LoginSite.BAIDU -> "BDUSS" in names
                else -> false
            }
        }
    }

    private fun current(login: LoginSite): String {
        if (login == LoginSite.BILI) return BiliClient.profile(store)?.let { ("bili." + it.id).sha256() }.orEmpty()
        return CloudCredentials.preferred(store,login.provider ?: return "")?.let(::identity).orEmpty()
    }
    fun label(login: LoginSite): String =
        if (login == LoginSite.BILI) BiliClient.profile(store)?.name?.ifBlank { login.label }.orEmpty()
        else CloudCredentials.preferred(store,requireNotNull(login.provider))?.name?.ifBlank { login.label }.orEmpty()

    private fun row(site: Site, login: LoginSite) = store.json(KEY).optJSONObject(key(site,login))
    private fun digest(site: Site) = store.string(site.componentId)
    fun status(site: Site, login: LoginSite): SiteAccess = synchronized(store) {
        if (!eligible(site) || login == LoginSite.ALI) return@synchronized SiteAccess.NATIVE
        val entry = row(site,login) ?: return@synchronized SiteAccess.NATIVE
        if (entry.optBoolean("off")) return@synchronized SiteAccess.DETACHED
        if (store.flag("private") || entry.text("jar") != digest(site)) return@synchronized SiteAccess.CHANGED
        val id = entry.text("owner")
        if (id != current(login)) SiteAccess.CHANGED
        else if (id.isEmpty()) SiteAccess.RECEIVE else SiteAccess.LINKED
    }

    fun configure(site: Site, login: LoginSite, access: SiteAccess, expected: Long, jar: String, saving: Boolean = false) = synchronized(store) {
        if (!eligible(site) || store.flag("private") || login == LoginSite.ALI ||
            !jar.matches(Regex("[0-9a-f]{64}")) || jar != digest(site) || store.loginRevision(login) != expected)
            throw UserProblem("账号或组件已更改，请重新打开")
        val entries = store.json(KEY)
        val name = key(site,login)
        if (access == SiteAccess.NATIVE) entries.remove(name)
        else {
            if (access == SiteAccess.CHANGED) throw UserProblem("请重新选择账号")
            if (!entries.has(name) && entries.length() >= LIMIT) throw UserProblem("本站授权数量已达上限，请先解除不用的授权")
            val owner = if (access == SiteAccess.DETACHED) "" else current(login)
            if (access == SiteAccess.LINKED && owner.isBlank() || access == SiteAccess.RECEIVE && owner.isNotBlank())
                throw UserProblem("登录状态已变化，请重新打开")
            entries.put(name,JSONObject().put("component",site.componentId).put("jar",jar)
                .put("owner",owner).put("off",access == SiteAccess.DETACHED).put("id",UUID.randomUUID().toString()))
        }
        store.put(KEY,entries)
        if (!saving) dismiss()
    }

    private fun pruneWhere(remove: (String,JSONObject) -> Boolean) = synchronized(store) {
        if (store.string(KEY).isEmpty()) return@synchronized
        val entries = store.json(KEY)
        val names = entries.keys().asSequence().filter { k ->
            entries.optJSONObject(k)?.let { remove(k,it) } != false
        }.toList()
        if (names.isNotEmpty()) {
            names.forEach(entries::remove)
            store.put(KEY,entries)
            dismiss()
        }
    }

    fun revoke(component: String) = pruneWhere { _,row -> row.text("component") == component }
    fun prune(sites: List<Site>) {
        val hashes = sites.asSequence().map { it.hash }.toHashSet()
        pruneWhere { name,_ -> name.substringBefore('.') !in hashes }
    }

    /** A reference is only a routing hint. The host also validates the original
     * Binder invocation and the live mapping on every read and response. */
    class Binding(val site: Site, val login: LoginSite, val id: String, val revision: Long, val jar: String) {
        val marker = "lg_site=" + id.replace("-","")
    }
    fun bindings(site: Site, jar: String): List<Binding> = synchronized(store) {
        if (!eligible(site) || store.flag("private") || store.string(KEY).isEmpty() || jar != digest(site)) return@synchronized emptyList()
        val entries = store.json(KEY)
        LoginSite.entries.filter { it != LoginSite.ALI }.mapNotNull { login ->
            val row = entries.optJSONObject(key(site,login)) ?: return@mapNotNull null
            Binding(site,login,row.text("id"),store.loginRevision(login),jar)
        }
    }
    fun live(b: Binding): SiteAccess = synchronized(store) {
        if (store.flag("private") || b.revision != store.loginRevision(b.login) || b.jar != digest(b.site) ||
            b.id != row(b.site,b.login)?.text("id")) SiteAccess.CHANGED else status(b.site,b.login)
    }

    class Change(val binding: Binding, val clear: Boolean, val expires: Long)
    private val changes = MutableStateFlow<Change?>(null)
    val pending = changes.asStateFlow()
    private val expiry by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private var draft = ""
    fun dismiss(change: Change? = null) = synchronized(store) {
        if (change == null || change === changes.value) {
            changes.value?.let { expiry.removeCallbacksAndMessages(it) }
            draft = ""
            changes.value = null
        }
    }
    fun propose(b: Binding, candidate: String, now: Long) = synchronized(store) {
        val state = live(b)
        if (state != SiteAccess.LINKED && state != SiteAccess.RECEIVE || candidate == b.marker ||
            changes.value?.let { now < it.expires } == true) return@synchronized
        if (candidate.isBlank()) {
            if (state != SiteAccess.LINKED) return@synchronized
        } else if (!valid(b.login,candidate)) return@synchronized
        dismiss()
        val next = Change(b,candidate.isBlank(),now+90_000L)
        draft = candidate
        changes.value = next
        // This also runs if no Activity is collecting the dialog flow.
        expiry.postAtTime({ dismiss(next) },next,android.os.SystemClock.uptimeMillis()+90_000L)
    }

    suspend fun confirm(change: Change, global: Boolean, validSite: (Site) -> Boolean) {
        val b = change.binding
        val login = b.login
        fun checkChange() {
            if (!validSite(b.site) || changes.value !== change || android.os.SystemClock.elapsedRealtime() >= change.expires ||
                live(b) !in setOf(SiteAccess.LINKED,SiteAccess.RECEIVE)) throw UserProblem("请求已失效，请重新打开站点")
        }
        if (change.clear) {
            synchronized(store) {
                checkChange()
                configure(b.site,login,SiteAccess.DETACHED,b.revision,b.jar,saving=true)
                if (global) {
                    if (login == LoginSite.BILI) {
                        store.put("bili.session",null)
                        store.put("bili.profile",null)
                        BiliClient.clearCache()
                    } else {
                        val provider = requireNotNull(login.provider)
                        val selected = CloudCredentials.preferred(store,provider) ?: throw UserProblem("账号已变化")
                        Account.save(store,Account.read(store).filterNot { it.type == provider && it.id == selected.id })
                        store.update("account.defaults") { it.remove(provider.name) }
                    }
                }
            }
        } else {
            val value = synchronized(store) { checkChange(); CredentialsInput.normalize(login,draft) }
            val result = if (login == LoginSite.BILI) LoginStep.Bili(BiliSessionCheck.verify(value),value)
                else LoginStep.Drive(Servers.verify(Account(requireNotNull(login.provider),login.label,secret=value)))
            currentCoroutineContext().ensureActive()
            LocalAuthorization.commit(store,login,result,b.revision, beforeSave={
                checkChange()
                val owner = when (result) {
                    is LoginStep.Drive -> CloudCredentials.preferred(store,result.account.type)?.sameIdentityAs(result.account)
                    is LoginStep.Bili -> BiliClient.profile(store)?.let { it.id == result.profile.id }
                    else -> false
                }
                if (owner == false) throw UserProblem("站点返回了其他账号，请在账号管理中单独登录")
            }, afterSave={
                configure(b.site,login,SiteAccess.LINKED,store.loginRevision(login),b.jar,saving=true)
            })
        }
        store.flush()
    }
}
