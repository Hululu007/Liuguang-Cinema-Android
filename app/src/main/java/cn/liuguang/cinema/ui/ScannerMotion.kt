package cn.liuguang.cinema.ui

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Bundle
import androidx.activity.result.ActivityResultLauncher
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.core.app.ActivityOptionsCompat
import com.itgsa.animation.sharedview.ViewAnimationExtras
import com.itgsa.animation.sharedview.ViewAnimationManager
import com.itgsa.animation.sharedview.ViewAnimationType
import com.journeyapps.barcodescanner.ScanOptions
import java.lang.ref.WeakReference
import kotlin.math.roundToInt

internal fun scannerUsesWindow(metadata: String?): Boolean =
    when (metadata?.substringAfter('|',"")?.substringBefore('|')?.trim()?.uppercase()) {
        "SCREEN" -> false
        "WINDOW" -> true
        else -> metadata?.contains("WINDOW",ignoreCase = true) == true
    }

/** Only the caller's fixed vector glyph can be rendered. No screenshots of
 * camera previews, account dialogs, QR codes or underlying application views. */
internal class ScanAnchor {
    var coordinates: LayoutCoordinates? = null
    var thumbnail: ((Int, Int) -> Bitmap)? = null

    fun bounds(window: Boolean): Rect? {
        val source = coordinates?.takeIf { it.isAttached } ?: return null
        val visible = source.boundsInWindow()
        val w = source.size.width
        val h = source.size.height
        if (w !in 1..384 || h !in 1..384 || visible.width < w*.94f || visible.height < h*.94f) return null
        val point = if (window) source.localToWindow(Offset.Zero) else source.localToScreen(Offset.Zero)
        if (!point.x.isFinite() || !point.y.isFinite()) return null
        val x = point.x.roundToInt()
        val y = point.y.roundToInt()
        return Rect(x,y,x+w,y+h)
    }
}

@Composable internal fun rememberScanAnchor(): ScanAnchor? {
    val layout = LocalLayout.current
    if (layout.reduce || layout.tv || ScannerMotion.protocol <= 0) return null
    return remember { ScanAnchor() }
}

@Composable internal fun ScanSourceIcon(
    anchor: ScanAnchor?, vector: ImageVector, label: String?, modifier: Modifier = Modifier,
    tint: Color = LocalContentColor.current
) {
    if (anchor == null) {
        Icon(vector,label,modifier,tint)
        return
    }
    val painter: Painter = rememberVectorPainter(vector)
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    DisposableEffect(anchor,painter,density,direction,tint) {
        anchor.thumbnail = { w,h ->
            val bitmap = Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888)
            CanvasDrawScope().draw(density,direction,Canvas(bitmap.asImageBitmap()),Size(w.toFloat(),h.toFloat())) {
                with(painter) { draw(size,colorFilter=androidx.compose.ui.graphics.ColorFilter.tint(tint)) }
            }
            bitmap
        }
        onDispose { anchor.thumbnail = null }
    }
    Icon(painter,label,modifier.onGloballyPositioned { anchor.coordinates = it },tint)
}

/** The camera is a separate Activity. In-window pages use the Compose transition
 * instead, so there is one moving layer even when the system supports the kit. */
internal object ScannerMotion {
    private const val SESSION = "cn.liuguang.cinema.scan.transition"
    val protocol by lazy { runCatching { ViewAnimationManager.isViewAnimationSupported() }.getOrDefault(0) }
    private data class Return(val token: Long,val anchor: WeakReference<ScanAnchor>,val window: Boolean)
    private var pending: Return? = null

    fun options(anchor: ScanAnchor?, input: ScanOptions): ActivityOptionsCompat? {
        if (anchor == null || protocol <= 0) return null
        return runCatching {
            val window = scannerUsesWindow(ViewAnimationManager.getViewAnimationExtras()?.get(ViewAnimationExtras.EXTRA_BOUNDS))
            val bounds = anchor.bounds(window) ?: return null
            val icon = anchor.thumbnail?.invoke(bounds.width(),bounds.height()) ?: return null
            val options = ViewAnimationManager.makeViewAnimationOptions(icon,bounds,0f,Bundle(),null)
                ?.toBundle() ?: return null
            val token = android.os.SystemClock.elapsedRealtimeNanos()
            input.addExtra(SESSION,token)
            pending = Return(token,WeakReference(anchor),window)
            object : ActivityOptionsCompat() {
                override fun toBundle() = options
            }
        }.getOrNull()
    }

    fun returning(activity: Activity) {
        val session = pending ?: return
        if (activity.intent.getLongExtra(SESSION,-1L) != session.token) return
        pending = null
        runCatching {
            val bounds = session.anchor.get()?.bounds(session.window)
            val data = Bundle()
            if (bounds == null) {
                data.putInt(ViewAnimationExtras.EXTRA_BACK_ANIM_TYPE,ViewAnimationType.VIEW_ANIM_FOLLOW_SYSTEM)
            } else {
                data.putParcelable(ViewAnimationExtras.EXTRA_BOUNDS,bounds)
                data.putFloat(ViewAnimationExtras.EXTRA_RADIUS,0f)
            }
            ViewAnimationManager.overrideViewAnimationTransition(activity,data)
        }
    }
}

internal fun ActivityResultLauncher<ScanOptions>.openScanner(prompt: String,anchor: ScanAnchor?) {
    val input = scanOptions(prompt)
    val options = ScannerMotion.options(anchor,input)
    if (options != null) launch(input,options) else launch(input)
}
