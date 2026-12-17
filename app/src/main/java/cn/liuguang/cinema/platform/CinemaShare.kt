package cn.liuguang.cinema.platform

import android.content.Context
import android.content.Intent
import cn.liuguang.cinema.data.CloudShare
import cn.liuguang.cinema.data.Film
import cn.liuguang.cinema.data.Playback
import cn.liuguang.cinema.data.mediaUrl
import cn.liuguang.cinema.data.web
import java.net.URI

/** Safe outbound sharing and inbound ACTION_SEND classification. Never emits credentials or local paths. */
object CinemaShare {
    enum class Kind { REPOSITORY, MEDIA, MAGNET, CLOUD, SEARCH }
    data class Inbound(val raw: String, val target: String, val kind: Kind)

    const val MAX_TEXT = 512
    private const val MAX_INBOUND = 8192
    private val urlPattern = Regex("""(?i)(?:https?://|magnet:\?)[^\s<>"']+""")
    private val secretPattern = Regex(
        """(?i)\b(cookie|set-cookie|authorization|proxy-authorization|token|access_token|refresh_token|id_token|sessdata|secret|api[_-]?key|password|passwd|pwd|signature|sign|session|auth|key)\s*[:=]\s*[^\s;,&]+""")
    private val bearerPattern = Regex("""(?i)\bBearer\s+[^\s,;]+""")
    private val localPattern = Regex(
        """(?i)(?:file|content|android\.resource)://\S+|\b[A-Za-z]:\\\S*|/(?:storage|sdcard|data|proc|system|private)/\S*""")
    private val sensitiveQuery = Regex(
        """(?i)(?:^|[?&])(?:token|access_token|refresh_token|key|secret|sign|signature|expires|session|auth|pass|pwd|cookie|sessdata)=|(?:^|[?&])(?:token|key|secret|sign)=[^&]*""")

    /** Remove secrets, credentials, local file locations and control characters from user-visible text. */
    fun sanitizeText(raw: String?, limit: Int = MAX_TEXT): String {
        if (raw.isNullOrEmpty()) return ""
        var text = raw.filter { !it.isISOControl() || it == '\n' || it == '\t' }
        text = text.replace(localPattern, " ")
        text = text.replace(Regex("""(?im)^\s*(?:cookie|set-cookie|authorization)\s*:.*$"""), " ")
        text = text.replace(secretPattern, " ")
        text = text.replace(bearerPattern, " ")
        text = text.replace(urlPattern) { match -> safePublicLink(match.value) ?: " " }
        text = text.replace(Regex("""\s+"""), " ").trim()
        val max = limit.coerceIn(1, MAX_TEXT)
        return if (text.length > max) text.take(max).trimEnd() + "…" else text
    }

    /** Outbound links are reduced to a public https origin + path; credentials, queries and local hosts are rejected. */
    fun safePublicLink(raw: String?): String? {
        val text = raw?.trim()?.trimEnd('.', ',', ';', ')', ']', '}', '，', '。') ?: return null
        if (text.isEmpty() || text.length > 2048 || !text.web()) return null
        val uri = runCatching { URI(text) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", true) && !uri.scheme.equals("http", true)) return null
        if (uri.userInfo != null || uri.host.isNullOrBlank()) return null
        val host = uri.host.lowercase()
        if (host == "localhost" || host.startsWith("127.") || host == "::1" || host == "[::1]" || host == "0.0.0.0" || host.endsWith(".local") ||
            host.startsWith("10.") || host.startsWith("192.168.") || host.startsWith("169.254.") ||
            Regex("""^172\.(1[6-9]|2\d|3[0-1])\.\d""").containsMatchIn(host)) return null
        if (uri.rawQuery != null && sensitiveQuery.containsMatchIn(text)) return null
        val path = (uri.rawPath ?: "").let { if (it.contains(Regex("""(?i)(?:token|secret|cookie|password|passwd)""")) ) "" else it }
        return "${uri.scheme.lowercase()}://${uri.host.lowercase()}$path"
    }

    fun filmText(film: Film): String {
        val builder = StringBuilder()
        builder.append("《").append(sanitizeText(film.name, 160)).append("》")
        if (film.year.isNotBlank()) builder.append(" ").append(sanitizeText(film.year, 8))
        if (film.area.isNotBlank()) builder.append(" · ").append(sanitizeText(film.area, 40))
        if (film.remark.isNotBlank()) builder.append(" · ").append(sanitizeText(film.remark, 60))
        val link = safePublicLink(film.webPage)
        if (link != null) builder.append("\n").append(link)
        builder.append("\n来自流光影院")
        return sanitizeText(builder.toString(), MAX_TEXT)
    }

    fun playbackText(item: Playback?): String {
        val play = item ?: return "流光影院"
        val builder = StringBuilder("《").append(sanitizeText(play.film.name, 160)).append("》")
        if (play.episode.name.isNotBlank() && play.episode.name != play.film.name)
            builder.append(" · ").append(sanitizeText(play.episode.name, 80))
        if (play.live) builder.append(" · 直播")
        builder.append("\n来自流光影院")
        return sanitizeText(builder.toString(), MAX_TEXT)
    }

    fun buildIntent(text: String): Intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, sanitizeText(text))
        putExtra(Intent.EXTRA_SUBJECT, "流光影院分享")
    }

    fun share(context: Context, text: String): Boolean = runCatching {
        context.startActivity(Intent.createChooser(buildIntent(text), "分享"))
        true
    }.getOrDefault(false)

    fun shareFilm(context: Context, film: Film): Boolean = share(context, filmText(film))

    fun sharePlayback(context: Context, item: Playback?): Boolean = share(context, playbackText(item))

    /** Classify Android share-sheet input without fetching anything. */
    fun inbound(text: String?, subject: String? = null): Inbound? {
        val raw = listOfNotNull(text, subject).joinToString("\n").trim().take(MAX_INBOUND)
        if (raw.isEmpty()) return null
        val magnet = Regex("""(?i)magnet:\?[^\s<>"']+""").find(raw)?.value
            ?.trimEnd('.', ',', ';', ')', ']', '，', '。')
        if (!magnet.isNullOrBlank()) return Inbound(raw, magnet, Kind.MAGNET)
        if (runCatching { CloudShare.parse(raw) }.getOrNull() != null) return Inbound(raw, raw, Kind.CLOUD)
        val url = Regex("""(?i)https?://[^\s<>"']+""").find(raw)?.value
            ?.trimEnd('.', ',', ';', ')', ']', '}', '，', '。')
        if (!url.isNullOrBlank() && url.web()) {
            return Inbound(raw, url, if (url.mediaUrl()) Kind.MEDIA else Kind.REPOSITORY)
        }
        val title = raw.lineSequence().map(String::trim).firstOrNull { it.isNotEmpty() } ?: return null
        if (title.contains("://")) return null
        val cleaned = title.replace(Regex("""\s+"""), " ").take(128)
        return if (cleaned.isBlank()) null else Inbound(raw, cleaned, Kind.SEARCH)
    }

    /** Text used by notifications and share-data drag: never includes playback URLs or headers. */
    fun notificationShareText(filmName: String, episodeName: String): String {
        val title = sanitizeText(filmName, 160)
        val episode = sanitizeText(episodeName, 80)
        return if (episode.isBlank() || episode == title) "《$title》 · 来自流光影院"
            else "《$title》 · $episode · 来自流光影院"
    }
}
