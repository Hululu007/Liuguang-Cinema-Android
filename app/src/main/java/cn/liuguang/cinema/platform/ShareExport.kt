package cn.liuguang.cinema.platform

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.core.content.FileProvider
import cn.liuguang.cinema.data.CoverArt
import cn.liuguang.cinema.data.Film
import cn.liuguang.cinema.data.UserProblem
import java.io.File
import kotlinx.coroutines.*

class CoverShareProvider : FileProvider()

internal object ShareExport {
    private const val LIMIT = 12 * 1024 * 1024
    private const val LIFETIME = 6L * 60 * 60 * 1000
    private const val MAX_COPIES = 10
    private fun directory(context: Context) = File(context.cacheDir,"shared-art")
    internal class Cover(val uri: Uri, val type: String, val extension: String)

    fun prune(context: Context, now: Long = System.currentTimeMillis()) {
        val files = directory(context).listFiles()?.filter { it.isFile && it.name.startsWith("cover-") }
            ?.sortedByDescending { it.lastModified() } ?: return
        for ((i,file) in files.withIndex()) {
            val age = now-file.lastModified()
            if (age >= LIFETIME || i >= MAX_COPIES && age >= 900_000L) file.delete()
        }
    }

    internal fun stage(context: Context, bytes: ByteArray): Cover {
        if (bytes.size !in 1..LIMIT) throw UserProblem("封面过大或没有内容")
        val options = BitmapFactory.Options().apply { inJustDecodeBounds=true }
        BitmapFactory.decodeByteArray(bytes,0,bytes.size,options)
        val type = options.outMimeType
        val extension = when (type) {
            "image/jpeg" -> "jpg"
            "image/webp" -> "webp"
            "image/png" -> "png"
            "image/gif" -> "gif"
            "image/avif" -> "avif"
            "image/heif" -> "heif"
            else -> throw UserProblem("暂不支持直接分享此封面格式")
        }
        if (options.outWidth<=0 || options.outHeight<=0 || options.outWidth.toLong()*options.outHeight>80_000_000L)
            throw UserProblem("封面尺寸无效或过大")
        val dir = directory(context)
        if (!dir.isDirectory && !dir.mkdirs()) throw UserProblem("无法创建封面分享目录")
        prune(context)
        val file=File.createTempFile("cover-","." + extension,dir)
        try {
            file.writeBytes(bytes)
            val uri = FileProvider.getUriForFile(context,context.packageName+".covers",file,"封面.$extension")
            return Cover(uri,type,extension)
        } catch (error: Exception) {
            file.delete()
            throw error
        }
    }

    suspend fun prepare(context: Context, film: Film): Cover = withContext(Dispatchers.IO) {
        val options = CoverArt.candidates(film,false)
        val original = CoverArt.parse(film.picture).url
        val cover = withTimeoutOrNull(16000L) {
            for (candidate in options.sortedByDescending { it.url==original }) {
                try {
                    val bytes = CoverArt.originalBytes(context,film,candidate,LIMIT)
                    ensureActive()
                    return@withTimeoutOrNull stage(context,bytes)
                } catch (ex: CancellationException) { throw ex }
                catch (_: Exception) { ensureActive() }
            }
            null
        }
        cover ?: throw UserProblem("暂时无法读取原封面，可重试或取消勾选封面后分享")
    }

    fun intent(text: String, cover: Cover?): Intent {
        require(text.isNotBlank() || cover!=null)
        return Intent(Intent.ACTION_SEND).apply {
            type=cover?.type ?: "text/plain"
            if (text.isNotBlank()) putExtra(Intent.EXTRA_TEXT,text)
            if (cover!=null) {
                putExtra(Intent.EXTRA_STREAM,cover.uri)
                clipData=ClipData.newRawUri("封面",cover.uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
    }

    fun open(context: Context, text: String, cover: Cover?) {
        // The system routes the chooser to the installed Android/HyperOS share sheet.
        // Do not hard-code a vendor package or auto-select a receiving application.
        val share = intent(text,cover)
        context.startActivity(Intent.createChooser(share,"分享给").apply {
            if (cover!=null) {
                clipData=share.clipData
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        })
    }
}
