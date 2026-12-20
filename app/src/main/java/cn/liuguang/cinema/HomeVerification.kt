package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.ScriptVisit
import cn.liuguang.cinema.data.BiliVerificationNeeded
import cn.liuguang.cinema.data.Site

/** Retain one failed, read-only page. Never use an opaque category from
 * another provider as text for the official verification search. */
internal class HomeVerification private constructor(
    private val site: Site, private val failed: PageState,
    private val access: Long, val visit: ScriptVisit?
) {
    val query = if (site.bili) failed.category else ""
    fun current(active: Site?, page: PageState, revision: Long) =
        active === site && failed === page && access == revision

    companion object {
        fun pending(site: Site, page: PageState, error: Throwable, access: Long,
                    visit: ScriptVisit?): HomeVerification? {
            if (error !is BiliVerificationNeeded || site.fromPeer) return null
            if (site.script && (page.category.isNotEmpty() || page.filters.isNotEmpty() || page.more ||
                    visit?.matches(site,access,"home","",1,false,false,false) != true)) return null
            return HomeVerification(site,page,access,visit?.takeIf { site.script })
        }
    }
}
