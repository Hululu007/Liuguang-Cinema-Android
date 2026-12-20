package cn.liuguang.cinema.data

import cn.liuguang.cinema.catalog.requiresDirectory
import java.util.Base64
import org.json.JSONObject
import org.json.JSONTokener

/** Kept in memory only for the active sheet or its login round-trip. */
internal class ShareRequest(
    val address: String, val episode: CloudEpisode? = null,
    val site: Site? = null, val playVerified: ((Playback) -> Unit)? = null,
    val useSite: (() -> Unit)? = null
)

/** A locally selected official-file preference applies to the next episode too.
 * An existing account alone should not replace a site's route or proxy. */
internal fun Catalog.linkedCloud(store: Vault, site: Site, request: Playback) =
    if (!hostFilesFirst(site)) null else CloudEpisode.linked(site,request,authorized(site),store.flag("private")) { type ->
        siteAccounts.status(site,LoginSite.of(type)) == SiteAccess.NATIVE && CloudCredentials.saved(store,type)
    }

/** True means that this selection must reach the active component first.
 * The decision is shared by a direct tap and automatic next-episode playback. */
internal fun Catalog.componentFirst(site: Site?, address: String, force: Boolean = false): Boolean {
    if (site == null || site.fromPeer || !site.requiresDirectory) return false
    if (force || !hostFilesFirst(site)) return true
    val provider = CloudShare.parse(address)?.provider ?: return false
    return provider == Provider.UC || siteAccounts.status(site,LoginSite.of(provider)) != SiteAccess.NATIVE
}

/** Keep the catalog's title, queue, selection and clock. A private playback
 * address belongs to this one confirmed file, never to the catalog row. */
internal fun Playback.withCloudFile(file: Playback): Playback {
    require(file.film.site.startsWith("server:") && file.episode.url.web() && !live && cacheId.isBlank())
    val selected = selectEpisode(line,index,start).copy(
        savedDuration=savedDuration, stream=file.episode.url, resolvedIndex=index,
        headers=file.headers, audio=file.audio, driveSubtitles=file.driveSubtitles,
        cloudSource=file.film.site, publicOnly=true
    )
    return selected.copy(driveMedia=file.driveMedia?.forEpisode(file,selected))
}

/**
 * A site may identify a file in a public share, but it never supplies the
 * session, file token, API origin or authority to save it. Those come from
 * the provider's own directory and an explicit user confirmation.
 */
internal class CloudEpisode private constructor(
    val link: CloudShare,
    val fileId: String,
    val parent: String,
    val bytes: Long,
) {
    override fun toString(): String = link.provider.label
    fun matches(item: SharedItem): Boolean = with(item.file) {
        id == fileId && playable() && (bytes == 0L || size == 0L || size == bytes)
    }

    companion object {
        private val identifier = Regex("[a-zA-Z0-9_-]{1,160}")
        private val numeric = Regex("[1-9][0-9]{0,23}")
        private val columns = Regex(
            """([a-fA-F0-9]{32})(\+\+|~~)[a-fA-F0-9]{32}\2([a-fA-F0-9]{12,13})\2[A-Za-z0-9+/_=-]{44}\2([^\r\n]{1,512})"""
        )
        // Share-first five-column native layout. Never use a component's file token, label or session.
        private val shareFirst = Regex("""([a-fA-F0-9]{12,13})\+([a-fA-F0-9]{32})\+[a-fA-F0-9]{32}\+[^+\r\n]{1,16}\+[^\r\n]{16,2048}""")
        private val jsonWrapper = Regex("(?i)^(quark|uc|baidu|ali|alipan)@")

        private val cloudFile = Regex("[a-fA-F0-9]{32}")
        private val cloudCode = Regex("[a-fA-F0-9]{12,13}")
        private val shortBaidu = Regex("1?[a-zA-Z0-9_-]{22}")
        private val shareCode = Regex("[a-zA-Z0-9]{4}")

        // A compact directory row carries a provider and a stringified second
        // record. Interpret only known field layouts; every file and share
        // token still has to come from the official listing.
        private fun compact(row: JSONObject, hint: Provider?): CloudEpisode? {
            if (row.length() !in 2..4 || row.keys().asSequence().any { it !in setOf("a","b","c","d") }) return null
            val type = provider(row.opt("a") as? String ?: return null) ?: return null
            if (type != hint) return null
            val child = when(val data = row.opt("b")) {
                is String -> asObject(data.trim()) ?: return null
                is JSONObject -> data
                else -> return null
            }
            fun string(key: String): String = (child.opt(key) as? String).orEmpty()
            fun number(key: String): String = when (val value = child.opt(key)) {
                is String, is Long, is Int -> value.toString()
                else -> ""
            }
            when (type) {
                Provider.QUARK, Provider.UC -> {
                    if (child.length() != 5 || !child.has("e") || !string("a").matches(cloudFile) ||
                        !string("b").matches(cloudFile) || !string("c").matches(cloudCode) ||
                        string("d").isBlank() || string("a")==string("b")) return null
                    val link = CloudShare.parse(type.web+"s/"+string("c")) ?: return null
                    return CloudEpisode(link,string("a"),"",0)
                }
                Provider.BAIDU -> {
                    val short = string("e")
                    val code = string("f")
                    if (child.length() != 7 || !child.has("g") || string("b").isBlank() ||
                        !number("a").matches(numeric) || !number("c").matches(numeric) || !number("d").matches(numeric) ||
                        !short.matches(shortBaidu) || !child.has("f") || code.isNotBlank() && !code.matches(shareCode)) return null
                    val id = if (short.length==22) "1$short" else short
                    val link = CloudShare.parse(type.web+"s/"+id+if(code.isEmpty()) "" else "?pwd=$code") ?: return null
                    return CloudEpisode(link,number("a"),"",0)
                }
                else -> return null
            }
        }

        private fun provider(value: String): Provider? = when (value.lowercase()) {
            "quark" -> Provider.QUARK
            "uc" -> Provider.UC
            "baidu" -> Provider.BAIDU
            "ali","alipan" -> Provider.ALI
            else -> null
        }

        // Short line labels alone must not turn a title or a settings item
        // into an account prompt. Only consult these while parsing file rows.
        fun lineService(name: String): LoginSite? = LoginSite.detect(name) ?: when {
            "优视" in name || "优汐" in name -> LoginSite.UC
            "夸父" in name -> LoginSite.QUARK
            else -> null
        }

        private fun asObject(text: String): JSONObject? {
            val body = when {
                text.startsWith("{") -> text
                text.startsWith("ey") -> {
                    val bytes = runCatching { Base64.getDecoder().decode(text) }.getOrNull()
                        ?: runCatching { Base64.getUrlDecoder().decode(text) }.getOrNull() ?: return null
                    runCatching { bytes.decodeToString(throwOnInvalidSequence=true) }.getOrNull() ?: return null
                }
                else -> return null
            }
            if (!body.startsWith("{") || !body.endsWith("}")) return null
            // Protocol rows are flat. Bound work for malformed provider data before parsing.
            if (body.count { it == '{' || it == '[' } > 24 || '\u0000' in body) return null
            val parser = JSONTokener(body)
            return runCatching {
                (parser.nextValue() as? JSONObject)?.takeIf { parser.nextClean() == '\u0000' }
            }.getOrNull()
        }

        /** A fully identified native share can open before the component's
         * slow play call. Require both catalog permission and local sign-in. */
        fun linked(site: Site, request: Playback, authorized: Boolean, privateMode: Boolean,
                   saved: (Provider) -> Boolean): CloudEpisode? {
            if (!authorized || privateMode || site.fromPeer || !site.requiresDirectory || request.film.site != site.hash ||
                request.live || request.cacheId.isNotBlank() || request.cast != null || request.stream.isNotEmpty()) return null
            val type = lineService(request.currentLine.name)
            if (type == LoginSite.BILI || type == LoginSite.UC) return null
            val episode = parse(request.episode.url,type?.provider) ?: return null
            // UC repositories can negotiate their own player or present more
            // than one choice. Never preempt that flow, even on an unlabelled line.
            return episode.takeIf { it.link.provider != Provider.UC && saved(it.link.provider) }
        }

        fun parse(raw: String, hint: Provider?): CloudEpisode? {
            if (raw.length !in 16..8192 || hint?.server == true) return null
            val text = raw.trim()
            if (hint == Provider.QUARK || hint == Provider.UC) {
                shareFirst.matchEntire(text)?.groupValues?.let { parts ->
                    val link = CloudShare.parse(hint.web+"s/"+parts[1]) ?: return null
                    return CloudEpisode(link,parts[2],"",0)
                }
                columns.matchEntire(text)?.groupValues?.let { parts ->
                    val link = CloudShare.parse(hint.web+"s/"+parts[3]) ?: return null
                    val parent = if (parts[2] == "++") parts[4].takeIf {
                        it == "0" || it.matches(Regex("[a-fA-F0-9]{32}"))
                    } ?: return null else ""
                    return CloudEpisode(link,parts[1],parent,0)
                }
            }
            val wrapper = jsonWrapper.find(text)
            val indicated = wrapper?.let { provider(it.groupValues[1]) }
            if (indicated != null && hint != null && indicated != hint) return null
            val row = asObject(text.drop(wrapper?.value?.length ?: 0)) ?: return null
            if (row.has("a") && row.has("b")) return compact(row,hint ?: indicated)
            var ambiguous = false
            fun field(vararg keys: String): String {
                val values = keys.filter { !row.isNull(it) }.map { key ->
                    when (val value = row.opt(key)) {
                        is Int, is Long, is String -> value.toString().trim()
                        else -> { ambiguous = true; "" }
                    }
                }.filter(String::isNotBlank).distinct()
                if (values.size > 1) ambiguous = true
                return values.firstOrNull().orEmpty()
            }

            val address = field("share_url","shareUrl")
            val direct = if (address.isBlank()) null else CloudShare.parse(address) ?: return null
            val declared = field("provider","panType").takeIf { it.isNotEmpty() }?.let { provider(it) ?: return null }
            val flag = lineService(row.optString("flag").take(80))?.provider
            val schema = when {
                row.has("surl") && row.has("fs_id") && row.has("uk") && row.has("share_id") -> Provider.BAIDU
                row.has("sId") && row.has("drive_id") && row.has("parent_file_id") &&
                    row.optString("file_id").matches(Regex("[0-9a-fA-F]{40}")) -> Provider.ALI
                else -> null
            }
            val type = listOfNotNull(hint,indicated,direct?.provider,declared,flag,schema)
                .distinct().singleOrNull() ?: return null
            val id: String
            val parent: String
            val short: String
            when (type) {
                Provider.BAIDU -> {
                    id = field("fs_id","fsId","fid")
                    if (!id.matches(numeric)) return null
                    parent = ""
                    val surl = field("surl")
                    short = when {
                        surl.isBlank() -> direct?.id ?: return null
                        direct != null && (surl == direct.id || "1"+surl == direct.id) -> direct.id
                        direct != null -> return null
                        surl.length == 22 -> "1"+surl
                        surl.length == 23 && surl.startsWith('1') -> surl
                        else -> return null
                    }
                }
                Provider.QUARK,Provider.UC -> {
                    id = field("fid","file_id","fileId")
                    parent = field("pdir_fid","pdirFid").ifEmpty { "0" }
                    short = field("pwd_id","pwdId","share_id","shareId","sId").ifEmpty { direct?.id ?: return null }
                }
                Provider.ALI -> {
                    id = field("file_id","fileId")
                    parent = field("parent_file_id","parentFileId").ifEmpty { direct?.folder.orEmpty() }
                    short = field("share_id","shareId","sId").ifEmpty { direct?.id ?: return null }
                    if (!direct?.folder.isNullOrEmpty() && direct?.folder != parent) return null
                }
                else -> return null
            }
            if (!short.matches(identifier) || !id.matches(identifier) || id == "0" ||
                parent.isNotEmpty() && (!parent.matches(identifier) || id == parent)) return null
            val secret = field("share_pwd","passcode","pwd","sharePwd")
            val length = field("file_size","fileSize","size")
            val size = if (length.isEmpty()) 0L else length.toLongOrNull()?.takeIf { it >= 0 } ?: return null
            if (ambiguous || secret.isNotEmpty() && !secret.matches(Regex("[a-zA-Z0-9_-]{1,64}"))) return null
            val link = direct ?: CloudShare.parse(type.web+"s/"+short) ?: return null
            if (link.id != short || link.code.isNotBlank() && secret.isNotEmpty() && link.code != secret) return null
            val result = if (secret.isEmpty() || link.code.isNotEmpty()) link
                else CloudShare.parse(link.official+"?pwd="+secret) ?: return null
            return CloudEpisode(result,id,parent,size)
        }
    }
}
