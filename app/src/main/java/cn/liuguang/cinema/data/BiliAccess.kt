package cn.liuguang.cinema.data

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Only BiliClient can add this in-memory receipt to a resolved episode. No
 * cookie, account identifier, CDN address or site-provided label belongs here. */
class BiliAccess internal constructor(
    internal val episodeId: String,
    internal val revision: Long,
    internal val allowed: Boolean,
    internal val signedIn: Boolean,
    internal val hint: String,
    internal val owner: Site? = null,
    private val siteConsent: String? = null
) {
    internal fun usable(current: Long, privateMode: Boolean) =
        !signedIn || allowed && !privateMode && current == revision

    internal fun usable(store: Vault) = usable(store.biliRevision.value, store.flag("private")) &&
        (!signedIn || owner == null || siteConsent == null || SiteAccounts(store).biliConsent(owner) == siteConsent)
    override fun toString() = "BiliAccess"
}

internal class BiliPermissionProblem(message: String, val expired: Boolean = false) : UserProblem(message)

internal fun Catalog.biliOrigin(store: Vault, film: Film): Boolean {
    if (store.flag("private")) return false
    if (film.site == "bili") return true
    val site = find(film.site) ?: return false
    return authorized(site) && siteAccounts.biliConsent(site) != null
}

/** Reissue only the exact official part selected by the original resolution.
 * No second spider invocation and no reinterpretation of a refreshed share. */
internal suspend fun Catalog.refreshBili(store: Vault, item: Playback): Playback {
    val access = item.biliAccess ?: throw UserProblem("请重新打开本集")
    val revision = store.biliRevision.value
    fun valid() = access.allowed && access.usable(store) && item.resolvedIndex == item.index && !item.live &&
        item.cacheId.isEmpty() && item.cast == null && biliOrigin(store,item.film) &&
        (if (item.film.site == "bili") access.owner == null else access.owner != null && find(item.film.site) === access.owner) &&
        store.biliRevision.value == revision && store.string("bili.session").isNotEmpty()
    if (!valid()) throw UserProblem("站点或账号已变化，请重新打开本集")
    val updated = BiliClient.resolve(store,item,episodeId=access.episodeId,owner=access.owner)
    currentCoroutineContext().ensureActive()
    if (!valid() || updated.biliAccess?.signedIn != true) throw UserProblem("账号已变化，请重新打开本集")
    return updated
}
