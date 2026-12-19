package cn.liuguang.cinema

import android.os.Bundle
import android.graphics.SurfaceTexture
import android.view.Surface
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MergingMediaSource
import cn.liuguang.cinema.platform.SystemIntegration
import cn.liuguang.cinema.platform.NotificationChannels
import cn.liuguang.cinema.platform.FocusIslandNotifier
import cn.liuguang.cinema.platform.AuthorizationService
import cn.liuguang.cinema.ui.directAvailable
import cn.liuguang.cinema.ui.QrAlbum
import cn.liuguang.cinema.player.MediaNetwork
import cn.liuguang.cinema.player.BufferPlan
import cn.liuguang.cinema.player.PlaybackOptions
import cn.liuguang.cinema.player.VideoSwitch
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.ui.installedClient
import cn.liuguang.cinema.ui.BiliSessionCheck
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in first-party device validation. Never expose account data, challenge URLs or QR content. */
class LoginFlowDeviceTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val app = runner.targetContext
    private fun report(message: String) = runner.sendStatus(0,Bundle().apply { putString("stream","\nQA $message\n") })

    private suspend fun foreground() {
        report("foreground-request")
        app.startActivity(android.content.Intent(app,MainActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        withTimeout(30_000) {
            while (!cn.liuguang.cinema.catalog.DirectoryForeground.available()) delay(100)
        }
        report("foreground-ready")
    }

    @Test fun preflight() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("preflight") == "1")
        check(BuildConfig.DEBUG && app.packageName in setOf("cn.liuguang.cinema.qa.debug","cn.liuguang.cinema.loginqa.debug"))
        runBlocking {
            foreground()
            val failures = LoginSite.entries.map { site -> async(Dispatchers.IO) {
                var phase = "challenge"
                try {
                    withTimeout(30_000) {
                        val session = LoginSession(site)
                        val challenge = session.start()
                        check(challenge.site == site && (challenge.content.isNotBlank() || challenge.png != null))
                        val installed = site.installedClient(app) != null
                        report("login=$site challenge=true link=${challenge.content.isNotBlank()} installed=$installed direct=${challenge.directAvailable(app)}")
                        if (site == LoginSite.ALI) {
                            phase = "qr"
                            checkAliGraphic(challenge)
                        }
                        phase = "poll"
                        val step = session.poll()
                        check(step == LoginStep.Waiting || step == LoginStep.Scanned)
                        report("login=$site poll=true")
                    }
                    false
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    report("login=$site phase=$phase error=${e.javaClass.simpleName}")
                    true
                }
            } }.awaitAll().count { it }
            assertEquals("First-party endpoints without a validated initial response",0,failures)
        }
    }

    private fun checkAliGraphic(challenge: LoginCode) {
        // Keep the actual session inside private storage. A synthetic, inert token tests MediaStore separately.
        val bitmap = checkNotNull(QrAlbum.bitmap(challenge))
        val tmp = java.io.File.createTempFile("qr-test-", ".png", app.cacheDir)
        try {
            tmp.outputStream().use { check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)) }
            check(QrReader.readImage(app,android.net.Uri.fromFile(tmp)) == challenge.content)
            for (size in listOf(384,256,192)) {
                val scaled = android.graphics.Bitmap.createScaledBitmap(bitmap,size,size,true)
                try { check(QrReader.read(scaled) == challenge.content) { "Unreadable QR at $size" } }
                finally { scaled.recycle() }
            }
            report("login=ALI png=true scaled=true")
        } finally {
            bitmap.recycle()
            check(tmp.delete() || !tmp.exists())
        }
    }

    @Test fun albumExportRoundTrip() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("albumQA") == "1")
        check(BuildConfig.DEBUG && app.packageName.endsWith(".loginqa.debug"))
        assumeTrue(android.os.Build.VERSION.SDK_INT >= 29)
        runBlocking {
            foreground()
            val session = LoginCode.create(LoginSite.ALI,
                "https://passport.alipan.com/qrcodeCheck.htm?lgToken=inert_local_qa_sample","inert_local_qa_sample")
            val uri = QrAlbum.save(app,session,"QA")
            try {
                check(QrReader.readImage(app,uri) == session.content)
                val temporary = QrAlbum.Temporary(app)
                val next = LoginCode.create(LoginSite.ALI,
                    "https://passport.alipan.com/qrcodeCheck.htm?lgToken=inert_new_qa_sample","inert_new_qa_sample")
                val replacement = try {
                    val first = temporary.prepare(session,"QA")
                    check(app.contentResolver.delete(first,null,null) == 1)
                    val retry = temporary.prepare(next,"QA")
                    check(QrReader.readImage(app,retry) == next.content)
                    check(temporary.stamp.matches(Regex("[0-9]{2}:[0-9]{2}:[0-9]{2}")))
                    val image = checkNotNull(QrAlbum.bitmap(next))
                    try {
                        temporary.prepare(image,"QA").also {
                            check(it != retry)
                            check(QrReader.readImage(app,it) == next.content)
                        }
                    } finally { image.recycle() }
                } finally { temporary.close() }
                withTimeout(5000) {
                    while (app.contentResolver.query(replacement,arrayOf("_id"),null,null,null)?.use { it.moveToFirst() } == true) delay(100)
                }
                check(QrReader.readImage(app,uri) == session.content)
                report("login=ALI album=true retry=true clean=true")
            } finally {
                check(app.contentResolver.delete(uri,null,null) == 1)
            }
        }
    }

    @Test fun failureAndExpiryUseOneReturnNotification() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("alertQA") == "1")
        check(BuildConfig.DEBUG && app.packageName == "cn.liuguang.cinema.loginqa.debug")
        runBlocking {
            foreground()
            val store = CinemaData.vault
            check(!store.flag("private"))
            val original = store.string(FocusIslandNotifier.PREF_KEY)
            val manager = requireNotNull(app.getSystemService(android.app.NotificationManager::class.java))
            check(manager.areNotificationsEnabled())
            try {
                for (enhanced in listOf(true,false)) {
                    store.put(FocusIslandNotifier.PREF_KEY,enhanced)
                    FocusIslandNotifier.showAuthFailureIsland(app,store,"测试提醒",expired = !enhanced)
                    val state = if (enhanced) "授权失败" else "二维码已过期"
                    withTimeout(6000) {
                        while (true) {
                            val item = manager.activeNotifications.singleOrNull { it.id == FocusIslandNotifier.AUTH_ISLAND_ID }?.notification
                            if (item != null && item.extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString()?.contains(state) == true) {
                                check(item.contentIntent != null && item.channelId == NotificationChannels.AUTH)
                                check(item.extras.containsKey(FocusIslandNotifier.EXTRA_PARAM) == enhanced)
                                check(item.visibility == android.app.Notification.VISIBILITY_PRIVATE)
                                check(item.actions.single().title.toString() == "返回重试")
                                break
                            }
                            delay(100)
                        }
                    }
                    report("failureAlert enhanced=$enhanced action=true")
                }
            } finally {
                FocusIslandNotifier.cancelAuthCompleteIsland(app)
                store.put(FocusIslandNotifier.PREF_KEY,original)
                store.flush(FocusIslandNotifier.PREF_KEY)
            }
        }
    }

    @Test fun shortServiceSurvivesImmediateCancellation() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("authorizationLifecycle") == "1")
        check(BuildConfig.DEBUG && app.packageName in setOf("cn.liuguang.cinema.qa.debug","cn.liuguang.cinema.loginqa.debug"))
        runBlocking {
            foreground()
            withContext(Dispatchers.Main) {
                repeat(4) {
                    val watch = AuthorizationService.Watch(app,LoginSite.ALI)
                    val job = launch(start = CoroutineStart.UNDISPATCHED) { watch.begin() }
                    watch.close()
                    job.cancelAndJoin()
                    delay(100)
                }
                val active = AuthorizationService.Watch(app,LoginSite.QUARK)
                try {
                    check(active.begin())
                    check(active.begin())
                } finally { active.close() }
            }
            delay(12_000)
            check(cn.liuguang.cinema.catalog.DirectoryForeground.available())
            val manager = requireNotNull(app.getSystemService(android.app.NotificationManager::class.java))
            check(manager.activeNotifications.none { it.notification.channelId == NotificationChannels.AUTH_PENDING })
            report("handoff cancellation=4 active=1 pending=0")
        }
    }

    /** A throwaway catalog exercises exactly the production resolution and refresh
     * paths without importing anything into the account-bearing test install. */
    @Test fun currentBiliAccess() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("biliAccess") == "1")
        check(BuildConfig.DEBUG && app.packageName == "cn.liuguang.cinema.qa.debug")
        runBlocking {
            foreground()
            val vault = CinemaData.vault
            val session = vault.string("bili.session")
            report("bili present=${session.isNotEmpty()} private=${vault.flag("private")}")
            assumeTrue(session.isNotEmpty() && !vault.flag("private"))
            val valid = BiliSessionCheck.verify(session)
            check(valid.id == BiliClient.profile(vault)?.id)
            report("bili verified=true member=${valid.vip}")
            val catalog = Catalog(app,vault)
            try {
                val sources = listOf("csp_BiliGuard","csp_HBBiliYSCAT","csp_BiliYsAmns")
                    .mapIndexed { n,name -> Site("local-$n","channel","哔哩哔哩",3,name) }
                val mixed = Site("https://example.org/root","plain","综合",1,"https://example.org/api")
                val peer = sources.first().copy(source="paired",fromPeer=true)
                catalog.entries.value = listOf(Repository("local","QA",org.json.JSONObject(),sources + mixed + peer,emptyList()))
                withTimeout(110_000) {
                    val card = catalog.biliDirectory().query(sources[0],CatalogRequest("home"),userSession=session).films.first { it.id.startsWith("BV") || it.id.startsWith("av") }
                    val targets = sources.map { catalog.biliDirectory().query(it,CatalogRequest("detail",card.id),userSession=session).films.single() }
                    val first = targets.first()
                    val entry = first.lines.single().episodes.first()
                    val page = first.webPage + "?p=1"
                    val composite = singleFilm("站点返回的官方页面",page,mixed.hash)
                    val guest = catalog.preparePlayback(Playback(first.copy(site=peer.hash)))
                    check(guest.biliAccess?.allowed == false && !requireNotNull(guest.biliAccess).signedIn)
                    check(runCatching { catalog.refreshBili(vault,guest) }.exceptionOrNull() is UserProblem)
                    report("bili guest=true video=${guest.streams.size} audio=${guest.audioStreams.size}")
                    for ((n,film) in (targets+composite).withIndex()) {
                        val resolved = catalog.preparePlayback(Playback(film))
                        check(resolved.biliAccess?.signedIn == true && resolved.biliAccess?.episodeId == entry.url)
                        check(resolved.headers.keys.none { it.equals("cookie",true) } && resolved.headers.values.none { session in it })
                        check(resolved.streamHeaders.isEmpty() && session !in resolved.stream && session !in resolved.audioStream)
                        report("bili method=$n account=true video=${resolved.streams.size} audio=${resolved.audioStreams.size} hd=${resolved.streams.any { it.height>=1080 }}")
                        if (n == targets.size) {
                            val renewed = catalog.refreshBili(vault,resolved)
                            check(renewed.biliAccess?.episodeId == entry.url && renewed.biliAccess?.signedIn == true)
                            decode(renewed)
                        }
                    }
                }
            } finally { catalog.dispose() }
        }
    }

    @Test fun authorizedBiliSources() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("verifiedPlayback") == "1")
        check(BuildConfig.DEBUG && app.packageName in setOf("cn.liuguang.cinema.loginqa.debug","cn.liuguang.cinema.qa.debug"))
        runBlocking {
            foreground()
            val vault = CinemaData.vault
            val session = vault.string("bili.session")
            check(session.isNotBlank() && BiliClient.profile(vault) != null)
            val source = BiliDirectory()
            val sites = listOf("csp_BiliGuard","csp_HBBiliYSCAT","csp_BiliYsAmns").mapIndexed { i,api ->
                Site("local-$i","channel","哔哩哔哩",3,api).also { check(it.bili) }
            }
            val failures = arrayListOf<String>()
            val verifyIndex = InstrumentationRegistry.getArguments().getString("verifyIndex") == "1"
            for ((i,site) in sites.withIndex()) {
                if (verifyIndex && i != 1) continue
                var stage = "search"
                try {
                    withTimeout(55_000) {
                        val page = source.query(site,CatalogRequest("search","人生一串"),userSession=session)
                        check(page.films.all { it.site == site.hash })
                        val card = page.films.first { it.id.startsWith("ss") == (i != 0) }
                        report("bili=$i search=true count=${page.films.size}")
                        stage = "detail"
                        val film = source.query(site,CatalogRequest("detail",card.id),userSession=session).films.single()
                        val episodes = film.lines.first().episodes
                        val premium = episodes.indexOfFirst { "会员" in it.name }
                        report("bili=$i episodes=${episodes.size} memberEpisode=${premium >= 0}")
                        stage = "play"
                        val item = BiliClient.resolve(vault,Playback(film,index=premium.coerceAtLeast(0)),personal=true,owner=site)
                        check(item.biliAccess?.signedIn==true && item.biliAccess?.owner===site)
                        check(item.stream.startsWith("https://") && item.headers.keys.none { it.equals("cookie",true) })
                        check(item.headers.values.none { it.contains(session) })
                        report("bili=$i qualities=${item.streams.size} audio=${item.audioStreams.size} lossless=${item.audioStreams.any { it.name.contains("Hi-Res") }} dolby=${item.audioStreams.any { it.name.contains("杜比") }} hd=${item.streams.any { "1080" in it.name || "4K" in it.name }}")
                        stage = "decode"
                        decode(item,verifyIndex)
                    }
                } catch (e: Exception) {
                    if (e is CancellationException && e !is TimeoutCancellationException) throw e
                    val kind = when {
                        e.message == BiliDirectory.verification -> "verification"
                        e is UserProblem && e.message?.contains("会员") == true -> "preview"
                        e is UserProblem && e.message?.contains("登录") == true -> "login"
                        e is UserProblem && e.message?.contains("访问权限") == true -> "access"
                        else -> e.javaClass.simpleName
                    }
                    report("bili=$i phase=$stage error=$kind")
                    failures += "$i/$stage/$kind"
                }
            }
            check(failures.isEmpty()) { failures.joinToString() }
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private suspend fun decode(item: Playback, verifyIndex: Boolean = false) = withContext(Dispatchers.Main) {
        val texture = SurfaceTexture(false)
        val surface = Surface(texture)
        val control = VideoSwitch()
        var rejected = false
        control.open { rejected = true }
        val plan = BufferPlan.plan(2,false,false,false,256)
        val player = ExoPlayer.Builder(app).setTrackSelector(plan.selector(app,PlaybackOptions(),control)).build()
        try {
            val network = MediaNetwork.source(item)
            val factory = DefaultMediaSourceFactory(network)
            val set = if (verifyIndex) cn.liuguang.cinema.player.IndexedVideo.build(item) else null
            if (verifyIndex) {
                report("index provided=${item.streams.count { it.index != null }} compatible=${set?.choices?.size ?: 0}")
                report("index base=${item.streams.indexOfFirst { it.url==item.stream }} public=${item.publicOnly} personal=${item.biliAccess!=null} unique=${item.streams.distinctBy { it.url }.size}")
                report("index tiers=" + item.streams.joinToString(",") { "${it.height}/${it.fps.toInt()}/${it.index?.codec?.substringBefore('.') ?: "-"}/${it.bps/1000}/${it.url.all { ch -> ch.code in 33..126 }}" })
                check(set != null)
            }
            val first = set?.takeIf { InstrumentationRegistry.getArguments().getString("pinStart") == "1" }
                ?.choices?.minByOrNull { kotlin.math.abs(it.height-480) }
            if (first != null) control.pinIndexed(requireNotNull(set.idFor(first.url)))
            val video = set?.source(network,MediaItem.fromUri(item.stream),cn.liuguang.cinema.player.StreamRetry(false))
                ?: factory.createMediaSource(MediaItem.fromUri(item.stream))
            player.volume = 0f
            player.setVideoSurface(surface)
            // Decoder input may change seconds before the frame reaches the surface.
            val frame = java.util.concurrent.atomic.AtomicReference<androidx.media3.common.Format>()
            if (set != null) player.setVideoFrameMetadataListener { _, _, format, _ ->
                if (frame.get() !== format) frame.set(format)
            }
            if (set != null) player.addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
                private var samples = 0
                private var prior = 0L
                private var previous = 0
                override fun onLoadCompleted(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                        loadEventInfo: androidx.media3.exoplayer.source.LoadEventInfo,
                        mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData) {
                    if (mediaLoadData.trackType != androidx.media3.common.C.TRACK_TYPE_VIDEO) return
                    val h = mediaLoadData.trackFormat?.height ?: return
                    val start = mediaLoadData.mediaStartTimeMs
                    val end = mediaLoadData.mediaEndTimeMs
                    if (samples < 18 && (h != previous || loadEventInfo.loadDurationMs > 660 || start < 15000))
                        report("segments h=$h from=$start to=$end at=${player.currentPosition} reserve=${player.totalBufferedDuration} cost=${loadEventInfo.loadDurationMs} bytes=${loadEventInfo.bytesLoaded} prev=$prior")
                    previous = h
                    if (end > 0) prior = end
                    samples++
                }
            })
            player.setMediaSource(if (item.audioStream.isEmpty()) video else MergingMediaSource(video,
                factory.createMediaSource(MediaItem.fromUri(item.audioStream))))
            player.prepare()
            player.play()
            withTimeout(18_000) {
                while (player.currentPosition < 800 || (player.videoDecoderCounters?.renderedOutputBufferCount ?: 0) < 3) {
                    player.playerError?.let { report("bili playbackError=${it.errorCode}"); error("decoder") }
                    delay(100)
                }
            }
            report("bili decoded=true frames=${player.videoDecoderCounters?.renderedOutputBufferCount} height=${player.videoFormat?.height}")
            if (set != null) {
                val before = player.videoFormat
                fun diagnosticId(id:String?) = id?.takeIf { it.matches(Regex("[0-9:.-]*(lgv)?[0-9]{1,3}")) } ?: "other"
                val group = player.currentTracks.groups.first { it.type == androidx.media3.common.C.TRACK_TYPE_VIDEO }
                report("index output=${diagnosticId(before?.id)} bps=${before?.bitrate} pin=${first?.height} manual=${control.manual} rejected=$rejected")
                report("index selected=" + (0 until group.length).joinToString(",") {
                    "${diagnosticId(group.getTrackFormat(it).id)}/${group.getTrackFormat(it).height}/${group.isTrackSelected(it)}"
                })
                if (first != null) {
                    check(control.manual && set.choice(before?.id) == first && set.choice(frame.get()?.id) == first)
                    report("index initialPin=${first.height}")
                }
                val other = (0 until group.length).filter { group.isTrackSupported(it) && group.isTrackSelected(it) && group.getTrackFormat(it).height != before?.height }
                    .minByOrNull { kotlin.math.abs(group.getTrackFormat(it).height - 720) } ?: error("no supported alternative")
                val audio = player.audioDecoderCounters
                val initial = player.currentPosition
                var stalls = 0
                var underruns = 0
                var waiting = -1L
                var maxWait = 0L
                player.addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
                    override fun onPlaybackStateChanged(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,state: Int) {
                        if (state == androidx.media3.common.Player.STATE_BUFFERING) {
                            stalls++
                            waiting = eventTime.realtimeMs
                            report("index waitingAt=${player.currentPosition} reserve=${player.totalBufferedDuration} height=${player.videoFormat?.height} buffered=${player.bufferedPosition}")
                        } else if (state == androidx.media3.common.Player.STATE_READY && waiting >= 0) {
                            maxWait = maxOf(maxWait,eventTime.realtimeMs-waiting)
                            waiting = -1L
                            report("index readyAt=${player.currentPosition} reserve=${player.totalBufferedDuration} maxWait=$maxWait height=${player.videoFormat?.height}")
                        }
                    }
                    override fun onAudioUnderrun(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                                                 bufferSize: Int,bufferSizeMs: Long,elapsedSinceLastFeedMs: Long) { underruns++ }
                })
                val to = group.getTrackFormat(other)
                report("index auto=${group.isAdaptiveSupported} target=${to.height} initial=$initial reserve=${player.totalBufferedDuration}")
                check(control.pin(group,other))
                withTimeout(18_000) {
                    while (frame.get()?.height != to.height || player.currentPosition < initial+2500) {
                        player.playerError?.let { report("bili switchError=${it.errorCode}"); error("switch") }
                        delay(80)
                    }
                }
                report("index height=${frame.get()?.height} reserve=${player.totalBufferedDuration} elapsed=${player.currentPosition-initial} audioRetained=${player.audioDecoderCounters===audio} stalls=$stalls underruns=$underruns")
                check(!rejected && underruns == 0 && stalls == 0 && player.audioDecoderCounters === audio)
                control.automatic()
                val resumed = player.currentPosition
                withTimeout(8000) {
                    while (player.currentPosition < resumed + 2900) {
                        player.playerError?.let { error("auto decode") }
                        delay(100)
                    }
                }
                report("index automatic=${!control.manual} height=${frame.get()?.height} audioRetained=${player.audioDecoderCounters===audio} stalls=$stalls underruns=$underruns")
                check(!control.manual && !rejected && underruns == 0 && stalls == 0 && player.audioDecoderCounters === audio)
            }
        } finally {
            player.release()
            surface.release()
            texture.release()
        }
    }

    @Test fun verifiedAccountSurvivesRestart() {
        val key = InstrumentationRegistry.getArguments().getString("verifiedLogin")
        assumeTrue(!key.isNullOrEmpty())
        check(BuildConfig.DEBUG && app.packageName == "cn.liuguang.cinema.loginqa.debug")
        val site = LoginSite.valueOf(requireNotNull(key))
        val vault = Vault(app)
        runBlocking {
            foreground()
            val alerts = app.getSystemService(android.app.NotificationManager::class.java)
            val channel = alerts?.getNotificationChannel(NotificationChannels.AUTH)
            val focus = withContext(Dispatchers.IO) { SystemIntegration.focusAllowed(app) }
            report("auth importance=${channel?.importance} focus=$focus promoted=${SystemIntegration.promotedAllowed(app)}")
            when (site) {
                LoginSite.BILI -> {
                    val profile = requireNotNull(BiliClient.profile(vault))
                    val session = vault.string("bili.session")
                    check(session.isNotBlank())
                    val fresh = BiliSessionCheck.verify(session)
                    check(fresh.id == profile.id)
                    report("login=$site verified=true member=${fresh.vip}")
                }
                else -> {
                    val account = requireNotNull(CloudCredentials.preferred(vault,requireNotNull(site.provider)))
                    val due = account.aliWeb && account.expiresAt <= System.currentTimeMillis()+45_000
                    val fresh = Servers.verify(account,vault)
                    check(fresh.sameIdentityAs(account))
                    val rows = Account.read(vault).filter { it.type == site.provider }
                    check(rows.count { it.sameIdentityAs(fresh) } == 1)
                    if (fresh.aliWeb) {
                        check(rows.single { it.id == fresh.id } == fresh)
                        check(fresh.expiresAt > System.currentTimeMillis())
                        if (due) check(fresh.expiresAt > account.expiresAt)
                        report("login=$site renewalDue=$due current=true persisted=true")
                    }
                    report("login=$site verified=true stored=${rows.size} stableId=${fresh.userId.isNotBlank()}")
                }
            }
        }
    }
}
