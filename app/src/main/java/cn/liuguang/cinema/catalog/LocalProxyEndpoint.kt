package cn.liuguang.cinema.catalog

import org.json.JSONArray
import org.json.JSONObject
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * Some verified catalogs build HTTP URLs for their own fixed loopback port.
 * Match their exact public builder or verified split-dispatch ABI. No
 * connection is made there. Convert the route back to the internal protocol
 * so the current catalog owns the request, including after a process restart.
 */
internal class LocalProxyEndpoint private constructor(private val prefix: String?, private val checked: Boolean = false,
                                                       private val mediaOnly: Boolean = false) {
    internal class Declaration(val address: LocalProxyEndpoint, val handler: Method)
    fun route(raw: String): String {
        if (raw.length > 16_384 || raw.any { it.isISOControl() } || '#' in raw) return raw
        if (prefix == null || checked) return checkedRoute(raw,prefix,mediaOnly)
        if (!raw.startsWith(prefix) || raw.length <= prefix.length) return raw
        return "proxy://do=" + raw.substring(prefix.length)
    }

    fun player(raw: String): String {
        if (raw.startsWith("http://")) return route(raw)
        if (!raw.trimStart().startsWith("{") || raw.length > 2 * 1024 * 1024) return raw
        val page = try { JSONObject(raw) } catch (_: org.json.JSONException) { return raw }
        var changed = false
        fun convert(item: Any?, depth: Int): Any {
            if (item == null || depth > 5) return item ?: JSONObject.NULL
            when (item) {
                is String -> return route(item).also { if (it != item) changed = true }
                is JSONArray -> for (i in 0 until minOf(item.length(),512)) item.put(i,convert(item.opt(i),depth+1))
                is JSONObject -> for (name in fields) if (item.has(name)) item.put(name,convert(item.opt(name),depth+1))
            }
            return item
        }
        convert(page,0)
        return if (changed) page.toString() else raw
    }

    fun playlist(raw: String): String = raw.lineSequence().joinToString("\n") { line ->
        if (line.trimStart().startsWith('#')) uri.replace(line) { "URI=\"" + route(it.groupValues[1]) + "\"" }
        else route(line.trim()).takeIf { it != line.trim() } ?: line
    }

    companion object {
        const val PROBE = "lgCinemaTest"
        // Only for a complete two-part bootstrap with its own loader and
        // proxyInvoke callback. These are SDK dispatch markers, not network
        // destinations. Other ports require an independent builder proof.
        fun split() = LocalProxyEndpoint(null)
        // -1 cannot be contacted as a socket. A verified instance which implements
        // the proxy contract can handle its own public media request in process.
        // This proof does not grant any bound port or register a global relay.
        fun hasProxyHandler(spider: com.github.catvod.crawler.Spider, owns: (Class<*>) -> Boolean): Boolean {
            val type = spider.javaClass
            if (!owns(type)) return false
            return try {
                listOf("proxyLocal","proxy").any { name ->
                    val method = type.getMethod(name,Map::class.java)
                    method.declaringClass != com.github.catvod.crawler.Spider::class.java &&
                        owns(method.declaringClass) && !Modifier.isStatic(method.modifiers) &&
                        !Modifier.isAbstract(method.modifiers) && Array<Any>::class.java.isAssignableFrom(method.returnType)
                }
            } catch (_: ReflectiveOperationException) { false }
            catch (_: LinkageError) { false }
        }
        fun instanceCallback(spider: com.github.catvod.crawler.Spider, owns: (Class<*>) -> Boolean): LocalProxyEndpoint? =
            if (hasProxyHandler(spider, owns)) LocalProxyEndpoint(unbound,checked=true,mediaOnly=true) else null
        private const val unbound = "http://127.0.0.1:-1/proxy?"
        private const val legacy = "http://127.0.0.1:9978/proxy?"
        private const val legacyLocalhost = "http://localhost:9978/proxy?"
        private val slot = Regex("[a-zA-Z0-9._-]{1,64}")
        private val forbiddenScheme = Regex("^(?:file|content|data|javascript|intent|jar|http|https|ftp|rtsp|rtmp):", RegexOption.IGNORE_CASE)
        private fun safeArgument(value: String): Boolean =
            value.none(Char::isISOControl) && value == value.trim() && '\\' !in value &&
                !value.startsWith("//") && value.split('/').none { it == ".." }

        // Some SDKs encode the nested media URL once. Check the same public
        // destination policy as plain URLs, then forward the original query
        // unchanged. Never expose an unverified opaque token as a route.
        private fun publicMedia(value: String): Boolean {
            if (!value.startsWith("aHR0c")) return cn.liuguang.cinema.data.Net.isPublicEndpoint(value)
            val safeAlphabet = '-' in value || '_' in value
            val bytes = try {
                val decoder = if (safeAlphabet) java.util.Base64.getUrlDecoder() else java.util.Base64.getDecoder()
                decoder.decode(value)
            } catch (_: IllegalArgumentException) { return false }
            val encoder = if (safeAlphabet) java.util.Base64.getUrlEncoder() else java.util.Base64.getEncoder()
            val canonical = encoder.encodeToString(bytes)
            if (value != canonical && value != canonical.trimEnd('=')) return false
            val url = bytes.toString(Charsets.UTF_8)
            return '\uFFFD' !in url && '#' !in url && safeArgument(url) &&
                cn.liuguang.cinema.data.Net.isPublicEndpoint(url)
        }

        private fun checkedRoute(raw: String, declared: String?, mediaOnly: Boolean): String {
            val prefix = when {
                declared != null -> {
                    val base = if (declared.endsWith("do=")) declared.removeSuffix("do=") else declared
                    base.takeIf { raw.startsWith(it) } ?: return raw
                }
                raw.startsWith(unbound) -> unbound
                raw.startsWith(legacy) -> legacy
                raw.startsWith(legacyLocalhost) -> legacyLocalhost
                else -> return raw
            }
            val query = raw.substring(prefix.length)
            val fields = query.split('&',limit=34)
            if (fields.size !in 2..33) return raw
            var doIndex = -1
            var doValue = ""
            val seen = mutableSetOf("site")
            for (i in fields.indices) {
                val field = fields[i]
                if ('=' !in field) return raw
                val key = field.substringBefore('=')
                if (!slot.matches(key) || !seen.add(key.lowercase())) return raw
                val value = try {
                    java.net.URLDecoder.decode(field.substringAfter('=').replace("+","%2B"),"UTF-8")
                } catch (_: IllegalArgumentException) { return raw }
                if (!safeArgument(value)) return raw
                if (key.equals("do", true)) {
                    if (!slot.matches(value)) return raw
                    doIndex = i
                    doValue = field.substringAfter('=')
                    continue
                }
                if (mediaOnly && key != "url" && !(key=="type" && slot.matches(value))) return raw
                if (key.equals("url",true)) {
                    if (!publicMedia(value)) return raw
                } else if (("://" in value || forbiddenScheme.containsMatchIn(value)) &&
                    !cn.liuguang.cinema.data.Net.isPublicEndpoint(value)) return raw
            }
            if (doIndex < 0 || mediaOnly && "url" !in seen) return raw
            if (doIndex == 0) return "proxy://$query"
            val reordered = buildList {
                add("do=$doValue")
                for (i in fields.indices) if (i != doIndex) add(fields[i])
            }
            return "proxy://" + reordered.joinToString("&")
        }
        // A public builder can explicitly declare any valid port or placeholder.
        private val allowed = Regex("""http://(?:127\.0\.0\.1|localhost):(-1|0|[1-9][0-9]{0,4})/proxy\?do=""")
        private val uri = Regex("URI=\"([^\"]+)\"")
        private val fields = setOf("url","urls","playUrl","play_url","data","list","video","src","subtitle","subt","values","v","result")
        /** An incomplete public facade delegates to its own bootstrap. Match
         * both halves of that ABI, never an archive or site name. */
        fun bootstrap(entry: Class<*>, facade: Class<*>, owns: (Class<*>) -> Boolean): Method? {
            if (entry === facade || !owns(entry) || !owns(facade) ||
                !Modifier.isPublic(entry.modifiers) || !Modifier.isPublic(facade.modifiers)) return null
            return try {
                val loader = entry.getDeclaredMethod("loader")
                val invoke = entry.getDeclaredMethod("proxyInvoke",Map::class.java)
                val handler = facade.getDeclaredMethod("proxy",Map::class.java)
                if (!exported(loader) || !ClassLoader::class.java.isAssignableFrom(loader.returnType) ||
                    !listOf(invoke,handler).all { exported(it) && Array<Any>::class.java.isAssignableFrom(it.returnType) } ||
                    facade.declaredMethods.any { it.name == "getProxyUrlDo" || it != handler && exported(it) }) null
                else invoke
            } catch (_: ReflectiveOperationException) { null }
            catch (_: LinkageError) { null }
        }

        // Older SDKs expose a base address and port instead of getProxyUrlDo.
        // Both must belong to the same class as proxy(Map), and agree exactly.
        // Only the /proxy?do= protocol on that origin can enter this callback.
        private val baseUrlPattern = Regex("""http://(127\.0\.0\.1|localhost):(-1|0|[1-9][0-9]{0,4})(?:/|/proxy|/proxy\?do=)?""")
        private fun declaredBase(type: Class<*>): LocalProxyEndpoint? {
            val baseMethod = try { type.getDeclaredMethod("getUrl") }
                catch (_: NoSuchMethodException) { type.getDeclaredMethod("getUrl",java.lang.Boolean.TYPE) }
            if (!exported(baseMethod) || baseMethod.returnType != String::class.java) return null
            val portMethod = try { type.getDeclaredMethod("getPort") } catch (_: NoSuchMethodException) { null }
            if (portMethod != null) {
                if (!exported(portMethod) || portMethod.returnType != Integer.TYPE) return null
                val port = portMethod.invoke(null) as Int
                if (port !in -1..65535) return null
                val base = (if (baseMethod.parameterCount == 0) baseMethod.invoke(null)
                    else baseMethod.invoke(null,true)) as? String ?: return null
                for (host in listOf("127.0.0.1","localhost")) {
                    val origin = "http://$host:$port"
                    if (base == origin || base == "$origin/" || base == "$origin/proxy" || base == "$origin/proxy?do=")
                        return LocalProxyEndpoint("$origin/proxy?do=",checked = true)
                }
                return null
            }
            val base = (if (baseMethod.parameterCount == 0) baseMethod.invoke(null)
                else baseMethod.invoke(null,true)) as? String ?: return null
            val match = baseUrlPattern.matchEntire(base) ?: return null
            val port = match.groupValues[2].toIntOrNull() ?: return null
            if (port !in -1..65535) return null
            return LocalProxyEndpoint("http://${match.groupValues[1]}:$port/proxy?do=",checked = true)
        }

        private fun exported(method: Method) =
            Modifier.isStatic(method.modifiers) && Modifier.isPublic(method.modifiers)

        /** Some archives provide both public SDK methods directly, without
         * an Init.loader bootstrap. Never borrow the host or another archive. */
        fun declaredBy(type: Class<*>, owns: (Class<*>) -> Boolean): Declaration? {
            if (!owns(type) || !Modifier.isPublic(type.modifiers)) return null
            return try {
                val handler = type.getDeclaredMethod("proxy",Map::class.java)
                if (!exported(handler) || !Array<Any>::class.java.isAssignableFrom(handler.returnType)) return null
                val builder = try { type.getDeclaredMethod("getProxyUrlDo",String::class.java) }
                    catch (_: NoSuchMethodException) {
                        return Declaration(declaredBase(type) ?: return null,handler)
                    }
                if (!exported(builder) || builder.returnType != String::class.java) return null
                val proof = builder.invoke(null,PROBE) as? String ?: return null
                Declaration(fromProbe(proof) ?: return null, handler)
            } catch (_: ReflectiveOperationException) { null }
            catch (_: LinkageError) { null }
        }
        fun fromProbe(proof: String): LocalProxyEndpoint? {
            if (!proof.endsWith(PROBE)) return null
            val prefix = proof.removeSuffix(PROBE)
            val port = allowed.matchEntire(prefix)?.groupValues?.get(1)?.toIntOrNull() ?: return null
            return if (port in -1..65535) LocalProxyEndpoint(prefix) else null
        }
    }
}
