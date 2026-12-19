package cn.liuguang.cinema.ui

import android.Manifest
import android.os.Build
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
import androidx.lifecycle.compose.LifecycleResumeEffect
import cn.liuguang.cinema.data.LocalNetwork

/** Request from an explicit control, never when opening the app or switching to Bluetooth. */
@Composable internal fun localAccess(purpose: String, onGranted: () -> Unit = {}): Boolean {
    if (Build.VERSION.SDK_INT < 37) return true
    val context = LocalContext.current
    val guide = rememberPermissionGuide(purpose)
    var allowed by remember { mutableStateOf(LocalNetwork.allowed(context)) }
    var denied by rememberSaveable { mutableStateOf(false) }
    var unavailable by rememberSaveable { mutableStateOf(false) }
    val granted by rememberUpdatedState(onGranted)
    fun update(next: Boolean) {
        if (next) { unavailable=false; denied=false }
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
            if (unavailable) Text("系统限制了权限设置。可使用在线片源或本机文件，电脑联动可选择蓝牙。",style=typography.bodySmall)
            else if (denied) Text("可在系统设置的应用权限里检查本地网络。",style = typography.bodySmall)
            Action(if (unavailable) "重新检查权限" else if (denied) "打开应用设置" else "允许访问局域网",Icons.Outlined.Wifi,true) {
                if (unavailable) {
                    update(LocalNetwork.allowed(context))
                    if (!allowed) { unavailable=false; denied=false }
                } else guide.explain(PermissionUse.Lan, settings = denied) {
                    if (!denied) runCatching { request.launch(Manifest.permission.ACCESS_LOCAL_NETWORK) }.onFailure { denied = true }
                    else unavailable=!cn.liuguang.cinema.platform.SystemIntegration.openApplicationSettings(context)
                }
            }
        }
    }
    return allowed
}
