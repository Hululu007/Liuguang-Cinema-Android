package com.github.catvod.spider

import android.content.Context
import cn.liuguang.cinema.catalog.SiteCookiePolicy
import cn.liuguang.cinema.catalog.ControlledDriveSample
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.MediaNetwork
import com.github.catvod.crawler.Spider
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Instrumentation only. Constructed directly in the test process. No repository
 * input or bindable component, and no API accepting a configurable play URL.
 * The only way to obtain the account secret is the production preference bridge.
 */
internal class PersonalMedia(
    private val login: LoginSite,
    private val live: () -> Boolean,
    private val withBridge: (() -> String) -> String,
    private val job: Job
) : Spider() {
    private val provider = requireNotNull(login.provider)
    private val space = login.name.lowercase()
    private val field = if (login == LoginSite.ALI) "access_token" else "cookie"
    private var selected = ""
    private var expectedName = ""
    private var expectedSize = 0L
    private lateinit var target: SiteCookiePolicy.Target
    private var issued: HttpUrl? = null
    private var responseCookies: DriveMediaCookies? = null
    private val mediaRequests = AtomicInteger()
    private val mediaRanges = AtomicInteger()
    private val mediaSuccess = AtomicInteger()
    @Volatile private var mediaStage = "none"
    @Volatile private var shape = "unknown"
    fun summary() = "mediaStage=$mediaStage mediaRequests=${mediaRequests.get()} " +
        "mediaRanges=${mediaRanges.get()} mediaSuccess=${mediaSuccess.get()} $shape"
    @Volatile var http = 0
        private set
    @Volatile var phase = "preference"
        private set

    private fun read() = withBridge {
        getContext().getSharedPreferences(space,Context.MODE_PRIVATE).getString(field,"").orEmpty()
    }
    fun matches(expected: String) = read() == expected
    fun active() = job.isActive && live() && read().isNotBlank()
    fun select(file: String, request: SiteCookiePolicy.Target,filename: String = "",size: Long = 0L) {
        check(selected.isEmpty() && file.isNotBlank() && request.playback)
        expectedName = filename
        expectedSize = size
        selected = file
        target = request
    }

    suspend fun exchange(url: String, body: ByteArray?): WebResult =
        ControlledDriveSample.exchange(login,url,body,::active,::read,{ http = it },
            if (::target.isInitialized) target else null)

    override fun playerContent(flag: String, id: String, vipFlags: MutableList<String>): String {
        check(flag == space && selected.isNotEmpty() && id == selected && issued == null)
        phase = "provider"
        val result = runBlocking(job) { exchange(target.url,target.body) }
        phase = "provider-response"
        val doc = JSONObject(result.text())
        check(DrivePlayerReply.successful(doc) && DrivePlayerReply.matches(doc,id))
        val credential = read()
        check(credential.isNotEmpty())
        fun verify(row: JSONObject) {
            if (expectedName.isEmpty()) return
            phase = "file-proof"
            check(listOf("file_name","server_filename","name","fileName").all {
                !row.has(it) || row.opt(it) == expectedName
            })
            check(!row.has("size") || row.opt("size")?.toString() == expectedSize.toString())
        }
        val value = if (login == LoginSite.ALI) {
            val request = JSONObject(requireNotNull(target.body).toString(Charsets.UTF_8))
            val ref = AliFileRef(request.getString("drive_id"),request.getString("file_id"))
            check(ref.fileId == id && AliSpaces.valid(ref.driveId))
            val layers = AliSpaces.envelope(doc)
            for (layer in layers) {
                verify(layer)
                for (key in listOf("file_info","fileInfo")) layer.optJSONObject(key)?.let(::verify)
            }
            phase = "media-slot"
            val address = AliPlayback.original(doc,ref)
            shape = "layers=${layers.size} original=${address != null}"
            requireNotNull(address).url
        } else {
            phase = "media-slot"
            // Only shape and pass/fail results. Never copy any upstream value,
            // provider notice, account, path or URL into instrumentation output.
            val entries = doc.optJSONArray("data") ?: doc.optJSONArray("list")
            val item = entries?.optJSONObject(0) ?: doc.optJSONObject("data")
            val link = item?.optString(if (login == LoginSite.BAIDU) "dlink" else "download_url").orEmpty()
            val protocol = when {
                link.startsWith("https://") -> "tls"
                link.startsWith("http://") -> "plain"
                link.isEmpty() -> "empty"
                else -> "other"
            }
            shape = "count=${entries?.length() ?: -1} id=${item?.let { DrivePlayerReply.matches(it,id) } == true} " +
                "ok=${item?.let { DrivePlayerReply.accepted(provider,id,it,doc) } == true} statusOne=${item?.optInt("status") == 1} " +
                "codeOk=${doc.optString("code") == "0"} protocol=$protocol " +
                "isPublic=${Net.isPublicEndpoint(link)} sameProvider=${runCatching { allowed(link.toHttpUrl()) }.getOrDefault(false)}"
            val row = DrivePlayerReply.rows(provider,id,doc,target.url.toHttpUrl().encodedPath).single()
            if (login == LoginSite.BAIDU) {
                phase = "file-proof"
                check(row.metrics.opt("fs_id")?.toString() == id)
            }
            if (login == LoginSite.QUARK || login == LoginSite.UC) {
                responseCookies = DriveMediaCookies.read(provider,result,row.url)
                shape += " mediaStateUpdated=${(responseCookies?.merge(row.url,credential) ?: credential) != credential}"
            }
            verify(row.metrics)
            phase = "media-origin"
            check(row.url in SiteCookiePolicy.mediaAddresses(login,target,id,result))
            val clean = SiteCookiePolicy.clean(result,target,credential)
            check(row.url in SiteCookiePolicy.mediaAddresses(login,target,id,clean))
            row.url
        }
        phase = "media-origin"
        check(value.length in 1..8192 && credential !in value && !value.hasSiteMarker() && value.none(Char::isISOControl))
        issued = value.toHttpUrl().also { check(allowed(it)) }
        phase = "parser"
        return JSONObject().put("parse",0).put("url",value).toString()
    }

    private fun allowed(url: HttpUrl) = url.isHttps && url.port == 443 && url.fragment == null &&
        Net.publicEndpoint(url) && MediaNetwork.isSameCloudOrOrigin(provider.web.toHttpUrl(),url)

    // Only the exact signed file may be opened by the player. No manifest,
    // external subtitle, key endpoint, inferred host, or arbitrary subresource.
    fun probe() = Interceptor { chain ->
        val request = chain.request()
        mediaStage = "binding"
        if (request.url != issued || !active()) throw IOException("Unapproved media request")
        mediaStage = "connect"
        http = 0
        val first = SiteMediaAccess.Attempt(request.url.toString())
        try {
            chain.proceed(request.newBuilder().tag(SiteMediaAccess.Attempt::class.java,first).build())
        } catch (_: IOException) {
            throw IOException("Controlled media unavailable")
        }
    }

    fun guard() = Interceptor { chain ->
        val request = chain.request()
        mediaStage = "origin"
        if (!active() || !allowed(request.url) || request.method !in setOf("GET","HEAD"))
            throw IOException("Unapproved media origin")
        val out = request.newBuilder().removeHeader("Cookie").removeHeader("Authorization")
        val first = request.tag(SiteMediaAccess.Attempt::class.java)?.take(request.method,request.url.toString()) == true
        if (first && request.url == issued) {
            mediaStage = "authorization"
            if (login == LoginSite.ALI) out.header("Referer",provider.web).header("Origin",provider.web.trimEnd('/'))
            else {
                val current = read()
                if (current.isEmpty()) throw IOException("Media authorization changed")
                val account = Account(provider,"",secret=responseCookies?.merge(request.url.toString(),current) ?: current)
                if (account.secret.isBlank() || !Servers.allowDriveCookie(provider,request.url.toString()))
                    throw IOException("Unapproved credential")
                Servers.mappedMediaHeaders(account).forEach { (name,value) -> out.header(name,value) }
            }
        }
        mediaRequests.incrementAndGet()
        if (request.header("Range") != null) mediaRanges.incrementAndGet()
        mediaStage = "transport"
        val response = chain.proceed(out.build())
        http = response.code
        mediaStage = if (response.isRedirect) "redirect" else "response"
        if (!active() || response.isRedirect && response.header("Location")?.let(request.url::resolve)?.let(::allowed) != true) {
            response.close()
            throw IOException("Media authorization changed")
        }
        if (response.isSuccessful) mediaSuccess.incrementAndGet()
        if (response.code == 403 && !shape.contains("refusal=")) {
            val info = runCatching { response.peekBody(4096L).string().lowercase() }.getOrDefault("")
            val reason = when {
                listOf("expired","过期").any(info::contains) -> "expired"
                listOf("cookie","login","登录").any(info::contains) -> "login"
                listOf("vip","会员","权限","limit","restricted").any(info::contains) -> "restricted"
                listOf("range","content-length").any(info::contains) -> "range"
                listOf("signature","签名").any(info::contains) -> "signature"
                info.isBlank() -> "empty"
                else -> "other"
            }
            shape += " refusal=$reason"
        }
        response.newBuilder().request(request).removeHeader("Set-Cookie").removeHeader("Set-Cookie2").build()
    }
}
