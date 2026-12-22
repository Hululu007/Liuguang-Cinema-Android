package cn.liuguang.cinema.data

import cn.liuguang.cinema.catalog.componentId
import cn.liuguang.cinema.catalog.requiresDirectory
import cn.liuguang.cinema.ui.BiliSessionCheck
import cn.liuguang.cinema.ui.CredentialsInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.UUID

/** A request-local redaction set. Callers must never persist, log or serialize it.
 * Read every account, not only the current defaults: a cached component response
 * may still contain a previous owner's cookie. */
internal fun Vault.linkSensitiveValues(): Set<String> = synchronized(this) {
    buildSet {
        fun include(value: String) {
            if (value.length >= 6) add(value)
        }
        val bili = string("bili.session")
        include(bili)
        biliDirectory.verifiedCredentials(bili)?.cookie?.let { cookie ->
            include(cookie)
            cookie.split(';').forEach { include(it.substringAfter('=',"").trim()) }
        }
        include(json("bili.sync").text("proof"))
        for (account in Account.read(this@linkSensitiveValues)) {
            include(account.secret)
            include(account.refreshToken)
            if (account.type.browser) account.secret.split(';').forEach {
                include(it.substringAfter('=',"").trim())
            }
        }
    }
}

internal enum class SiteAccess { NATIVE, LINKED, RECEIVE, DETACHED, CHANGED, SHARED }

/** The stored relation is between one local site definition, the approved
 * archive bytes, a provider and a specific account. Never sync or back it up. */
internal class SiteAccounts(private val store: Vault) {
    companion object {
        const val KEY = "local.siteAccounts.v1"
        private const val LIMIT = 4096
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
        internal fun eligible(site: Site) = !site.fromPeer && site.requiresDirectory
        internal fun canShare(site: Site) = eligible(site) && site.isSpider && !site.script
        internal fun canDelegateScript(site: Site, login: LoginSite) = eligible(site) && site.script &&
            login in setOf(LoginSite.BILI,LoginSite.QUARK,LoginSite.UC,LoginSite.BAIDU)
        private fun key(site: Site, login: LoginSite) = site.hash + "." + login.name
        private fun repoKey(source: String, login: LoginSite) = "repo:" + source.sha256() + "." + login.name
        private fun originalKey(source: String, login: LoginSite) = "local.siteOriginal." + source.sha256() + "." + login.name
        private fun identity(account: Account) = (account.id + ":" + account.canonicalIdentity()).sha256()
        private val keyCharacters = Regex("[A-Za-z0-9._-]{5,48}")
        private val separators = Regex("[._-]")
        private val driveField = Regex("(uc|quark)\\.(__puus|__pus)",RegexOption.IGNORE_CASE)
        private val cookiePrefix = Regex("^Cookie *: *",RegexOption.IGNORE_CASE)
        private val digestPattern = Regex("[0-9a-f]{64}")
        private fun compact(key: String) = key.lowercase().replace(separators,"")
        // Match a complete provider and a complete field. In particular, a bare
        // token, an ambiguous Ali refresh key or an unrelated cookie stays local.
        fun alias(key: String): LoginSite? {
            if (!key.matches(keyCharacters)) return null
            driveField.matchEntire(key)?.let { return if (it.groupValues[1].equals("uc",true)) LoginSite.UC else LoginSite.QUARK }
            return when (compact(key)) {
                "quarkcookie","cookiequark","quarkpancookie","quarkdrivecookie","cookiequarkpan","panquarkcookie","quarkck" -> LoginSite.QUARK
                "uccookie","cookieuc","ucpancookie","ucdrivecookie","cookieucpan","panuccookie","ucck" -> LoginSite.UC
                "baiducookie","cookiebaidu","baidupancookie","bdcookie","baidudrivecookie","cookiebaidupan","panbaiducookie",
                "baidubduss","baidupanbduss","baiduck","bdck" -> LoginSite.BAIDU
                "bilicookie","bilibilicookie","cookiebili","cookiebilibili","bilisessdata","bilibilisessdata","bilick","bilibilick" -> LoginSite.BILI
                "aliaccesstoken","alipanaccesstoken","aliyunaccesstoken","aliyundriveaccesstoken" -> LoginSite.ALI
                else -> null
            }
        }
        /** A qualified field in a general settings file is unambiguous. In a
         * provider-specific file never project another provider into getAll().
         * Treat a host as an exact name only, never a URL or suffix match. */
        private fun namespaceOwner(namespace: String?): LoginSite? {
            if (namespace.isNullOrEmpty() || namespace.length > 48) return null
            val host = namespace.lowercase()
            return when (host) {
                "bilibili.com","www.bilibili.com" -> LoginSite.BILI
                "quark.cn" -> LoginSite.QUARK
                "uc.cn" -> LoginSite.UC
                "alipan.com","aliyundrive.com" -> LoginSite.ALI
                else -> alias("$host.cookie") ?: alias("$host.access_token")
                    ?: LoginSite.entries.firstOrNull { it.owns(host) }
            }
        }
        @JvmStatic fun preferenceKey(namespace: String?, name: String?): String? {
            if (name.isNullOrEmpty() || name.length > 48) return null
            val owner = namespaceOwner(namespace)
            val named = alias(name)
            if (named != null) return name.takeIf { owner == null || owner == named }
            if (owner == null) return null
            val field = when (name.lowercase()) {
                "cookie","sessdata","bduss","access_token","access-token","accesstoken","__puus","__pus" -> name
                else -> return null
            }
            return "${owner.name.lowercase()}.$field".takeIf { alias(it) == owner }
        }
        /** Some stores keep an individual cookie value under a provider-specific
         * key. An opaque lookup reference is not a valid individual cookie. */
        fun individualField(key: String): String? = when (compact(key)) {
            "bilisessdata","bilibilisessdata" -> "SESSDATA"
            "baidubduss","baidupanbduss" -> "BDUSS"
            else -> driveField.matchEntire(key)?.groupValues?.get(2)?.lowercase()
        }
        private fun cookieBody(input: String) = input.trim().replaceFirst(cookiePrefix,"")
        private fun pairs(input: String) = cookieBody(input).split(';').map(String::trim).filter(String::isNotBlank)
        /** A preferences editor may copy back a snapshot or delete individual
         * fields. Only a complete, changed credential can propose a login. */
        internal fun candidate(login: LoginSite, input: String, current: String): String? {
            if (input.length > 4096 || input.any { it.code !in 32..126 }) return null
            val value = cookieBody(input)
            if (cookiePrefix.containsMatchIn(value) || !valid(login,value)) return null
            val values = pairs(value)
            if (values.any { field ->
                    val key = field.substringBefore('=',"")
                    key.isEmpty() || key.any { it == ' ' || it == ':' }
                }) return null
            val names = values.map { it.substringBefore('=').trim().lowercase() }
            val principals = names.filter { it in setOf("sessdata","bduss","__pus","__puus") }
            if (principals.isEmpty() || principals.size != principals.distinct().size || principals.any { name ->
                when (name) {
                    "sessdata" -> login != LoginSite.BILI
                    "bduss" -> login != LoginSite.BAIDU
                    else -> login != LoginSite.UC && login != LoginSite.QUARK
                }
            }) return null
            if (current.isNotEmpty() && (values.sorted() == pairs(current).sorted() ||
                login == LoginSite.BILI && CredentialsInput.normalize(login,value) == CredentialsInput.normalize(login,current)))
                return null
            return value
        }
        fun valid(login: LoginSite, input: String): Boolean {
            if (input.length !in 1..4096 || input.any { it.code !in 32..126 } || !CredentialsInput.valid(login,input)) return false
            val names = pairs(input).filter { it.substringAfter('=',"").isNotBlank() }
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

    // A large approved component can contain hundreds of sites. Index a vault
    // snapshot once, including for synchronous native settings reads on Main.
    // Only configure/revoke parse mutable copies. Never mutate this snapshot.
    private var indexed: String? = null
    private var index = JSONObject()
    private fun grants(): JSONObject {
        val value = store.string(KEY,"{}")
        if (indexed !== value) {
            index = JSONObject(value)
            indexed = value
        }
        return index
    }
    private fun row(site: Site, login: LoginSite) = grants().optJSONObject(key(site,login))
    private fun repoRow(source: String, login: LoginSite) = grants().optJSONObject(repoKey(source,login))
    private fun effectiveRow(site: Site, login: LoginSite) = row(site,login) ?: repoRow(site.source,login)
    private fun digest(site: Site) = store.string(site.componentId)

    /** Whether the user explicitly chose the repository's own implementation for this service. */
    fun isUsingOriginalImpl(source: String, login: LoginSite): Boolean = synchronized(store) {
        source.isNotBlank() && store.flag(originalKey(source,login),false)
    }

    fun setUseOriginalImpl(source: String, login: LoginSite, original: Boolean) = synchronized(store) {
        if (source.isBlank()) return@synchronized
        store.put(originalKey(source,login),if (original) true else null)
    }

    fun status(site: Site, login: LoginSite): SiteAccess = synchronized(store) {
        if (!eligible(site) || isUsingOriginalImpl(site.source,login)) return@synchronized SiteAccess.NATIVE
        val siteEntry = row(site,login)
        if (siteEntry != null) {
            if (siteEntry.optBoolean("off")) return@synchronized SiteAccess.DETACHED
            if (store.flag("private") || siteEntry.text("component") != site.componentId ||
                siteEntry.text("jar") != digest(site)) return@synchronized SiteAccess.CHANGED
            val id = siteEntry.text("owner")
            // Script grants are a distinct, read-only record. Never reinterpret an
            // old native record or a malformed selection as script permission.
            if (site.script != siteEntry.optBoolean("script") || site.script &&
                (!canDelegateScript(site,login) || siteEntry.optBoolean("shared") || siteEntry.text("group").isNotBlank() ||
                    id.isEmpty() || siteEntry.text("id").isBlank() || !siteEntry.text("jar").matches(digestPattern)))
                return@synchronized SiteAccess.CHANGED
            return@synchronized if (id != current(login)) SiteAccess.CHANGED
            else if (id.isEmpty()) SiteAccess.RECEIVE
            else if (siteEntry.optBoolean("shared")) SiteAccess.SHARED else SiteAccess.LINKED
        }
        val repoEntry = repoRow(site.source,login) ?: return@synchronized SiteAccess.NATIVE
        if (repoEntry.optBoolean("off")) return@synchronized SiteAccess.DETACHED
        if (store.flag("private")) return@synchronized SiteAccess.CHANGED
        val id = repoEntry.text("owner")
        if (id.isEmpty() || id != current(login)) return@synchronized SiteAccess.CHANGED
        if (!digest(site).matches(digestPattern)) return@synchronized SiteAccess.NATIVE
        if (site.script) {
            if (canDelegateScript(site,login)) SiteAccess.LINKED else SiteAccess.NATIVE
        } else if (canShare(site)) {
            if (repoEntry.optBoolean("shared")) SiteAccess.SHARED
            else if (login == LoginSite.ALI) SiteAccess.NATIVE
            else SiteAccess.LINKED
        } else SiteAccess.NATIVE
    }

    fun repoStatus(source: String, sites: List<Site>, login: LoginSite): SiteAccess = synchronized(store) {
        if (source.isBlank() || store.flag("private")) return@synchronized SiteAccess.NATIVE
        val entry = repoRow(source,login)
        if (entry != null) {
            if (entry.optBoolean("off")) return@synchronized SiteAccess.DETACHED
            val id = entry.text("owner")
            if (id.isEmpty() || id != current(login)) return@synchronized SiteAccess.CHANGED
            return@synchronized if (entry.optBoolean("shared")) SiteAccess.SHARED else SiteAccess.LINKED
        }
        val states = sites.filter(::eligible).map { status(it,login) }
        when {
            states.any { it == SiteAccess.SHARED } -> SiteAccess.SHARED
            states.any { it == SiteAccess.LINKED } -> SiteAccess.LINKED
            states.any { it == SiteAccess.CHANGED } -> SiteAccess.CHANGED
            states.isNotEmpty() && states.all { it == SiteAccess.DETACHED } -> SiteAccess.DETACHED
            else -> SiteAccess.NATIVE
        }
    }

    /** Authorize the app's logged-in cloud/Bili account for the entire repository
     * (all compatible native components and script sites in one atomic grant). */
    fun configureRepository(source: String, sites: List<Site>, digests: Map<String,String>, login: LoginSite,
                            shared: Boolean, expectedLogin: Long, expectedAccess: Long): Int = synchronized(store) {
        val owner = current(login)
        if (source.isBlank() || store.flag("private") || owner.isBlank() ||
            expectedLogin != store.loginRevision(login) || expectedAccess != store.siteAccountRevision.value)
            throw UserProblem("账号或授权已变化，请重新打开")
        val useShared = shared || login == LoginSite.ALI
        val entries = store.json(KEY)
        val group = UUID.randomUUID().toString()
        val rKey = repoKey(source,login)
        entries.put(rKey,JSONObject().put("repo",true).put("source",source).put("owner",owner)
            .put("off",false).put("shared",useShared)
            .put("publicSearch",login == LoginSite.BILI).put("officialPlayback",login == LoginSite.BILI)
            .put("group",group).put("id",UUID.randomUUID().toString()))
        var count = 0
        for (site in sites) {
            if (!eligible(site) || site.source != source) continue
            val name = key(site,login)
            val jar = digests[site.hash]?.takeIf { it.matches(digestPattern) && it == digest(site) }
            if (jar == null) {
                entries.remove(name)
                continue
            }
            if (!entries.has(name) && entries.length() >= LIMIT) break
            if (site.script) {
                if (!canDelegateScript(site,login)) continue
                entries.put(name,JSONObject().put("component",site.componentId).put("jar",jar)
                    .put("owner",owner).put("off",false).put("shared",false)
                    .put("publicSearch",login == LoginSite.BILI)
                    .put("script",true).put("officialPlayback",login == LoginSite.BILI)
                    .put("id",UUID.randomUUID().toString()))
                count++
            } else if (canShare(site)) {
                entries.put(name,JSONObject().put("component",site.componentId).put("jar",jar)
                    .put("owner",owner).put("off",false).put("shared",useShared)
                    .put("publicSearch",login == LoginSite.BILI)
                    .put("group",group).put("id",UUID.randomUUID().toString()))
                count++
            }
        }
        store.put(originalKey(source,login),null)
        store.put(KEY,entries)
        dismiss()
        count
    }

    fun detachRepository(source: String, sites: List<Site>, login: LoginSite, expectedAccess: Long) = synchronized(store) {
        if (source.isBlank() || store.flag("private") || store.siteAccountRevision.value != expectedAccess)
            throw UserProblem("授权已变化，请重新打开")
        val entries = store.json(KEY)
        entries.remove(repoKey(source,login))
        for (site in sites) {
            if (site.source != source) continue
            val name = key(site,login)
            if (entries.has(name)) {
                entries.optJSONObject(name)?.put("owner","")?.put("off",true)?.put("shared",false)
                    ?.put("id",UUID.randomUUID().toString())?.remove("group")
            }
        }
        store.put(KEY,entries)
        dismiss()
    }

    /** An official Bili page may be resolved locally for an ordinary catalog.
     * A revoked or mismatched component must remain a guest, even on refresh. */
    fun biliConsent(site: Site): String? = synchronized(store) {
        if (site.fromPeer || store.flag("private")) return@synchronized null
        val entry = effectiveRow(site,LoginSite.BILI)
        if (site.script) {
            if (status(site,LoginSite.BILI) != SiteAccess.LINKED) return@synchronized null
            return@synchronized entry?.takeIf { it.optBoolean("officialPlayback") }
                ?.text("id")?.takeIf(String::isNotBlank)
        }
        when (status(site,LoginSite.BILI)) {
            SiteAccess.NATIVE -> ""
            SiteAccess.LINKED, SiteAccess.SHARED -> entry?.text("id")?.takeIf(String::isNotBlank)
            else -> null
        }
    }

    fun configure(site: Site, login: LoginSite, access: SiteAccess, expected: Long, jar: String, saving: Boolean = false) =
        storeAccess(site,login,access,expected,jar,saving,false,false)

    /** Explicit opt-ins are independent. The second applies only to host
     * playback of a selected official Bili link, never to a script request. */
    internal fun configureScript(site: Site, login: LoginSite, expected: Long, expectedAccess: Long, jar: String,
                                 publicSearch: Boolean = false, officialPlayback: Boolean = false) = synchronized(store) {
        if (!canDelegateScript(site,login) || expectedAccess != store.siteAccountRevision.value ||
            login != LoginSite.BILI && (publicSearch || officialPlayback)) throw UserProblem("账号或授权已变化")
        storeAccess(site,login,SiteAccess.LINKED,expected,jar,false,publicSearch,officialPlayback)
    }

    private fun storeAccess(site: Site, login: LoginSite, access: SiteAccess, expected: Long, jar: String,
                            saving: Boolean, publicSearch: Boolean, officialPlayback: Boolean) = synchronized(store) {
        if (!eligible(site) || store.flag("private") ||
            site.script && (saving || access == SiteAccess.SHARED || access == SiteAccess.RECEIVE ||
                access == SiteAccess.LINKED && !canDelegateScript(site,login)) ||
            (login == LoginSite.ALI && access in setOf(SiteAccess.LINKED,SiteAccess.RECEIVE)) ||
            !jar.matches(digestPattern) || jar != digest(site) || store.loginRevision(login) != expected)
            throw UserProblem("账号或组件已更改，请重新打开")
        val entries = store.json(KEY)
        val name = key(site,login)
        if (access == SiteAccess.NATIVE) entries.remove(name)
        else {
            if (access == SiteAccess.CHANGED) throw UserProblem("请重新选择账号")
            if (!entries.has(name) && entries.length() >= LIMIT) throw UserProblem("本站授权数量已达上限，请先解除不用的授权")
            val owner = if (access == SiteAccess.DETACHED) "" else current(login)
            if (access in setOf(SiteAccess.LINKED,SiteAccess.SHARED) && owner.isBlank() || access == SiteAccess.RECEIVE && owner.isNotBlank())
                throw UserProblem("登录状态已变化，请重新打开")
            val previous = entries.optJSONObject(name)
            val group = if (saving && access == SiteAccess.SHARED && previous?.text("owner") == owner)
                previous.text("group") else ""
            entries.put(name,JSONObject().put("component",site.componentId).put("jar",jar)
                .put("owner",owner).put("off",access == SiteAccess.DETACHED).put("shared",access == SiteAccess.SHARED)
                .put("publicSearch",login == LoginSite.BILI && access == SiteAccess.LINKED &&
                    (if (site.script) publicSearch else !saving ||
                        previous?.optBoolean("publicSearch") == true && previous.text("owner") == owner))
                .apply { if (site.script) put("script",true).put("officialPlayback",officialPlayback) }
                .put("id",UUID.randomUUID().toString()).apply { if (group.isNotEmpty()) put("group",group) })
        }
        store.put(KEY,entries)
        if (!saving) dismiss()
    }

    /** One explicit selection per repository + verified binary. No wildcard
     * authorizations: future sites, switched repositories and peer imports need
     * their own confirmation. A multi-select commits as one vault record. */
    class Selection(val sites: List<Site>, val jar: String)

    fun configureShared(sites: List<Site>, login: LoginSite, expected: Long, jar: String) =
        configureSelected(listOf(Selection(sites,jar)),login,expected,store.siteAccountRevision.value)

    fun configureSelected(groups: List<Selection>, login: LoginSite, expected: Long, expectedAccess: Long) = synchronized(store) {
        val owner = current(login)
        if (store.flag("private") || groups.isEmpty() || owner.isBlank() ||
            expected != store.loginRevision(login) || expectedAccess != store.siteAccountRevision.value)
            throw UserProblem("账号或授权已变化")
        val targets = LinkedHashMap<String,Pair<Site,String>>()
        for (selection in groups) {
            val sites = selection.sites
            val jar = selection.jar
            val source = sites.firstOrNull()?.source ?: throw UserProblem("没有已启用的站点")
            if (!jar.matches(digestPattern) || sites.any { !canShare(it) || it.source != source || digest(it) != jar })
                throw UserProblem("组件已变化")
            for (site in sites) targets[key(site,login)] = site to jar
        }
        val entries = store.json(KEY)
        if (entries.length() + targets.keys.count { !entries.has(it) } > LIMIT) throw UserProblem("授权数量已达上限")
        val group = UUID.randomUUID().toString()
        for ((name,target) in targets) {
            val (site,jar) = target
            entries.put(name,JSONObject().put("component",site.componentId)
                .put("jar",jar).put("owner",owner).put("off",false).put("shared",true)
                .put("group",group).put("id",UUID.randomUUID().toString()))
        }
        store.put(KEY,entries)
        dismiss()
    }

    private fun matchingBatch(entries: JSONObject, site: Site, login: LoginSite): List<JSONObject> {
        val group = entries.optJSONObject(key(site,login))?.text("group").orEmpty()
        if (group.isEmpty()) return emptyList()
        return entries.keys().asSequence().filter { it.endsWith("."+login.name) }
            .mapNotNull { entries.optJSONObject(it) }
            .filter { !it.optBoolean("off") && it.optBoolean("shared") && it.text("group") == group }.toList()
    }

    fun batchSize(site: Site, login: LoginSite) = synchronized(store) { matchingBatch(grants(),site,login).size }

    fun detachBatch(site: Site, login: LoginSite, expectedAccess: Long) = synchronized(store) {
        if (store.siteAccountRevision.value != expectedAccess || store.flag("private")) throw UserProblem("授权已变化")
        val entries = store.json(KEY)
        val batch = matchingBatch(entries,site,login)
        if (batch.isEmpty()) throw UserProblem("没有这批授权")
        for (entry in batch) entry.put("owner","").put("off",true).put("shared",false)
            .put("id",UUID.randomUUID().toString()).remove("group")
        store.put(KEY,entries)
        dismiss()
    }

    fun credential(b: Binding): String = synchronized(store) {
        if (!canShare(b.site) || live(b) != SiteAccess.SHARED) return@synchronized ""
        if (b.login == LoginSite.ALI) {
            val account = CloudCredentials.preferred(store,Provider.ALI) ?: return@synchronized ""
            // A renewable web grant stays in the host. A component receives
            // only its bearer access value, never the refresh credential.
            return@synchronized account.secret.takeIf {
                it.length in 1..8192 && it.all { c -> c in '!'..'~' } && it != account.refreshToken &&
                    (!account.aliWeb || account.expiresAt > System.currentTimeMillis())
            }.orEmpty()
        }
        val value = if (b.login == LoginSite.BILI) {
            // Keep the existing component read limit. A larger verified
            // visitor can only travel through the host's official request.
            biliRequestHeaders(b).getValue("Cookie").takeIf { valid(LoginSite.BILI,it) }
                ?: ("SESSDATA=" + store.string("bili.session"))
        } else CloudCredentials.secret(store,requireNotNull(b.login.provider))
        value.takeIf { valid(b.login,it) }.orEmpty()
    }

    /** Use the same verified visitor as local playback, bound to this vault and
     * session. A delegated reader receives only a marker; raw values are shared
     * solely via credential() after explicit consent for this component. */
    internal fun biliRequestHeaders(binding: Binding): Map<String,String> = synchronized(store) {
        check(binding.login == LoginSite.BILI && live(binding) in setOf(SiteAccess.SHARED,SiteAccess.LINKED))
        val session = store.string("bili.session")
        check(session.length in 1..4096 && session.none { it == ';' || it !in '!'..'~' })
        val proof = store.biliDirectory.verifiedCredentials(session)
        val login = "SESSDATA=$session"
        val extras = proof?.cookie?.split(';')?.map { it.trim() }
            ?.filterNot { it.substringBefore('=').equals("SESSDATA",true) }.orEmpty()
        val joined = (listOf(login) + extras).joinToString("; ")
        // BiliDirectory has already checked the account, accepted visitor
        // fields and expiry. Match its 8 KiB ceiling, not a preference write.
        val visitor = joined.takeIf { proof != null && it.length <= 8192 && it.all { c -> c in ' '..'~' } }
        mapOf("Cookie" to (visitor ?: login),
            "User-Agent" to (proof?.userAgent ?: BiliClient.BROWSER_UA), "Referer" to "https://www.bilibili.com/")
    }

    /** Earlier delegation grants covered identity and playback only. Keep that
     * scope until the user confirms the expanded Bili delegation on this site. */
    internal fun allowsPublicSearch(site: Site): Boolean = synchronized(store) {
        when (status(site,LoginSite.BILI)) {
            SiteAccess.SHARED -> true
            SiteAccess.LINKED -> effectiveRow(site,LoginSite.BILI)?.optBoolean("publicSearch") == true
            else -> false
        }
    }

    /** Refresh via the host's existing single-flight login transport before
     * creating a directory call. A synchronous preference read must never block
     * a component's main thread on a network request. */
    suspend fun refreshAccess(site: Site, transport: LoginTransport = officialLogin) {
        val login = LoginSite.ALI
        val (id,account) = synchronized(store) {
            if (status(site,login) != SiteAccess.SHARED) return
            val owner = CloudCredentials.preferred(store,Provider.ALI) ?: return
            if (!owner.aliWeb || owner.expiresAt > System.currentTimeMillis()+45_000L) return
            effectiveRow(site,login)?.text("id") to owner
        }
        val active = try { withTimeoutOrNull(15_000L) { AliSession.active(account,store,transport) } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
        currentCoroutineContext().ensureActive()
        if (active == null) throw UserProblem("阿里云盘续期失败，请检查网络或重新登录")
        synchronized(store) {
            if (effectiveRow(site,login)?.text("id") != id || status(site,login) != SiteAccess.SHARED ||
                active != CloudCredentials.preferred(store,Provider.ALI)) throw UserProblem("账号或授权已变化，请重新选择")
        }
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
        val repoKeys = sites.asSequence().map { "repo:" + it.source.sha256() }.toHashSet()
        pruneWhere { name,_ ->
            val prefix = name.substringBefore('.')
            if (prefix.startsWith("repo:")) prefix !in repoKeys else prefix !in hashes
        }
    }

    /** A reference is only a routing hint. The host also validates the original
     * Binder invocation and the live mapping on every read and response. */
    class Binding(val site: Site, val login: LoginSite, val id: String, val revision: Long, val jar: String,
                  val group: String, val accessRevision: Long, val proof: Long = 0L) {
        val marker = if (site.script) "" else "lg_site=" + id.replace("-","")
    }
    fun bindings(site: Site, jar: String): List<Binding> = synchronized(store) {
        if (!eligible(site) || store.flag("private") || store.string(KEY).isEmpty() || jar != digest(site)) return@synchronized emptyList()
        LoginSite.entries.mapNotNull { login ->
            if (isUsingOriginalImpl(site.source,login)) return@mapNotNull null
            val row = effectiveRow(site,login) ?: return@mapNotNull null
            if (row.optBoolean("off")) return@mapNotNull null
            val currentStatus = status(site,login)
            if (site.script && currentStatus != SiteAccess.LINKED) return@mapNotNull null
            if (row.optBoolean("repo") && currentStatus !in setOf(SiteAccess.LINKED,SiteAccess.SHARED)) return@mapNotNull null
            val id = row.text("id")
            val proof = if (login == LoginSite.BILI) store.biliDirectory.proofRevision() else 0L
            Binding(site,login,id,store.loginRevision(login),jar,row.text("group").ifBlank { id },store.siteAccountRevision.value,proof)
        }
    }
    fun live(b: Binding): SiteAccess = synchronized(store) {
        if (store.flag("private") || b.accessRevision != store.siteAccountRevision.value ||
            b.revision != store.loginRevision(b.login) || b.jar != digest(b.site) ||
            b.login == LoginSite.BILI && b.proof != store.biliDirectory.proofRevision() ||
            b.id != effectiveRow(b.site,b.login)?.text("id")) SiteAccess.CHANGED else status(b.site,b.login)
    }

    // A ticket is owned by the selected playback only. The actual reply
    // cookie stays in this account scope, outside all playback metadata.
    internal class MediaTicket
    private class Session(val owner: Binding,val cookies: DriveMediaCookies)
    private val mediaSessions = java.util.WeakHashMap<MediaTicket,Session>()
    internal fun mediaTicket(b: Binding, address: String, reply: WebResult): MediaTicket? = synchronized(store) {
        val provider = b.login.provider ?: return@synchronized null
        if (b.site.script || live(b) != SiteAccess.LINKED) return@synchronized null
        val state = DriveMediaCookies.read(provider,reply,address) ?: return@synchronized null
        mediaSessions.entries.removeAll { it.value.owner.accessRevision != b.accessRevision }
        MediaTicket().also { mediaSessions[it] = Session(b,state) }
    }

    /** Called only by the local network interceptor for an exact address
     * certified by SiteMediaAccess. Do not add these to playback metadata. */
    internal fun mediaHeaders(b: Binding, address: String, ticket: MediaTicket? = null): Map<String,String>? = synchronized(store) {
        val provider = b.login.provider ?: return@synchronized null
        if (b.site.script || live(b) != SiteAccess.LINKED || !Servers.allowDriveCookie(provider,address)) return@synchronized null
        val account = CloudCredentials.preferred(store,provider) ?: return@synchronized null
        if (!valid(b.login,account.secret)) return@synchronized null
        if (ticket == null) return@synchronized Servers.mappedMediaHeaders(account)
        val session = mediaSessions[ticket]?.takeIf { it.owner === b } ?: return@synchronized null
        val merged = session.cookies.merge(address,account.secret)
        if (merged.isBlank()) return@synchronized null
        Servers.mappedMediaHeaders(account.copy(secret=merged))
    }

    // Isolate singleton caches inside a component class loader as well as its
    // SharedPreferences. Only sites sharing the *same* set of batch approvals
    // within one repository can share a native runtime.
    fun scope(bindings: List<Binding>): String = synchronized(store) {
        if (bindings.isEmpty()) return@synchronized ""
        bindings.joinToString("|") { b ->
            b.login.name + ":" + b.group + ":" + live(b).name
        }.sha256()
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
    fun current(change: Change, now: Long) = synchronized(store) {
        !change.binding.site.script && changes.value === change && now < change.expires &&
            live(change.binding) in setOf(SiteAccess.LINKED,SiteAccess.SHARED,SiteAccess.RECEIVE)
    }
    fun propose(b: Binding, candidate: String, now: Long) = synchronized(store) {
        if (b.site.script) return@synchronized
        val state = live(b)
        if (state !in setOf(SiteAccess.LINKED,SiteAccess.SHARED,SiteAccess.RECEIVE) || candidate == b.marker ||
            changes.value?.let { current(it,now) } == true) return@synchronized
        val nextValue = if (candidate.isEmpty()) {
            if (state !in setOf(SiteAccess.LINKED,SiteAccess.SHARED)) return@synchronized
            ""
        } else SiteAccounts.candidate(b.login,candidate,credential(b)) ?: return@synchronized
        dismiss()
        val next = Change(b,nextValue.isEmpty(),now+90_000L)
        draft = nextValue
        changes.value = next
        // This also runs if no Activity is collecting the dialog flow.
        expiry.postAtTime({ dismiss(next) },next,android.os.SystemClock.uptimeMillis()+90_000L)
    }

    suspend fun confirm(change: Change, global: Boolean, validSite: (Site) -> Boolean) {
        val b = change.binding
        val login = b.login
        fun checkChange() {
            if (!validSite(b.site) || !current(change,android.os.SystemClock.elapsedRealtime()))
                throw UserProblem("请求已失效，请重新打开站点")
        }
        if (change.clear) {
            synchronized(store) {
                checkChange()
                configure(b.site,login,SiteAccess.DETACHED,b.revision,b.jar,saving=true)
                if (global) {
                    if (login == LoginSite.BILI) {
                        store.signOutBili()
                        BiliClient.clearCache()
                    } else {
                        val provider = requireNotNull(login.provider)
                        val selected = CloudCredentials.preferred(store,provider) ?: throw UserProblem("账号已变化")
                        if (!LocalAuthorization.removeAccount(store,selected)) throw UserProblem("账号已变化")
                    }
                }
            }
        } else {
            val shared = synchronized(store) { checkChange(); live(b) == SiteAccess.SHARED }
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
                configure(b.site,login,if (shared) SiteAccess.SHARED else SiteAccess.LINKED,store.loginRevision(login),b.jar,saving=true)
            })
        }
        store.flush()
    }
}
