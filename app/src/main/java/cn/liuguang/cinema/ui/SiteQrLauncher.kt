package cn.liuguang.cinema.ui

import android.app.AlertDialog
import android.os.Build
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.withResumed
import cn.liuguang.cinema.platform.SystemIntegration
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import cn.liuguang.cinema.data.LoginSite
import cn.liuguang.cinema.data.forUser
import kotlinx.coroutines.*

/** Bound to one displayed code. No raw URL, arbitrary package or intent from a site.
 * Direct links require the same allow-list as account login. A gallery export
 * requires a second, explicit action, including when the provider is unknown. */
internal class SiteQrLauncher(
    private val owner: ComponentActivity,
    private val qr: SiteQr,
    private val valid: () -> Boolean,
    private val reminders: () -> Boolean = { false },
    private val beforeLaunch: suspend (LoginSite) -> Unit = {},
    private val delivered: (LoginSite) -> Unit = {},
    private val aborted: () -> Unit = {}
) : AutoCloseable {
    private val album = QrAlbum.Temporary(owner)
    private var dialog: AlertDialog? = null
    private var task: Job? = null
    private var expire: Job? = null
    private var closed = false
    private var asked = false
    private var permission: ActivityResultLauncher<String>? = null
    val prompting get() = dialog?.isShowing == true

    private fun available() = !closed && !owner.isFinishing && !owner.isDestroyed &&
        owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && valid()

    fun open() {
        if (!qr.readable || closed || owner.isFinishing || owner.isDestroyed) return
        if (!owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            note("请返回应用后再打开扫码客户端")
            return
        }
        if (!available() || task?.isActive == true || prompting || permission != null) return
        if (!asked && Build.VERSION.SDK_INT >= 33 && reminders() &&
            !SystemIntegration.notificationPermissionGranted(owner)) {
            val purpose = PermissionUse.Login
            present(builder().setTitle(purpose.title)
                .setMessage(purpose.purpose + "\n\n" + purpose.alternative)
                .setNeutralButton("不提醒，继续") { _,_ -> asked = true; resumeAfterPrompt() }
                .setPositiveButton("同意并继续") { _,_ ->
                    if (!available()) return@setPositiveButton
                    asked = true
                    try {
                        permission = owner.activityResultRegistry.register(
                            "site-reminder-" + java.util.UUID.randomUUID(),ActivityResultContracts.RequestPermission()
                        ) {
                            permission?.unregister()
                            permission = null
                            resumeAfterPrompt()
                        }
                        permission?.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                    } catch (_: RuntimeException) {
                        permission?.unregister()
                        permission = null
                        resumeAfterPrompt()
                    }
                })
            return
        }
        task = owner.lifecycleScope.launch {
            val direct = qr.code
            val candidates = withContext(Dispatchers.IO) {
                (qr.app?.let { listOf(it) } ?: LoginSite.entries).filter { it.installedClient(owner) != null }
            }
            if (!available()) return@launch
            when {
                direct != null && direct.directAvailable(owner) -> send(direct.site,true)
                candidates.isEmpty() -> note("未找到可验证的${qr.app?.clientName ?: "扫码"}客户端，可使用另一台设备扫码")
                qr.app != null -> explain(qr.app)
                else -> {
                    val names = candidates.map { it.clientName }.toTypedArray()
                    present(builder().setTitle("选择站点要求的扫码客户端")
                        .setItems(names) { _,index -> explain(candidates[index]) })
                }
            }
        }
    }

    private fun resumeAfterPrompt() {
        owner.window.decorView.post {
            if (closed || owner.isDestroyed || owner.isFinishing) return@post
            owner.lifecycleScope.launch {
                try { owner.lifecycle.withResumed { open() } }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { }
            }
        }
    }

    private fun builder() = AlertDialog.Builder(owner,android.R.style.Theme_Material_Light_Dialog_Alert)
        .setNegativeButton("暂不", null)

    private fun present(builder: AlertDialog.Builder) {
        if (!available()) return
        val shown = builder.create()
        shown.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        shown.setOnDismissListener { if (dialog === shown) dialog = null }
        dialog = shown
        try { shown.show() } catch (_: WindowManager.BadTokenException) { dialog = null }
    }

    private fun explain(site: LoginSite) {
        val export = Build.VERSION.SDK_INT >= 29
        val purpose = if (export)
            "将当前二维码临时存入 LiuguangCinema 相册，打开${site.clientName}首页。请点「扫一扫」，从相册选图并核对权限。如站点更新二维码，请返回后再扫描新图。图片可能同步到云相册，请勿转发。结束后会尝试清理临时图片。"
        else "将打开${site.clientName}。此设备不会自动保存站点图片，也可以用另一台设备扫码。请仔细核对授权对象和权限。"
        present(builder().setTitle("用${site.clientName}扫码")
            .setMessage(purpose)
            .setPositiveButton(if (export) "同意并继续" else "打开客户端") { _,_ ->
                if (task?.isActive != true) task = owner.lifecycleScope.launch { send(site,false) }
            })
    }

    private suspend fun send(site: LoginSite,direct: Boolean) {
        if (!available()) return
        var armed = false
        var sent = false
        try {
            if (!direct && Build.VERSION.SDK_INT >= 29) {
                // Recheck the package before producing an album copy.
                if (site.installedClient(owner) == null) return note("未找到可验证的${site.clientName}客户端")
                expire?.cancel()
                album.prepare(qr.bitmap,site.clientName,qr.fingerprint)
                if (!available()) return
            }
            armed = true
            beforeLaunch(site)
            if (!available()) return
            sent = if (direct) qr.code?.authorize(owner) == Handoff.SENT else site.openScannerOrClient(owner)
            if (sent) {
                if (!direct && album.stamp.isNotEmpty()) expire = owner.lifecycleScope.launch {
                    delay(180_000)
                    album.clear()
                }
                delivered(site)
                if (!direct && album.stamp.isNotEmpty()) note("请在首页点「扫一扫」，选择 ${album.stamp} 的二维码，核对后确认")
            } else if (direct && site.installedClient(owner) != null) explain(site)
            else note("无法打开${site.clientName}，请使用另一台设备扫码")
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            if (available()) note(error.forUser())
        } finally {
            if (!sent && !direct) clearAlbum()
            if (armed && !sent) aborted()
        }
    }

    fun clearAlbum() {
        expire?.cancel()
        expire = null
        album.clear()
    }

    private fun note(text: String) = Toast.makeText(owner.applicationContext,text,Toast.LENGTH_LONG).show()

    override fun close() {
        if (closed) return
        closed = true
        expire?.cancel()
        permission?.unregister()
        permission = null
        task?.cancel()
        dialog?.dismiss()
        dialog = null
        album.close()
    }
}
