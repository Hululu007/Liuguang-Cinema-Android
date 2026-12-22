package cn.liuguang.cinema.data

import android.app.Application
import android.net.ConnectivityManager
import cn.liuguang.cinema.BuildConfig
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class UpdateStage { Idle, Check, Current, Offer, Download, Paused, Ready, Verify, Error }
internal const val AUTO_UPDATE_KEY = "updates.autoCheck"
internal const val SKIPPED_UPDATE_KEY = "updates.skippedVersion"
internal const val NEVER_CHECK_UPDATE_KEY = "updates.neverCheck"
internal fun autoCheckAllowed(enabled: Boolean, privateMode: Boolean, online: Boolean, neverCheck: Boolean = false): Boolean =
    enabled && !neverCheck && !privateMode && online
internal fun shouldPromptUpdate(
    offer: UpdateOffer?,
    currentCode: Int,
    skippedCode: Int,
    neverCheck: Boolean,
    manual: Boolean
): Boolean {
    if (offer == null || offer.version.code <= currentCode) return false
    if (manual) return true
    return !neverCheck && offer.version.code > skippedCode
}
internal data class UpdateState(
    val stage: UpdateStage = UpdateStage.Idle, val offer: UpdateOffer? = null, val message: String = "",
    val progress: UpdateProgress? = null, val direct: Boolean = false, val file: File? = null,
    val dnsProblem: Boolean = false, val manual: Boolean = false
) {
    val busy get() = stage==UpdateStage.Check || stage==UpdateStage.Download || stage==UpdateStage.Verify
}

/** Own the download above the About composition. A paused job must finish closing its
 * calls and files before a retry, and returning to About can't start a second job. */
internal class AndroidUpdates(
    private val app: Application, private val scope: CoroutineScope,
    private val http: UpdateHttp = UpdateHttp()
) {
    private val source = ReleaseSource(http)
    private val transfer = UpdateTransfer(app.cacheDir,http) { file,offer ->
        UpdateInstaller.verifyUpgrade(app,file,offer)
    }
    private val mutable = MutableStateFlow(UpdateState())
    val state = mutable.asStateFlow()
    private var active: Job? = null

    fun check(silent: Boolean = false) {
        if (active != null || state.value.busy) return
        if (!silent) mutable.value = UpdateState(UpdateStage.Check, manual = true)
        active = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val offer = source.latest()
                mutable.value = if (offer.version.code > BuildConfig.VERSION_CODE)
                    UpdateState(UpdateStage.Offer,offer,"有新版本 ${offer.version.name}", manual = !silent)
                else if (silent) UpdateState()
                else UpdateState(UpdateStage.Current,message="已是最新正式版", manual = true)
            } catch (e: CancellationException) {
                mutable.value=UpdateState()
                throw e
            } catch (e: Exception) {
                if (silent) mutable.value = UpdateState()
                else failed(e,null)
            }
            finally { active = null }
        }
        active?.start()
    }

    /** Cold-start silent check; callers enforce private/offline/opt-out policy. */
    fun autoCheck(enabled: Boolean, privateMode: Boolean, online: Boolean, neverCheck: Boolean = false) {
        if (autoCheckAllowed(enabled, privateMode, online, neverCheck)) check(silent = true)
    }

    fun download(direct: Boolean) {
        val old = state.value
        val published = old.offer ?: return
        if (active != null || old.busy || published.version.code <= BuildConfig.VERSION_CODE) return
        mutable.value = UpdateState(UpdateStage.Download,published,"读取官方校验信息",direct=direct)
        active = scope.launch(start = CoroutineStart.LAZY) {
            var offer = published
            try {
                offer = source.verifiedOffer(published)
                val saved = offer
                val metered = app.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered != false
                val current = coroutineContext.job
                val file = transfer.download(saved,direct,if (metered) 2 else 3) { progress ->
                    if (current.isActive) mutable.value=UpdateState(UpdateStage.Download,saved,progress.route,progress,direct)
                }
                ensureActive()
                mutable.value = UpdateState(UpdateStage.Ready,saved,"安装包和发布签名已核对",file=file)
            } catch (e: CancellationException) {
                mutable.value = mutable.value.copy(stage=UpdateStage.Paused,offer=offer,message="已暂停，完整分段已保留")
                throw e
            } catch (e: Exception) { failed(e,offer) }
            finally { active = null }
        }
        active?.start()
    }

    fun pause() {
        if (state.value.stage == UpdateStage.Download || state.value.stage == UpdateStage.Check) active?.cancel()
    }

    private fun failed(e: Exception, offer: UpdateOffer?) {
        val dns = e is java.net.UnknownHostException
        mutable.value = UpdateState(UpdateStage.Error,offer,
            if (dns) "地址解析失败，可更换下方的备用解析后重试" else e.forUser(),dnsProblem=dns)
    }

    /** Called from a visible page after the user chooses Install. No background launches. */
    suspend fun verifiedFile(): File? {
        val old = state.value
        val file = old.file ?: return null
        val offer = old.offer ?: return null
        if (old.stage != UpdateStage.Ready || active != null) return null
        mutable.value=old.copy(stage=UpdateStage.Verify,message="正在复核安装包")
        return try {
            withContext(Dispatchers.IO) {
                if (!UpdateTransfer.matches(file,offer)) throw UserProblem("文件已变化或被清理，请重新下载")
                UpdateInstaller.verifyUpgrade(app,file,offer)
            }
            mutable.value=old
            file
        } catch (e: CancellationException) {
            mutable.value=old
            throw e
        } catch (e: Exception) { failed(e,offer); null }
    }
}
