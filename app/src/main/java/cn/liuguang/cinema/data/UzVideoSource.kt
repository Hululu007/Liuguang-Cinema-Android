package cn.liuguang.cinema.data

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/** Only public video descriptors can become reviewable scripts. The UZ
 * subscription is data, never an executable environment or a grant. */
internal class UzVideoSource private constructor(
    val script: String, val home: String, val type: Int, private val version: String,
    private val instanceHash: String
) {
    val scope get() = listOf(type.toString(),home,version,instanceHash).joinToString("\n").sha256()
    fun site(name: String): JSONObject {
        val key = "uz-" + (type.toString() + "\n" + script).sha256().take(24)
        val ext = JSONObject().put("script",script).put("uzType",type).put("webSite",home).put("version",version)
        if (type == 100) ext.put("instanceHash",instanceHash)
        return JSONObject().put("key",key).put("name",name).put("type",3).put("api",API).put("ext",ext)
    }
    companion object {
        const val API = "uz.video"
        private val gated = setOf("codeid","sid","verifylink","saltapp2backend","saltbackend2app","encrypted")
        private val environment = setOf("env","environment","cookie","setcookie","token","accesstoken",
            "refreshtoken","authorization","password","apikey")
        private fun fieldName(key: String) = key.trim().lowercase().replace("_","").replace("-","")
        fun restrictedField(key: String) = fieldName(key).let { it in gated || it in environment }
        private val versionSyntax = Regex("[0-9A-Za-z._-]{1,48}")
        private val identifier = Regex("""[a-zA-Z_$][a-zA-Z0-9_$]{0,95}""")
        private val declaration = Regex("""\b(?:const|let|var)\s+([a-zA-Z_$][a-zA-Z0-9_$]{0,95})\s*=""")
        private val reserved = setOf("this","constructor","__proto__","prototype","eval","arguments",
            "globalThis","window","document","self","undefined","null","true","false","super")

        // A legacy manifest identifies a top-level instance. It is never
        // interpreted as JS, nor persisted in a site descriptor verbatim.
        fun instanceDigest(name: String) = name.takeIf { identifier.matches(it) && it !in reserved }?.sha256()

        fun restriction(key: String, value: String): String? {
            val field = fieldName(key)
            val content = value.trim()
            if (content.isEmpty() ||
                field == "encrypted" && (content == "0" || content.equals("false",true)) ||
                field in setOf("env","environment") && (content == "[]" || content == "{}")) return null
            return when (field) {
                in gated -> "protected"
                in environment -> "environment"
                else -> null
            }
        }
        fun restriction(row: JSONObject): String? {
            var reason: String? = null
            for (key in row.keys()) {
                if (!restrictedField(key)) continue
                val value = restriction(key,row.text(key)) ?: continue
                if (value == "protected") return value
                reason = value
            }
            return reason
        }

        fun publicHome(value: String): Boolean {
            val url = value.toHttpUrlOrNull() ?: return false
            return value.length <= 2048 && url.query == null && url.fragment == null &&
                !value.hasSiteMarker() && Net.isPublicEndpoint(value)
        }

        fun restore(ext: JSONObject): UzVideoSource? {
            if (restriction(ext) != null) return null
            val type = ext.optInt("uzType",-1)
            val script = (ext.opt("script") as? String)?.trim() ?: return null
            val home = (ext.opt("webSite") as? String)?.trim().orEmpty()
            if (type !in setOf(100,101) || script.length !in 1..4096 ||
                !Net.isPublicEndpoint(script) || script.hasSiteMarker() || '#' in script ||
                home.isNotEmpty() && !publicHome(home) || type == 100 && home.isEmpty()) return null
            val version = ext.text("version").takeIf { it.matches(versionSyntax) }.orEmpty()
            val digest = if (type == 100) {
                ext.text("instanceHash").takeIf { it.matches(Regex("[0-9a-f]{64}")) } ?: return null
            } else ""
            return UzVideoSource(script,home,type,version,digest)
        }

        /** Remove only complete, paired UZ development sections. Inspect
         * protection declarations even inside those sections. The digest
         * reviewed by the user always covers the untouched bytes. */
        private val note = Regex("""^\s*//\s*@([A-Za-z0-9_-]+)\s*[:：]\s*(.*)$""")
        private val skip = Regex("""^\s*//\s+ignore\s*$""")
        private val directory = Regex("""\b(?:getClassList|getVideoList|getSubclassVideoList|searchVideo)\s*(?:\(|:|=)""")
        data class Prepared(val code: String, val home: String, val instance: String)

        fun prepare(source: UzVideoSource, text: String): Prepared {
            var ignoring = false
            var home = source.home
            val code = StringBuilder()
            for (line in text.lineSequence()) {
                if (line.length <= 8192 && skip.matches(line)) {
                    ignoring = !ignoring
                    continue
                }
                val header = note.matchEntire(line)
                if (header != null) {
                    val key = header.groupValues[1]
                    val value = header.groupValues[2].trim()
                    if (restriction(key,value) != null)
                        throw UserProblem("此 UZ 扩展声明了验证、加密或环境依赖，请在原应用中使用")
                    if (key.equals("deprecated",true) && (value == "1" || value.equals("true",true)))
                        throw UserProblem("此 UZ 扩展已停用")
                    if (key.equals("webSite",true) && value.isNotBlank() && home.isEmpty()) {
                        if (!publicHome(value)) throw UserProblem("此 UZ 扩展未提供可用的公开主页")
                        home = value
                    }
                }
                if (!ignoring) code.append(line).append('\n')
            }
            if (ignoring) throw UserProblem("此 UZ 扩展的开发区段不完整")
            if (!directory.containsMatchIn(code)) throw UserProblem("未识别到公开的 UZ 视频目录接口")
            val instance = if (source.type == 100) {
                val declared = declaration.findAll(code).take(512).map { it.groupValues[1] }
                declared.firstOrNull { instanceDigest(it) == source.instanceHash }
                    ?: throw UserProblem("未找到清单指定的 UZ 视频目录实例")
            } else ""
            return Prepared(code.toString(),home,instance)
        }
    }
}
