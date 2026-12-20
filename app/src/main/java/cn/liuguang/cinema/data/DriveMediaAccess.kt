package cn.liuguang.cinema.data

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/** A read-only lease for the explicitly selected personal account. It neither
 * grants access to a site nor carries the account's raw Cookie in Playback. */
internal class DriveFileLogin(
    val provider: Provider, val source: String,
    val current: () -> Boolean, private val read: () -> String?
) {
    fun cookie() = if (current()) read()?.takeIf { value ->
        value.isNotBlank() && value.all { it.code in 32..126 } && !value.hasSiteMarker()
    } else null

    companion object {
        fun begin(account: Account, store: Vault): DriveFileLogin = synchronized(store) {
            val source = account.source
            val type = account.type
            val revision = store.driveRevision.value
            fun saved() = Account.read(store).singleOrNull { it.source == source && it.type == type }
            val row = saved()
            if ((!type.browser && type != Provider.ALI) || row == null || row.secret.isBlank() || row.secret != account.secret ||
                row.userId != account.userId) throw UserProblem("网盘账号已变化，请重新选择文件")
            DriveFileLogin(type,source,{ store.driveRevision.value == revision }) {
                synchronized(store) { if (type.browser && store.driveRevision.value == revision) saved()?.secret else null }
            }
        }
    }
}

/** Transient and local to one selected drive file, including its seek requests.
 * No credential or signed media address is a reusable catalog permission. */
class DriveMediaAccess private constructor(
    private val login: DriveFileLogin,
    private val episodeKey: String,
    private val root: String,
    private val credentialed: Boolean,
    private val cookies: DriveMediaCookies?,
    internal val preview: Boolean,
    private val publicHeaders: Map<String,String>
) {
    companion object {
        private fun selection(item: Playback): String? {
            val row = item.film.lines.getOrNull(item.line)?.episodes?.getOrNull(item.index) ?: return null
            return listOf(item.film.identity,item.line,item.index,row.url.sha256(),item.cloudSource).joinToString(":")
        }

        internal fun attach(item: Playback, login: DriveFileLogin, reply: DriveFileAddress): Playback {
            require(item.film.site == login.source && item.film.id == reply.file && item.cloudSource.isEmpty() &&
                login.provider == reply.provider && item.episode.url == reply.address &&
                item.headers.keys.all { it.lowercase() in setOf("user-agent","referer","origin") })
            if (!login.current()) throw UserProblem("网盘账号已变化，请重新选择文件")
            val root = requireNotNull(reply.address.toHttpUrlOrNull()).toString().sha256()
            val access = DriveMediaAccess(login,requireNotNull(selection(item)),root,reply.credentialed,
                reply.cookies,reply.preview,item.headers.toMap())
            return item.copy(driveMedia=access,publicOnly=true)
        }
    }

    private fun exact(address: String) = address.toHttpUrlOrNull()?.toString()?.sha256() == root

    internal fun usable(item: Playback): Boolean = item.driveMedia === this && login.current() &&
        item.publicOnly && !item.live && item.cacheId.isBlank() && item.cast == null &&
        item.davRoot.isEmpty() && item.siteMedia == null && item.biliAccess == null &&
        item.audioStream.isEmpty() && selection(item) == episodeKey && exact(item.episode.url) &&
        item.cloudSource.ifEmpty { item.film.site } == login.source

    /** Called only after the user chose a file from the verified share. */
    internal fun forEpisode(file: Playback, target: Playback): DriveMediaAccess {
        require(usable(file) && file.cloudSource.isEmpty() && target.cloudSource == login.source &&
            target.index == target.resolvedIndex && exact(target.stream))
        return DriveMediaAccess(login,requireNotNull(selection(target)),root,credentialed,cookies,preview,publicHeaders)
    }

    private class Attempt(val original: String) {
        val consumed = AtomicBoolean()
    }

    // Each independent range is a new Call. Redirects and transport retries,
    // even those returning to the initial URL, share the one consumed tag.
    internal fun start(req: Request): Request = req.newBuilder()
        .tag(Attempt::class.java,Attempt(req.url.toString())).build()

    internal fun request(item: Playback, req: Request): Request {
        if (!usable(item)) throw IOException("网盘账号已变化，请重新选择文件")
        val attempt = req.tag(Attempt::class.java)
        val address = req.url.toString()
        val original = attempt != null && attempt.consumed.compareAndSet(false,true) &&
            attempt.original == address && (req.method == "GET" || req.method == "HEAD") && exact(address)
        val builder = req.newBuilder().removeHeader("Authorization").removeHeader("Cookie")
            .removeHeader("Cookie2").removeHeader("X-Emby-Token")
        publicHeaders.forEach { (name,value) -> builder.header(name,value) }
        if (original && credentialed && Servers.allowDriveCookie(login.provider,address)) {
            val base = login.cookie() ?: throw IOException("网盘账号已变化，请重新选择文件")
            val merged = cookies?.merge(address,base) ?: base
            if (merged.isBlank() || !login.current()) throw IOException("网盘授权已失效，请重新选择文件")
            builder.header("Cookie",merged)
        }
        return builder.build()
    }

    internal fun startCall() = Interceptor { chain -> chain.proceed(start(chain.request())) }

    internal fun authorize(item: Playback) = Interceptor { chain ->
        val original = chain.request()
        val response = chain.proceed(request(item,original))
        if (!usable(item)) {
            response.close()
            throw IOException("网盘账号已变化，请重新选择文件")
        }
        // Keep the injected header out of redirect builders, probes and logs.
        response.newBuilder().request(original).removeHeader("Set-Cookie").removeHeader("Set-Cookie2").build()
    }

    override fun toString() = "DriveMediaAccess"
}
