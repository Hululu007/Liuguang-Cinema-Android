package cn.liuguang.cinema.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import com.google.zxing.*
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader

internal object QrReader {
    private val hints = mapOf(DecodeHintType.TRY_HARDER to true, DecodeHintType.CHARACTER_SET to "UTF-8")
    fun loginPng(data: ByteArray): String {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data,0,data.size,bounds)
        if (bounds.outMimeType != "image/png" || bounds.outWidth !in 60..1600 || bounds.outHeight !in 60..1600)
            loginError()
        val image = BitmapFactory.decodeByteArray(data,0,data.size) ?: loginError()
        return try { read(image).orEmpty() } finally { image.recycle() }
    }

    fun read(image: Bitmap): String? {
        val w = image.width
        val h = image.height
        require(w.toLong()*h <= 4_194_304)
        val pixels = IntArray(w*h)
        image.getPixels(pixels,0,w,0,0,w,h)
        return decodePixels(w, h, pixels)
    }

    /** Pure ZXing decode entry used by both camera/gallery bitmaps and JVM regressions. */
    internal fun decodePixels(w: Int, h: Int, pixels: IntArray): String? {
        require(w > 0 && h > 0 && w.toLong() * h <= 4_194_304L)
        val source = RGBLuminanceSource(w,h,pixels)
        val reader = QRCodeReader()
        for (plane in listOf(source,source.invert())) {
            try { return reader.decode(BinaryBitmap(HybridBinarizer(plane)),hints).text }
            catch (_: ReaderException) { reader.reset() }
        }
        return null
    }

    /** Decodes a locally picked gallery image without uploading it or using any network. */
    fun readImage(context: Context, uri: Uri): String? {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        // Bounds-only decoding deliberately returns null even for a valid image.
        val stream = resolver.openInputStream(uri) ?: return null
        stream.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth !in 1..12000 || bounds.outHeight !in 1..12000) return null
        var sample = 1
        while (bounds.outWidth / sample > 1600 || bounds.outHeight / sample > 1600 ||
            (bounds.outWidth.toLong() / sample) * (bounds.outHeight / sample) > 4_194_304L) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) } ?: return null
        return try { read(bitmap) } finally { bitmap.recycle() }
    }
}
