package cn.liuguang.cinema.link

import cn.liuguang.cinema.data.UserProblem
import cn.liuguang.cinema.ui.SpiderActionField
import cn.liuguang.cinema.ui.SpiderActionModel
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder

/** Session-local projection only. No credentials, component field keys, choice
 * values, raw commands or response templates belong on the paired computer. */
internal class LinkedPrivacy(values: Set<String>) {
    private val secrets = values.filter { it.isNotEmpty() }.distinct().sortedByDescending { it.length }
    private fun sensitive(value: String, form: Boolean): Boolean = assignments.containsMatchIn(value) ||
        (form && formAssignments.containsMatchIn(value)) ||
        secrets.any(value::contains)

    fun confidential(value: String): Boolean = sensitiveText(value,false)
    private fun formSecret(value: String): Boolean = sensitiveText(value,true)

    private fun sensitiveText(value: String, form: Boolean): Boolean {
        if (sensitive(value,form)) return true
        if ('%' !in value) return false
        var decoded = value
        repeat(2) {
            // A stray percent (e.g. "80%") must not mask encoded secrets
            // later in the same caption or input.
            val encoded = strayPercent.replace(decoded,"%25")
            decoded = runCatching { URLDecoder.decode(encoded,"UTF-8") }.getOrNull() ?: return true
            if (sensitive(decoded,form)) return true
            if ('%' !in decoded) return false
        }
        return false
    }

    fun text(value: String, limit: Int = 2048): String {
        if (confidential(value)) return "内容已隐藏，请在手机查看"
        return value.take(limit).filter { it == '\n' || !it.isISOControl() }
    }

    // Check before writing a frame. Text may come from ordinary metadata, a filter,
    // an image address or an exception converted to an action, not just a form.
    fun check(value: Any?, depth: Int = 0) {
        if (depth > 18) throw UserProblem("large")
        when (value) {
            is JSONObject -> value.keys().forEach { name ->
                if (confidential(name)) throw UserProblem("phone")
                check(value.opt(name),depth+1)
            }
            is JSONArray -> repeat(value.length()) { check(value.opt(it),depth+1) }
            is String -> if (confidential(value)) throw UserProblem("phone")
        }
    }

    private fun hidden(field: SpiderActionField) = field.id.length !in 1..128 || field.id.any(Char::isISOControl) ||
        field.id.lowercase() in reserved || privateField(field.id,field.label+" "+field.tip) ||
        formSecret(field.value) || formSecret(field.id) || formSecret(field.label) || formSecret(field.tip) ||
        field.value.length > 2048 || field.value.any(Char::isISOControl) ||
        field.label.length > 256 || field.tip.length > 512 ||
        field.choices.size > 64 || field.choices.any { formSecret(it.first) || formSecret(it.second) }

    fun form(view: SpiderActionModel): JSONArray {
        if (view.fields.size > 16 || view.options.size > 64) return JSONArray()
        val duplicates = view.fields.map { it.id.lowercase() }.distinct().size != view.fields.size
        return JSONArray(view.fields.mapIndexed { index,field ->
            val blocked = duplicates || hidden(field)
            val row = JSONObject().put("id","f$index").put("name",text(field.label,256)).put("private",blocked)
            if (!blocked) {
                row.put("tip",text(field.tip,512))
                if (field.choices.isEmpty()) row.put("value",text(field.value))
                else {
                    val selected = field.choices.indexOfFirst { it.second == field.value }
                    row.put("value",if (selected < 0) "" else "v$selected")
                    row.put("choices",JSONArray(field.choices.mapIndexed { n,(label,_) ->
                        JSONObject().put("name",text(label,256)).put("value","v$n")
                    }))
                }
            }
            row
        })
    }

    fun submission(view: SpiderActionModel, inputs: Map<String,String>): Map<String,String> {
        if (view.fields.size > 16 || view.options.size > 64 || inputs.size != view.fields.size ||
            view.fields.distinctBy { it.id.lowercase() }.size != view.fields.size) throw UserProblem("phone")
        return view.fields.mapIndexed { index,field ->
            val input = inputs["f$index"] ?: throw UserProblem("unsupported")
            if (hidden(field) || formSecret(input) || input.length > 2048 || input.any(Char::isISOControl))
                throw UserProblem("phone")
            val value = if (field.choices.isEmpty()) input else {
                val n = input.removePrefix("v").toIntOrNull() ?: throw UserProblem("unsupported")
                if (input != "v$n") throw UserProblem("unsupported")
                field.choices.getOrNull(n)?.second ?: throw UserProblem("unsupported")
            }
            field.id to value
        }.toMap()
    }

    companion object {
        private val strayPercent = Regex("%(?![a-fA-F0-9]{2})")
        private val reserved = setOf("_confirmed","actionid","action","command","method","callback","__proto__","constructor","prototype")
        private val sensitiveNames = Regex("cookie|token|secret|password|passwd|authorization|api.?key|bduss|sessdata|__puus|__pus|__kps|bili_jct|passcode|验证码|短信码|手机号|口令|密码|凭证|令牌|密钥|提取码|授权码",RegexOption.IGNORE_CASE)
        private val formAssignments = Regex("""(?:token|passcode|验证码|短信码|手机号(?:码)?|密码|口令|密钥|凭证|令牌)["']?\s*[:=：]\s*\S""",RegexOption.IGNORE_CASE)
        private val assignments = Regex("""(?:cookie|sessdata|bduss|stoken|__puus|__pus|__kps|bili_jct|lg_site|access[-_]?token|refresh[-_]?token|authorization|password|passwd|api[-_]?key|client[-_]?secret)["']?\s*[:=：]\s*\S|(?:^|\s)bearer\s+\S+""",RegexOption.IGNORE_CASE)
        fun privateField(id: String,label: String) = sensitiveNames.containsMatchIn("$id $label")
    }
}
