package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.ui.SpiderActionParser
import org.json.JSONObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** Only coarse shapes for test guest episodes. Never emit a URL, opaque ID,
 * value, title, server message, share code or account information. */
internal object CloudShapeAudit {
    private val fields = setOf("share_id","shareId","shareid","file_id","fileId","fileid","fid","fs_id",
        "share_fid_token","pwd_id","pwdId","surl","share_url","shareUrl","file_name","fileName","filename",
        "file_size","size","path","url","dir","fid_token","token","stoken","passcode","share_pwd","code",
        "pdir_fid","parent_file_id","parentId","name","id","type","provider","pan","pwd","data","ext","link",
        "folder_id","folderId","drive_id","driveId","position","format","headers","header","from","category")
    private val glossary = (fields + listOf("sharePwd","share","shareKey","passCode","password","shareLink","extractCode",
        "shareToken","fileToken","shareFidToken","shareFileId","fidToken","fileIndex","fileSize","pwd","shareUrl","parent",
        "stoken","isDir","fsid","sharePdirFid","shortUrl","pDirFid","file","shareFrom","drive","panType","flag",
        "s","k","d","i","p","t","f","a","b","c","e","g","uk","filePath","shareCode","order","title","userId","safeId",
        "quark","uc","q","u","w","x","y","z","h","j","m","n","o","r","l","v","sharePwdId","surlId")).map {
        it.lowercase().replace("_","")
    }.toSet()

    private fun decode(raw: String): String? {
        if (raw.length !in 12..8192) return null
        val bytes = runCatching { java.util.Base64.getDecoder().decode(raw) }.getOrNull()
            ?: runCatching { java.util.Base64.getUrlDecoder().decode(raw) }.getOrNull() ?: return null
        return runCatching { bytes.decodeToString(throwOnInvalidSequence=true) }.getOrNull()
            ?.takeIf { s -> s.none { it.isISOControl() && !it.isWhitespace() } }
    }

    private fun shape(text: String): String {
        val raw = text.trim().take(8192)
        val inner = decode(raw)
        val value = inner ?: raw
        val json = if (value.startsWith("{")) runCatching { JSONObject(value) }.getOrNull() else null
        val structure = when {
            value.isBlank() -> "empty"
            json != null -> "object"
            value.startsWith("[") -> "array"
            value.web() -> "url"
            value.all(Char::isDigit) -> "number"
            value.all(Char::isLetterOrDigit) -> "code"
            else -> "other"
        }
        val names = if (json == null) "" else fields.filter { json.has(it) }.joinToString(",")
        val separators = listOf("~","|","*","+","@","_","/","#",":",";","-","&",",","$").mapIndexedNotNull { i,c ->
            val n = value.count { it==c[0] }
            if (n in 1..14) i.toString()+"x"+n else null
        }.joinToString(",")
        return (if(inner!=null) "wrapped-" else "")+structure+"/f="+names+"/s="+separators+
            "/official="+(CloudShare.parse(value)?.provider?.name ?: "none")
    }

    private fun labels(text: String): String {
        val normalized = java.text.Normalizer.normalize(text,java.text.Normalizer.Form.NFKC)
        return listOf("uc","优视","夸","百度","baidu","度盘","阿里","ali","quark","网盘","移动","天翼","迅雷",
            "盘","云","BD","QK","优","C","U","Q","A","B","百","度","阿","里","克","视","汐","猫","大","鱼","巴",
            "橙","蓝","红","小","米","⚡","✅","🔵","🟠","🟢","🔴","㊙","🅰","🅱","🐟","🐿","🐱","🟣","🔶","🌐","☁","💾",
            "💿","💎","极速","原画","4K","VIP","壹","壳","盘古","飞","父","地","普","客","讯","区","度娘","千","库")
            .mapIndexedNotNull { index, item -> if (normalized.contains(item,true)) index else null }.joinToString(".")
    }

    private fun componentFields(samples: List<String>): String {
        val raw = samples.first().take(8192)
        val part = if (raw.substringBefore('@').lowercase() in listOf("quark","uc","ali","baidu")) raw.substringAfter('@') else raw
        val decoded = decode(part) ?: part
        val json = decoded.takeIf { it.startsWith("{") }?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (json != null) {
            val share = CloudShare.parse(json.optString("share_url"))
            val id = json.optString("fid")
            val known = Regex("(?i)^(?:share|shared|shar|file|flag|parent|fid|fs|pwd|code|id|pan|dir|url|web|short|sub|access|pass|ext|data|key|link|drive|p|token|type|meta|user|old|ali|root|title|quark|uc|md5|cid|info|cloud|is|api|name|from|save|path|s|item|category|owner|index|size|pc|play|task|idx|to|origin|original|no|status|list|time|attr|obj|local|sort|content|mime|down|download|value|video|movie|channel|auth|identify|public|series|tv|box|identifier|res|uri|password|vip|f|passwd|pid|disk|tag|copy|object|sign|mark|str|group|client|current|ref|extra|seek|folder|track|vid|media|target|site|config|display|close|open|out|state|label|source|bd|baidu|sid|detail|asset|remote|provider|server|episode|_){1,4}$")
            val keys = json.keys().asSequence().take(24).joinToString(",") { key ->
                val v = json.optString(key)
                val kind = when {
                    v.isEmpty() -> "empty"
                    v.all(Char::isDigit) -> "num"
                    v.matches(Regex("[0-9a-fA-F]+")) -> "hex"
                    v.web() -> "url"
                    v.matches(Regex("[0-9a-zA-Z_-]+")) -> "id"
                    else -> "other"
                }
                val name = key.lowercase().replace("_","").takeIf { it in glossary }
                    ?: key.takeIf { it.length <= 22 && known.matches(it) } ?: "?"
                name+"."+kind+(if(v.length<=64) v.length.toString() else "long")
            }
            return " flagType="+SpiderActionParser.detectLoginSite(json.optString("flag"))+" icons="+labels(json.optString("flag"))+" keys="+keys+" exact=" + (id.matches(Regex("[1-9][0-9]{0,23}"))) +
                " codeGiven=" + (!share?.code.isNullOrEmpty()) +
                " surlMatch=" + (share?.id?.removePrefix("1") == json.optString("surl").removePrefix("1"))
        }
        val delimiter = when {
            raw.contains("++") -> "++"
            raw.contains("**") -> "**"
            raw.contains("||") -> "||"
            raw.contains("~") -> "~"
            raw.count { it=='@' } == 1 -> "@"
            raw.count { it == '+' } in 3..15 -> "+"
            else -> return ""
        }
        val lists = samples.map { it.take(8192).split(delimiter,limit=14) }
        val pieces = lists.first()
        return " columns=" + pieces.size + " parts=" + pieces.mapIndexed { index, value ->
            val kind = when {
                value.isEmpty() -> "blank"
                value.all { it in '0'..'9' } -> "num"
                value.matches(Regex("[0-9a-fA-F]+")) -> "hex"
                value.matches(Regex("[0-9a-zA-Z_-]+")) -> "id"
                value.web() -> "url"
                else -> "other"
            }
            val size = if (value.length <= 64) value.length.toString() else "long"
            val stable = lists.all { it.getOrNull(index) == value }
            kind + size + if (stable) "c" else "v"
        }.joinToString(",")
    }

    suspend fun verify(film: Film, source: Catalog, checkRoute: Boolean, sample: java.io.File?,
                       log: (String)->Unit) {
        val tried = mutableSetOf<Provider>()
        val advertised = mutableSetOf<Provider>()
        for ((index,line) in film.lines.take(12).withIndex()) {
            val raw = line.episodes.firstOrNull()?.url ?: continue
            val hint = CloudEpisode.lineService(line.name)?.provider
            val declared = CloudEpisode.parse(raw,hint)
            if ((declared?.link?.provider ?: hint)?.let { !advertised.add(it) } == true) continue
            val resolved = if (checkRoute) {
                try {
                    withTimeoutOrNull(10_000L) {
                        source.preparePlayback(Playback(film,index))
                        log("line=$index route=direct")
                        true
                    } ?: log("line=$index route=timeout")
                    null
                } catch (e: SitePlaybackInteractionException) {
                    val message = runCatching { JSONObject(e.payload).optString("msg") }.getOrDefault("")
                    val target = e.linkedEpisode()
                    log("line=$index route=notice login=" + LoginSite.detect(message) +
                        " linked=" + target?.link?.provider + " plain=" +
                        (runCatching { JSONObject(e.payload).optString("type") }.getOrNull()=="msg"))
                    target
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { log("line=$index route=" + e.javaClass.simpleName.take(42)); null }
            } else null
            val match = resolved ?: declared ?: continue
            val provider = match.link.provider
            if (!tried.add(provider)) continue
            if (provider == Provider.BAIDU) {
                log("provider=$provider check=parsed-auth-required")
                if (sample != null && match.link.code.isEmpty() &&
                    match.link.id.matches(Regex("1[a-zA-Z0-9_-]{22}")) &&
                    match.fileId.matches(Regex("[1-9][0-9]{0,23}")) && sample.createNewFile()) {
                    // Only public identifiers for a read-only test. Never a URL,
                    // passcode, remote header, site token, name or cookie.
                    sample.writeText(match.link.id+"\n"+match.fileId)
                    log("provider=$provider public-sample=ready")
                }
                continue
            }
            var phase = "token"
            val result = try {
                withTimeoutOrNull(18_000L) {
                    var directories = 0
                    val api = ShareBrowser(match.link,null,http=ShareTransport { url,headers,body ->
                        check("Cookie" !in headers && "Authorization" !in headers)
                        if (phase == "listing") directories++
                        Net.read(url,headers,limit=3*1024*1024,publicOnly=true,follow=false,
                            method=if(body==null) "GET" else "POST",body=body,singleAttempt=true)
                    })
                    api.connect(match.link.code)
                    phase = "listing"
                    val landing = api.open(match)
                    val status = if (landing.selection != null) "exact-file" else "missing-file"
                    "$status pages=$directories folders=" + landing.root.items.count { it.file.directory } +
                        " files=" + landing.root.items.count { !it.file.directory }
                } ?: "timeout-$phase"
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { "$phase-" + e.javaClass.simpleName.take(42) }
            log("provider=$provider check=$result")
        }
        if (tried.isEmpty()) log("check=no-recognized-share")
    }

    fun episode(film: Film,log: (String)->Unit) {
        log("cloud-card="+shape(film.id)+" textLink="+(CloudShare.parse(film.description)?.provider?.name ?: "none"))
        for ((n,line) in film.lines.take(18).withIndex()) {
            val first = line.episodes.firstOrNull() ?: continue
            val provider = SpiderActionParser.detectLoginSite(line.name)
            val flags = labels(line.name)
            log("drive-line=$n service=$provider episodes=" + line.episodes.size + " flags="+flags+" form=" + shape(first.url) +
                componentFields(line.episodes.take(4).map { it.url }))
        }
    }
}
