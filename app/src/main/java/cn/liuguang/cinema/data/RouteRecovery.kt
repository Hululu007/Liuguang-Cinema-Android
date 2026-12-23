package cn.liuguang.cinema.data

import cn.liuguang.cinema.catalog.needsWindow
import cn.liuguang.cinema.catalog.settingsDirectory
import cn.liuguang.cinema.player.MagnetStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

private const val MAX_AUTO_LINES = 5

/** Only a local response with explicit playback intent may signal a missing
 * direct stream. HTTP, authorization and decoder errors remain distinct. */
internal sealed class MissingDirectStream(message: String) : UserProblem(message)
internal class EmptyPlaybackAddress : MissingDirectStream("站点没有返回可播放地址，请切换线路")
internal class UnsupportedDirectAddress : MissingDirectStream("线路只返回了播放标识，无法直接播放，请切换线路")

internal fun Playback.sameEpisodeRoutes(site: Site): Sequence<Playback> = sequence {
    if (site.hash != film.site || !site.changeable || site.fromPeer || site.bili || site.settingsDirectory ||
        cacheId.isNotEmpty() || live || audio || cast != null || queue != null ||
        site.needsWindow("player",currentLine.name) || currentLine.uniqueEpisode(episodeKey(episode.name)) != index) return@sequence
    val tried = hashSetOf(currentLine.name to currentLine.episodes[index].url)
    for ((i,row) in film.lines.withIndex()) {
        if (i == line || i in unavailableLines || site.needsWindow("player",row.name)) continue
        val part = matchEpisode(film,row.name,episode.name,onlyLine=i)?.second ?: continue
        val value = row.episodes[part].url
        if (value.isBlank() || CloudShare.parse(value) != null || MagnetStream.isMagnet(value) ||
            !tried.add(row.name to value)) continue
        if (value.web() || EpisodeAddress.needsLookup(site,value)) {
            yield(selectEpisode(i,part,start).copy(headers=site.headers))
        }
    }
}

/** Live alternatives are URLs on the same channel. VOD alternatives must
 * come from the original authorized site and pass the same part checks. */
internal fun Playback.nextRecovery(site: Site?, attempted: Set<Int>, position: Long): Playback? {
    val excluded = unavailableLines + attempted + line
    if (live) {
        if (film.site != "live") return null
        for ((i, row) in film.lines.withIndex()) {
            if (i in excluded) continue
            val part = row.episodes.singleOrNull() ?: continue
            val nativeLive = !publicOnly && (part.url.startsWith("rtsp://", true) ||
                part.url.startsWith("rtmp://", true) || part.url.startsWith("rtmps://", true))
            val allowedUrl = (part.url.web() && (!publicOnly || Net.isPublicEndpoint(part.url))) || nativeLive
            if (part.name == episode.name && part.url != episode.url && allowedUrl) {
                return selectEpisode(i,0).copy(
                    headers = playbackScopedHeaders(episode.url,part.url,headers),
                    unavailableLines = excluded
                )
            }
        }
        return null
    }
    if (site == null || excluded.size >= MAX_AUTO_LINES) return null
    return copy(start=position,unavailableLines=excluded).sameEpisodeRoutes(site)
        .firstOrNull()?.copy(unavailableLines=excluded)
}

/** Only a foreground selection can request an authorization window. Automatic
 * probes share a small time budget and cannot publish partial quality headers. */
internal suspend fun resolveSameEpisode(
    initial: Playback, site: Site?, automatic: Boolean,
    checkSession: () -> Unit, timeoutMs: Long = 14_000,
    resolve: suspend (Playback) -> Playback
): Playback {
    val failure = try { return resolve(initial) }
    catch (e: MissingDirectStream) { e }
    catch (e: cn.liuguang.cinema.catalog.DirectoryGapProblem) {
        if (site != null && e.gap == cn.liuguang.cinema.catalog.DirectoryGap.EMPTY_PLAYER &&
            !site.needsWindow("player", initial.currentLine.name)) e else throw e
    }
    if (!automatic || site == null) throw failure
    val alternate = withTimeoutOrNull(timeoutMs) {
        val failed = (initial.unavailableLines + initial.line).toMutableSet()
        for (next in initial.sameEpisodeRoutes(site).take((MAX_AUTO_LINES - failed.size).coerceAtLeast(0))) {
            currentCoroutineContext().ensureActive()
            checkSession()
            val resolved = try { withTimeoutOrNull(6500L) { resolve(next) } ?: run { failed += next.line; continue } }
                catch (_: MissingDirectStream) { failed += next.line; continue }
                catch (e: cn.liuguang.cinema.catalog.DirectoryGapProblem) {
                    if (e.gap == cn.liuguang.cinema.catalog.DirectoryGap.EMPTY_PLAYER) { failed += next.line; continue }
                    else break
                }
                catch (_: SitePlaybackInteractionException) { break }
                catch (_: BiliPermissionProblem) { break }
            currentCoroutineContext().ensureActive()
            checkSession()
            val uri = resolved.episode.url
            if (uri.web() && CloudShare.parse(uri) == null) return@withTimeoutOrNull resolved.copy(unavailableLines=failed.toSet())
        }
        null
    }
    currentCoroutineContext().ensureActive()
    checkSession()
    return alternate ?: throw failure
}
