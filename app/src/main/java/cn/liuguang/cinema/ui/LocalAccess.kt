package cn.liuguang.cinema.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import cn.liuguang.cinema.data.LocalNetwork

/** Request from an explicit control, never when opening the app or switching to Bluetooth. */
@Composable internal fun localAccess(purpose: String, onGranted: () -> Unit = {}): Boolean {
    if (Build.VERSION.SDK_INT < 37) return true
    val context = LocalContext.current
    val guide = rememberPermissionGuide(purpose)
    var allowed by remember { mutableStateOf(LocalNetwork.allowed(context)) }
    var denied by rememberSaveable { mutableStateOf(false) }
    val granted by rememberUpdatedState(onGranted)
    fun update(next: Boolean) {
        if (next && !allowed) granted()
        allowed = next
    }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        denied = !ok
        update(ok)
    }
    LifecycleResumeEffect(Unit) {
        update(LocalNetwork.allowed(context))
        onPauseOrDispose { }
    }
    if (!allowed) {
        Column(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(purpose,style = typography.bodyMedium)
            if (denied) Text("在系统设置的权限列表中允许访问附近的设备或本地网络。",style = typography.bodySmall)
            Action(if (denied) "打开应用设置" else "允许访问局域网",Icons.Outlined.Wifi,true) {
                guide.explain(PermissionUse.Lan, settings = denied) {
                    if (!denied) runCatching { request.launch(Manifest.permission.ACCESS_LOCAL_NETWORK) }.onFailure { denied = true }
                    else runCatching {
                        context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            "package:${context.packageName}".toUri()))
                    }.onFailure { denied = false }
                }
            }
        }
    }
    return allowed
}
