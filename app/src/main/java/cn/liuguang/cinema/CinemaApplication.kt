package cn.liuguang.cinema

import android.app.Application
import android.content.Context
import android.os.Build
import android.webkit.WebView

/** WebView locks its data directory per process. Native directory UIs may start
 * before the main login window. Give them a separate profile before any provider
 * or component can touch WebView. This does not grant access to login cookies. */
class CinemaApplication : Application() {
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            getProcessName() == base.packageName + ":directory_native") {
            try {
                WebView.setDataDirectorySuffix("directory_native")
            } catch (_: RuntimeException) {
                // Missing provider. A failed UI must not take down unrelated native catalogs.
            } catch (_: LinkageError) {
                // Some vendor builds omit the WebView implementation.
            }
        }
    }
}
