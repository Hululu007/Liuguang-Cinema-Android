package cn.liuguang.cinema

import android.app.PictureInPictureParams
import android.content.*
import android.content.res.Configuration
import android.os.*
import android.util.Rational
import android.view.*
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import cn.liuguang.cinema.platform.drawToEdges
import androidx.activity.SystemBarStyle
import androidx.activity.viewModels
import androidx.emoji2.text.EmojiCompatInitializer
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.startup.AppInitializer
import kotlinx.coroutines.launch
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.luminance
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.link.LinkService
import cn.liuguang.cinema.platform.CinemaShare
import cn.liuguang.cinema.platform.FocusIslandNotifier
import cn.liuguang.cinema.platform.NotificationChannels
import cn.liuguang.cinema.platform.LegalAccess
import cn.liuguang.cinema.player.PlaybackService
import cn.liuguang.cinema.ui.*
import cn.liuguang.cinema.widget.CinemaWidgets

class MainActivity : ComponentActivity() {
    private var online = false
    private val activeModel by viewModels<CinemaModel>()
    val model: CinemaModel get() {
        check(online) { "请先在本机阅读并同意用户协议" }
        return activeModel
    }
    private var pendingLocal by mutableStateOf<android.net.Uri?>(null)
    private var freshLaunch = false
    var inPip by mutableStateOf(false)
        private set
    var multiWindow by mutableStateOf(false)
        private set
    val canRotate: Boolean get() = !multiWindow && !isInMultiWindowMode && !inPip && resources.configuration.smallestScreenWidthDp < 600
    var returningFromFiles = false
        set(value) { field = value; refreshPip() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Keep the actual navigation area transparent on API 26–28 too. Both icon
        // tones are owned by the active surface below, independent of system dark mode.
        val clearBar = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = clearBar, navigationBarStyle = clearBar)
        multiWindow = isInMultiWindowMode
        window.drawToEdges()
        freshLaunch = savedInstanceState == null && !fromHistory(intent)
        if (LegalAccess.allowed(this)) openCinema(freshLaunch)
        else {
            // The launcher can keep the last RemoteViews across an upgrade.
            // Replace it now, before the next scheduled widget refresh.
            runCatching { CinemaWidgets.updateAll(this) }
            FocusIslandNotifier.cancelAuthCompleteIsland(this)
            pendingLocal = localView(intent)
            setContent {
                FirstReading(pendingLocal,::finish) { direct -> openCinema(direct && freshLaunch) }
            }
        }
    }

    private fun fromHistory(request: Intent?) =
        ((request?.flags ?: 0) and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0

    private fun localView(request: Intent?) = offlineDocument(request?.takeIf { it.action == Intent.ACTION_VIEW }?.data)

    private fun openCinema(handleIntent: Boolean) {
        if (online || isFinishing || isDestroyed || !LegalAccess.allowed(this)) return
        online = true
        // A decision made in offline settings must not re-run an abandoned
        // VIEW, SEND, widget or link action. Keep only a direct, fresh launch.
        val launch = if (handleIntent) intent else null
        if (!handleIntent) setIntent(Intent(this,MainActivity::class.java))
        pendingLocal = null
        freshLaunch = false
        // The default initializer may ask a system provider for a downloadable
        // font. App Startup runs it once, including when accepted after launch.
        AppInitializer.getInstance(applicationContext).initializeComponent(EmojiCompatInitializer::class.java)
        CinemaData.initialize(this)
        NotificationChannels.ensure(this)
        runCatching { CinemaWidgets.updateAll(this) }
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) resumeLink()
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) resumeCinema()
        if (launch != null) handle(launch)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                launch { model.refreshWhenIdle() }
                model.recoverVisibleCatalog()
            }
        }
        setContent {
            CinemaTheme(model) {
                val player = model.showing(Screen.Player)
                val split = model.splitPlayer
                val light = palette.background.luminance() > .5f
                val fold = rememberFold(this)
                val display = LocalLayout.current
                val header = remember { HeaderSurface() }
                val visible = header.top ?: model.screen
                val drawnTop = visible.underStatusBar(fold?.area(display) ?: display)
                val darkHeader = fold != null && !fold.vertical || drawnTop && header.canvas[visible] != true
                val settings by model.store.revision.collectAsState()
                val awake = remember(settings) { model.store.flag("awake", true) }
                val theatre = display.tv && display.rail && display.width > display.height
                // A dialog, the search keyboard or the system player can return a
                // transient bar appearance. Reapply it when our window takes focus.
                val focused = androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused
                val inline = !player && model.playingVisible && model.playback?.audio==false &&
                    remember(settings) { model.store.flag("player.inline",true) }
                LaunchedEffect(player,inline,split,theatre,multiWindow,inPip,light,awake,darkHeader,focused) {
                    val bars = WindowCompat.getInsetsController(window, window.decorView)
                    bars.isAppearanceLightNavigationBars = light && (!player || split == true)
                    bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    when {
                        multiWindow || inPip -> bars.show(WindowInsetsCompat.Type.systemBars())
                        theatre || player && split == false -> bars.hide(WindowInsetsCompat.Type.systemBars())
                        !player || split == true -> bars.show(WindowInsetsCompat.Type.systemBars())
                    }
                    // Set the final contrast after a show/hide, including a direct
                    // return from the fullscreen player into the light search page.
                    bars.isAppearanceLightStatusBars = light && !player && !darkHeader
                    if ((player || inline) && awake) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
                CompositionLocalProvider(LocalHeaderSurface provides header) {
                    WindowStage(model,fold) { CinemaShell(model,this) }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (online) resumeLink()
    }
    private fun resumeLink() {
        runCatching { LinkService.resume(this) }.onFailure { model.alert("请在联动页重新开启设备连接") }
    }
    // Read only from the UI thread by idle composition jobs. Never consume input.
    internal var lastTouchTime = 0L
        private set
    internal var touching = false
        private set

    internal var onInteractionStart: (() -> Unit)? = null

    override fun onUserInteraction() {
        super.onUserInteraction()
        onInteractionStart?.invoke()
    }

    override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean {
        lastTouchTime = android.os.SystemClock.uptimeMillis()
        touching = event.actionMasked != android.view.MotionEvent.ACTION_UP &&
            event.actionMasked != android.view.MotionEvent.ACTION_CANCEL
        return super.dispatchTouchEvent(event)
    }

    override fun onResume() {
        touching = false
        super.onResume()
        if (online) resumeCinema()
    }
    private fun resumeCinema() {
        cn.liuguang.cinema.catalog.DirectoryForeground.resume(this)
        FocusIslandNotifier.cancelAuthCompleteIsland(this)
        runCatching { CinemaWidgets.updateAll(this) }
    }
    override fun onPause() {
        if (online) cn.liuguang.cinema.catalog.DirectoryForeground.pause(this)
        super.onPause()
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (online) {
            if (!fromHistory(intent)) handle(intent)
        } else {
            freshLaunch = !fromHistory(intent)
            pendingLocal = localView(intent)
        }
    }
    private fun handle(request: Intent?) {
        when (request?.action) {
            Intent.ACTION_VIEW -> request.data?.takeIf { it.scheme == "content" }?.let {
                model.playExternal(it, request.type)
            }
            Intent.ACTION_SEND -> (request.getStringExtra(Intent.EXTRA_TEXT)
                ?: request.getStringExtra(Intent.EXTRA_SUBJECT))?.trim()?.takeIf { it.length <= 8192 }?.let {
                val inbound = CinemaShare.inbound(it, request.getStringExtra(Intent.EXTRA_SUBJECT))
                model.pendingShare = inbound?.let { parsed -> when (parsed.kind) {
                    CinemaShare.Kind.CLOUD -> parsed.raw.take(8192)
                    else -> parsed.target
                } } ?: ""
            }
            "site_link" -> model.go(Screen.Link)
            "resume_playback" -> PlaybackService.instance.value?.current?.let { model.returnToPlayer() }
            "share_playback" -> {
                val item = PlaybackService.instance.value?.current
                if (item == null) model.alert("当前没有可分享的播放内容")
                else model.sharePlayback(item)
            }
            "widget_continue" -> model.whenReady { model.continueWatching() }
            "widget_open" -> when (request.getStringExtra("widget_target").orEmpty()) {
                "search" -> model.go(Screen.Search)
                "live" -> model.go(Screen.Live)
                "channels" -> model.go(Screen.Channel)
                "link" -> model.go(Screen.Link)
                "downloads" -> model.go(Screen.Downloads)
                else -> model.go(Screen.Home)
            }
        }
    }
    private val pipSupported by lazy { runCatching { packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE) }.getOrDefault(false) }
    private var videoView: View? = null
    private var lastPipRect: android.graphics.Rect? = null
    private var lastPipAuto = false
    private var lastPipRatio = 0
    private val layoutChanged = View.OnLayoutChangeListener { _,_,_,_,_,_,_,_,_ -> refreshPip() }
    fun bindVideo(view: View?) {
        if (videoView === view) return
        videoView?.removeOnLayoutChangeListener(layoutChanged)
        videoView = view
        view?.addOnLayoutChangeListener(layoutChanged)
        refreshPip()
    }

    fun unbindVideo(view: View?) { if (videoView === view) bindVideo(null) }
    private fun allowAutoPip() = online && model.screen == Screen.Player && model.store.string("backgroundMode","pip") == "pip" &&
        model.outgoingShare == null && model.biliPrompt == null && model.biliVerification == null && !returningFromFiles && !multiWindow && PlaybackService.instance.value?.player?.isPlaying == true && model.playback?.audio == false

    private fun pipParameters(force: Boolean): PictureInPictureParams? {
        if (!online || !pipSupported || inPip || isFinishing) return null
        val area = android.graphics.Rect().takeIf { videoView?.getGlobalVisibleRect(it) == true && !it.isEmpty }
        val auto = allowAutoPip() && area != null
        val size = PlaybackService.instance.value?.player?.videoSize
        val ratio = if (size != null && size.height > 0) size.width * size.pixelWidthHeightRatio / size.height else 16f / 9
        val units = (ratio * 1000).toInt().coerceIn(450,2200)
        if (!force && lastPipRect == area && lastPipAuto == auto && lastPipRatio == units) return null
        lastPipRect = area
        lastPipAuto = auto
        lastPipRatio = units
        return PictureInPictureParams.Builder().apply {
            setAspectRatio(Rational(units,1000))
            if (area != null) setSourceRectHint(area)
            if (Build.VERSION.SDK_INT >= 31) {
                if (auto) setAutoEnterEnabled(true) else setAutoEnterEnabled(false)
                setSeamlessResizeEnabled(true)
            }
        }.build()
    }
    fun refreshPip() {
        if (Build.VERSION.SDK_INT >= 31 && !isDestroyed)
            runCatching { pipParameters(false)?.let { setPictureInPictureParams(it) } }
    }
    fun pip(userInitiated: Boolean = true) {
        if (!online || inPip || isFinishing) return
        val entered=runCatching {
            val params = pipParameters(true) ?: return@runCatching false
            enterPictureInPictureMode(params)
        }.getOrDefault(false)
        if (!entered && userInitiated) {
            if (model.minimizeVideo()) model.alert("系统画中画不可用，已切到应用内小窗")
            else model.alert("此设备未提供或未允许系统画中画，可在播放设置开启应用内小窗")
        }
    }
    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        multiWindow = isInMultiWindowMode
        refreshPip()
    }
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < 31 && !inPip && allowAutoPip()) pip(userInitiated=false)
    }
    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip = isInPictureInPictureMode
        if (!inPip) { lastPipRatio = 0; refreshPip() }
    }
    override fun onStop() {
        if (online) PlaybackService.instance.value?.let {
            it.persist()
            if (!isChangingConfigurations && !inPip && it.current?.audio != true && model.store.string("backgroundMode") != "audio") it.player.pause()
        }
        super.onStop()
    }
    override fun onDestroy() {
        if (online && isFinishing && model.playback?.audio != true && model.store.string("backgroundMode") != "audio")
            PlaybackService.instance.value?.end()
        super.onDestroy()
    }
}
