package cn.liuguang.cinema.data

import org.json.JSONObject

/** A declared script, separate from a repository-wide CatVod JAR and from an HTTP T4 endpoint. */
internal data class ScriptSource(val entry: String, val rules: String?, val python: Boolean,
                                 val uzVideo: UzVideoSource? = null) {
    val uz get() = uzVideo != null
    val typeName get() = if (uz) "UZ 视频脚本" else if (python) "Python" else "JavaScript"
    val addresses get() = listOfNotNull(entry,rules)
    val identity by lazy { (typeName + "\n" + addresses.joinToString("\n") +
        (uzVideo?.let { "\n" + it.scope } ?: "")).sha256() }

    companion object {
        private fun language(value: String): String {
            val path=value.substringBefore(';').substringBefore('?').substringBefore('#')
            return path.substringAfterLast('.',"").lowercase()
        }
        fun resolve(site: Site): ScriptSource? {
            if (site.type != 3) return null
            if (site.api == UzVideoSource.API) {
                val source = UzVideoSource.restore(site.ext as? JSONObject ?: return null) ?: return null
                return ScriptSource(source.script,null,false,source)
            }
            val external = (site.ext as? String)?.trim() ?: (site.ext as? JSONObject)?.text("script").orEmpty()
            val api=site.api
            val file = when {
                language(api) in setOf("js","mjs","py") -> api
                api.lowercase() in setOf("csp_js","csp_drpy","csp_py","csp_python","js","py","python") ||
                    api.startsWith("py_") || api.startsWith("js_") -> external
                else -> return null
            }
            val kind=language(file)
            if (kind !in setOf("js","mjs","py")) return null
            val second=external.takeIf {
                it!=file && kind!="py" && language(it) in setOf("js","mjs") && it.length<=8192 &&
                    (it.substringBefore(';').web() || it.startsWith('.') || it.startsWith("file:") || it.startsWith("clan:"))
            }
            return ScriptSource(file,second,kind=="py")
        }
    }
}
