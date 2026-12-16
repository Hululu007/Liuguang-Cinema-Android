package cn.liuguang.cinema.data

/** The provider URI is the file identity. Never replace it with the displayed name. */
internal object ExternalTitle {
    private val unsafe = Regex("""[\p{Cc}\u061c\u200e\u200f\u202a-\u202e\u2066-\u2069]+""")
    private val videos = setOf("avi","mkv","m4v","mov","mp4","webm","ts","m2ts","3gp","flv","mpeg","mpg","wmv")
    private val songs = setOf("aac","flac","ogg","opus","mp3","m4a","wav","amr","ape","oga")
    private fun suffix(name: String?) = name?.substringAfterLast('.', "")?.lowercase().orEmpty()
    fun kind(extension: String, mime: String): String = when {
        mime.startsWith("audio/") -> "音乐"
        extension == "iso" || mime == "application/x-iso9660-image" || mime == "application/x-iso-image" -> "光盘镜像"
        extension in songs -> "音乐"
        extension in videos || mime.startsWith("video/") -> "视频"
        else -> ""
    }
    private fun leaf(value: String?): String? = value?.take(4096)?.substringAfterLast('/')
        ?.substringAfterLast('\\')?.replace(unsafe, " ")?.trim()
        ?.takeUnless { it.isBlank() || it == "." || it == ".." }

    fun playback(displayName: String?, lastPath: String?, url: String, mime: String?): Playback {
        val file = leaf(displayName) ?: leaf(lastPath?.substringAfterLast(':'))?.takeIf {
            kind(suffix(it),"").isNotEmpty()
        }
        val extension = suffix(file)
        val stem = if (kind(extension,"").isEmpty()) file.orEmpty() else file.orEmpty().substringBeforeLast('.').trim()
        val name = stem.take(240).dropLastWhile(Char::isHighSurrogate).ifBlank { "本地媒体" }
        val mediaKind = kind(extension, mime?.substringBefore(';')?.trim()?.lowercase().orEmpty())
        val film = singleFilm(name, url)
        return Playback(if (mediaKind == "光盘镜像") film.copy(remark = mediaKind) else film, audio = mediaKind == "音乐")
    }
}
