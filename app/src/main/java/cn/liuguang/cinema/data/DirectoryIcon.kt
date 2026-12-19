package cn.liuguang.cinema.data

import android.graphics.BitmapFactory
import java.util.Base64

/** Small, in-memory menu graphics. No WebView, URL fetch, cache file or shared field. */
class DirectoryIcon private constructor(internal val bytes: ByteArray) {
    override fun toString() = "DirectoryIcon"

    internal companion object {
        private val header = Regex("""^data:image/(png|jpe?g|webp|gif);base64,""",RegexOption.IGNORE_CASE)
        private const val MAX_ENCODED = 512 * 1024
        private const val PAGE_BUDGET = 2 * 1024 * 1024

        fun read(raw: String): DirectoryIcon? {
            if (raw.length !in 24..MAX_ENCODED) return null
            val type = header.find(raw) ?: return null
            val encoded = raw.substring(type.value.length).replace("\r","").replace("\n","")
            val data = try { Base64.getDecoder().decode(encoded) } catch (_: IllegalArgumentException) { return null }
            val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data,0,data.size,info)
            if (info.outWidth !in 1..4096 || info.outHeight !in 1..4096 ||
                info.outWidth.toLong()*info.outHeight > 4_194_304) return null
            val declared = type.groupValues[1].lowercase()
            if (info.outMimeType != "image/" + if (declared=="jpg") "jpeg" else declared) return null
            return DirectoryIcon(data)
        }

        fun extract(page: CatalogPage, local: Boolean): CatalogPage {
            if (page.films.none { it.picture.startsWith("data:",true) || it.wide.startsWith("data:",true) }) return page
            var left = PAGE_BUDGET
            return page.copy(films=page.films.map { film ->
                val primary = film.picture.startsWith("data:",true)
                val wide = film.wide.startsWith("data:",true)
                if (!primary && !wide) return@map film
                val raw = if (primary) film.picture else film.wide
                val icon = if (local && raw.length <= left) {
                    left -= raw.length
                    read(raw)
                } else null
                film.copy(picture=if (primary) "" else film.picture, wide=if (wide) "" else film.wide,directoryIcon=icon)
            })
        }
    }
}
