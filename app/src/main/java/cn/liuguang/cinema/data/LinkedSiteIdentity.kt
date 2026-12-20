package cn.liuguang.cinema.data

import java.net.URI
import java.util.Locale

/**
 * The desktop describes HTTP endpoints using Uri.AbsoluteUri. Match that spelling for
 * link messages only. Never rewrite a request URL, local grants, or a bookmark's key.
 * Do not turn an opaque component name, userinfo or a path separator into a URL alias.
 */
internal fun linkAddress(value: String): String {
    if (!value.startsWith("https://", true) && !value.startsWith("http://", true)) return value
    val candidate = if (value.web()) value else {
        // Uri.AbsoluteUri escapes, for example, a literal pipe in a query.
        // Validate the original authority independently. Never repair userinfo,
        // control characters, a backslash or an invalid authority.
        val start = value.indexOfAny(charArrayOf('/','?','#'),value.indexOf("://")+3)
        if (start < 0 || !value.substring(0,start).web() || value.any { it.isISOControl() || it == '\\' }) return value
        val suffix = value.substring(start)
        val encoded = buildString {
            append(value,0,start)
            suffix.forEachIndexed { index, c ->
                if (c in " \"<>^`{|}" || c == '%' && (index+2 >= suffix.length ||
                        suffix[index+1].digitToIntOrNull(16) == null || suffix[index+2].digitToIntOrNull(16) == null)) {
                    append('%')
                    append(c.code.toString(16).uppercase(Locale.ROOT))
                } else append(c)
            }
        }
        if (!encoded.web()) return value
        encoded
    }
    return runCatching {
        val uri = URI(candidate)
        val scheme = uri.scheme.lowercase(Locale.ROOT)
        val authority = uri.rawAuthority.lowercase(Locale.ROOT)
            .removeSuffix(if (scheme == "http") ":80" else ":443")
        val path = uri.rawPath.orEmpty().ifEmpty { "/" }
        val suffix = path + (uri.rawQuery?.let { "?$it" } ?: "") + (uri.rawFragment?.let { "#$it" } ?: "")
        // Encode only the suffix. In particular, a Unicode authority stays Unicode.
        val escaped = if (suffix.all { it.code < 128 }) suffix
            else URI("https://link.invalid$suffix").toASCIIString().removePrefix("https://link.invalid")
        "$scheme://$authority$escaped"
    }.getOrDefault(value)
}

/** Keep the original IDN spelling when Android's request resolver encoded
 * it as an ASCII host. Only use the hint while it still resolves to this JAR.
 * Preserve the integrity suffix byte for byte. */
internal fun linkedBinary(binary: String, declaredAddress: String): String {
    val path = binary.substringBefore(';')
    val original = declaredAddress.takeIf { it.isNotEmpty() && it.web() &&
        absolute("https://link.invalid/",it) == path }
    return linkAddress(original ?: path) + binary.drop(path.length)
}

/** Built from the entire catalog snapshot, before checking sharing or trust.
 * If distinct local sites map to the same identity, neither can claim it.
 * Older archives may contain the exact, unambiguous local identifier. */
internal class LinkedSiteIndex(sites: List<Site>) {
    private val local = HashMap<String, Site>(sites.size)
    private val aliases = HashMap<String, Site>(sites.size)
    private val ambiguous = HashSet<String>()
    init {
        for (site in sites) {
            if (local.putIfAbsent(site.hash, site) != null) continue
            fun add(id: String) {
                val prior = aliases.putIfAbsent(id, site)
                if (prior != null && prior.hash != site.hash) ambiguous.add(id)
            }
            add(site.hash)
            if (site.linkHash != site.hash) add(site.linkHash)
        }
    }

    fun incoming(id: String): Site? = if (id in ambiguous) null else aliases[id]
    fun outgoing(id: String): String? = local[id]?.linkHash?.takeUnless { it in ambiguous }
    fun announce(shared: List<Site>): Map<String, Site> = buildMap {
        for (site in shared) {
            if (local[site.hash] !== site) continue
            val key = outgoing(site.hash) ?: continue
            put(key, site)
        }
    }
}
