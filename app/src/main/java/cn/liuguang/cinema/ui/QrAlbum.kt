package cn.liuguang.cinema.ui

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import cn.liuguang.cinema.data.*
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.journeyapps.barcodescanner.BarcodeEncoder
import kotlinx.coroutines.*
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal object QrAlbum {
    fun fileName(site: String, now: Long = System.currentTimeMillis()): String {
        val clean = site.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(24).ifBlank { "qr" }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.ROOT).format(Date(now))
        return "liuguang-$clean-$stamp.png"
    }
    /** A one-use copy for the client handoff, distinct from an explicit album export. */
    class Temporary(context: Context) {
        private val app = context.applicationContext
        private var current: Uri? = null
        private var disposed = false
        private var revision = 0L
        var stamp: String = ""
            private set

        suspend fun prepare(code: LoginCode, site: String, reuse: Boolean = false): Uri {
            if (reuse && code.content.isNotEmpty()) existing(code.content.sha256())?.let { return it }
            return publish { now -> save(app,code,site,now) }
        }

        // The caller has the user's consent to export this site's current code only.
        suspend fun prepare(bitmap: Bitmap, site: String, expectedDigest: String? = null): Uri {
            if (expectedDigest != null) existing(expectedDigest)?.let { return it }
            return publish { now ->
                withContext(Dispatchers.IO) {
                    val copied = bitmap.copy(Bitmap.Config.ARGB_8888,false) ?: loginError()
                    try {
                        val text = QrReader.read(copied) ?: throw UserProblem("二维码已变化，请重新扫码")
                        if (expectedDigest != null && expectedDigest != text.sha256()) throw UserProblem("二维码已更新，请核对后重试")
                        write(app,copied,site,now,text)
                    } finally { copied.recycle() }
                }
            }
        }

        // A second scan can use the same ticket. Never trust the filename or
        // MediaStore row alone. A gallery can delete, edit or replace the copy.
        private suspend fun existing(digest: String): Uri? {
            val uri = current ?: return null
            val start = revision
            val valid = withContext(Dispatchers.IO) {
                runCatching { QrReader.readImage(app,uri)?.sha256() == digest }.getOrDefault(false)
            }
            if (disposed || revision != start) throw CancellationException("Authorization changed")
            return uri.takeIf { valid }
        }

        private suspend fun publish(create: suspend (Long) -> Uri): Uri {
            if (disposed) throw CancellationException("Authorization page closed")
            val start = ++revision
            // An older completion cannot replace a new challenge. Keep the
            // resulting URI for cleanup even when the host closes during I/O.
            return withContext(NonCancellable) {
                val now = System.currentTimeMillis()
                val created = create(now)
                if (disposed || revision != start) {
                    remove(created)
                    throw CancellationException("Authorization changed")
                }
                val old = current
                current = created
                stamp = time(now)
                if (old != null && old != created) remove(old)
                // Give the client picker a chance to observe the new MediaStore row.
                delay(220)
                if (disposed || revision != start) throw CancellationException("Authorization changed")
                created
            }
        }

        fun close() {
            disposed = true
            clear()
        }

        fun clear() {
            revision++
            stamp = ""
            val uri = current ?: return
            current = null
            remove(uri)
        }

        private fun remove(uri: Uri) {
            cleanup.launch {
                runCatching {
                    if (uri.scheme == "file" && Build.VERSION.SDK_INT < 29) {
                        val folder = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),"LiuguangCinema")
                        val owned = File(requireNotNull(uri.path)).canonicalFile
                        if (owned.parentFile == folder.canonicalFile && owned.name.startsWith("liuguang-")) owned.delete()
                    } else app.contentResolver.delete(uri,null,null)
                }
            }
        }
    }
    private val cleanup = CoroutineScope(SupervisorJob()+Dispatchers.IO)

    /** Keep a clean white border after gallery thumbnailing. No tint, transparency or scaling. */
    internal fun bitmap(code: LoginCode): Bitmap? {
        if (code.png != null) return BitmapFactory.decodeByteArray(code.png,0,code.png.size)
        return runCatching {
            BarcodeEncoder().encodeBitmap(code.content,BarcodeFormat.QR_CODE,768,768,
                mapOf(EncodeHintType.MARGIN to 6, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M))
                .apply { setHasAlpha(false) }
        }.getOrNull()
    }

    private fun time(now: Long) = SimpleDateFormat("HH:mm:ss",Locale.ROOT).format(Date(now))

    suspend fun save(context: Context, code: LoginCode, site: String, now: Long = System.currentTimeMillis()): Uri =
        withContext(Dispatchers.IO) {
            val image = bitmap(code) ?: throw UserProblem("二维码图片生成失败，请刷新后重试")
            try { write(context,image,site,now,code.content.ifEmpty { null }) }
            finally { image.recycle() }
        }

    // Keep the QR pixels and quiet zone intact. A timestamp below the original
    // image helps distinguish retries in galleries which cache old thumbnails.
    private fun datedCopy(image: Bitmap, now: Long): Bitmap {
        if (image.width !in 288..1600 || image.height !in 288..1480) return image
        val extra = (image.width / 10).coerceIn(32,120)
        val copy = Bitmap.createBitmap(image.width,image.height+extra,Bitmap.Config.ARGB_8888)
        copy.density = image.density
        Canvas(copy).apply {
            drawColor(Color.WHITE)
            drawBitmap(image,0f,0f,null)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = extra*.58f
                textAlign = Paint.Align.CENTER
                color = Color.rgb(56,62,73)
            }
            drawText(time(now),image.width*.5f,image.height+extra*.68f,paint)
        }
        return copy
    }

    private suspend fun write(context: Context, source: Bitmap, site: String, now: Long, expected: String?): Uri {
        val image = datedCopy(source,now)
        return try {
            val resolver = context.contentResolver
            val name = fileName(site,now)
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.DATE_TAKEN, now)
            }
            if (Build.VERSION.SDK_INT < 29) {
                if (ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED)
                    throw SecurityException("missing storage permission")
                val folder = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "LiuguangCinema")
                if (!folder.isDirectory && !folder.mkdirs()) throw UserProblem("无法写入相册")
                val file = File.createTempFile(name.removeSuffix(".png")+"-", ".png",folder)
                try {
                    if (!FileOutputStream(file).use { image.compress(Bitmap.CompressFormat.PNG,100,it) })
                        throw UserProblem("无法写入相册")
                    values.put(MediaStore.Images.Media.DATA,file.absolutePath)
                    resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,values) ?: Uri.fromFile(file)
                } catch (error: Exception) {
                    file.delete()
                    throw error
                }
            } else {
                values.put(MediaStore.Images.Media.RELATIVE_PATH,Environment.DIRECTORY_PICTURES + "/LiuguangCinema")
                values.put(MediaStore.Images.Media.IS_PENDING,1)
                val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,values)
                    ?: throw UserProblem("无法写入相册")
                try {
                    if (resolver.openOutputStream(uri)?.use { image.compress(Bitmap.CompressFormat.PNG,100,it) } != true)
                        throw UserProblem("无法写入相册")
                    if (expected != null && QrReader.readImage(context,uri) != expected)
                        throw UserProblem("相册图片无法识别，请刷新二维码或用另一台设备扫码")
                    values.clear()
                    values.put(MediaStore.Images.Media.DATE_TAKEN,now)
                    values.put(MediaStore.Images.Media.IS_PENDING,0)
                    if (resolver.update(uri,values,null,null) != 1) throw UserProblem("无法发布二维码图片")
                    // A successful update can precede the first non-pending gallery row.
                    // Do not report a failed save solely because an OEM index is late.
                    val projection = arrayOf(MediaStore.Images.Media.IS_PENDING,MediaStore.Images.Media.SIZE)
                    for (attempt in 0..7) {
                        val ready = runCatching {
                            resolver.query(uri,projection,null,null,null)?.use {
                                it.moveToFirst() && it.getInt(0) == 0 && it.getLong(1) > 0L
                            }
                        }.getOrNull()
                        if (ready != false) break
                        delay(60)
                    }
                    runCatching { resolver.notifyChange(uri,null) }
                    uri
                } catch (error: Exception) {
                    runCatching { resolver.delete(uri,null,null) }
                    throw error
                }
            }
        } finally { if (image !== source) image.recycle() }
    }
}
