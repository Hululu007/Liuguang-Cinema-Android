package cn.liuguang.cinema.data

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import java.io.File
import java.security.MessageDigest

class UpdateProvider : FileProvider()

internal object UpdateInstaller {
    // Public distribution signing certificate. Never accept a debug or test signer.
    const val SIGNER = "ec4cfb37ef3e86e0470b4790c6e044832dd37929c41bf2c9a5d625aa7695e429"
    const val PACKAGE = "cn.liuguang.cinema"

    @Suppress("DEPRECATION")
    private fun signer(info: PackageInfo): String? {
        val signatures = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures
        return signatures?.singleOrNull()?.let { MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).hex() }
    }

    @Suppress("DEPRECATION")
    private fun flags() = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
        else PackageManager.GET_SIGNATURES

    @Suppress("DEPRECATION")
    internal fun verifyArchive(manager: PackageManager, file: File, offer: UpdateOffer) {
        val apk = manager.getPackageArchiveInfo(file.absolutePath,flags())
        if (apk == null || apk.packageName != PACKAGE || apk.versionName != offer.version.name ||
            PackageInfoCompat.getLongVersionCode(apk) != offer.version.code.toLong() || signer(apk) != SIGNER)
            throw UserProblem("安装包身份、版本或签名不符，已停止安装")
    }

    @Suppress("DEPRECATION")
    fun verifyUpgrade(context: Context, file: File, offer: UpdateOffer) {
        val pm = context.packageManager
        val current = pm.getPackageInfo(context.packageName,flags())
        if (current.packageName != PACKAGE || signer(current) != SIGNER)
            throw UserProblem("当前应用签名与正式版不同，无法覆盖安装")
        if (PackageInfoCompat.getLongVersionCode(current) >= offer.version.code)
            throw UserProblem("当前版本无需更新")
        verifyArchive(pm,file,offer)
    }

    fun intent(context: Context, file: File): Intent {
        val uri = FileProvider.getUriForFile(context,context.packageName+".updates",file)
        return Intent(Intent.ACTION_VIEW).setDataAndType(uri,"application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .apply { clipData = ClipData.newRawUri("流光影院",uri) }
    }
}
