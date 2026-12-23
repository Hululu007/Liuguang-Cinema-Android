package cn.liuguang.cinema.data

import cn.liuguang.cinema.catalog.settingsDirectory
import cn.liuguang.cinema.player.PreparedManifest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/** Only an explicitly direct URL from a local media component is eligible.
 * Posters in the catalogue, web pages and third-party login prompts never enter here. */
internal object NativePlaylist {
    private val imageSuffix = Regex("""(?i)\.(?:jpg|jpeg|png|webp)$""")
    private val reserved = Regex("""(?i)(?:login|signin|sign-in|passport|qrcode|oauth|authorize)""")
    private val fields = setOf("url","parse","jx","playUrl","header","headers","danmaku","danmu",
        "sub","subtitle","subtitles","subs","flag","from","code","status","msg","message","quality","format","type","ua",
        "parse_extra","click","playerType","timeout","site","jx_url","extra","ext","key","name","title","id","position","values")
    private val publicHints = setOf("user-agent","referer","origin","accept-language","accept")

    fun directValue(site: Site,document: JSONObject): String? {
        if (!site.isSpider || site.fromPeer || site.settingsDirectory || site.recommendationShelf ||
            site.wallpaperDirectory || document.length() > fields.size ||
            document.keys().asSequence().any { it !in fields }) return null
        if (document.text("parse").lowercase() !in setOf("0","false") ||
            document.text("jx").lowercase() !in setOf("","false","0") || document.text("playUrl").isNotBlank() ||
            listOf("code","status").any { document.text(it).lowercase() !in setOf("","0","1","200","ok","success") } ||
            listOf("msg","message").any { document.text(it).lowercase() !in setOf("","ok","success","成功") } ||
            document.text("type").lowercase() !in setOf("","video","m3u8","mpd","hls","0")) return null
        return (document.opt("url") as? String)?.trim()?.takeIf { it.length in 1..16384 && it.none(Char::isISOControl) }
    }

    // A token in an explicitly direct slot is not a URL. Never decode it
    // or send it to a parser. The normal same-episode policy can try a
    // different authorized line on the same site.
    private val opaque = Regex("""[A-Za-z0-9+_-][A-Za-z0-9/+_-]{15,4095}={0,2}""")
    fun isOpaque(value: String) = opaque.matches(value) && !value.startsWith("http",true) &&
        !value.contains("://") && value.any(Char::isDigit) && value.any(Char::isLetter)

    fun candidate(value: String): Boolean {
        val target = value.toHttpUrlOrNull() ?: return false
        return target.fragment == null && imageSuffix.containsMatchIn(target.encodedPath) &&
            !reserved.containsMatchIn(value) && Net.isPublicEndpoint(value)
    }

    /** Bound the body just as for a normal manifest. Seed the same bytes for
     * Media3 so a short-lived URL is not consumed twice. Do not propagate
     * secrets to an unconfirmed asset, even if it looks like a media endpoint. */
    suspend fun load(address: String,headers: Map<String,String>,
                     read: suspend (String,Map<String,String>) -> WebResult = { url,hints ->
                         Net.read(url,hints,limit=PreparedManifest.MAX_BYTES,publicOnly=true,
                             timeoutSeconds=6,singleAttempt=true,allowAnyPort=true)
                     }): PreparedManifest? {
        if (!candidate(address)) return null
        currentCoroutineContext().ensureActive()
        val response = read(address,headers.filterKeys { it.lowercase() in publicHints })
        currentCoroutineContext().ensureActive()
        if (response.code != 200 || response.headers["Content-Range"] != null ||
            !Net.isPublicEndpoint(response.url) || reserved.containsMatchIn(response.url) ||
            response.bytes.size > PreparedManifest.MAX_BYTES) return null
        val mime = PreparedManifest.mime(response.bytes) ?: return null
        return PreparedManifest(address,mime,response.bytes,response.url)
    }
}
