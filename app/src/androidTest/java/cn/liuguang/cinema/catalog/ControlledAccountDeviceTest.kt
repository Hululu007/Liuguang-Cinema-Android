@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema.catalog

import android.content.Context
import android.content.ContextWrapper
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.view.Surface
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.BuildConfig
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.MediaNetwork
import cn.liuguang.cinema.player.CloudRangeProxy
import cn.liuguang.cinema.player.manifestMime
import com.github.catvod.crawler.Spider
import com.github.catvod.spider.PersonalMedia
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

// Exactly the executable code from the installed instrumentation APK.
// No file, class name or endpoint can be supplied by a repository.
internal fun controlledComponentArchive(): ByteArray {
    val runner = InstrumentationRegistry.getInstrumentation()
    val bytes = ByteArrayOutputStream()
    ZipOutputStream(bytes).use { out ->
        ZipFile(runner.context.applicationInfo.sourceDir).use { apk ->
            apk.entries().asSequence().filter { it.name.matches(Regex("""classes[0-9]*\.dex""")) }.forEach {
                out.putNextEntry(ZipEntry(it.name))
                apk.getInputStream(it).use { input -> input.copyTo(out) }
                out.closeEntry()
            }
        }
    }
    return bytes.toByteArray()
}

/**
 * Runs only in the account QA install with explicit instrumentation flags.
 * The original Vault can only renew its own existing official session.
 * The temporary encrypted overlay has no
 * imported source, web refresh token, real repository approval or history.
 */
class ControlledAccountDeviceTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val app = runner.targetContext
    private val args = InstrumentationRegistry.getArguments()
    private fun report(value: String) {
        runner.sendStatus(0,Bundle().apply { putString("stream","\nQA controlled $value\n") })
    }

    private fun isolated(personal: Boolean = false, block: suspend (Vault,Vault,Catalog,Site,String) -> Unit) {
        check(BuildConfig.DEBUG && app.packageName == "cn.liuguang.cinema.qa.debug")
        val original = CinemaData.localVault(app)
        check(!original.flag("private"))
        val root = Files.createTempDirectory(app.cacheDir.toPath(),"qa-account-").toFile()
        val local = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir() = root
            override fun getCacheDir() = File(root,"cache").apply { mkdirs() }
        }
        try {
            runBlocking {
                val store = Vault(local)
                val catalog = Catalog(local,store)
                val component = if (personal) "csp_PersonalMedia" else "csp_ProviderPlayback"
                val site = Site("test-apk","probe","回归样本",3,component,"https://test.invalid/component.jar")
                catalog.entries.value = listOf(Repository(site.source,"QA",JSONObject(),listOf(site),emptyList()))
                try {
                    val jar = catalog.review(site,controlledComponentArchive())
                    catalog.trust(site,jar)
                    check(catalog.siteGrant(site) == jar)
                    block(original,store,catalog,site,jar)
                } finally {
                    try {
                        catalog.revoke(site)
                        catalog.dispose()
                    } finally {
                        store.put("accounts",null)
                        store.put("bili.session",null)
                        store.put("bili.profile",null)
                        store.flush()
                    }
                }
            }
        } finally {
            check(root.canonicalFile.parentFile == app.cacheDir.canonicalFile && root.name.startsWith("qa-account-"))
            check(root.deleteRecursively())
        }
    }

    /** Only the selected provider, no refresh credential or account name. */
    private fun install(original: Vault, store: Vault, service: LoginSite): String? {
        check(!original.flag("private"))
        if (service == LoginSite.BILI) {
            val profile = BiliClient.profile(original) ?: return null
            val session = original.string("bili.session").takeIf { it.isNotBlank() } ?: return null
            store.put("bili.profile",JSONObject().put("id",profile.id))
            store.put("bili.session",session)
            return "SESSDATA="+session
        }
        val provider = requireNotNull(service.provider)
        val account = CloudCredentials.preferred(original,provider) ?: return null
        if (account.secret.isBlank() || account.secret == account.refreshToken ||
            account.aliWeb && account.expiresAt <= System.currentTimeMillis()+60_000L) return null
        Account.save(store,listOf(Account(provider,provider.label,secret=account.secret,userId=account.userId)))
        return account.secret
    }

    /** Direct in-process call only. No Binder transactions, file writes or
     * networking are available to this preference reader. */
    private class PreferenceProbe : Spider() {
        fun matches(space: String, field: String, expected: String): Boolean {
            val prefs = getContext().getSharedPreferences(space,Context.MODE_PRIVATE)
            return prefs.contains(field) && prefs.getString(field,"") == expected && prefs.all[field] == expected
        }
        fun absent(space: String, field: String): Boolean {
            val prefs = getContext().getSharedPreferences(space,Context.MODE_PRIVATE)
            return !prefs.contains(field) && prefs.getString(field,"").isNullOrEmpty() && field !in prefs.all
        }
    }
    private class ReadOnly(private val call: SiteCookieCall) : IReadPublic.Stub() {
        override fun cookie(key: String, write: Boolean, value: String) =
            if (write) "" else call.access(key,false,"")
        override fun readSettings() = "{}"
        override fun readNativeCredentials() = "{}"
        override fun stageNativeCredentials(changes: String) = false
        override fun initializing(active: Boolean) = Unit
        override fun stageSettings(changes: String) = false
        override fun showWindow(ticket: String) = false
        override fun windowState(ticket: String, visible: Boolean) = Unit
        override fun cancelWindow(ticket: String) = Unit
        override fun prepareClient(ticket: String, provider: Int) = false
        override fun leaveClient(ticket: String) = Unit
        override fun get(address: String, headers: String): ParcelFileDescriptor? = null
        override fun openLive(): ParcelFileDescriptor? = null
        override fun request(method: String, address: String, headers: String, body: ByteArray?): ParcelFileDescriptor? = null
    }

    /** Every participating class comes from this test APK. The original vault and
     * imported repositories never receive a grant or any change from this test. */
    @Test fun controlledCrossRepositoryReuse() {
        assumeTrue(args.getString("verifyControlledAccounts") == "1")
        isolated { original,store,catalog,primary,jar ->
            val sibling = primary.copy(key="second")
            val other = primary.copy(source="test-apk-other",key="third",jar="https://other.invalid/reader.jar")
            val future = other.copy(key="not-selected")
            catalog.entries.value = listOf(Repository(primary.source,"A",JSONObject(),listOf(primary,sibling),emptyList()),
                Repository(other.source,"B",JSONObject(),listOf(other,future),emptyList()))
            val secondJar = catalog.review(other,controlledComponentArchive())
            catalog.trust(other,secondJar)
            val policy = catalog.siteAccounts
            try {
                val grants = listOf(SiteAccounts.Selection(listOf(primary,sibling),jar),
                    SiteAccounts.Selection(listOf(other),secondJar))
                val covered = listOf(primary,sibling,other)
                for (service in LoginSite.entries) {
                    val expected = checkNotNull(install(original,store,service)) { "Missing selected service" }
                    val login = store.loginRevision(service)
                    val before = store.siteAccountRevision.value
                    catalog.grantSelectedAccounts(grants,service,login,before)
                    check(policy.batchSize(primary,service) == covered.size)
                    check(policy.bindings(future,secondJar).none { it.login == service })
                    check(policy.bindings(other.copy(fromPeer=true),secondJar).isEmpty())
                    val field = if (service == LoginSite.ALI) "access_token" else "cookie"
                    val space = service.name.lowercase()
                    val sessions = covered.map { current ->
                        val binding = policy.bindings(current,checkNotNull(catalog.siteGrant(current))).single { it.login == service }
                        val context = DirectoryContext(app,false)
                        val probe = PreferenceProbe().also { it.setContext(context) }
                        val call = SiteCookieCall(policy,store,listOf(binding),false,false,"")
                        try {
                            context.setCookieBridge(ReadOnly(call))
                            check(probe.matches(space,field,expected) && probe.absent(space,"refresh_token"))
                        } finally { context.setCookieBridge(null); probe.close() }
                        binding
                    }
                    check(runCatching { catalog.grantSelectedAccounts(grants,service,login,before) }.isFailure)
                    policy.detachBatch(other,service,store.siteAccountRevision.value)
                    check(sessions.all { policy.credential(it).isEmpty() && policy.live(it) != SiteAccess.SHARED })
                    check(covered.all { policy.status(it,service) == SiteAccess.DETACHED })
                    report("service=${service.name} repositories=2 matched=3 unselected=isolated stale=blocked revoked=true")
                    Account.save(store,emptyList())
                    store.put("bili.session",null)
                    store.put("bili.profile",null)
                }
            } finally { catalog.revoke(other) }
        }
    }

    @Test fun controlledPreferences() {
        assumeTrue(args.getString("verifyControlledAccounts") == "1")
        isolated { original,store,catalog,site,jar ->
            val policy = catalog.siteAccounts
            val services = LoginSite.entries.filter { args.getString("service")?.let { s -> s == it.name } ?: true }
            check(services.isNotEmpty())
            var passed = 0
            for (login in services) {
                val result = try {
                    val expected = install(original,store,login)
                    if (expected == null) "missing-or-expired" else {
                        val space = login.name.lowercase()
                        val field = if (login == LoginSite.ALI) "access_token" else "cookie"
                        val context = DirectoryContext(app,false)
                        val probe = PreferenceProbe().also { it.setContext(context) }
                        try {
                            check(probe.absent(space,field))
                            policy.configure(site,login,SiteAccess.SHARED,store.loginRevision(login),jar)
                            val binding = policy.bindings(site,jar).single { it.login == login }
                            val call = SiteCookieCall(policy,store,listOf(binding),false,false,"")
                            context.setCookieBridge(ReadOnly(call))
                            check(probe.matches(space,field,expected))
                            check(probe.absent(space,"refresh_token"))
                            policy.configure(site,login,SiteAccess.DETACHED,store.loginRevision(login),jar)
                            check(probe.absent(space,field))
                            "matched-and-revoked"
                        } finally {
                            context.setCookieBridge(null)
                            probe.close()
                        }
                    }
                } catch (e: CancellationException) { throw e }
                  catch (_: Exception) { "unavailable" }
                report("service=${login.name} preference=$result")
                if (result == "matched-and-revoked") passed++
                Account.save(store,emptyList())
                store.put("bili.session",null)
                store.put("bili.profile",null)
            }
            check(passed == services.size) { "Some controlled preferences were unavailable" }
        }
    }

    /** A sample contains exactly two public identifiers. No URL, passcode,
     * access token, arbitrary catalog or user file path is accepted here. */
    private fun publicSample(login: LoginSite): String {
        val sample = File(app.cacheDir,"drive-qa-public-"+login.name.lowercase())
        val fields = try {
            check(sample.isFile && !Files.isSymbolicLink(sample.toPath()) && sample.length() in 3..192)
            sample.readText().split('\n')
        } finally {
            if (sample.exists()) check(sample.delete())
        }
        check(fields.size == 2)
        val row = JSONObject().put("provider",login.name.lowercase())
        if (login == LoginSite.BAIDU) {
            check(fields[0].matches(Regex("1[a-zA-Z0-9_-]{22}")) && fields[1].matches(Regex("[1-9][0-9]{0,23}")))
            row.put("surl",fields[0]).put("fs_id",fields[1])
        } else {
            check(login == LoginSite.QUARK || login == LoginSite.UC)
            check(fields[0].matches(Regex("[a-zA-Z0-9_-]{1,24}")) && fields[1].matches(Regex("[a-zA-Z0-9_-]{1,160}")))
            row.put("pwd_id",fields[0]).put("fid",fields[1])
        }
        val raw = row.toString()
        val episode = requireNotNull(CloudEpisode.parse(raw,login.provider))
        check(episode.link.code.isEmpty() && episode.fileId == fields[1])
        return raw
    }

    private suspend fun decode(item: Playback, catalog: Catalog, personal: PersonalMedia? = null,
                               seek: Boolean = false, proxy: CloudRangeProxy? = null,
                               active: () -> Boolean = { true },
                               stage: (String) -> Unit = {}) = withContext(Dispatchers.Main) {
        check(active())
        val texture = SurfaceTexture(false)
        val surface = Surface(texture)
        val player = ExoPlayer.Builder(app).build()
        try {
            var rendered = false
            var jumped = false
            val frameMs = AtomicLong(-1L)
            if (seek) {
                player.addListener(object : Player.Listener {
                    override fun onRenderedFirstFrame() { rendered = true }
                    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo,
                                                         newPosition: Player.PositionInfo,reason: Int) {
                        if (reason == Player.DISCONTINUITY_REASON_SEEK) jumped = true
                    }
                })
                player.setVideoFrameMetadataListener { timeUs,_,_,_ -> frameMs.set(timeUs/1000) }
                stage("first-frame")
            }
            val source = DefaultMediaSourceFactory(proxy?.dataSourceFactory() ?: MediaNetwork.sourceForCatalog(item,catalog,
                ranges=personal?.guard(),probe=personal?.probe()))
            val video = source.createMediaSource(MediaItem.Builder().setUri(item.episode.url)
                .setMimeType(item.manifestMime()).build())
            player.volume = 0f
            player.setVideoSurface(surface)
            player.setMediaSource(if (item.audioStream.isBlank()) video else MergingMediaSource(video,
                source.createMediaSource(MediaItem.fromUri(item.audioStream))))
            player.prepare()
            player.play()
            fun needsAudio() = item.audioStream.isNotEmpty() || (personal != null || seek) &&
                player.currentTracks.groups.any { it.type == C.TRACK_TYPE_AUDIO }
            fun checkPlayer() {
                check(active())
                player.playerError?.let { report("playerError=${it.errorCode}"); error("decode") }
                if (personal != null) check(personal.active())
            }
            withTimeout(25_000L) {
                while (seek && (!rendered || frameMs.get() < 0L) ||
                    player.currentPosition < 1000L || (player.videoDecoderCounters?.renderedOutputBufferCount ?: 0) < 3 ||
                    needsAudio() && (player.audioDecoderCounters?.renderedOutputBufferCount ?: 0) < 1) {
                    checkPlayer()
                    delay(100)
                }
            }
            checkPlayer()
            report("videoFrames=${player.videoDecoderCounters?.renderedOutputBufferCount} " +
                "audioBuffers=${player.audioDecoderCounters?.renderedOutputBufferCount ?: 0} positionMs=${player.currentPosition}")
            if (seek) {
                val audio = needsAudio()
                report("firstFrame=true hasAudio=$audio")
                stage("seek")
                val start = player.currentPosition
                val duration = player.duration
                check(player.isCurrentMediaItemSeekable && duration in 4500L..86_400_000L)
                val target = duration * 2 / 3
                check(target >= start + 1000L && target >= frameMs.get() + 750L)
                val initialVideo = requireNotNull(player.videoDecoderCounters)
                val initialAudio = player.audioDecoderCounters
                val videoBefore = initialVideo.renderedOutputBufferCount
                val audioBefore = initialAudio?.renderedOutputBufferCount ?: 0
                fun videoDelta() = player.videoDecoderCounters?.let {
                    it.renderedOutputBufferCount - if (it === initialVideo) videoBefore else 0
                } ?: 0
                fun audioDelta() = player.audioDecoderCounters?.let {
                    it.renderedOutputBufferCount - if (it === initialAudio) audioBefore else 0
                } ?: 0
                frameMs.set(-1L)
                player.seekTo(target)
                report("seekRequested=true targetMs=$target")
                stage("post-seek")
                withTimeout(25_000L) {
                    while (!jumped || frameMs.get() < target + 350L || player.currentPosition < target + 650L ||
                        videoDelta() < 3 || audio && audioDelta() < 1) {
                        checkPlayer()
                        check(player.playbackState != Player.STATE_ENDED)
                        delay(80)
                    }
                }
                checkPlayer()
                report("seekVerified=true videoDelta=${videoDelta()} audioDelta=${audioDelta()} " +
                    "frameMs=${frameMs.get()} positionMs=${player.currentPosition}")
            }
        } finally {
            player.release()
            surface.release()
            texture.release()
        }
    }

    /** Re-query just the file already verified by name and size. This exercises
     * the production LINKED transport and its Media3 interceptor independently
     * of the SHARED component. Never invent a public share for a private file. */
    private suspend fun verifyDelegatedFile(owner: Account, file: String, store: Vault,
                                            catalog: Catalog,site: Site,jar: String,active: () -> Boolean,
                                            stage: (String) -> Unit) {
        val login = LoginSite.of(owner.type)
        val policy = catalog.siteAccounts
        val tag = "service=${login.name} access=LINKED"
        val target = ControlledDriveSample.target(owner,file)
        val request = Playback(singleFilm("受控文件",file,site.hash),publicOnly=true)
        val capture = SiteMediaCapture(request)
        stage("delegated-grant")
        policy.configure(site,login,SiteAccess.LINKED,store.loginRevision(login),jar)
        val b = policy.bindings(site,jar).single { it.login == login }
        var linked: SiteMediaAccess? = null
        try {
            val call = SiteCookieCall(policy,store,listOf(b),false,true,file,capture)
            check(active() && policy.live(b) == SiteAccess.LINKED && policy.credential(b).isEmpty())
            stage("delegated-provider")
            val doc = call.exchangeSelected(if (target.body == null) "GET" else "POST",target.url,target.body,b,file)
            check(active() && doc.headers.values("Set-Cookie").isEmpty())
            val url = SiteCookiePolicy.mediaAddresses(login,target,file,doc).single()
            val play = capture.attach(request.copy(stream=url,resolvedIndex=0))
            linked = requireNotNull(play.siteMedia)
            check(linked.binding(play,url) === b && linked.usable(catalog) && play.headers.isEmpty())
            report("$tag authorizedResponse=true exactMatch=true")
            decode(play,catalog,seek=true,active=active) { stage("delegated-$it") }
            check(linked.usable(catalog) && CloudCredentials.preferred(store,owner.type)?.secret == owner.secret)
        } finally {
            policy.configure(site,login,SiteAccess.DETACHED,store.loginRevision(login),jar)
            check(policy.live(b) != SiteAccess.LINKED && linked?.usable(catalog) != true)
        }
        report("$tag decoded=true revoked=true exactMatch=true seekVerified=true")
    }

    private suspend fun verifyHostFile(owner: Account, file: String, exact: ControlledDriveSample.Exact,
                                       original: Vault, store: Vault, catalog: Catalog, active: () -> Boolean,
                                       stage: (String) -> Unit) {
        // Ali's original installation ID scopes the selected drive tag and its
        // existing session determines the official API. Never copy the refresh
        // credential into the test profile, fabricate a token or revoke the owner.
        check(original !== store)
        val ali = owner.type == Provider.ALI
        val vault = if (ali) original else store
        val local = requireNotNull(CloudCredentials.preferred(vault,owner.type))
        check((ali || owner.type.browser) && owner.secret == local.secret && owner.userId == local.userId)
        val expectedId = if (ali) {
            check(owner.id == local.id && owner.aliWeb == local.aliWeb)
            val ref = AliSpaces.file(owner,file)
            if (ref.driveId == owner.userId) ref.fileId else file
        } else file
        val row = RemoteFile(file,exact.filename,size=requireNotNull(exact.bytes))
        val prepared = mutableListOf<Playback>()
        for (accelerate in listOf(false,true)) {
            check(active())
            val tag = "service=${owner.type.name} access=HOST proxy=$accelerate"
            stage("host-address")
            if (local.aliWeb && local.expiresAt <= System.currentTimeMillis()+60_000L) {
                stage("host-session-expiring")
                error("Session needs renewal in the host")
            }
            val direct = Servers.play(local,row,vault)
            val grant = requireNotNull(direct.driveMedia)
            check(grant.usable(direct) && direct.siteMedia == null && direct.film.id == expectedId &&
                direct.film.site == local.source && direct.headers.keys.none {
                it.equals("Cookie",true) || it.equals("Authorization",true)
            })
            check(active())
            report("$tag exactFile=true preview=${grant.preview}")
            if (grant.preview) {
                stage("host-preview-only")
                error("No original file address")
            }
            prepared.add(direct)
            if (accelerate) {
                val proxy = CloudRangeProxy()
                val address = try {
                    val loop = proxy.register(direct.episode.url,direct.headers,CloudSettings.Accel(),row.name,
                        publicOnly=true,drive=direct)
                    check(proxy.isOwnUrl(loop))
                    val playback = Playback(singleFilm("受控代理",loop,"ephemeral:qa"))
                    decode(playback,catalog,seek=true,proxy=proxy,active=active) { stage("host-proxy-$it") }
                    val window = proxy.readWindow(loop)
                    check(window > 0)
                    report("$tag decoded=true seekVerified=true readWindow=$window")
                    loop
                } finally { proxy.stop() }
                check(!proxy.isOwnUrl(address) && proxy.readWindow(address) == 0)
            } else {
                decode(direct,catalog,seek=true,active=active) { stage("host-direct-$it") }
                report("$tag decoded=true seekVerified=true preview=${grant.preview}")
            }
            check(active() && grant.usable(direct) && CloudCredentials.preferred(vault,owner.type) == local)
        }
        if (ali) {
            report("service=ALI access=HOST originalSessionPreserved=true revocation=not-tested")
            return
        }
        // Remove only the isolated copy. The real login is unchanged.
        Account.save(store,emptyList())
        check(active() && prepared.all { it.driveMedia?.usable(it) == false })
        report("service=${owner.type.name} access=HOST released=true revoked=true")
    }

    @Test fun controlledAccountMedia() {
        assumeTrue(args.getString("verifyAccountMedia") == "1")
        val rootOnly = when (args.getString("verifyRoot")) {
            null, "0" -> false
            "1" -> true
            else -> error("Invalid QA root selector")
        }
        val login = LoginSite.entries.single { it.name == args.getString("service") && it.provider != null }
        val provider = requireNotNull(login.provider)
        val exact = if (args.containsKey("sampleId")) {
            val bytes = if (args.containsKey("sampleBytes")) args.getString("sampleBytes").orEmpty() else null
            ControlledDriveSample.Exact.from(args.getString("sampleId").orEmpty(),bytes)
        } else {
            require(!args.containsKey("sampleBytes")) { "QA sample selector required" }
            null
        }
        require(!rootOnly || exact?.bytes != null) { "Root lookup requires the exact sample and size" }
        val path = ControlledDriveSample.path(args.getString("verifyPath"),provider,exact)
        val source = if (rootOnly) "root" else "search"
        val independent = path == ControlledDriveSample.Path.HOST || path == ControlledDriveSample.Path.LINKED
        val tag = "service=${login.name} access=" + if (independent) path.name else "SHARED"
        var phase = "local"
        var unavailable = ""
        var http = 0
        try {
            isolated(personal=true) { original,store,catalog,site,jar ->
                withTimeout(if (path == ControlledDriveSample.Path.ALL) 240_000L else 140_000L) {
                    phase = "account"
                    // A normal official directory read may renew a session. This
                    // sample run only works from the current, already valid owner.
                    val owner = CloudCredentials.preferred(original,provider)
                    if (owner == null || owner.secret.isBlank()) {
                        unavailable = "missing-account"
                        return@withTimeout
                    }
                    if (owner.aliWeb && owner.expiresAt <= System.currentTimeMillis()+60_000L) {
                        unavailable = if (owner.expiresAt <= System.currentTimeMillis()) "expired" else "expiring"
                        return@withTimeout
                    }
                    val revision = original.siteAccountRevision.value
                    fun live() = original.siteAccountRevision.value == revision && !original.flag("private") &&
                        (!owner.aliWeb || owner.expiresAt > System.currentTimeMillis()) &&
                        CloudCredentials.preferred(original,provider) == owner
                    val hostOnlyAli = path == ControlledDriveSample.Path.HOST && provider == Provider.ALI
                    if (!live() || !hostOnlyAli && install(original,store,login) != owner.secret) {
                        unavailable = "account-changed"
                        return@withTimeout
                    }
                    var drive: Account = owner
                    suspend fun locate(sample: ControlledDriveSample.Exact, spider: PersonalMedia?): ControlledDriveSample.Match {
                        suspend fun read(url: String, body: JSONObject?): JSONObject {
                            val bytes = body?.toString()?.toByteArray()
                            val reply = if (spider != null) spider.exchange(url,bytes) else
                                ControlledDriveSample.exchange(login,url,bytes,::live,{ owner.secret },{ http = it })
                            val doc = JSONObject(reply.text())
                            val profile = provider == Provider.ALI && url == AliSession.url(owner,"profile")
                            ControlledDriveSample.issue(doc,aliIdentity=profile)?.let {
                                phase = it
                                error("Provider did not accept the request")
                            }
                            return doc
                        }
                        if (provider == Provider.ALI) {
                            phase = "drive-roles"
                            val doc = read(AliSession.url(owner,"profile"),JSONObject())
                            phase = "drive-owner"
                            drive = AliSpaces.verified(owner,doc)
                            if (AliSpaces.needsPersonalDrives(drive)) {
                                phase = "personal-drives"
                                drive = AliSpaces.personalDrives(drive,read(AliSession.url(owner,"personalDrives"),JSONObject()))
                            }
                            check(drive.userId == owner.userId && drive.id == owner.id && drive.secret == owner.secret && live())
                            val roles = requireNotNull(drive.aliSpaces)
                            report("$tag anchorConfirmed=true spaces=${AliSpaces.ids(drive).size} " +
                                "default=${roles.primary.isNotEmpty()} resource=${roles.resource.isNotEmpty()} backup=${roles.backup.isNotEmpty()}")
                        }
                        val match = ControlledDriveSample.findExact(drive,sample,root=rootOnly,page={
                            phase = "exact-$source"
                            report("$tag lookup=exact source=$source page=$it")
                        },space={ number,state ->
                            report("$tag source=$source space=$number result=$state")
                        }) { url,body ->
                            val document = read(url,body)
                            phase = "$source-response"
                            document
                        }
                        check(live() && spider?.active() != false)
                        report("$tag source=$source result=${match.issue.ifEmpty { "exact-match" }}")
                        if (match.file == null) unavailable = match.issue
                        else report("$tag exactMatch=true sizeChecked=true")
                        return match
                    }
                    suspend fun checkPath(file: String) {
                        val sample = requireNotNull(exact)
                        check(live())
                        if (provider.browser && path != ControlledDriveSample.Path.HOST) {
                            http = 0
                            verifyDelegatedFile(owner,file,store,catalog,site,jar,::live) { phase = it }
                        }
                        if (path != ControlledDriveSample.Path.LINKED) {
                            http = 0
                            verifyHostFile(drive,file,sample,original,store,catalog,::live) { phase = it }
                        }
                    }
                    // Explicit HOST and LINKED runs never grant the component raw
                    // credentials, even temporarily, to discover the test sample.
                    if (independent) {
                        val file = locate(requireNotNull(exact),null).file ?: return@withTimeout
                        checkPath(file)
                        phase = "cleanup"
                        return@withTimeout
                    }
                    val policy = catalog.siteAccounts
                    phase = "grant"
                    policy.configure(site,login,SiteAccess.SHARED,store.loginRevision(login),jar)
                    val binding = policy.bindings(site,jar).single { it.login == login }
                    val bridge = ReadOnly(SiteCookieCall(policy,store,listOf(binding),false,true,""))
                    val context = DirectoryContext(app,false)
                    val spider = PersonalMedia(login,live={
                        live() && catalog.siteGrant(site) == jar && policy.live(binding) == SiteAccess.SHARED
                    },withBridge={ read ->
                        // DirectoryContext's bridge is thread-local. Scope it to
                        // this one synchronous read, even on an OkHttp worker.
                        check(!context.hasCookieBridge())
                        context.setCookieBridge(bridge)
                        try { read() } finally { context.setCookieBridge(null) }
                    },job=currentCoroutineContext().job).also { it.setContext(context) }
                    var delegated = ""
                    try {
                        check(spider.active() && spider.matches(owner.secret))
                        report("$tag preference=matched")
                        var size = 0L
                        val file = if (exact != null) {
                            val match = locate(exact,spider)
                            size = match.bytes
                            match.file ?: return@withTimeout
                        } else {
                            phase = "directory"
                            ControlledDriveSample.find(owner,spider) {
                                report("$tag directory=true")
                                phase = "sample-search"
                            }
                        }
                        check(spider.active())
                        if (file == null) {
                            unavailable = "no-eligible-sample"
                            return@withTimeout
                        }
                        report("$tag eligible=true")
                        phase = "request"
                        val rawId = if (provider == Provider.ALI) AliSpaces.file(drive,file).fileId else file
                        spider.select(rawId,ControlledDriveSample.target(drive,file),exact?.filename.orEmpty(),size)
                        val flag = login.name.lowercase()
                        val film = singleFilm("受控样片",rawId,site.hash).copy(lines=listOf(Line(flag,listOf(Episode("1",rawId)))))
                        val request = Playback(film,publicOnly=true)
                        phase = "component"
                        val raw = withContext(Dispatchers.IO) { spider.playerContent(flag,rawId,mutableListOf()) }
                        phase = "parser"
                        val parsed = EpisodeAddress.extract(site,request,flag,raw)
                        parsed.checkPermission()
                        check(!parsed.parse && !parsed.jx && parsed.headers.isEmpty() && parsed.choiceHeaders.values.all { it.isEmpty() })
                        val value = parsed.choices.single().url
                        check(value == JSONObject(raw).getString("url") && spider.active())
                        val result = request.copy(stream=value,resolvedIndex=0)
                        report("$tag controlledPlayer=true authorizedResponse=true")
                        phase = "decode"
                        decode(result,catalog,spider,seek=exact!=null) { phase=it }
                        phase = "media-proof"
                        check(spider.active() && spider.http in 200..299)
                        if (exact != null && path == ControlledDriveSample.Path.ALL) delegated = file
                    } finally {
                        if (phase == "component") phase = spider.phase
                        http = spider.http
                        try {
                            val last = phase
                            if (exact != null) report("$tag stage=$last http=$http ${spider.summary()}")
                            phase = "revoke"
                            policy.configure(site,login,SiteAccess.DETACHED,store.loginRevision(login),jar)
                            check(!spider.active() && spider.matches("") && policy.live(binding) != SiteAccess.SHARED)
                            report("$tag revoked=true")
                            phase = last
                        } finally { spider.close() }
                    }
                    if (delegated.isNotEmpty()) {
                        report("$tag decoded=true revoked=true exactMatch=true seekVerified=true")
                        checkPath(delegated)
                    }
                    phase = "cleanup"
                }
            }
        } catch (_: TimeoutCancellationException) {
            throw AssertionError("$tag timeout stage=$phase http=$http")
        } catch (_: CancellationException) { throw CancellationException("$tag cancelled stage=$phase") }
          catch (_: java.net.SocketTimeoutException) { throw AssertionError("$tag timeout stage=$phase http=$http") }
          catch (_: Exception) { throw AssertionError("$tag unavailable stage=$phase http=$http") }
        if (unavailable.isNotEmpty()) report("$tag unverified=$unavailable")
        assumeTrue("Account media unverified",unavailable.isEmpty())
        if (!independent && (exact == null || path == ControlledDriveSample.Path.SHARED))
            report("$tag decoded=true revoked=true" + if (exact != null) " exactMatch=true seekVerified=true" else "")
    }

    @Test fun controlledOriginalPlayback() {
        assumeTrue(args.getString("verifyControlledPlayback") == "1")
        require(!args.containsKey("sampleId") && !args.containsKey("sampleBytes")) {
            "Use controlledAccountMedia for a private QA sample"
        }
        val login = LoginSite.entries.single { it.name == args.getString("service") }
        check(login != LoginSite.ALI) { "No delegated Ali media API" }
        var stage = "local"
        try {
            isolated { original,store,catalog,site,jar ->
                withTimeout(92_000L) {
                    stage = "sample"
                    val sample = if (login == LoginSite.BILI) null else publicSample(login)
                    stage = "account"
                    check(install(original,store,login) != null)
                    val policy = catalog.siteAccounts
                    policy.configure(site,login,SiteAccess.LINKED,store.loginRevision(login),jar)
                    check(policy.live(policy.bindings(site,jar).single()) == SiteAccess.LINKED)
                    val flag = login.name.lowercase()
                    stage = "directory"
                    val id = sample ?: run {
                        val official = Site("local","official","官方视频",3,"csp_BiliGuard")
                        val page = catalog.biliDirectory().query(official,CatalogRequest("home"),
                            userSession=store.string("bili.session"))
                        page.films.first { it.id.matches(Regex("BV[a-zA-Z0-9]{10}|av[1-9][0-9]{0,18}")) }.id
                    }
                    val film = singleFilm("受控播放器",id,site.hash).copy(lines=listOf(Line(flag,listOf(Episode("1",id)))))
                    report("service=${login.name} input=ready delegated=true")
                    stage = "original-player"
                    // No automatic route, host drive fallback, dialog or save.
                    val result = catalog.preparePlayback(Playback(film),recoverEmpty=false,gesture=false)
                    stage = "proof"
                    check(result.publicOnly && result.stream.startsWith("https://") && result.resolvedIndex == 0)
                    check(result.headers.keys.none { it.equals("Cookie",true) || it.equals("Authorization",true) })
                    if (login == LoginSite.BILI) {
                        check(result.biliAccess?.signedIn == true && result.biliAccess?.owner === site)
                    } else {
                        check(result.siteMedia?.binding(result,result.stream)?.login == login)
                        check(result.siteMedia?.usable(catalog) == true)
                    }
                    report("service=${login.name} controlledPlayer=true authorizedResponse=true")
                    stage = "decode"
                    decode(result,catalog)
                    stage = "revoke"
                    policy.configure(site,login,SiteAccess.DETACHED,store.loginRevision(login),jar)
                    check(result.siteMedia?.usable(catalog) == false || result.biliAccess?.usable(store) == false)
                    report("service=${login.name} decoded=true revoked=true")
                }
            }
        } catch (_: TimeoutCancellationException) {
            throw AssertionError("Controlled media timeout during $stage")
        } catch (e: CancellationException) { throw e }
          catch (_: Exception) { throw AssertionError("Controlled media unavailable during $stage") }
    }
}
