package cn.liuguang.cinema.data

import org.json.JSONObject

/** Only compare stable release tags. VersionCode groups reserve two decimal
 * places each for minor and patch and must fit Android's positive range. */
internal data class AndroidRelease(val name: String, val code: Int) {
    companion object {
        private val stable = Regex("""v?([1-9][0-9]{0,5})\.(0|[1-9][0-9]?)(?:\.(0|[1-9][0-9]?))?""")
        fun read(json: JSONObject): AndroidRelease {
            if (json.opt("draft") != false || json.opt("prerelease") != false)
                throw UserProblem("没有可核对的正式版")
            return fromStableTag(json.text("tag_name"))
        }

        fun fromStableTag(tag: String): AndroidRelease {
            val parts = stable.matchEntire(tag)?.groupValues ?: throw UserProblem("没有可核对的正式版")
            val code = parts[1].toLong()*10000 + parts[2].toInt()*100 + parts[3].ifEmpty { "0" }.toInt()
            if (code !in 1L..2_100_000_000L) throw UserProblem("版本号超出范围")
            return AndroidRelease(tag.removePrefix("v"),code.toInt())
        }
    }
}
