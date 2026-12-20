package cn.liuguang.cinema.catalog

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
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
                        } else if (launcher != null && lastBitmap != null &&
                            (lastImage?.isAttachedToWindow != true ||
                                (lastImage.drawable as? BitmapDrawable)?.bitmap !== lastBitmap ||
                                lastBitmap.isRecycled || lastBitmap.generationId != generation)) {
                            // Only compare the already displayed drawable's
                            // identity. Never decode a replacement in background.
                            detach()
                            lastBitmap = null
                            lastImage = null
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
                        WindowInspector.getGlobalWindowViews().singleOrNull {
                            it !== owner.window.decorView && it.isShown && it.hasWindowFocus() &&
                                it.context.packageName == owner.packageName
                        } else null
                    if (root !== lastRoot) {
                        lastRoot = root
                        lastBitmap = null
                        lastImage = null
                        detach()
                    }
                    if (root == null) continue
                    val nodes = views(root)
                    val image = nodes.filterIsInstance<ImageView>().filter { it.isShown }
                        .maxByOrNull { it.width.toLong() * it.height }
                    if (image == null) { detach(); lastBitmap = null; continue }
                    val bitmap = (image.drawable as? BitmapDrawable)?.bitmap
                    if (bitmap == null || bitmap.isRecycled || bitmap.width !in 80..2048 ||
                        bitmap.height !in 80..2048 || bitmap.width.toFloat()/bitmap.height !in .75f..1.33f) {
                        detach(); lastBitmap = null
                        continue
                    }
                    if (lastBitmap === bitmap && generation == bitmap.generationId) continue
                    detach()
                    lastBitmap = bitmap
                    lastImage = image
                    generation = bitmap.generationId
                    val provider = hint ?: nodes.filterIsInstance<TextView>().asSequence()
                        .mapNotNull { SpiderActionParser.detectLoginSite(it.text?.take(100)?.toString().orEmpty()) }
                        .distinct().toList().singleOrNull()
                    val qr = withContext(Dispatchers.Default) {
                        val readable = if (bitmap.config == Bitmap.Config.HARDWARE)
                            runCatching { bitmap.copy(Bitmap.Config.ARGB_8888,false) }.getOrNull() else bitmap
                        readable?.let { SiteQr.read(it,provider) }
                    }
                    if (qr != null && valid(root,image,bitmap,generation)) offer(root,image,bitmap,generation,qr)
                    else if (qr != null) lastBitmap = null
                }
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

    private fun valid(root: View, image: ImageView, bitmap: Bitmap, version: Int): Boolean =
        !owner.isDestroyed && !owner.isFinishing && DirectoryWindow.currentActivity() === owner &&
            root.hasWindowFocus() && image.isAttachedToWindow && image.isShown &&
            (image.drawable as? BitmapDrawable)?.bitmap === bitmap &&
            !bitmap.isRecycled && bitmap.generationId == version

    private fun offer(root: View, image: ImageView, bitmap: Bitmap, version: Int, qr: SiteQr) {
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
                (image.drawable as? BitmapDrawable)?.bitmap === bitmap &&
                !bitmap.isRecycled && bitmap.generationId == version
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
            setOnClickListener { if (valid(root,image,bitmap,version)) sender.open() }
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
