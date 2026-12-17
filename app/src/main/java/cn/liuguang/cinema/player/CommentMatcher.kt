package cn.liuguang.cinema.player

import cn.liuguang.cinema.data.Playback
import cn.liuguang.cinema.data.UserProblem
import cn.liuguang.cinema.data.Vault
import kotlinx.coroutines.*

internal data class CommentPreference(
    val source: String = AUTO, val auto: Boolean = false,
    val order: String = orders.first(), val aggregate: List<CommentSource> = providers
) {
    fun groups(hasAccount: Boolean): List<List<CommentSource>> {
        val sequence=if (source==AUTO) order.split(',') else listOf(source)
        return sequence.mapNotNull {
            when(it) {
                BILI -> listOf(CommentSource.Bili)
                AGGREGATE -> aggregate.takeIf(List<CommentSource>::isNotEmpty)
                DANDAN -> if (hasAccount) listOf(CommentSource.Dandan) else null
                else -> null
            }
        }
    }
    companion object {
        const val AUTO="auto"
        const val BILI="bilibili"
        const val AGGREGATE="aggregate"
        const val DANDAN="dandanplay"
        const val ORIGINAL="origin"
        val choices=linkedMapOf(AUTO to "智能匹配", DANDAN to "弹弹play", BILI to "哔哩哔哩",
            AGGREGATE to "其他聚合", ORIGINAL to "来源自带 / 本地文件")
        val providers=listOf(CommentSource.Tencent,CommentSource.Iqiyi,CommentSource.Aiyifan,CommentSource.Renren)
        val orders=listOf("bilibili,aggregate,dandanplay","bilibili,dandanplay,aggregate","aggregate,bilibili,dandanplay",
            "aggregate,dandanplay,bilibili","dandanplay,bilibili,aggregate","dandanplay,aggregate,bilibili")
        fun describe(order: String) = order.split(',').joinToString(" → ") { choices.getValue(it) }
        fun switch(source: CommentSource) = "dm.provider."+source.name.lowercase()
        fun read(v: Vault) = CommentPreference(v.string("dm.source").takeIf { it in choices } ?: AUTO,
            v.flag("dm.auto"),v.string("dm.order").takeIf { it in orders } ?: orders.first(),
            providers.filter { v.flag(switch(it),true) })
    }
}

/** Owned by the playback UI. Reserve before opening a URI or starting HTTP,
 * so an older response cannot displace a later choice, even on A → B → A. */
internal class CommentLoads {
    private var generation = 0L
    private var manual = false
    fun invalidate() { generation++; manual=false }
    fun begin(automatic: Boolean): Long? {
        if (automatic && manual) return null
        manual = !automatic
        return ++generation
    }
    fun valid(ticket: Long, key: String, active: String?) = ticket==generation && key==active
    fun finish(ticket: Long) { if (ticket==generation) manual=false }
    fun importing() = manual
}

internal data class ReadyComments(val window: CommentWindow, val cues: List<TimedText.Cue>)

/** Conservative matching: prefer a verified year, require an exact episode number for series,
 * and hand ambiguous choices back to manual search. Never send a file path or a stream URL. */
internal object CommentMatcher {
    private val mediaExtension=Regex("""(?i)\.(mp4|avi|mkv|ts|mov|flv|webm|m4v|iso|m3u8)$""")
    private val markup=Regex("""[\s·:：_\-–—，,。!！()（）]+""")
    fun title(item: Playback) = item.film.name.substringAfterLast('/').substringAfterLast('\\')
        .substringBefore('?').substringBefore('#').replace(mediaExtension,"").trim().take(80)
    fun maySend(item: Playback, privateMode: Boolean, fromCatalog: Boolean): Boolean {
        val name=item.film.name
        return fromCatalog && !privateMode && !item.audio && !item.live && item.cast==null && item.cacheId.isEmpty() &&
            item.film.site !in setOf("bili","local") && !item.film.site.startsWith("ephemeral:") &&
            !item.film.site.startsWith("server:") && name.length in 1..80 && name==title(item) &&
            name.none { it in "/\\?#=&@" || it.isISOControl() } && "://" !in name
    }

    private fun normalized(s: String) = s.lowercase().replace(markup,"")
    fun choose(shows: List<CommentSeries>, name: String, year: String): List<CommentSeries> {
        val target=normalized(name)
        if (target.isEmpty()) return emptyList()
        val exact=shows.filter { normalized(it.title)==target }
        val y=year.takeIf { it.matches(Regex("[12][0-9]{3}")) }
        val known=exact.map { it.year }.filter { it.matches(Regex("[12][0-9]{3}")) }.distinct()
        if (y==null && known.size>1) return emptyList()
        val valid=when {
            y==null || known.isEmpty() -> exact
            y !in known -> emptyList()
            else -> exact.filter { it.year==y }
        }
        return valid.groupBy { it.source }.values.mapNotNull { it.singleOrNull() }
    }

    fun episode(entries: List<CommentEpisode>, number: Int?, single: Boolean): CommentEpisode? {
        if (number!=null) return entries.singleOrNull { it.number==number }
        return if (single) entries.singleOrNull() else null
    }

    suspend fun match(api: CommentCatalog, item: Playback, groups: List<List<CommentSource>>,
                      stamp: Long, duration: Long, searching: (String)->Unit): ReadyComments? {
        val name=title(item)
        if (name.isBlank() || name.contains("://") || item.film.name.contains("://")) return null
        val number=CommentCatalog.number(item.episode.name.takeUnless { it == item.film.name }.orEmpty())
        val single=item.currentLine.episodes.size==1
        if (number==null && !single) return null
        var unavailable = false
        for (group in groups) {
            currentCoroutineContext().ensureActive()
            searching(group.joinToString("、") { it.label })
            val result=withTimeoutOrNull(12_000) {
                val candidates=api.search(name,group)
                unavailable = unavailable || candidates.failures.isNotEmpty()
                for (show in choose(candidates.shows,name,item.film.year)) {
                    try {
                        val entry=episode(api.episodes(show,number),number,single) ?: continue
                        val match=CommentMatch(show.source,entry,show.title)
                        val window=CommentWindow(api,match,"","")
                        var cues=emptyList<TimedText.Cue>()
                        window.update(stamp,duration) { cues=it }
                        if (cues.isNotEmpty()) return@withTimeoutOrNull ReadyComments(window,cues)
                    } catch (ex: CancellationException) { throw ex }
                    catch (_: Exception) { unavailable=true }
                }
                null
            }
            currentCoroutineContext().ensureActive()
            if (result!=null) return result
        }
        if (unavailable) throw UserProblem("部分弹幕源暂时不可用，可稍后重试或手动搜索")
        return null
    }
}
