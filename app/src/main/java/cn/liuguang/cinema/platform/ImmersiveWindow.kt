package cn.liuguang.cinema.platform

import android.os.Build
import android.view.View
import android.view.Window
import android.view.WindowManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat

/** All full-size windows draw the background to the physical edge, including the cutout.
 * Foreground text, buttons and list ends own their insets independently. */
internal fun Window.drawToEdges() {
    WindowCompat.setDecorFitsSystemWindows(this,false)
    if (Build.VERSION.SDK_INT >= 29) {
        isNavigationBarContrastEnforced = false
        isStatusBarContrastEnforced = false
    }
    if (Build.VERSION.SDK_INT >= 28) attributes = attributes.apply {
        layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30)
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
    }
}

/** A View-based foreground over a dark preview or scrim. Do not accumulate padding
 * across rotations, IME animations or changes of navigation mode. */
internal fun Window.insetDarkControls(controls: View) {
    drawToEdges()
    WindowCompat.getInsetsController(this,decorView).apply {
        isAppearanceLightStatusBars = false
        isAppearanceLightNavigationBars = false
    }
    val l = controls.paddingLeft
    val r = controls.paddingRight
    val t = controls.paddingTop
    val b = controls.paddingBottom
    ViewCompat.setOnApplyWindowInsetsListener(controls) { view,insets ->
        val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or
            WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.mandatorySystemGestures() or
            WindowInsetsCompat.Type.ime())
        view.setPadding(l+safe.left,t+safe.top,r+safe.right,b+safe.bottom)
        insets
    }
    ViewCompat.requestApplyInsets(controls)
}
