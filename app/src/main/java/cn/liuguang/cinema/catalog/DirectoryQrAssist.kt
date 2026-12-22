package cn.liuguang.cinema.catalog

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.Button
import android.widget.ImageView
import android.widget.PopupWindow
import android.widget.TextView
import androidx.annotation.RequiresApi
import androidx.lifecycle.lifecycleScope
import cn.liuguang.cinema.data.LoginSite
import cn.liuguang.cinema.ui.SiteQr
import cn.liuguang.cinema.ui.SiteQrLauncher
import androidx.lifecycle.Lifecycle
import cn.liuguang.cinema.ui.SpiderActionParser
import kotlinx.coroutines.*

/** For native site dialogs which supply only a QR bitmap, offer an optional action
 * attached to that dialog. The original code, polling and dismissal stay with the site.
 * No screen capture or system overlay. Album handoff requires explicit consent. */
@RequiresApi(29)
internal class DirectoryQrAssist(
    private val owner: DirectoryDialogActivity,
    private val hint: LoginSite?,
    private val entry: DirectoryWindow,
    private val reminders: Boolean
) {
    private var monitor: Job? = null
    private var popup: PopupWindow? = null
    private var launcher: SiteQrLauncher? = null
    private var delivered: String? = null

    private fun detach() {
        launcher?.close()
        launcher = null
        popup?.dismiss()
        popup = null
    }

    fun stop() {
        monitor?.cancel()
        monitor = null
        detach()
    }

    fun watch() {
        if (monitor?.isActive == true) return
        monitor = owner.lifecycleScope.launch {
            var lastBitmap: Bitmap? = null
            var lastImage: ImageView? = null
            var lastDrawable: Drawable? = null
            var lastRendered: Bitmap? = null
            var generation = 0
            var lastRoot: View? = null
            var detachedBehindClient = false
            try {
                while (isActive) {
                    delay(320)
                    // Our purpose dialog and the official client temporarily take focus.
                    // Retain the album copy until this site's own window actually closes.
                    val resumed = owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
                    if (!resumed) {
                        if (lastRoot?.isAttachedToWindow == false && launcher != null) {
                            detach()
                            entry.clientDialogAttached(false)
                            detachedBehindClient = true
                            lastRoot = null
                            lastBitmap = null
                            lastImage = null
                            lastDrawable = null
                            lastRendered = null
                        } else if (launcher != null && lastBitmap != null &&
                            (lastImage?.isAttachedToWindow != true ||
                                !sameDrawable(lastImage,lastBitmap,lastDrawable) ||
                                lastBitmap.isRecycled ||
                                (lastDrawable is BitmapDrawable && lastBitmap.generationId != generation))) {
                            // Only compare the already displayed drawable's
                            // identity. Never decode a replacement in background.
                            detach()
                            lastBitmap = null
                            lastImage = null
                            lastDrawable = null
                            lastRendered = null
                            detachedBehindClient = true
                            lastRoot = null
                            entry.clientDialogAttached(false)
                            entry.clientDialogAttached(true)
                        }
                        // Do not inspect a background window's content. A second dialog
                        // in this process can take the place of the detached one.
                        if (detachedBehindClient && DirectoryWindow.currentActivity() === owner) {
                            val replacement = WindowInspector.getGlobalWindowViews().any {
                                it !== owner.window.decorView && it.isAttachedToWindow &&
                                    it.context.packageName == owner.packageName
                            }
                            entry.clientDialogAttached(replacement)
                        }
                        continue
                    }
                    detachedBehindClient = false
                    if (lastRoot?.isAttachedToWindow == true &&
                        launcher?.prompting == true) continue
                    val root = if (DirectoryWindow.currentActivity() === owner)
                        WindowInspector.getGlobalWindowViews().lastOrNull {
                            it !== owner.window.decorView && it.isShown && it.hasWindowFocus() &&
                                it.context.packageName == owner.packageName
                        } else null
                    if (root !== lastRoot) {
                        lastRoot = root
                        lastBitmap = null
                        lastImage = null
                        lastDrawable = null
                        lastRendered = null
                        detach()
                    }
                    if (root == null) continue
                    val nodes = views(root)
                    val image = nodes.filterIsInstance<ImageView>().filter { it.isShown }
                        .maxByOrNull { it.width.toLong() * it.height }
                    if (image == null) { detach(); lastBitmap = null; lastDrawable = null; continue }
                    val drawable = image.drawable
                    val bitmap: Bitmap?
                    var version = generation
                    if (drawable is BitmapDrawable) {
                        bitmap = drawable.bitmap
                        version = bitmap?.generationId ?: 0
                    } else if (drawable == null) {
                        bitmap = null
                    } else if (drawable === lastDrawable && lastRendered != null &&
                        lastRendered!!.width == image.width && lastRendered!!.height == image.height) {
                        bitmap = lastRendered
                    } else {
                        bitmap = render(image,drawable)
                        if (bitmap != null) {
                            lastDrawable = drawable
                            lastRendered = bitmap
                            version = ++generation
                        }
                    }
                    if (bitmap == null || bitmap.isRecycled || bitmap.width !in 80..2048 ||
                        bitmap.height !in 80..2048 || bitmap.width.toFloat()/bitmap.height !in .75f..1.33f) {
                        detach(); lastBitmap = null; lastDrawable = null
                        continue
                    }
                    if (lastBitmap === bitmap && lastDrawable === drawable && generation == version) continue
                    detach()
                    lastBitmap = bitmap
                    lastImage = image
                    lastDrawable = drawable
                    generation = version
                    val provider = hint ?: nodes.filterIsInstance<TextView>().asSequence()
                        .mapNotNull { SpiderActionParser.detectLoginSite(it.text?.take(100)?.toString().orEmpty()) }
                        .distinct().toList().singleOrNull()
                    val qr = withContext(Dispatchers.Default) {
                        val readable = if (bitmap.config == Bitmap.Config.HARDWARE)
                            runCatching { bitmap.copy(Bitmap.Config.ARGB_8888,false) }.getOrNull() else bitmap
                        readable?.let { SiteQr.read(it,provider) }
                    }
                    if (qr != null && valid(root,image,bitmap,version,drawable)) offer(root,image,bitmap,version,drawable,qr)
                    else if (qr != null) lastBitmap = null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Vendor window inspectors and custom drawables must not crash the host window.
            } finally { detach() }
        }
    }

    private fun views(root: View): List<View> {
        val result = ArrayList<View>()
        result += root
        var i = 0
        while (i < result.size && result.size < 256) {
            val group = result[i++] as? ViewGroup ?: continue
            repeat(minOf(group.childCount,256-result.size)) { result.add(group.getChildAt(it)) }
        }
        return result
    }

    private fun sameDrawable(image: ImageView?, bitmap: Bitmap?, drawable: Drawable?): Boolean =
        when (drawable) {
            is BitmapDrawable -> drawable.bitmap === bitmap
            null -> false
            else -> image?.drawable === drawable
        }

    private fun render(image: ImageView, drawable: Drawable): Bitmap? = runCatching {
        val width = image.width
        val height = image.height
        if (width !in 80..2048 || height !in 80..2048) return@runCatching null
        val bitmap = Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bitmap)
        val previous = Rect(drawable.bounds)
        drawable.setBounds(0,0,width,height)
        drawable.draw(canvas)
        drawable.setBounds(previous)
        bitmap
    }.getOrNull()

    private fun valid(root: View, image: ImageView, bitmap: Bitmap, version: Int, drawable: Drawable?): Boolean =
        !owner.isDestroyed && !owner.isFinishing && DirectoryWindow.currentActivity() === owner &&
            root.hasWindowFocus() && image.isAttachedToWindow && image.isShown &&
            sameDrawable(image,bitmap,drawable) &&
            !bitmap.isRecycled && (drawable !is BitmapDrawable || bitmap.generationId == version)

    private fun offer(root: View, image: ImageView, bitmap: Bitmap, version: Int, drawable: Drawable?, qr: SiteQr) {
        if (!qr.readable) return
        entry.qrObserved()
        val density = owner.resources.displayMetrics.density
        fun dp(size: Int) = (size*density).toInt()
        val screen = Rect().also { owner.window.decorView.getWindowVisibleDisplayFrame(it) }
        val location = IntArray(2).also { image.getLocationOnScreen(it) }
        val below = screen.bottom - location[1] - image.height
        val above = location[1] - screen.top
        if (maxOf(below,above) < dp(65)) return
        val sender = SiteQrLauncher(owner,qr,valid = {
            root.isAttachedToWindow && image.isAttachedToWindow && image.isShown &&
                DirectoryWindow.currentActivity() === owner &&
                sameDrawable(image,bitmap,drawable) &&
                !bitmap.isRecycled && (drawable !is BitmapDrawable || bitmap.generationId == version)
        },reminders = { reminders },beforeLaunch = entry::beforeClient,
            delivered = { delivered = qr.fingerprint },aborted = entry::leaveClient)
        val action = Button(owner,null,android.R.attr.borderlessButtonStyle).apply {
            id = cn.liuguang.cinema.R.id.site_qr_client
            text = if (delivered != null && delivered != qr.fingerprint) "再次扫码 · ${qr.button}" else qr.button
            textSize = 15f
            setTextColor(Color.WHITE)
            setPadding(dp(22),0,dp(22),0)
            background = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(0xff245cc4.toInt())
            }
            setOnClickListener { if (valid(root,image,bitmap,version,drawable)) sender.open() }
        }
        val window = PopupWindow(action,ViewGroup.LayoutParams.WRAP_CONTENT,dp(48),false).apply {
            elevation = dp(5).toFloat()
        }
        val align = if (below >= above) Gravity.BOTTOM else Gravity.TOP
        if (runCatching { window.showAtLocation(root,align or Gravity.CENTER_HORIZONTAL,0,dp(16)) }.isSuccess) {
            launcher = sender
            popup = window
        } else sender.close()
    }
}
