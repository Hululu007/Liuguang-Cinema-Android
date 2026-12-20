package cn.liuguang.cinema.data

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** One commit path for sign-in from the account pages, a site, or a shared link.
 * A verified reply for a previous account selection must never undo logout or switching. */
internal object LocalAuthorization {
    /** A dialog can outlive token renewal or another login. Never save the
     * page's old list back over accounts added, removed or renewed meanwhile. */
    fun removeAccount(store: Vault, expected: Account): Boolean = synchronized(store) {
        if (expected.id.isBlank()) return@synchronized false
        val saved = Account.read(store)
        val current = saved.singleOrNull { it.type == expected.type && it.id == expected.id }
            ?: return@synchronized false
        if (!current.sameIdentityAs(expected) || current.canonicalIdentity() != expected.canonicalIdentity())
            return@synchronized false
        Account.save(store, saved.filterNot { it === current })
        if (!current.type.server) {
            val defaults = store.json("account.defaults")
            if (defaults.optString(current.type.name) == current.id)
                store.put("account.defaults",defaults.apply { remove(current.type.name) })
        }
        true
    }

    suspend fun commit(store: Vault, site: LoginSite, result: LoginStep, expected: Long,
                       beforeSave: () -> Unit = {}, afterSave: () -> Unit = {}): LoginStep {
        currentCoroutineContext().ensureActive()
        val saved = synchronized(store) {
            if (store.loginRevision(site) != expected) throw UserProblem("账号已变化，请重新确认授权")
            beforeSave()
            val value = when (result) {
                is LoginStep.Drive -> {
                    require(result.account.type == site.provider && !result.account.type.server)
                    LoginStep.Drive(CloudCredentials.replace(store,result.account))
                }
                is LoginStep.Bili -> {
                    require(site == LoginSite.BILI)
                    BiliClient.saveLogin(store,result)
                    result
                }
                else -> throw UserProblem("授权尚未完成")
            }
            afterSave()
            value to store.loginRevision(site)
        }
        if (site == LoginSite.BILI) {
            store.flush(BiliVaultRecord.KEY)
        } else {
            store.flush("accounts")
            store.flush("account.defaults")
        }
        currentCoroutineContext().ensureActive()
        if (store.loginRevision(site) != saved.second) throw UserProblem("账号已切换，请重新打开")
        return saved.first
    }
}
