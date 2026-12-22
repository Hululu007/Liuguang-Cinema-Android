package cn.liuguang.cinema.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import cn.liuguang.cinema.data.*
import com.google.zxing.BarcodeFormat
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import com.journeyapps.barcodescanner.BarcodeEncoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A challenge belongs to its current site dialog only. Never cache, log, share
 * across windows or send a repository-provided intent to the system. */
internal class SiteQr private constructor(
    val bitmap: Bitmap, val app: LoginSite?, val code: LoginCode?, val readable: Boolean,
    val fingerprint: String = ""
) {
    val button: String get() = when {
        app == null -> "选择扫码客户端"
        app == LoginSite.UC || app == LoginSite.BAIDU -> "打开${app.clientName}首页扫码"
        code != null -> "用${app.clientName}授权"
        else -> "用${app.clientName}扫码"
    }

    companion object {
        private fun challenge(bitmap: Bitmap, text: String, hint: LoginSite?): SiteQr {
            val value = text.trim().trim('\uFEFF','\u200B').take(4096)
            if (value.isEmpty() || value.any { it.isISOControl() && it !in "\r\n\t" })
                return SiteQr(bitmap,hint,null,false)
            val code = runCatching { LoginCode.fromSite(value,hint) }.getOrNull()
            // A recognized origin may identify the scanner even when this client
            // cannot safely pass the URL as a deep link.
            val host = runCatching { value.toHttpUrlOrNull()?.host }.getOrNull()
            val known = host?.let { h -> LoginSite.entries.firstOrNull { it.owns(h) } }
            val app = code?.site ?: known ?: hint ?: LoginSite.detect(value)
            return SiteQr(bitmap, app, code, true, value.sha256())
        }

        /** Examine only an image offered by the active site. No screenshot, file or upload. */
        fun read(bitmap: Bitmap, hint: LoginSite?): SiteQr? {
            if (bitmap.isRecycled || bitmap.width !in 80..2048 || bitmap.height !in 80..2048 ||
                bitmap.width.toLong() * bitmap.height > 4_194_304L) return null
            val decoded = runCatching { QrReader.read(bitmap) }.getOrNull() ?: return null
            return challenge(bitmap,decoded,hint)
        }

        suspend fun load(view: SpiderActionModel, ownProxy: Boolean): SiteQr? = withContext(Dispatchers.IO) {
            try {
                if (view.qrContent.isNotBlank()) {
                    val content = view.qrContent.trim().takeIf { it.length in 1..4096 } ?: return@withContext null
                    val bitmap = BarcodeEncoder().encodeBitmap(content, BarcodeFormat.QR_CODE,600,600)
                    return@withContext challenge(bitmap,content,view.suggestedLogin)
                }
                val address = view.imageUrl.trim()
                if (address.isEmpty() || address.length > 16384) return@withContext null
                val bytes = if (address.startsWith("data:image",true)) {
                    val data = address.substringAfter("base64,", "")
                    require(data.length in 1..2_000_000)
                    Base64.decode(data,Base64.DEFAULT)
                } else {
                    require(ownProxy || Net.isPublicWeb(address))
                    Net.read(address,limit = 2_000_000,publicOnly = !ownProxy,
                        follow = !ownProxy,timeoutSeconds = 10).bytes
                }
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes,0,bytes.size,bounds)
                require(bounds.outWidth in 1..4096 && bounds.outHeight in 1..4096 &&
                    bounds.outWidth.toLong() * bounds.outHeight <= 6_000_000)
                val bitmap = BitmapFactory.decodeByteArray(bytes,0,bytes.size) ?: return@withContext null
                read(bitmap,view.suggestedLogin) ?: SiteQr(bitmap,null,null,false)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
            catch (_: OutOfMemoryError) { null }
        }
    }
}
