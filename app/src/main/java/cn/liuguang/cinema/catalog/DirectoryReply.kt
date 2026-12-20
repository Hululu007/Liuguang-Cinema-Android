package cn.liuguang.cinema.catalog

import cn.liuguang.cinema.data.UserProblem
import com.github.catvod.crawler.Spider
import org.json.JSONObject
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** An inherited empty CatVod method is not a successful empty query. Keep this
 * protocol local to the Binder call. No component values or messages enter QA. */
internal enum class DirectoryGap(val op: String, val code: String, val message: String) {
    MISSING_SEARCH("search","missing-search","此组件没有实现搜索，请使用分类或其他站点"),
    EMPTY_SEARCH("search","empty-search","站点搜索没有返回数据，请重试或更换站点"),
    MISSING_PLAYER("player","missing-player","此组件没有实现播放解析，当前分集也没有可用直链"),
    PROXY_ONLY("player","missing-player","此组件只提供内置代理，当前分集没有可用的代理地址"),
    EMPTY_PLAYER("player","empty-player","站点播放接口未返回内容，请检查线路或授权状态"),
    GUARDED_PLAYER("player","guarded-player","站点未返回播放信息，请核对原站授权后重试");

    val marker get() = "!directory/$name"

    companion object {
        fun identify(op: String, raw: String, guarded: Boolean): DirectoryGap? {
            val gap = entries.firstOrNull { it.op == op && it.marker == raw } ?: return null
            return if (guarded && op == "player") GUARDED_PLAYER else gap
        }

        private fun inherited(spider: Spider, method: String, vararg args: Class<*>): Boolean = try {
            spider.javaClass.getMethod(method,*args).declaringClass == Spider::class.java
        } catch (_: ReflectiveOperationException) { false }
        catch (_: SecurityException) { false }
        catch (_: LinkageError) { false }

        // Only a concrete implementation can qualify a player-less directory.
        // Failing to reflect a method is never evidence of an override.
        private fun proxyImplemented(spider: Spider) = listOf("proxyLocal","proxy").any { name ->
            try { spider.javaClass.getMethod(name,Map::class.java).declaringClass != Spider::class.java }
            catch (_: ReflectiveOperationException) { false }
            catch (_: SecurityException) { false }
            catch (_: LinkageError) { false }
        }

        fun encode(spider: Spider, operation: String, raw: String, presented: Boolean, notice: String): String {
            // A component cannot opt itself into a host fallback by returning a wire marker.
            if (raw.startsWith("!directory/")) return if (operation == "player") GUARDED_PLAYER.marker else EMPTY_SEARCH.marker
            if (raw.isNotBlank()) return raw
            if (notice.isNotBlank()) return JSONObject().put("type","msg").put("msg",notice).toString()
            if (presented) return DirectoryDetailResult.CLOSED
            val string = String::class.java
            return when (operation) {
                "search" -> if (inherited(spider,"searchContent",string,java.lang.Boolean.TYPE,string) &&
                    inherited(spider,"searchContent",string,java.lang.Boolean.TYPE)) MISSING_SEARCH.marker else EMPTY_SEARCH.marker
                "player" -> when {
                    !inherited(spider,"playerContent",string,string,List::class.java) -> EMPTY_PLAYER.marker
                    proxyImplemented(spider) -> PROXY_ONLY.marker
                    else -> MISSING_PLAYER.marker
                }
                else -> error("Unexpected directory operation")
            }
        }
    }
}

internal class DirectoryGapProblem(val gap: DirectoryGap) : UserProblem(gap.message)

/** The device probe only observes counts and closed categories. Diagnostics
 * never need raw replies, user prompts or a second player request. */
internal class DirectoryPlayerProbe(
    val inspect: ((Shape) -> Unit)? = null,
    val recovered: (DirectoryGap) -> Unit
) : AbstractCoroutineContextElement(Key) {
    enum class Target { Own, Proxy, Media, External, Private, Unsupported, None }
    data class Shape(val line: Int,val parse: Boolean,val jx: Boolean,val choices: Int,
                     val target: Target,val denied: Boolean,val empty: Boolean)
    companion object Key : CoroutineContext.Key<DirectoryPlayerProbe>
}
