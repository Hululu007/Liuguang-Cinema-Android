package cn.liuguang.cinema.data

import java.net.URLEncoder
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

object BiliClient {
    internal const val api = "https://api.bilibili.com"
    private const val CACHE_TTL_MS = 90_000L
    internal const val BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private val referer = mapOf("Referer" to "https://www.bilibili.com/")
    internal val browserHeaders = mapOf(
        "User-Agent" to BROWSER_UA,
        "Referer" to "https://www.bilibili.com/",
        "Origin" to "https://www.bilibili.com"
    )
    data class Folder(val id: Long, val name: String)
    data class Profile(
        val id: Long,
        val name: String,
        val avatar: String = "",
        val vip: Boolean = false,
        val vipLabel: String = ""
    )
    data class Results(val items: List<Film>, val more: Boolean)
    internal data class StreamSelection(
        val video: List<StreamChoice>,
        val audio: List<StreamChoice>,
        val primaryVideo: String,
        val primaryAudio: String,
        val fallback: String = ""
    )
    private data class CacheEntry<T>(val value: T, val expiresAt: Long)

    private val cacheLock = Any()
    private val folderCache = HashMap<String, CacheEntry<List<Folder>>>()
    private val detailCache = HashMap<String, CacheEntry<Film>>()

    internal fun clearCache() {
        synchronized(cacheLock) {
            folderCache.clear()
            detailCache.clear()
        }
    }

    private fun <T> cacheGet(map: HashMap<String, CacheEntry<T>>, key: String): T? {
        synchronized(cacheLock) {
            val entry = map[key] ?: return null
            if (entry.expiresAt > System.currentTimeMillis()) return entry.value
            map.remove(key)
            return null
        }
    }

    private fun <T> cachePut(map: HashMap<String, CacheEntry<T>>, key: String, value: T) {
        synchronized(cacheLock) {
            if (map.size >= 64 && key !in map) map.clear()
            map[key] = CacheEntry(value, System.currentTimeMillis() + CACHE_TTL_MS)
        }
    }

    internal fun data(doc: JSONObject): JSONObject {
        if (BiliDirectory.requiresVerification(doc)) throw BiliVerificationNeeded()
        when(doc.optInt("code", -1)) {
            0 -> return doc.optJSONObject("data") ?: doc.optJSONObject("result") ?: throw UserProblem("未读取到哔哩哔哩数据")
            -101 -> throw BiliPermissionProblem("哔哩哔哩登录已过期，请重新扫码",expired=true)
            -403, -10403, 53013 -> throw BiliPermissionProblem("当前账号没有访问权限")
            else -> throw UserProblem("哔哩哔哩暂时无法提供此内容")
        }
    }

    private fun requireProfile(store: Vault, expected: Long) {
        if (store.flag("private") || profile(store)?.id != expected)
            throw UserProblem("账号或隐私设置已变化，请重新打开")
    }

    internal suspend fun get(store: Vault, path: String, personal: Boolean = true, expected: Long? = null): JSONObject {
        require(path.startsWith("/") && !path.startsWith("//"))
        currentCoroutineContext().ensureActive()
        if (expected != null) requireProfile(store,expected)
        if (personal && store.flag("private")) throw UserProblem("隐私模式已开启，请重新打开")
        val revision = store.biliRevision.value
        val session = if (personal) store.string("bili.session") else ""
        val headers = BiliApi.headers(store,session,personal)
        val response = BiliApi.read(api + path,headers)
        currentCoroutineContext().ensureActive()
        if (expected != null) requireProfile(store,expected)
        if (personal && (store.biliRevision.value != revision || store.flag("private") ||
            store.string("bili.session") != session)) throw UserProblem("账号已切换，请重新打开")
        return data(JSONObject(response.text()))
    }

    internal suspend fun resolveSubtitlePage(store: Vault, page:BiliWebPage, personal:Boolean) = page.episode(get(store,detailPath(page.id),personal))
    internal suspend fun subtitleData(store: Vault, aid:Long, cid:Long, personal:Boolean):JSONObject {
        require(aid>0L && cid>0L)
        return get(store,"/x/player/v2?aid=$aid&cid=$cid",personal)
    }

    internal fun profileJson(profile: Profile): JSONObject = JSONObject()
        .put("id", profile.id)
        .put("name", profile.name)
        .put("avatar", profile.avatar)
        .put("vip", profile.vip)
        .put("vipLabel", profile.vipLabel)

    internal fun decodeProfile(obj: JSONObject?): Profile? {
        if (obj == null) return null
        val id = obj.optLong("id")
        if (id <= 0) return null
        return Profile(
            id = id,
            name = obj.text("name").ifBlank { "哔哩哔哩用户" },
            avatar = image(obj.text("avatar")),
            vip = obj.optBoolean("vip"),
            vipLabel = obj.text("vipLabel")
        )
    }

    internal fun parseNavProfile(data: JSONObject): Profile {
        val id = data.optLong("mid").takeIf { it > 0 }
            ?: data.optLong("uid").takeIf { it > 0 }
            ?: throw UserProblem("SESSDATA 无效或已过期")
        val vipObj = data.optJSONObject("vip")
        val status = if (data.has("vipStatus")) data.optInt("vipStatus", 0)
        else vipObj?.optInt("status", 0) ?: 0
        val rawLabel = vipObj?.opt("label")
        val label = when (rawLabel) {
            is JSONObject -> rawLabel.text("text")
            is String -> rawLabel.trim()
            else -> ""
        }
        val avatar = image(data.text("face").ifBlank { data.text("avatar") })
        val name = data.text("uname").ifBlank { data.text("name") }.ifBlank { "哔哩哔哩用户" }
        return Profile(id, name, avatar, status == 1 || label.isNotEmpty(), label)
    }

    internal fun saveLogin(store: Vault, result: LoginStep.Bili) {
        require(result.profile.id > 0 && result.session.isNotBlank())
        clearCache()
        synchronized(store) {
            store.replaceBili(BiliVaultRecord(profileJson(result.profile).toString(), result.session,
                store.biliLibrary.loginRecord(result)))
            if (!store.flag("private")) store.biliDirectory.acceptLogin(result)
        }
    }

    fun profile(store: Vault): Profile? = synchronized(store) {
        if (store.string("bili.session").isEmpty()) null else decodeProfile(store.json("bili.profile"))
    }

    /** Silently refreshes avatar, nickname and VIP state from the login navigation endpoint. */
    suspend fun refreshProfile(store: Vault): Profile? {
        val (session,current,revision) = synchronized(store) {
            val active = store.string("bili.session")
            if (active.isEmpty() || store.flag("private")) return null
            Triple(active,profile(store),store.biliRevision.value)
        }
        val updated = try {
            val headers = BiliApi.headers(store,session,true)
            val response = BiliApi.read("$api/x/web-interface/nav", headers, timeoutSeconds = 10)
            val doc = JSONObject(response.text())
            if (BiliDirectory.requiresVerification(doc)) throw BiliVerificationNeeded()
            val payload = doc.optJSONObject("data")
            if (doc.optInt("code",-1) == -101 || doc.optInt("code",-1) == 0 && payload?.has("isLogin") == true &&
                !payload.optBoolean("isLogin")) {
                return synchronized(store) {
                    if (store.biliRevision.value == revision && !store.flag("private") && store.string("bili.session") == session) {
                        store.signOutBili()
                        clearCache()
                    }
                    profile(store)
                }
            }
            parseNavProfile(data(doc))
        } catch (ex: CancellationException) {
            throw ex
        } catch (_: Exception) {
            return current
        }
        return synchronized(store) {
            if (store.biliRevision.value != revision || store.flag("private") || store.string("bili.session") != session) profile(store) else {
                store.put("bili.profile", profileJson(updated))
                updated
            }
        }
    }

    suspend fun folders(store: Vault, profile: Profile, refresh: Boolean = false): List<Folder> {
        requireProfile(store,profile.id)
        val key = "${profile.id}|${store.string("bili.session").sha256()}"
        if (!refresh) cacheGet(folderCache, key)?.let { return it }
        val result = get(store, "/x/v3/fav/folder/created/list-all?up_mid=${profile.id}",expected=profile.id).objects("list").map {
            if (it.has("mid") && it.optLong("mid") != profile.id) throw UserProblem("收藏夹账号已变化，请刷新")
            Folder(it.optLong("id"), it.text("title"))
        }.filter { it.id > 0 && it.name.isNotBlank() }
        cachePut(folderCache, key, result)
        return result
    }

    internal fun image(value: String): String {
        val raw = value.trim()
        if (raw.isEmpty()) return ""
        return when {
            raw.startsWith("//") -> "https:$raw"
            raw.startsWith("http://", true) -> "https://" + raw.substring(7)
            raw.web() -> raw
            else -> ""
        }
    }

    suspend fun library(store: Vault, profile: Profile, tab: Int, folder: Long, keyword: String,
                        order: Int, page: Int): Results {
        val path = if (tab == 0) urlParams("$api/x/v3/fav/resource/list", "media_id" to folder,
            "pn" to page, "ps" to 20, "platform" to "web", "keyword" to keyword.ifBlank { null },
            "order" to listOf("mtime","pubtime","view")[order.coerceIn(0,2)])
        else urlParams("$api/x/space/bangumi/follow/list", "vmid" to profile.id, "type" to tab, "pn" to page,
            "ps" to 30, "follow_status" to order.takeIf { it in 1..3 })
        val doc = get(store, path.removePrefix(api),expected=profile.id)
        return parse(doc, tab, page)
    }

    internal fun favorite(row: JSONObject): Film? {
        val id = row.text("bvid").ifBlank { row.text("bv_id") }.ifBlank { "av"+row.text("id") }
        if (!BiliLibraryProtocol.ugc(id) || row.text("title").isBlank() ||
            row.has("type") && row.optInt("type") != 2) return null
        return Film("bili",id,row.text("title"),image(row.text("cover")),
            remark=row.optJSONObject("upper")?.text("name").orEmpty(),description=row.text("evaluate"),
            webPage="https://www.bilibili.com/video/$id")
    }

    fun parse(doc: JSONObject, tab: Int, page: Int): Results {
        val rows = doc.objects(if (tab == 0) "medias" else "list")
        val entries = rows.mapNotNull { row ->
            if (tab == 0) return@mapNotNull favorite(row)
            val id = "ss" + row.text("season_id")
            val name = row.text("title")
            if (!id.matches(Regex("BV[a-zA-Z0-9]{10}|(?:av|ss)[0-9]{1,20}")) || name.isBlank()) return@mapNotNull null
            val label = row.optJSONObject("new_ep")?.text("index_show")
            Film("bili", id, name, image(row.text("cover")), remark = label.orEmpty(), description = row.text("evaluate"),
                webPage = "https://www.bilibili.com/bangumi/play/$id")
        }
        return Results(entries, doc.optBoolean("has_more") || (tab != 0 && doc.optInt("total") > 30 * page))
    }

    internal fun detailPath(id: String) = when {
        id.matches(Regex("ss[0-9]+")) -> "/pgc/view/web/season?season_id=" + id.drop(2)
        id.matches(Regex("ep[1-9][0-9]{0,18}")) -> "/pgc/view/web/season?ep_id=" + id.drop(2)
        id.matches(Regex("BV[a-zA-Z0-9]{10}")) -> "/x/web-interface/view?bvid=$id"
        id.matches(Regex("av[0-9]+")) -> "/x/web-interface/view?aid=" + id.drop(2)
        else -> throw UserProblem("无效的哔哩哔哩条目")
    }

    suspend fun detail(store: Vault, film: Film, personal: Boolean = !store.flag("private")): Film {
        val scope = if (personal) store.string("bili.session") else ""
        val key = "${film.site}|${film.id}|${scope.sha256()}"
        cacheGet(detailCache, key)?.let { return it }
        val data = get(store,detailPath(film.id),personal)
        val result = officialDetail(film,data)
        cachePut(detailCache, key, result)
        return result
    }

    internal fun officialDetail(film: Film,data: JSONObject): Film {
        val id = film.id
        val season = id.startsWith("ss") || id.startsWith("ep")
        if (id.startsWith("ss") && data.text("season_id") != id.drop(2) ||
            !season && BiliLibraryProtocol.favoriteAid(id,data) == null)
            throw UserProblem("网站返回了其他作品，请刷新片单")
        val described = describe(film.copy(picture=film.picture.ifEmpty { image(data.text(if (season) "cover" else "pic")) }),
            data,season)
        if (!id.startsWith("ep")) return described
        val selected = described.lines.singleOrNull()?.episodes?.singleOrNull { it.url.substringAfterLast(':') == id.drop(2) }
            ?: throw UserProblem("哔哩哔哩没有返回此分集的正片")
        return described.copy(lines=listOf(Line("哔哩哔哩",listOf(selected))))
    }

    internal fun describe(film: Film, data: JSONObject, season:Boolean): Film {
        val episodes = data.objects(if (season) "episodes" else "pages").mapIndexedNotNull { i, row ->
            val aid = if (season) row.optLong("aid") else data.optLong("aid")
            val cid = row.optLong("cid")
            val ep = if (season) row.optLong("id") else 0
            if (aid <= 0 || cid <= 0 || season && ep <= 0) return@mapIndexedNotNull null
            val badge = row.text("badge").ifEmpty { row.optJSONObject("badge_info")?.text("text").orEmpty() }
            if (badge in setOf("预告","预告片","花絮","试看","PV")) return@mapIndexedNotNull null
            val label = if (season) listOf(row.text("title"),row.text("long_title"),badge).filter { it.isNotBlank() }.joinToString(" ")
                else row.text("part")
            Episode(label.ifBlank { "第 ${i + 1} 集" }, "bili:$aid:$cid:$ep",
                publicPart = if (season) 0 else row.optInt("page",i+1).coerceAtLeast(1))
        }.distinctBy { it.url }
        return film.copy(name = data.text("title",film.name), actor = data.optJSONObject("owner")?.text("name") ?: data.text("actors"),
            description = data.text(if (season) "evaluate" else "desc"), lines = if (episodes.isEmpty()) emptyList() else listOf(Line("哔哩哔哩",episodes)))
    }

    private val videoQualityLabels = mapOf(
        127 to "8K 超高清",
        126 to "杜比视界",
        125 to "HDR 真彩",
        120 to "4K 超高清",
        116 to "1080P 60帧",
        112 to "1080P 高码率",
        80 to "1080P 高清",
        74 to "720P 60帧",
        64 to "720P 高清",
        32 to "480P 清晰",
        16 to "360P 流畅",
        6 to "240P 极速"
    )
    private val videoQualityOrder = listOf(127, 126, 125, 120, 116, 112, 80, 74, 64, 32, 16, 6)
    private val audioLabelOrder = listOf("Hi-Res无损", "杜比全景声", "192K", "132K", "64K")

    private data class VideoCandidate(
        val id: Int,
        val label: String,
        val url: String,
        val codecRank: Int,
        val bandwidth: Long,
        val height: Int,
        val fps: Float,
        val index: cn.liuguang.cinema.player.VideoIndex?,
        val backupUrls: List<String> = emptyList()
    )

    @Volatile internal var preferHevcOverride: Boolean? = null
    private val deviceHasHwHevc: Boolean by lazy {
        runCatching {
            android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                if (info.isEncoder) return@any false
                val hw = if (android.os.Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated
                    else !info.name.startsWith("OMX.google.", true) && !info.name.startsWith("c2.android.", true)
                hw && info.supportedTypes.any { it.equals("video/hevc", true) } &&
                    !info.name.lowercase().let { n -> n.contains("google") || n.contains("ffmpeg") || n.startsWith("c2.android.") }
            }
        }.getOrDefault(false)
    }
    private fun preferHevc(): Boolean = preferHevcOverride ?: deviceHasHwHevc

    private fun normalizeMediaUrl(raw: String): String? {
        val value = raw.trim()
        if (value.isEmpty()) return null
        val upgraded = when {
            value.startsWith("//") -> "https:$value"
            value.startsWith("http://", true) -> "https://" + value.substring(7)
            else -> value
        }
        return upgraded.takeIf(::permittedMedia)
    }

    /** Prefer a standard HTTPS backup over a regional edge port. Only keep a
     * non-standard endpoint when it belongs to the provider's signed media CDN.
     * Playback still uses the public-only DNS and redirect checks. */
    internal fun permittedMedia(address: String): Boolean {
        val target = address.toHttpUrlOrNull() ?: return false
        if (!target.isHttps || !Net.publicEndpoint(target)) return false
        return target.port == 443 || target.host.endsWith(".bilivideo.com") ||
            target.host.endsWith(".bilivideo.cn")
    }

    private fun trackUrls(row: JSONObject): List<String> {
        val raw = ArrayList<String>()
        raw += row.text("base_url")
        raw += row.text("baseUrl")
        raw += row.text("url")
        (row.optJSONArray("backup_url") ?: row.optJSONArray("backupUrl"))?.let { raw += it.strings() }
        return raw.mapNotNull(::normalizeMediaUrl).distinct().sortedBy { !Net.isPublicWeb(it) }
    }

    private fun codecRank(row: JSONObject): Int {
        val codecs = row.text("codecs").lowercase()
        val codecId = row.optInt("codecid", 0)
        val mime = row.text("mime_type").ifBlank { row.text("mimeType") }.lowercase()
        val hevcFirst = preferHevc()
        return when {
            codecs.startsWith("hev1") || codecs.startsWith("hvc1") || codecId == 12 || mime.contains("hevc") ->
                if (hevcFirst) 0 else 1
            codecs.startsWith("avc1") || codecId == 7 || mime.contains("avc") ->
                if (hevcFirst) 1 else 0
            codecs.startsWith("av01") || codecId == 13 -> 2
            else -> 3
        }
    }

    private fun videoRank(id: Int): Int {
        val known = videoQualityOrder.indexOf(id)
        return if (known >= 0) known else videoQualityOrder.size + (100_000 - id)
    }

    private fun parseVideoCandidates(dash: JSONObject, durationMs: Long, automatic: Boolean): List<VideoCandidate> {
        val grouped = HashMap<Int, MutableList<VideoCandidate>>()
        for (row in dash.objects("video")) {
            val id = row.optInt("id", row.optInt("quality", 0))
            if (id <= 0) continue
            val urls = trackUrls(row)
            val url = urls.firstOrNull() ?: continue
            val backups = urls.drop(1).take(3)
            val bandwidth = row.optLong("bandwidth", 0L)
            val label = videoQualityLabels[id]
                ?: row.text("new_description").ifBlank { row.text("display_desc") }.ifBlank { row.text("superscript") }
                    .ifBlank { "B站画质 $id" }
            val frameRate = row.text("frame_rate").ifBlank { row.text("frameRate") }
            val fps = (frameRate.substringBefore('/').toFloatOrNull() ?: 0f) /
                (frameRate.substringAfter('/',"1").toFloatOrNull() ?: 1f)
            val candidate = VideoCandidate(id,label,url,codecRank(row),bandwidth.coerceIn(0,1_000_000_000L),
                row.optInt("height").takeIf { it in 120..16384 } ?: 0,fps.takeIf { it in 1f..480f } ?: 0f,
                if (id == 125 || id == 126) null else cn.liuguang.cinema.player.VideoIndex.from(row,durationMs),
                backups)
            grouped.getOrPut(id) { ArrayList() } += candidate
        }
        val preference = compareBy<VideoCandidate> { it.codecRank }.thenByDescending { it.bandwidth }
        val best = grouped.values.map { it.minWith(preference) }
            .sortedWith(compareBy<VideoCandidate> { videoRank(it.id) }.thenByDescending { it.id })
        // A provider may offer HEVC-only 4K and both AVC and HEVC below.
        // Prefer the top rendition's codec throughout a compatible automatic
        // group. Keep explicit user choices and unrelated tracks unchanged.
        if (!automatic) return best
        val codec = best.firstOrNull { it.index != null }?.index?.codec?.substringBefore('.') ?: return best
        return best.map { preferred ->
            grouped[preferred.id]?.filter { it.index?.codec?.substringBefore('.') == codec && it.bandwidth > 0 }
                ?.minWithOrNull(preference) ?: preferred
        }
    }

    private fun audioTracks(value: Any?): List<JSONObject> = when (value) {
        is JSONArray -> value.objects()
        is JSONObject -> {
            val direct = listOf("base_url", "baseUrl", "backup_url", "backupUrl").any { value.has(it) }
            if (direct) listOf(value)
            else when (val nested = value.opt("audio")) {
                is JSONArray -> nested.objects()
                is JSONObject -> if (listOf("base_url", "baseUrl", "backup_url", "backupUrl").any { nested.has(it) }) listOf(nested) else emptyList()
                else -> emptyList()
            }
        }
        else -> emptyList()
    }

    private fun audioLabel(row: JSONObject, source: String, id: Int): String {
        val codecs = row.text("codecs").lowercase()
        val mime = row.text("mime_type").ifBlank { row.text("mimeType") }.lowercase()
        return when {
            source == "flac" || id == 30251 || codecs.contains("flac") -> "Hi-Res无损"
            source == "dolby" || id == 30250 || mime.contains("ec-3") || codecs.contains("ec-3") -> "杜比全景声"
            id == 30280 -> "192K"
            id == 30232 -> "132K"
            id == 30216 -> "64K"
            else -> row.text("display_desc").ifBlank { if (id > 0) "${id}" else "音频" }
        }
    }

    private fun audioRank(label: String): Int {
        val known = audioLabelOrder.indexOf(label)
        return if (known >= 0) known else audioLabelOrder.size + 100
    }

    private fun parseAudioCandidates(dash: JSONObject): List<StreamChoice> {
        val grouped = HashMap<String, Pair<Long, StreamChoice>>()
        fun collect(source: String, value: Any?) {
            for (row in audioTracks(value)) {
                val mime = row.text("mime_type").ifBlank { row.text("mimeType") }.lowercase()
                if (mime.isNotEmpty() && !mime.startsWith("audio/")) continue
                val urls = trackUrls(row)
                val url = urls.firstOrNull() ?: continue
                val backups = urls.drop(1).take(3)
                val id = row.optInt("id", 0)
                val label = audioLabel(row, source, id)
                val bandwidth = row.optLong("bandwidth", 0L)
                val previous = grouped[label]
                if (previous == null || bandwidth > previous.first) {
                    grouped[label] = bandwidth to StreamChoice(label,url,bandwidth.coerceIn(0,10_000_000L),backupUrls=backups)
                }
            }
        }
        collect("audio", dash.opt("audio"))
        dash.optJSONObject("flac")?.let { collect("flac", it.opt("audio") ?: it) }
        dash.optJSONObject("dolby")?.let { collect("dolby", it.opt("audio") ?: it) }
        return grouped.values
            .map { it.second }
            .sortedWith(compareBy<StreamChoice> { audioRank(it.name) })
    }

    private fun chooseVideo(candidates: List<VideoCandidate>, preference: String): VideoCandidate? {
        if (candidates.isEmpty()) return null
        val pref = preference.trim().lowercase()
        if (pref.isEmpty() || pref == "auto" || pref == "highest") return candidates.first()
        val numeric = pref.toIntOrNull()
        if (numeric != null) candidates.firstOrNull { it.id == numeric }?.let { return it }
        candidates.firstOrNull { it.label.lowercase().contains(pref) }?.let { return it }
        val byLabel = videoQualityLabels.entries.firstOrNull { it.value.lowercase().contains(pref) }?.key
        return candidates.firstOrNull { it.id == byLabel } ?: candidates.first()
    }

    private fun chooseAudio(audio: List<StreamChoice>, preference: String): String {
        if (audio.isEmpty()) return ""
        val pref = preference.trim().lowercase()
        if (pref.isEmpty() || pref == "auto" || pref == "highest") return audio.first().url
        return when (pref) {
            "hires", "hi-res", "flac", "30251" -> audio.firstOrNull { it.name.contains("Hi-Res", true) }?.url ?: audio.first().url
            "dolby", "atmos", "30250" -> audio.firstOrNull { it.name.contains("杜比", true) }?.url ?: audio.first().url
            "192", "30280", "132", "30232", "64", "30216" -> {
                val label = if (pref == "30280") "192K" else if (pref == "30232") "132K" else if (pref == "30216") "64K" else pref.uppercase() + "K"
                audio.firstOrNull { it.name.equals(label, true) }?.url ?: audio.first().url
            }
            else -> audio.firstOrNull { it.name.contains(pref, true) }?.url ?: audio.first().url
        }
    }

    /** Parses DASH video/audio renditions (including FLAC/Dolby) and falls back to a single durl file. */
    internal fun parsePlayback(doc: JSONObject, qualityPreference: String = "auto",
                               audioPreference: String = "auto"): StreamSelection {
        if (doc.optBoolean("is_preview") || doc.optInt("is_preview") == 1 || doc.optBoolean("is_preview_video"))
            throw BiliPermissionProblem("当前账号只能试看，请检查哔哩哔哩登录状态与会员权益")
        val dash = doc.optJSONObject("dash")
        if (dash != null) {
            val durationMs = doc.optLong("timelength").takeIf { it in 1000L..86_400_000L }
                ?: dash.optLong("duration").coerceIn(0,86_400)*1000
            val videos = parseVideoCandidates(dash,durationMs,qualityPreference.isBlank() || qualityPreference.equals("auto",true))
            val audio = parseAudioCandidates(dash)
            val primary = chooseVideo(videos, qualityPreference)?.url
            if (!primary.isNullOrBlank()) {
                return StreamSelection(
                    video = videos.map { StreamChoice(it.label,it.url,it.bandwidth,it.height,it.fps,it.index,it.backupUrls) },
                    audio = audio,
                    primaryVideo = primary,
                    primaryAudio = chooseAudio(audio, audioPreference)
                )
            }
        }
        val rows = doc.objects("durl")
        if (rows.size != 1) throw UserProblem("当前账号未获得完整直连地址，请到官方页面观看")
        val target = trackUrls(rows.first()).firstOrNull()
            ?: throw UserProblem("播放地址已失效，请重试")
        return StreamSelection(emptyList(), emptyList(), target, "", target)
    }

    /** An advertised format is a hint, never a playable row. Only display
     * known tier names, and only when the provider states a requirement. */
    internal fun accessHint(doc: JSONObject, tracks: StreamSelection, signedIn: Boolean): String {
        fun JSONObject.enabled(key: String) = optBoolean(key) || optInt(key) == 1
        val visible = tracks.video.map { it.name }.toSet()
        val hints = doc.objects("support_formats").take(48).mapNotNull { row ->
            val id = row.optInt("quality")
            val label = videoQualityLabels[id] ?: return@mapNotNull null
            if (label in visible || id == doc.optInt("quality") && tracks.fallback.isNotEmpty()) return@mapNotNull null
            when {
                row.enabled("need_vip") -> true to id
                !signedIn && row.enabled("need_login") -> false to id
                else -> null
            }
        }
        return listOf(false,true).mapNotNull { vip ->
            val id = hints.filter { it.first == vip }.minByOrNull { videoRank(it.second) }?.second ?: return@mapNotNull null
            videoQualityLabels[id] + if (vip) "需会员" else "需登录"
        }.joinToString(" · ")
    }

    private fun encodeQuery(args: Map<String, Any?>): String = args.entries.joinToString("&") { (key, value) ->
        if (value == null) key else key + "=" + URLEncoder.encode(value.toString(), "UTF-8").replace("+", "%20")
    }

    private fun mergeCookie(session: String, guest: BiliDirectory.Credentials?): String {
        val parts = ArrayList<String>()
        if (session.isNotBlank()) parts += "SESSDATA=$session"
        if (guest != null) {
            val cookie = guest.cookie.trim()
            if (cookie.isNotEmpty()) {
                for (part in cookie.split(';')) {
                    val trimmed = part.trim()
                    if (trimmed.isNotEmpty() && parts.none { it.substringBefore('=').equals(
                            trimmed.substringBefore('='), ignoreCase = true) }) parts += trimmed
                }
            }
        }
        return parts.joinToString("; ")
    }

    private fun localVisitor(store: Vault, personal: Boolean, session: String): BiliDirectory.Credentials? {
        if (!personal || store.flag("private") || store.string("bili.session") != session) return null
        return store.biliDirectory.verifiedCredentials(session)
    }

    private suspend fun guestCredentials(): BiliDirectory.Credentials? {
        if (CinemaData.ready) {
            try {
                return CinemaData.catalog.biliDirectory().credentials()
            } catch (ex: CancellationException) {
                throw ex
            } catch (_: Exception) {
                // Fall back to the process shared guest context below.
            }
        }
        return try {
            BiliDirectory.sharedCredentials()
        } catch (ex: CancellationException) {
            throw ex
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun fetchPlayUrl(
        ugc: Boolean,
        args: Map<String, Any?>,
        headers: Map<String, String>,
        wbiKey: String?,
        store: Vault,
        session: String,
        personal: Boolean
    ): JSONObject {
        suspend fun read(path: String, query: String): JSONObject {
            if (personal && store.string("bili.session") != session) throw UserProblem("账号已切换，请重新打开")
            val response = BiliApi.read("$api$path?$query",headers,timeoutSeconds=10)
            currentCoroutineContext().ensureActive()
            if (personal && store.string("bili.session") != session) throw UserProblem("账号已切换，请重新打开")
            return data(JSONObject(response.text()))
        }
        if (!ugc) {
            return read("/pgc/player/web/playurl", encodeQuery(args))
        }
        if (!wbiKey.isNullOrBlank()) {
            try {
                val signed = BiliDirectory.webQuery(
                    wbiKey,
                    args.mapValues { it.value.toString() },
                    System.currentTimeMillis() / 1000
                )
                return read("/x/player/wbi/playurl", signed)
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: BiliPermissionProblem) {
                throw ex
            } catch (ex: BiliVerificationNeeded) {
                throw ex
            } catch (_: Exception) {
                // Some accounts/CDNs reject WBI playurl; retry the unsigned endpoint.
            }
        }
        return read("/x/player/playurl", encodeQuery(args))
    }

    suspend fun resolve(store: Vault, play: Playback, personal: Boolean = true,
                        episodeId: String = play.currentLine.episodes[play.index].url, owner: Site? = null): Playback {
        val ref = episodeId.split(':')
        if (ref.size != 4 || ref.first() != "bili" || ref.drop(1).any { it.length !in 1..19 || it.toLongOrNull()?.toString() != it } ||
            ref[1].toLong() <= 0 || ref[2].toLong() <= 0 || ref[3].toLong() < 0) throw UserProblem("分集标识无效")
        val revision = store.biliRevision.value
        // Host-managed official playback still belongs to the originating
        // directory. Check every owner, including scripts and future engines.
        val policy = owner?.let { SiteAccounts(store) }
        val consent = if (owner != null) policy?.biliConsent(owner) else null
        val allowed = personal && owner?.fromPeer != true && !store.flag("private") && (policy == null || consent != null)
        fun checkAccess() {
            if (allowed && (revision != store.biliRevision.value || store.flag("private") ||
                owner != null && policy?.biliConsent(owner) != consent))
                throw UserProblem("哔哩哔哩账号已变化，请重试")
        }
        val (_, aid, cid, ep) = ref
        val ugc = ep == "0"
        val qualityPreference = store.string("bili.quality", "auto")
        val audioPreference = store.string("bili.audio", "auto")
        val session = if (allowed) store.string("bili.session") else ""
        val guest = localVisitor(store,allowed,session) ?: guestCredentials()
        checkAccess()
        val cookie = mergeCookie(session, guest)
        val pageReferer = if (ugc) "https://www.bilibili.com/video/av$aid/" else "https://www.bilibili.com/bangumi/play/ep$ep"
        val headers = linkedMapOf(
            "User-Agent" to guest?.userAgent.orEmpty().ifEmpty { BROWSER_UA },
            "Referer" to pageReferer,
            "Origin" to "https://www.bilibili.com"
        )
        if (cookie.isNotBlank()) headers["Cookie"] = cookie
        val args = linkedMapOf<String, Any?>(
            "cid" to cid,
            "qn" to 127,
            "fnval" to 4048,
            "fnver" to 0,
            "fourk" to 1,
            "try_look" to 0
        )
        if (ugc) args["avid"] = aid else {
            args["ep_id"] = ep
            args["support_multi_audio"] = "true"
        }
        val doc = fetchPlayUrl(ugc, args, headers, guest?.key?.takeIf { it.matches(Regex("[a-zA-Z0-9]{64}")) },
            store, session, allowed)
        currentCoroutineContext().ensureActive()
        checkAccess()
        val parsed = parsePlayback(doc, qualityPreference, audioPreference)
        val target = parsed.primaryVideo
        if (!target.web() || !target.startsWith("https://")) throw UserProblem("播放地址已失效，请重试")
        return play.copy(
            stream = target,
            resolvedIndex = play.index,
            // The signed media URL authorizes the CDN. Session cookies belong to
            // the API request only, never to the player, subtitle loader or a download.
            headers = headers.filterKeys { !it.equals("Cookie",true) },
            streamHeaders = emptyMap(),
            danmaku = "$api/x/v1/dm/list.so?oid=$cid",
            streams = parsed.video,
            audioStream = parsed.primaryAudio,
            audioStreams = parsed.audio,
            publicOnly = true,
            manifest = null,
            siteMedia = null,
            biliAccess = BiliAccess(episodeId,revision,allowed,session.isNotBlank(),
                accessHint(doc,parsed,session.isNotBlank()),owner,consent)
        )
    }

    /** A resolved Bili stream can be re-signed after its CDN URL expires (HTTP 403). */
    internal fun refreshable(play: Playback): Boolean {
        val access = play.biliAccess ?: return false
        return access.episodeId.isNotBlank() && play.resolvedIndex == play.index && !play.live &&
            play.cacheId.isEmpty() && play.cast == null
    }

    internal suspend fun refreshPlayback(store: Vault, play: Playback): Playback {
        val access = play.biliAccess ?: throw UserProblem("请重新打开本集")
        if (!refreshable(play) || !access.usable(store) || store.flag("private"))
            throw UserProblem("站点或账号已变化，请重新打开本集")
        val personal = access.allowed && !store.flag("private")
        val updated = resolve(store,play,personal=personal,episodeId=access.episodeId,owner=access.owner)
        currentCoroutineContext().ensureActive()
        if (!access.usable(store) || updated.biliAccess?.usable(store) != true || !refreshable(updated))
            throw UserProblem("账号或站点已变化，请重新打开本集")
        return updated
    }
}
