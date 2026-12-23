package cn.liuguang.cinema.catalog

import android.app.Activity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import cn.liuguang.cinema.MainActivity
import cn.liuguang.cinema.platform.insetDarkControls
import cn.liuguang.cinema.data.DirectoryProtocol
import cn.liuguang.cinema.data.LoginSite
import cn.liuguang.cinema.data.Film
import cn.liuguang.cinema.data.Site
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Deliberately absent from search, prefetch, linked sessions and automatic playback retries. */
internal class DirectoryGesture private constructor(val local: Boolean, val form: Boolean) :
    AbstractCoroutineContextElement(Key) {
    constructor() : this(true,false)
    companion object Key : CoroutineContext.Key<DirectoryGesture> {
        /** Remote commands can submit a reviewed form, never open a phone Activity. */
        fun remote() = DirectoryGesture(false,false)
        fun card() = DirectoryGesture(true,true)
    }
}

// A menu card can be mixed in with playable content, including a component
// whose class name has no known protocol. This affects presentation only.
internal fun Site.nativeForm(film: Film): Boolean {
    if (film.site != hash || fromPeer || script || !requiresDirectory || film.isCatalogFolder ||
        film.localShelfTitle || film.lines.isNotEmpty()) return false
    if (settingsDirectory || film.isCatalogAction) return true
    val tag = film.vodTag.trim().lowercase(java.util.Locale.ROOT)
    if (tag in setOf("menu","option","form","dialog","button","setting","settings","config","tool")) return true
    if (tag.isNotEmpty() || film.year.isNotBlank() || film.director.isNotBlank() || film.folderDetailKey != null) return false
    val label = film.name.filter(Char::isLetterOrDigit)
    return label.length in 2..32 && (formLabel.matches(label) || formLabel.matches(name.filter(Char::isLetterOrDigit)))
}

private val formLabel = Regex("""(?i)(?:.{0,22}(?:设置|管理|配置|选项|控制台|工具箱|个人中心|用户中心)|(?:settings?|configuration|preferences|tools?|options?))""")

internal fun Site.needsWindow(operation: String, line: String): Boolean {
    if (fromPeer || script || !requiresDirectory) return false
    if (operation == "action") return true
    if (operation == "detail") return settingsDirectory
    return operation == "player" && (protocol == DirectoryProtocol.CloudPlayback ||
        cloudLabel.containsMatchIn(line) || settingsDirectory)
}
private val cloudLabel = Regex("网盘|云盘|夸克|夸父|阿里|百度|迅雷|天翼|移动云|优汐|优视|115|123|(?:^|[^a-z])(?:uc|quark|ali|alipan|baidu|pikpak|pan|drive)(?:$|[^a-z])",RegexOption.IGNORE_CASE)
internal val Site.settingsDirectory get() = protocol.interactive

/** Main process. Only an active foreground gesture can mint a one-request capability.
 * No login payload, secret, URL or Activity crosses the process boundary. */
internal object DirectoryForeground {
    @Volatile private var current = WeakReference<MainActivity>(null)
    fun resume(activity: MainActivity) { current = WeakReference(activity) }
    fun pause(activity: MainActivity) { if (current.get() === activity) current.clear() }
    fun available() = current.get() != null
    fun show(ticket: String, caption: String, provider: LoginSite?, reminders: Boolean, active: () -> Boolean): Boolean {
        val activity = current.get() ?: return false
        fun launch(): Boolean = try {
            if (!active() || current.get() !== activity || activity.isFinishing || activity.isDestroyed ||
                activity.isInPictureInPictureMode) false
            else {
                activity.startActivity(Intent(activity,DirectoryDialogActivity::class.java)
                    .putExtra("reminders",reminders)
                    .putExtra("ticket",ticket).putExtra("provider",provider?.name).putExtra("site",caption.filterNot(Char::isISOControl).take(48)))
                true
            }
        } catch (_: Throwable) { false }
        try {
            if (Looper.myLooper() == Looper.getMainLooper()) return launch()
            activity.runOnUiThread { launch() }
            return true
        } catch (_: Throwable) {
            return false
        }
    }
}

/** Native directory process. A real, non-exported Activity supplies a window token to
 * implementations that show their own Android dialogs while playerContent is waiting. */
internal class DirectoryWindow private constructor(
    val ticket: String, val owner: DirectoryContext, private val bridge: IReadPublic,
    private val cookies: Boolean, private val edits: DirectoryOptions.Edits?,
    private val nativeCreds: DirectoryNativeCredentials.Edits?
) : AutoCloseable {
    private val networkScope = DirectoryTransport.current()
    private val ready = CountDownLatch(1)
    private val closed = AtomicBoolean()
    @Volatile var activity: DirectoryDialogActivity? = null
        private set
    @Volatile var dialog = false
    @Volatile var presented = false
        private set
    @Volatile var touched = false
        private set
    @Volatile private var opened = false
    private var obscured = false
    private var customContent = false
    private var offeredQr = false
    @Volatile private var retainUntil = 0L
    fun qrObserved() { offeredQr = true }
    fun focusChanged(focused: Boolean) {
        obscured = !focused
        changed()
    }

    fun contentChanged(visible: Boolean) {
        customContent = visible
        changed()
    }

    private fun changed() {
        if (!active) return
        // A component can replace the Activity's content instead of showing
        // a Dialog. Focus can also return briefly between two posted menus.
        val visible = obscured || customContent
        if (dialog == visible) return
        if (visible) {
            presented = true
            dialog = true
        } else {
            retainUntil = SystemClock.elapsedRealtime() + if (offeredQr) 2_000L else 950L
            dialog = false
        }
        runCatching { bridge.windowState(ticket,visible) }
    }
    val active get() = !closed.get()

    fun attach(value: DirectoryDialogActivity, state: Bundle?) {
        activity = value
        owner.attachWindow(value,state)
    }
    fun resumed() { ready.countDown() }

    private var waitingForClient = false

    suspend fun beforeClient(site: LoginSite) {
        if (!active || !dialog) return
        waitingForClient = true
        withContext(Dispatchers.IO) {
            runCatching { bridge.prepareClient(ticket,site.ordinal) }
        }
    }

    fun leaveClient() {
        if (!waitingForClient) return
        waitingForClient = false
        runCatching { bridge.leaveClient(ticket) }
    }

    /** While another app is on top the underlying activity may never receive a
     * focus event between the site's first and second dialogs. */
    fun clientDialogAttached(attached: Boolean) {
        if (active && waitingForClient && dialog != attached) focusChanged(!attached)
    }

    fun cancelled() {
        if (!closed.compareAndSet(false,true)) return
        windows.remove(ticket,this)
        ready.countDown()
        runCatching { bridge.cancelWindow(ticket) }
        activity?.let { view -> view.runOnUiThread { if (!view.isFinishing) view.finish() } }
    }

    fun awaitDialog() {
        if (activity == null && !touched) return
        // A spider may post its dialog on Main and immediately return a status.
        // Give the posted work a chance to run, then retain the owner until dismissal.
        val start = SystemClock.elapsedRealtime()
        while (active && SystemClock.elapsedRealtime() - start < 180_000) {
            val now = SystemClock.elapsedRealtime()
            if (!dialog && now - start >= 950 && now >= retainUntil) return
            Thread.sleep(50)
        }
        if (active) cancelled()
    }

    @Synchronized fun ensure() {
        if (!active) return
        touched = true
        if (opened) return
        opened = true
        try {
            if (bridge.showWindow(ticket) && ready.await(5000,TimeUnit.MILLISECONDS) &&
                active && activity != null) return
        } catch (_: Throwable) { }
    }

    override fun close() {
        if (!closed.compareAndSet(false,true)) return
        windows.remove(ticket,this)
        ready.countDown()
        activity?.let { view -> view.runOnUiThread { if (!view.isFinishing) view.finish() } }
    }

    companion object {
        private val windows = ConcurrentHashMap<String,DirectoryWindow>()
        private val thread = ThreadLocal<DirectoryWindow>()
        private val lazyTickets = ConcurrentHashMap.newKeySet<String>()
        fun find(ticket: String) = windows[ticket]?.takeIf { it.active }
        fun release(ticket: String) { windows[ticket]?.close() }
        fun leave() { thread.remove() }
        @JvmStatic fun defer(ticket: String) { if (ticket.isNotEmpty()) lazyTickets.add(ticket) }

        private fun onMain(): Boolean = try {
            Looper.myLooper() == Looper.getMainLooper()
        } catch (_: Throwable) { false }

        @JvmStatic fun ensureOpen(): Activity? {
            val window = if (onMain()) null else {
                val current = DirectoryTransport.current()
                thread.get()?.takeIf { it.active } ?: windows.values.filter { it.active }
                    .firstOrNull { current != null && it.networkScope === current }
            }
            runCatching { window?.ensure() }
            return currentActivity()
        }

        @JvmStatic fun dispatchNetwork(owner: DirectoryContext, activity: Activity, task: Runnable) {
            val window = windows.values.filter { it.active && it.owner === owner && it.activity === activity }.firstOrNull()
            DirectoryTransport.dispatch(window?.networkScope) {
                val previous = com.github.catvod.Init.context()
                val loader = Thread.currentThread().contextClassLoader
                try {
                    com.github.catvod.Init.init(owner)
                    Thread.currentThread().contextClassLoader = owner.classLoader
                    task.run()
                } finally {
                    com.github.catvod.Init.init(previous)
                    Thread.currentThread().contextClassLoader = loader
                }
            }
        }

        // Dialog click listeners are called by Android after the posted
        // runnable has returned. Bind work scheduled from that callback to
        // its exact loaded archive and ticket, never to the next active site.
        @JvmStatic fun bindCallback(callback: Runnable): Runnable? {
            if (windows.isEmpty() || DirectoryTransport.current() != null ||
                Looper.myLooper() != Looper.getMainLooper() || com.github.catvod.Init.context() != null) return null
            val window = windows.values.filter {
                it.active && (it.owner.classLoader as? JarFirstClassLoader)?.owns(callback.javaClass) == true
            }.firstOrNull() ?: return null
            val view = window.activity ?: return null
            return Runnable {
                if (window.active && windows[window.ticket] === window && window.networkScope?.active == true &&
                    !view.isFinishing && !view.isDestroyed)
                    dispatchNetwork(window.owner,view,callback)
            }
        }

        @JvmStatic fun currentActivity(): Activity? {
            val current = DirectoryTransport.current()
            val active = windows.values.filter { it.active }
            val value = when {
                current != null -> active.firstOrNull { it.networkScope === current }
                onMain() -> active.firstOrNull()
                else -> thread.get()
            }
            if (value != null && value.active && value.activity == null && !onMain())
                runCatching { value.ensure() }
            return value?.takeIf { it.active }?.activity?.takeUnless { it.isDestroyed || it.isFinishing }
        }

        private fun matchingWindow(owner: DirectoryContext, predicate: (DirectoryWindow) -> Boolean): DirectoryWindow? {
            val current = DirectoryTransport.current()
            val candidates = windows.values.filter { it.active && it.owner === owner && predicate(it) }
            val match = if (current != null) candidates.firstOrNull { it.networkScope === current } ?: candidates.singleOrNull()
                else candidates.firstOrNull()
            return match?.takeIf { it.activity?.let { act -> !act.isDestroyed && !act.isFinishing } != false }
        }

        @JvmStatic fun currentCookieBridge(owner: DirectoryContext): IReadPublic? =
            matchingWindow(owner) { it.cookies }?.bridge

        @JvmStatic fun currentEdits(owner: DirectoryContext): DirectoryOptions.Edits? =
            matchingWindow(owner) { it.edits != null }?.edits

        @JvmStatic fun currentNativeCreds(owner: DirectoryContext): DirectoryNativeCredentials.Edits? =
            matchingWindow(owner) { it.nativeCreds != null }?.nativeCreds

        fun open(ticket: String, owner: DirectoryContext, bridge: IReadPublic, cookies: Boolean,
                 edits: DirectoryOptions.Edits?, nativeCreds: DirectoryNativeCredentials.Edits? = null): DirectoryWindow? {
            if (ticket.isEmpty()) return null
            val deferred = lazyTickets.remove(ticket)
            val window = DirectoryWindow(ticket,owner,bridge,cookies,edits,nativeCreds)
            if (windows.putIfAbsent(ticket,window) != null) return null
            if (deferred) {
                thread.set(window)
                return window
            }
            try {
                if (bridge.showWindow(ticket) && window.ready.await(5000,TimeUnit.MILLISECONDS) &&
                    window.active && window.activity != null) {
                    window.opened = true
                    thread.set(window)
                    return window
                }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (_: android.os.RemoteException) { }
            window.close()
            return null
        }
    }
}

class DirectoryDialogActivity : ComponentActivity() {
    private var request: DirectoryWindow? = null
    private var focused = false
    private var body: ViewGroup? = null
    private val layout = android.view.ViewTreeObserver.OnGlobalLayoutListener {
        val base = body ?: return@OnGlobalLayoutListener
        val root = findViewById<ViewGroup>(android.R.id.content) ?: return@OnGlobalLayoutListener
        // Only the host progress view existed before attaching the archive.
        val visible = (0 until root.childCount).any { index ->
            root.getChildAt(index).let { child -> child !== base && child.isShown }
        } || (base.isShown && (1 until base.childCount).any { base.getChildAt(it).isShown })
        request?.contentChanged(visible)
    }

    // Preferences opened from an Activity or its Dialog must reach the
    // very same archive, never the application's unscoped preferences.
    override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
        request?.owner?.getSharedPreferences(name,mode) ?: super.getSharedPreferences(name,mode)
    override fun deleteSharedPreferences(name: String?): Boolean =
        request?.owner?.deleteSharedPreferences(name) ?: super.deleteSharedPreferences(name)
    private var assistant: DirectoryQrAssist? = null
    private val timer = Handler(Looper.getMainLooper())
    private val expire = Runnable { request?.cancelled() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val entry = DirectoryWindow.find(intent.getStringExtra("ticket").orEmpty())
        if (entry == null || entry.activity != null) { finish(); return }
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        request = entry
        if (Build.VERSION.SDK_INT >= 29) {
            val provider = LoginSite.entries.firstOrNull { it.name == intent.getStringExtra("provider") }
            assistant = DirectoryQrAssist(this,provider,entry,intent.getBooleanExtra("reminders",false))
        }
        val density = resources.displayMetrics.density
        fun px(v: Int) = (v * density).toInt()
        val content = FrameLayout(this).apply {
            setBackgroundColor(0x99000000.toInt())
        }
        val bar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(16),px(8),px(8),px(8))
            background = GradientDrawable().apply {
                cornerRadius = px(20).toFloat()
                setColor(0xf5222730.toInt())
            }
            addView(ProgressBar(context),px(23),px(23))
            addView(TextView(context).apply {
                text = context.getString(cn.liuguang.cinema.R.string.directory_waiting, intent.getStringExtra("site").orEmpty())
                textSize = 14f
                maxLines = 2
                setTextColor(Color.WHITE)
                setPadding(px(12),0,px(4),0)
            },LinearLayout.LayoutParams(0,ViewGroup.LayoutParams.WRAP_CONTENT,1f))
            addView(Button(context,null,android.R.attr.borderlessButtonStyle).apply {
                text = "取消"
                setTextColor(Color.WHITE)
                setOnClickListener { entry.cancelled() }
            })
        }
        content.addView(bar,FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM).apply {
            setMargins(px(20),0,px(20),px(32))
        })
        setContentView(content)
        body = content
        window.decorView.viewTreeObserver.addOnGlobalLayoutListener(layout)
        window.insetDarkControls(content)
        onBackPressedDispatcher.addCallback(this) { entry.cancelled() }
        timer.postDelayed(expire,180_000)
        entry.attach(this,savedInstanceState)
    }

    override fun onStart() { super.onStart(); request?.owner?.windowStarted(this) }
    override fun onResume() {
        super.onResume()
        request?.leaveClient()
        request?.owner?.windowResumed(this)
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        val entry = request ?: return
        if (hasFocus) { focused = true; entry.resumed() }
        if (!focused || !entry.active) return
        entry.focusChanged(hasFocus)
        if (Build.VERSION.SDK_INT >= 29) {
            if (hasFocus) assistant?.stop() else assistant?.watch()
        }
    }
    override fun onPause() { request?.owner?.windowPaused(this); super.onPause() }
    override fun onStop() { request?.owner?.windowStopped(this); super.onStop() }
    override fun onDestroy() {
        timer.removeCallbacks(expire)
        if (Build.VERSION.SDK_INT >= 29) assistant?.stop()
        window.decorView.viewTreeObserver.takeIf { it.isAlive }?.removeOnGlobalLayoutListener(layout)
        body = null
        request?.let {
            it.owner.detachWindow(this)
            // Back, expiry, host cancellation and revocation have already
            // cancelled the ticket. A component may finish its own editor
            // after saving. Only a reviewed, staged delta can then commit.
            if (isFinishing && it.presented) it.close() else it.cancelled()
        }
        request = null
        super.onDestroy()
    }
}
