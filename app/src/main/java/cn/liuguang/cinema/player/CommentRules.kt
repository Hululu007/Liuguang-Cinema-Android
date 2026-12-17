package cn.liuguang.cinema.player

import cn.liuguang.cinema.data.RepositoryInput
import cn.liuguang.cinema.data.UserProblem
import cn.liuguang.cinema.data.Vault
import com.google.re2j.Pattern
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

internal data class BlockRule(val text: String, val regex: Boolean = false)
internal data class CommentRules(val words: String = "", val patterns: String = "", val basic: Boolean = true,
                                 val unreadable: Boolean = false) {
    fun entries() = words.lines()
        .map { it.trim() }.filter { it.isNotEmpty() }.map { BlockRule(it) } +
        patterns.lines().map { it.trim() }.filter { it.isNotEmpty() }.map { BlockRule(it,true) }

    fun save(store: Vault) {
        store.put("dm.rules",encode())
    }

    /** Operates on already parsed data, so removing a rule restores hidden comments without
     * a network request. Existing local lists created before the import limits still work. */
    suspend fun apply(cues: List<TimedText.Cue>): List<TimedText.Cue> {
        if (unreadable) throw UserProblem("屏蔽规则损坏，请在屏蔽页重置")
        if (!basic && words.isBlank() && patterns.isBlank()) return cues
        val ctx = currentCoroutineContext()
        val items = entries()
        val strings = items.filterNot { it.regex }.map { it.text.lowercase() }
        val expressions = items.filter { it.regex }.also {
            if (it.size>64) throw UserProblem("请在屏蔽页减少正则规则")
        }.map {
            Pattern.compile(it.text,Pattern.CASE_INSENSITIVE)
        }
        return cues.filterIndexed { index,cue ->
            if (index%64==0) ctx.ensureActive()
            val text=cue.text
            if (basic && text.length<=64 && solicit.matcher(text).matches()) return@filterIndexed false
            if (strings.isNotEmpty()) {
                val lower=text.lowercase()
                if (strings.any { lower.contains(it) }) return@filterIndexed false
            }
            expressions.none { it.matcher(text).find() }
        }
    }

    fun encode(): String = JSONObject().put("version",1).put("rules",JSONArray(entries().map {
        JSONObject().put("text",it.text).put("isRegex",it.regex)
    })).toString(2)

    companion object {
        const val LIMIT=256*1024
        private val solicit=Pattern.compile(
            """(?i)^\s*(?:(?:(?:请|欢迎)?加(?:微信|微|vx)|(?:广告|商务)合作\s*[:：]?\s*(?:微信|微|vx))\s*[:：]?\s*(?:[a-z][a-z0-9_-]{5,19}|1[3-9][0-9]{9})|(?:(?:请|欢迎)?(?:加|进)(?:qq)?群|qq群|群号|免费领券|扫码领红包)\s*[:：]?\s*[1-9][0-9]{4,11}|(?:全网)?低价(?:代充|代刷)(?:点券|会员|游戏币)?)\s*[！!。.]?\s*$""")

        fun read(store: Vault): CommentRules = restore(store.string("dm.rules"),store.flag("filter",true),
            store.string("blocked"),store.string("regex"))

        internal fun restore(saved: String, basic: Boolean, legacy: String, regex: String): CommentRules {
            if (saved.isNotBlank()) return try {
                // Read validated data. Compilation and matching stay off the UI thread.
                val rows=JSONObject(saved).getJSONArray("rules")
                require(rows.length()<=4096)
                val items=(0 until rows.length()).map {
                    val item=rows.getJSONObject(it)
                    BlockRule(item.getString("text"),item.getBoolean("isRegex"))
                }
                from(items,basic)
            } catch (_: Exception) {
                CommentRules(basic=basic,unreadable=true)
            }
            val words=if ('\n' in legacy || '\r' in legacy) legacy else legacy.replace(Regex("""[\s,，、]+"""),"\n")
            return CommentRules(words,regex,basic)
        }

        /** A user must be able to remove legacy entries even if the remaining list exceeds
         * today's import limits, or a different entry is a malformed older expression. */
        fun from(items: List<BlockRule>, basic: Boolean=true) =
            CommentRules(items.filterNot { it.regex }.joinToString("\n") { it.text },
                items.filter { it.regex }.joinToString("\n") { it.text },basic)

        fun normalize(input: List<BlockRule>): CommentRules {
            val rules = input.map { it.copy(text=it.text.trim()) }.distinctBy { it.regex to if (it.regex) it.text else it.text.lowercase() }
            if (rules.size>64) throw UserProblem("最多 64 条屏蔽规则")
            val patterns=rules.filter { it.regex }
            val text=patterns.joinToString("\n") { it.text }
            if (patterns.size>32 || text.length>4096) throw UserProblem("正则最多 32 条，共 4096 个字符")
            rules.forEachIndexed { i,r ->
                if (r.text.length !in 1..256 || r.text.any { it.isISOControl() })
                    throw UserProblem("第 ${i+1} 条请使用 1 至 256 个字符，不要换行")
                if (r.regex) try { Pattern.compile(r.text,Pattern.CASE_INSENSITIVE) }
                catch (_: com.google.re2j.PatternSyntaxException) { throw UserProblem("第 ${i+1} 条不符合 RE2 正则语法") }
            }
            return CommentRules(rules.filterNot { it.regex }.joinToString("\n") { it.text },text)
        }

        fun decode(raw: String): CommentRules {
            if (raw.toByteArray().size>LIMIT) throw UserProblem("规则文件不能超过 256 KB")
            val data=RepositoryInput.normalizeJson(raw.trimStart('\uFEFF')).trim()
            val list=if (data.startsWith("[")) JSONArray(data) else JSONObject(data).getJSONArray("rules")
            if (list.length()>1024) throw UserProblem("规则文件包含过多条目")
            val rules=(0 until list.length()).map { i ->
                when (val item=list.get(i)) {
                    is String -> BlockRule(item)
                    is JSONObject -> {
                        val value=(item.opt("text") ?: item.opt("Text")) as? String ?: throw UserProblem("第 ${i+1} 条缺少文本")
                        val type=item.opt("isRegex") ?: item.opt("IsRegex") ?: item.opt("regex") ?: false
                        if (type !is Boolean) throw UserProblem("第 ${i+1} 条的正则标记无效")
                        BlockRule(value,type)
                    }
                    else -> throw UserProblem("第 ${i+1} 条不是屏蔽规则")
                }
            }
            return normalize(rules)
        }
    }
}
