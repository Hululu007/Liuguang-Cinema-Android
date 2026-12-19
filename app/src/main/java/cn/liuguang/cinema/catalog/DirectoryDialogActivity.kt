package cn.liuguang.cinema.catalog

import android.app.Activity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.content.Intent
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
import cn.liuguang.cinema.data.Site
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Deliberately absent from search, prefetch, linked sessions and automatic playback retries. */
internal class DirectoryGesture : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<DirectoryGesture>
}

internal fun Site.needsWindow(operation: String, line: String): Boolean {
    if (fromPeer || script || !requiresDirectory) return false
    if (operation == "action") return true
    if (operation == "detail") return settingsDirectory
    return operation == "player" && (protocol == DirectoryProtocol.CloudPlayback ||
        cloudLabel.containsMatchIn(line) || settingsDirectory)
}
private val cloudLabel = Regex("网盘|云盘|夸克|阿里|百度|迅雷|天翼|移动云|(?:^|[^a-z])(?:uc|quark|ali|alipan|baidu|pikpak)(?:$|[^a-z])",RegexOption.IGNORE_CASE)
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
        activity.runOnUiThread {
            if (!active() || current.get() !== activity || activity.isFinishing || activity.isDestroyed ||
                activity.isInPictureInPictureMode) return@runOnUiThread
            runCatching {
                activity.startActivity(Intent(activity,DirectoryDialogActivity::class.java)
                    .putExtra("reminders",reminders)
                    .putExtra("ticket",ticket).putExtra("provider",provider?.name).putExtra("site",caption.filterNot(Char::isISOControl).take(48)))
            }
        }
        return true
    }
}

/** Native directory process. A real, non-exported Activity supplies a window token to
 * implementations that show their own Android dialogs while playerContent is waiting. */
internal class DirectoryWindow private constructor(
    val ticket: String, val owner: DirectoryContext, private val bridge: IReadPublic
) : AutoCloseable {
    private val ready = CountDownLatch(1)
    private val closed = AtomicBoolean()
    @Volatile var activity: DirectoryDialogActivity? = null
        private set
    @Volatile var dialog = false
    @Volatile var presented = false
        private set
    fun focusChanged(focused: Boolean) {
        if (!active) return
        dialog = !focused
        if (!focused) presented = true
        runCatching { bridge.windowState(ticket,dialog) }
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

    /** The underlying activity cannot regain window focus while another app
     * is on top. The actual site dialog has detached, so release awaitDialog. */
    fun dialogDetached() {
        if (active && waitingForClient && dialog) focusChanged(true)
    }

    fun cancelled() {
        if (!closed.compareAndSet(false,true)) return
        windows.remove(ticket,this)
        ready.countDown()
        runCatching { bridge.cancelWindow(ticket) }
        activity?.finish()
    }

    fun awaitDialog() {
        // A spider may post its dialog on Main and immediately return a status.
        // Give the posted work a chance to run, then retain the owner until dismissal.
        val start = SystemClock.elapsedRealtime()
        while (active && SystemClock.elapsedRealtime() - start < 180_000) {
            if (!dialog && SystemClock.elapsedRealtime() - start >= 450) break
            Thread.sleep(50)
        }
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
        fun find(ticket: String) = windows[ticket]?.takeIf { it.active }
        fun release(ticket: String) { windows[ticket]?.close() }
        fun leave() { thread.remove() }

        @JvmStatic fun currentActivity(): Activity? {
            val value = if (Looper.myLooper() == Looper.getMainLooper()) windows.values.singleOrNull() else thread.get()
            return value?.takeIf { it.active }?.activity?.takeUnless { it.isDestroyed || it.isFinishing }
        }

        fun open(ticket: String, owner: DirectoryContext, bridge: IReadPublic): DirectoryWindow? {
            if (ticket.isEmpty()) return null
            val window = DirectoryWindow(ticket,owner,bridge)
            if (windows.putIfAbsent(ticket,window) != null) return null
            try {
                if (bridge.showWindow(ticket) && window.ready.await(3500,TimeUnit.MILLISECONDS) &&
                    window.active && window.activity != null) {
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
        request?.let { it.owner.detachWindow(this); it.cancelled() }
        request = null
        super.onDestroy()
    }
}
