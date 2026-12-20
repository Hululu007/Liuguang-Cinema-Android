package cn.liuguang.cinema.data

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

private fun mediaIdentity(address: String): String? = address.toHttpUrlOrNull()
    ?.takeIf { it.fragment == null && it.isHttps && it.port == 443 && it.username.isEmpty() && it.password.isEmpty() }
    ?.toString()?.sha256()

private fun Playback.mediaSource(): String? {
    val original = film.lines.getOrNull(line)?.episodes?.getOrNull(index) ?: return null
    return "${film.identity}:$line:$index:${original.url.sha256()}"
}

// This placeholder is understood solely by the scoped directory bridge. Do
// not let a player echo it to a parser, a media origin or another component.
internal fun String.hasSiteMarker() = contains("lg",ignoreCase=true) &&
    markerSyntax.containsMatchIn(this)
private val markerSyntax = Regex("""lg(?:_|%5f)site(?:\s|%20)*(?:=|%3d)""", RegexOption.IGNORE_CASE)

/** Lives inside exactly one player invocation. A component's suggested URL,
 * cookie marker or CDN hostname alone can never issue a media grant. */
internal class SiteMediaCapture(request: Playback) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<SiteMediaCapture>
    private val issued = linkedMapOf<String,SiteAccounts.Binding>()
    private val tickets = mutableMapOf<String,SiteAccounts.MediaTicket>()
    private val source = request.mediaSource()
    private val site = request.film.site
    private val episode = request.film.lines.getOrNull(request.line)?.episodes?.getOrNull(request.index)?.url

    @Synchronized fun record(binding: SiteAccounts.Binding, original: String, addresses: Collection<String>,
                             ticket: (String) -> SiteAccounts.MediaTicket? = { null }) {
        if (site != binding.site.hash || original != episode) return
        val provider = binding.login.provider ?: return
        for (address in addresses) {
            if (issued.size >= 64) return
            if (address.hasSiteMarker() || !Servers.allowDriveCookie(provider,address) || !Net.isPublicEndpoint(address)) continue
            mediaIdentity(address)?.let { key ->
                issued[key] = binding
                tickets.remove(key)
                ticket(address)?.let { tickets[key] = it }
            }
        }
    }

    @Synchronized fun attach(item: Playback): Playback {
        if (issued.isEmpty() || item.live || item.cast != null || item.cacheId.isNotBlank() ||
            item.index != item.resolvedIndex || item.stream.isEmpty()) return item
        val selected = (listOf(item.stream) + item.streams.map { it.url }).mapNotNull(::mediaIdentity).toSet()
        val grants = issued.filter { (digest,b) -> digest in selected && item.film.site == b.site.hash }
        if (grants.isEmpty()) return item
        if (source == null || item.mediaSource() != source) return item
        return item.copy(siteMedia=SiteMediaAccess(source,grants,tickets.filterKeys(grants::containsKey)),publicOnly=true)
    }
}

/** Never serialize this object. Keep just the original episode fingerprint,
 * opaque bindings and signed URL fingerprints. The local player obtains the
 * current credential on each exact GET/HEAD, never on redirect or subresource. */
class SiteMediaAccess internal constructor(
    private val source: String,
    private val grants: Map<String,SiteAccounts.Binding>,
    private val tickets: Map<String,SiteAccounts.MediaTicket>
) {
    internal fun binding(item: Playback, address: String): SiteAccounts.Binding? {
        if (!item.publicOnly || item.live || item.cast != null || item.cacheId.isNotBlank() ||
            item.index != item.resolvedIndex || item.siteMedia !== this ||
            item.mediaSource() != source) return null
        val target = mediaIdentity(address) ?: return null
        if (target != mediaIdentity(item.stream)) return null
        return grants[target]?.takeIf { item.film.site == it.site.hash }
    }

    internal fun usable(owner: Catalog) = grants.values.distinct().all {
        owner.siteGrant(it.site) == it.jar && owner.siteAccounts.live(it) == SiteAccess.LINKED
    }

    // OkHttp may follow a redirect within a call, including a redirect back to
    // exactly the same URL. Bind one attempt to the original request, never to
    // the origin, a redirect target, or a whole HLS/DASH tree.
    internal class Attempt(private val original: String) {
        private val consumed = AtomicBoolean()
        fun take(method: String, address: String) = consumed.compareAndSet(false,true) &&
            (method == "GET" || method == "HEAD") && original == address
    }
    internal fun startCall() = Interceptor { chain ->
        val req = chain.request()
        chain.proceed(req.newBuilder().tag(Attempt::class.java,Attempt(req.url.toString())).build())
    }
    internal fun authorize(item: Playback, owner: Catalog) = Interceptor { chain ->
        val req = chain.request()
        val url = req.url.toString()
        if (!usable(owner)) throw IOException("站点账号授权已变化")
        val grant = if (req.tag(Attempt::class.java)?.take(req.method,url) == true) binding(item,url) else null
        if (grant == null) return@Interceptor chain.proceed(req)
        val headers = owner.siteAccounts.mediaHeaders(grant,url,tickets[mediaIdentity(url)])
            ?: throw IOException("站点账号授权已变化")
        val out = req.newBuilder().removeHeader("Authorization").removeHeader("X-Emby-Token")
        for ((name,value) in headers) out.header(name,value)
        val response = chain.proceed(out.build())
        if (!usable(owner)) {
            response.close()
            throw IOException("站点账号授权已变化")
        }
        // The response is visible to probes and follow-up request builders.
        // Keep the injected cookie local to this one transport transaction.
        response.newBuilder().request(req).removeHeader("Set-Cookie").removeHeader("Set-Cookie2").build()
    }
    override fun toString() = "SiteMediaAccess"
}
