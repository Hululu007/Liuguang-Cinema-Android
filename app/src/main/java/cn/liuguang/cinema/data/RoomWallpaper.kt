package cn.liuguang.cinema.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.os.Build
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** User-selected decoration. No permission for the system wallpaper, media library or
 * shared storage. The store keeps only an opaque key, never a signed image URL. */
internal object RoomWallpaper {
    private const val LIMIT = 6 * 1024 * 1024
    private const val PREFIX = "wallpaper:"
    private val key = Regex("wallpaper:[0-9a-f]{32}")

    fun candidates(film: Film): List<String> =
        listOf(film.wide,film.picture,film.id).asSequence()
            .filter { it.isNotBlank() && it.length <= 8192 }
            .map { CoverArt.normalizeUrl(it) }.filter(Net::isPublicWeb).distinct().toList()

    fun file(root: File,value: String): File? = if (key.matches(value))
        File(root,"room-${value.removePrefix(PREFIX)}.jpg") else null

    internal fun sample(width: Int,height: Int): Int {
        if (width !in 1..16384 || height !in 1..16384 || width.toLong()*height > 64_000_000)
            throw UserProblem("这张壁纸的尺寸不受支持")
        var step = 1
        while (maxOf(width,height) > 3072 * step || width.toLong()*height > 3_200_000L * step * step)
            step *= 2
        return step
    }

    internal fun decode(bytes: ByteArray): Bitmap {
        if (bytes.isEmpty() || bytes.size > LIMIT) throw UserProblem("壁纸文件无效或太大")
        val options = BitmapFactory.Options().apply { inJustDecodeBounds=true }
        BitmapFactory.decodeByteArray(bytes,0,bytes.size,options)
        val scale = sample(options.outWidth,options.outHeight)
        if (Build.VERSION.SDK_INT >= 28) {
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder,info,_ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetSampleSize(sample(info.size.width,info.size.height))
                decoder.setTargetColorSpace(android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB))
            }
        }
        options.inJustDecodeBounds = false
        options.inSampleSize = scale
        return BitmapFactory.decodeByteArray(bytes,0,bytes.size,options) ?: throw UserProblem("壁纸图片无效")
    }

    suspend fun preview(film: Film): Bitmap = withContext(Dispatchers.IO) {
        for (address in candidates(film)) {
            ensureActive()
            try {
                val result = Net.read(address,limit=LIMIT,publicOnly=true,timeoutSeconds=10)
                ensureActive()
                if (result.code == 200) return@withContext decode(result.bytes)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* Try the alternate card image, without login headers. */ }
        }
        throw UserProblem("无法读取壁纸，请刷新后重试或选择其他图片")
    }

    /** A never-reused private filename avoids the old image flickering during replacement.
     * Publish the key only after a complete write. */
    fun save(root: File,image: Bitmap): String {
        val value = PREFIX + UUID.randomUUID().toString().replace("-","")
        val target = checkNotNull(file(root,value))
        check(target.createNewFile())
        try {
            target.outputStream().buffered().use { check(image.compress(Bitmap.CompressFormat.JPEG,94,it)) }
            return value
        } catch (e: Exception) {
            target.delete()
            throw e
        }
    }
}
