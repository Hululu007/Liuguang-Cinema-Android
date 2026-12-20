package cn.liuguang.cinema.catalog

import cn.liuguang.cinema.data.UserProblem
import cn.liuguang.cinema.data.UzPlayerPage
import org.json.JSONObject

/** The isolate is untrusted. Never echo a state, exception, identifier or HTTP
 * code supplied by the script. Debug reports contain a closed classification
 * and only the last status code observed by the host's real HTTP client. */
internal object UzVideoIssue {
    private val labels = setOf("TYPE","REF","SYNTAX","RANGE","URI","JSON","UNDEF","NOTFN","MAP","GET",
        "CHILD","PARENT","NEXT","TRIM","MATCH","SPLIT","REPLACE","FIND","TEXT","ATTR","NOHTML",
        "ATTRMISS","ATTRINDEX","ATTRNODE","ATTRREAD","ATTRCALL","ATTRDATA","DATACHILD","HTML","REMOVE",
        "CLONE","SELECT","URL","BUFFER","LIST","CLASS","METHOD","OPTIONS","DOM","MESSAGE","TOAST","ENV",
        "SNIFF","SNIFFORIGIN","SNIFFOPTIONS","SNIFFMULTI","SNIFFHEADER","SNIFFUA","SNIFFSCRIPT","SNIFFPAGE",
        "AUDIO","MISSING","FORMAT","FILTER","PLAYER","UPSTREAM","UNKNOWN","BIND")

    fun problem(frame: JSONObject, status: Int, diagnostics: Boolean): UserProblem {
        val (kind,text) = when (frame.opt("state")) {
            "uzEnvironment" -> "ENV" to "此 UZ 扩展需要专属环境或原应用验证"
            "uzUnsupported" -> "UNKNOWN" to "当前隔离环境暂不支持此 UZ 扩展所需的功能"
            "uzBrowser" -> "SNIFFUA" to UzPlayerPage.BROWSER_NOTICE
            "uzPageBlocked" -> "SNIFF" to "此播放页需要额外的浏览器功能或音轨，请切换线路"
            "uzRejected" -> "UPSTREAM" to "UZ 视频扩展报告错误，请稍后重试或检查本站说明"
            "uzFormat" -> "FORMAT" to "UZ 视频扩展返回的目录格式不匹配"
            "uzFilter" -> "FILTER" to "此分类的筛选项已变化，请清空筛选后重试"
            "uzPlayer" -> "PLAYER" to "UZ 视频扩展未返回可直接播放的公开地址"
            "changed" -> "METHOD" to "脚本重复提交时参数已变化，已停止重发，请先核对原站状态"
            "method" -> "METHOD" to "此站点要求目录以外的访问方式，请使用其他片源"
            "missing" -> "MISSING" to "此脚本未提供该目录操作"
            "module" -> "MISSING" to "此 UZ 扩展需要额外的脚本模块"
            "rule" -> "SELECT" to "此站点使用未支持的网页规则，请切换站点"
            "syntax" -> "SYNTAX" to "UZ 脚本格式或语言版本不兼容"
            "reference" -> "REF" to "UZ 脚本依赖的函数或变量不可用"
            "type" -> "TYPE" to "UZ 脚本读取到的数据格式不匹配"
            "range" -> "RANGE" to "UZ 脚本超出可处理范围"
            else -> "UNKNOWN" to "UZ 站点未能读取此目录"
        }
        fun problem(message: String) = when (frame.opt("state")) {
            "uzBrowser", "uzPageBlocked" -> UzPlayerPage.Failure(message)
            else -> UserProblem(message)
        }
        if (!diagnostics) return problem(text)
        val code = (frame.opt("issue") as? String)?.takeIf { it in labels } ?: kind
        val http = status.takeIf { it in 100..599 } ?: 0
        return problem("UZD $code H$http $text")
    }
}
