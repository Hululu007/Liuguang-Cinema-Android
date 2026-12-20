package cn.liuguang.cinema.player

import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.net.toUri
import cn.liuguang.cinema.data.Net
import cn.liuguang.cinema.data.Playback
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URI

/** A user chooses an exported viewer for exactly one item. Never grant access to an
 * entire tree, pass headers, unpack the offline cache or send account/cast URLs. */
internal object ExternalPlayback {
    data class Target(val title: String, val component: ComponentName)
    private val blockedSegment = Regex("""(?i)(?:access[_-]?token|api[_-]?key|password|token|auth|signature|session|cookie|bearer)""")

    fun allowed(item: Playback): Boolean {
        if (item.cast != null || item.cacheId.isNotBlank() || item.headers.isNotEmpty() ||
            item.siteMedia != null || item.driveMedia != null || item.cloudSource.isNotEmpty() ||
            item.film.site.startsWith("server:") || item.film.site.startsWith("ephemeral:") ||
            item.film.site == "bili" || item.film.site == "download") return false
        val raw = item.episode.url
        if (raw.length !in 10..8192 || raw.any(Char::isISOControl)) return false
        if (raw.startsWith("content://")) {
            val uri = runCatching { URI(raw) }.getOrNull() ?: return false
            return item.film.site == "local" && !uri.rawAuthority.isNullOrBlank() && '@' !in uri.rawAuthority &&
                !uri.rawPath.isNullOrBlank() && uri.fragment == null &&
                (!uri.path.startsWith("/tree/") || "/document/" in uri.path)
        }
        if (!Net.isPublicWeb(raw)) return false
        val url = raw.toHttpUrlOrNull() ?: return false
        return url.query == null && url.fragment == null && url.pathSegments.none {
            blockedSegment.containsMatchIn(it) || it.length > 160 || it.any(Char::isISOControl)
        }
    }

    fun intent(item: Playback, positionMs: Long): Intent {
        require(allowed(item))
        val uri = item.episode.url.toUri()
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri,if (item.audio) "audio/*" else "video/*")
            if (uri.scheme == "content") {
                clipData = ClipData.newRawUri("media",uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (!item.live && positionMs in 1..Int.MAX_VALUE.toLong()) putExtra("position",positionMs.toInt())
        }
    }

    @Suppress("DEPRECATION")
    suspend fun targets(context: Context, item: Playback) = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val matches = pm.queryIntentActivities(intent(item,0),PackageManager.MATCH_DEFAULT_ONLY)
        matches.mapNotNull { result ->
            val activity = result.activityInfo ?: return@mapNotNull null
            if (!activity.enabled || !activity.exported || activity.packageName == context.packageName ||
                activity.permission?.let { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED } == true)
                return@mapNotNull null
            val label = result.loadLabel(pm)?.toString()?.filterNot(Char::isISOControl)?.trim()?.take(70)
            Target(label?.takeIf(String::isNotEmpty) ?: activity.packageName,ComponentName(activity.packageName,activity.name))
        }.distinctBy { it.component.packageName }.sortedBy { it.title }
    }
}
