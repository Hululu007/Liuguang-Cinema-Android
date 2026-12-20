package cn.liuguang.cinema.player

import android.content.Context
import androidx.core.net.toUri
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

/** Keep signed addresses in memory only and out of labels, logs and export files. */
internal class CaptionTrack(val title:String, val value:String, val file:RemoteFile?=null, val bili:Boolean=false)

internal object CaptionSources {
    private val ref = Regex("bili:([1-9][0-9]{0,18}):([1-9][0-9]{0,18}):[0-9]{1,19}")
    private val code=Regex("BV[a-zA-Z0-9]{10}|(?:av|ss|ep)[1-9][0-9]{0,18}")
    private fun label(text:String, default:String)=text.trim().filterNot(Char::isISOControl).take(80)
        .takeIf { it.isNotBlank() && "://" !in it && '?' !in it } ?: default
    private fun remote(value:String):String? {
        val url=if (value.startsWith("//")) "https:$value" else value
        if (url.length !in 9..16384) return null
        val parsed=url.toHttpUrlOrNull() ?: return null
        if (!Net.publicTarget(parsed) || parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
        return parsed.toString()
    }

    fun provided(item:Playback):List<CaptionTrack> {
        if (item.film.site=="local" && item.film.localSubtitles.isNotEmpty()) {
            return item.film.localSubtitles.entries.filter { it.value.startsWith("content://") }
                .sortedByDescending { it.value==item.subtitle }.take(12).map { CaptionTrack(it.key,it.value) }
        }
        if (item.driveSubtitles.isNotEmpty() && item.film.site.startsWith("server:")) {
            return item.driveSubtitles.take(12).filter { !it.directory && CaptionFiles.matches(item.film.name,it.name) }
                .map { CaptionTrack(it.name,"",it) }
        }
        val raw=item.subtitle.trim()
        if (raw.isEmpty() || raw.length>CaptionFiles.LIMIT) return emptyList()
        if (raw.startsWith("content://")) return if (item.film.site=="local") listOf(CaptionTrack("本地字幕",raw)) else emptyList()
        val result=mutableListOf<CaptionTrack>()
        fun add(name:String, value:String) {
            val url=remote(value.trim()) ?: return
            if (result.size<24 && result.none { it.value==url }) result+=CaptionTrack(label(name,"来源字幕 ${result.size+1}"),url)
        }
        fun add(row:JSONObject) {
            add(row.text("name").ifBlank { row.text("label") }.ifBlank { row.text("lang") }.ifBlank { row.text("lan_doc") },
                row.text("url").ifBlank { row.text("src") }.ifBlank { row.text("file") }.ifBlank { row.text("subtitle_url") })
        }
        when {
            raw.startsWith("[") && ("\nDialogue:" in raw || raw.startsWith("[Script Info]",true)) ->
                return listOf(CaptionTrack("来源字幕",raw))
            raw.startsWith("[") || raw.startsWith("{") -> {
                val json=runCatching { RepositoryInput.normalizeJson(raw) }.getOrNull() ?: return emptyList()
                val obj=if (json.startsWith("{")) runCatching { JSONObject(json) }.getOrNull() else null
                if (obj?.has("body")==true) return listOf(CaptionTrack("来源字幕",raw))
                val rows=obj?.optJSONArray("subtitles") ?: obj?.optJSONArray("tracks")
                    ?: runCatching { JSONArray(json) }.getOrNull()
                if (rows==null && obj!=null) add(obj)
                if (rows!=null) for (i in 0 until minOf(24,rows.length())) {
                    when (val row=rows.opt(i)) {
                        is JSONObject -> add(row)
                        is String -> add("",row)
                    }
                }
            }
            raw.contains("-->") || raw.contains("Dialogue:") -> return listOf(CaptionTrack("来源字幕",raw))
            else -> for (entry in raw.split(Regex("""#(?=[^#]{0,40}[$]https?://)|#(?=https?://)"""),limit=24)) {
                if (entry.web() || entry.startsWith("//")) add("",entry)
                else add(entry.substringBefore('$'),entry.substringAfter('$',""))
            }
        }
        return result
    }

    fun biliTracks(data:JSONObject):List<CaptionTrack> =
        data.optJSONObject("subtitle")?.objects("subtitles").orEmpty().asSequence().mapNotNull {
            val value=remote(it.text("subtitle_url"))?.takeIf { url -> url.startsWith("https://") } ?: return@mapNotNull null
            CaptionTrack(label(it.text("lan_doc").ifBlank { it.text("lan") },"在线字幕"),value,bili=true)
        }.distinctBy { it.value }.take(24).toList()

    fun reference(item:Playback):String? {
        item.biliAccess?.let { return it.episodeId }
        val original=item.currentLine.episodes.getOrNull(item.index)?.url.orEmpty()
        return original.takeIf(ref::matches) ?: BiliWebPage.parse(original)?.address
    }

    suspend fun match(store:Vault,item:Playback,term:String):List<CaptionTrack> = withContext(Dispatchers.IO) {
        val target=term.trim()
        val revision=store.biliRevision.value
        val personal=!store.flag("private") && item.biliAccess?.allowed!=false &&
            (!CinemaData.ready || CinemaData.catalog.find(item.film.site)?.fromPeer!=true)
        fun checkAccount() {
            if (personal && (revision!=store.biliRevision.value || store.flag("private")))
                throw UserProblem("账号或隐私模式已变化，请重新查找字幕")
        }
        val token=reference(item).takeIf { target.isBlank() }
        val key=when {
            token!=null && token.matches(ref) -> token
            token!=null -> BiliClient.resolveSubtitlePage(store,requireNotNull(BiliWebPage.parse(token)),personal)
            else -> {
                val title=target.ifEmpty { CommentMatcher.title(item) }
                if (title.isEmpty() || title.contains("://")) throw UserProblem("请输入片名或哔哩哔哩节目编号")
                val id=if (code.matches(title)) title else {
                    val results=CommentCatalog().search(title,listOf(CommentSource.Bili))
                    if (results.failures.isNotEmpty()) throw UserProblem("在线字幕搜索暂不可用，也可以输入节目编号")
                    CommentMatcher.choose(results.shows,title,item.film.year,CommentEdition(item)).singleOrNull()?.id
                        ?: throw UserProblem("未找到唯一匹配的节目，可改用 BV 或 ss 编号")
                }
                checkAccount()
                val detail=BiliClient.detail(store,Film("bili",id,title),personal)
                val list=detail.lines.firstOrNull()?.episodes.orEmpty()
                val wanted=CommentMatcher.episodeNumber(item)
                val entry=when {
                    id.startsWith("ep") -> list.singleOrNull { it.url.substringAfterLast(':')==id.drop(2) }
                    wanted!=null -> list.singleOrNull { CommentCatalog.number(it.name)==wanted }
                        ?: list.singleOrNull { it.publicPart==wanted }
                    item.currentLine.episodes.size<=1 -> list.singleOrNull()
                    else -> null
                }
                entry?.url ?: throw UserProblem("未能确认当前分集，可输入对应的 ep 编号")
            }
        }
        val parts=ref.matchEntire(key)?.groupValues ?: throw UserProblem("无效的节目编号")
        val aid=parts[1].toLongOrNull() ?: throw UserProblem("无效的节目编号")
        val cid=parts[2].toLongOrNull() ?: throw UserProblem("无效的分集编号")
        checkAccount()
        biliTracks(BiliClient.subtitleData(store,aid,cid,personal)).also { checkAccount() }
    }

    suspend fun read(context:Context,store:Vault,item:Playback,track:CaptionTrack):String = withContext(Dispatchers.IO) {
        val selected=track.file
        if (selected!=null) {
            if (selected !in item.driveSubtitles || !CaptionFiles.matches(item.film.name,selected.name))
                throw UserProblem("字幕与当前文件不符")
            val source = item.cloudSource.ifEmpty { item.film.site }
            if (item.driveMedia?.usable(item) == false) throw UserProblem("网盘账号已切换")
            val account=Account.read(store).singleOrNull { it.source==source } ?: throw UserProblem("网盘账号已切换")
            val resolved=Servers.play(account,selected,store)
            val bytes = if (resolved.driveMedia != null) Net.withinBudget(10_000) {
                val req = okhttp3.Request.Builder().url(resolved.episode.url).build()
                val call = MediaNetwork.driveClient(resolved).newCall(req)
                with(Net) { call.fetch(CaptionFiles.LIMIT).second.bytes }
            } else Net.read(resolved.episode.url,resolved.headers,CaptionFiles.LIMIT,
                publicOnly=!account.type.server,timeoutSeconds=10,follow=!account.type.server).bytes
            ensureActive()
            if (resolved.driveMedia?.usable(resolved) == false ||
                Account.read(store).none { it.source==account.source && it.sameIdentityAs(account) }) throw UserProblem("网盘账号已切换")
            return@withContext CaptionFiles.decode(bytes)
        }
        val raw=track.value
        when {
            raw.startsWith("content://") && item.film.site=="local" -> MediaExtras.readText(context,raw.toUri())
            raw.web() -> {
                // No playback headers or credentials are copied to arbitrary subtitle hosts.
                val headers=if (track.bili) mapOf("Referer" to "https://www.bilibili.com/") else emptyMap()
                CaptionFiles.decode(Net.read(raw,headers,CaptionFiles.LIMIT,publicOnly=true,timeoutSeconds=10).bytes)
            }
            else -> raw
        }
    }
}
