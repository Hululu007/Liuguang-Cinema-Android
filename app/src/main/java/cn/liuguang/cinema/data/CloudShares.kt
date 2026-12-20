package cn.liuguang.cinema.data

import kotlinx.coroutines.*
import okhttp3.Cookie
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.RequestBody
import org.json.JSONArray
import org.json.JSONObject

private val cloudId = Regex("[a-zA-Z0-9_-]{1,160}")
private val numericId = Regex("[0-9]{1,24}")

/** Short-lived. Share codes, tokens and source URLs do not belong in the library. */
internal class CloudShare private constructor(val provider: Provider, val id: String, val folder: String, val code: String) {
    val official get() = provider.web + "s/" + id + if (folder.isBlank()) "" else "/folder/$folder"
    override fun toString() = provider.label
    companion object {
        private val address = Regex("""(?i)https?://[^\s<>"'，。；（）、【】]+""")
        private val extraction = Regex("""(?:提取码|提取密码|访问码|密码|口令)\s*[:：=]?\s*([a-zA-Z0-9_-]{1,64})(?![a-zA-Z0-9_-])""")
        fun parse(raw: String): CloudShare? {
            if (raw.length > 8192) return null
            val stripped = raw.trim().let {
                if (it.startsWith("push://", true)) it.substring(7).trim() else it
            }
            if (!stripped.contains("http",true)) return null
            val urls = address.findAll(stripped).take(2).toList()
            // Never attach one share's passcode to another link.
            val token = urls.singleOrNull() ?: return null
            val text = token.value.trimEnd('.',',',')',']',';')
            if (text.contains('\\') || text.substringAfter("://").substringBefore('/').contains('@')) return null
            val url = text.toHttpUrlOrNull() ?: return null
            if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.port != if (url.isHttps) 443 else 80) return null
            val type = when (url.host) {
                "pan.quark.cn" -> Provider.QUARK
                "drive.uc.cn" -> Provider.UC
                "alipan.com","www.alipan.com","aliyundrive.com","www.aliyundrive.com" -> Provider.ALI
                "pan.baidu.com","yun.baidu.com" -> Provider.BAIDU
                else -> return null
            }
            val path = url.pathSegments.dropLastWhile { it.isEmpty() }
            val id = when {
                type == Provider.BAIDU && path == listOf("share","init") -> {
                    val short = url.queryParameter("surl")?.takeIf { it.matches(cloudId) } ?: return null
                    if (short.startsWith("1")) short else "1$short"
                }
                path.size == 2 && path.first() == "s" -> path[1]
                type == Provider.ALI && path.size == 4 && path[0] == "s" && path[2] == "folder" -> path[1]
                else -> return null
            }
            val folder = path.getOrNull(3).orEmpty()
            if (!id.matches(cloudId) || folder.isNotEmpty() && !folder.matches(cloudId)) return null
            val code = listOf("pwd","passcode","share_pwd").firstNotNullOfOrNull { url.queryParameter(it) }
                ?: extraction.find(stripped.removeRange(token.range))?.groupValues?.get(1).orEmpty()
            if (code.length > 64 || code.any(Char::isISOControl)) return null
            return CloudShare(type,id,folder,code)
        }
    }
}

/** The provider assigns a different file ID to a personal copy. Reopening a
 * verified share must not submit another transfer. Keep only bounded, local
 * encrypted receipts, never a session, playback URL, name or share token. */
internal object DriveCopies {
    private const val KEY = "drive.copies"
    private const val LIMIT = 256

    fun index(account: Account, share: CloudShare, file: RemoteFile): String? {
        if (account.type != share.provider || account.type.server || account.id.isBlank() ||
            file.directory || file.size <= 0 || !file.id.matches(cloudId)) return null
        return listOf(account.type.name,account.id,share.id,file.id,file.size.toString(),file.name)
            .joinToString("\u0000").sha256()
    }

    fun find(store: Vault, key: String?, file: RemoteFile): RemoteFile? {
        if (key == null || store.flag("private")) return null
        val id = store.json(KEY).optString(key)
        if (id == "0" || !id.matches(cloudId)) return null
        return file.copy(id=id)
    }

    fun remember(store: Vault, key: String?, id: String) {
        if (key == null || id == "0" || !id.matches(cloudId)) return
        synchronized(store) {
            if (store.flag("private")) return
            store.update(KEY) { rows ->
                rows.remove(key)
                while (rows.length() >= LIMIT) rows.remove(rows.keys().next())
                rows.put(key,id)
            }
        }
    }

    fun forget(store: Vault, key: String, id: String) = synchronized(store) {
        if (store.json(KEY).optString(key) == id) store.update(KEY) { it.remove(key) }
    }
}

internal class SharedItem(val file: RemoteFile, val token: String = "", val path: String = "", val parent: String = "0")
internal class SharedPage(val items: List<SharedItem>, val next: String)
internal class ShareLanding(val root: SharedPage, val selection: SharedItem? = null)
internal fun interface ShareTransport {
    suspend fun request(url: String, headers: Map<String,String>, body: RequestBody?): WebResult
}

/** Only fixed official HTTPS endpoints receive share codes. The source site never receives an account. */
internal class ShareBrowser(private val link: CloudShare, private val account: Account?,
    private val current: () -> Boolean = { true },
    private val http: ShareTransport = ShareTransport { url,headers,body ->
        if (body == null && url.startsWith("https://pan.baidu.com/s/")) {
            // Inspect a verification redirect locally. Never forward account headers.
            Net.exchange(url,headers=headers,limit=3*1024*1024,publicOnly=true,follow=false)
        } else Net.read(url,headers,limit = 3 * 1024 * 1024,publicOnly = true,follow = false,
            method = if (body == null) "GET" else "POST",body = body,singleAttempt = body != null)
    }) {
    init { require(account == null || account.type == link.provider) }
    private val provider = link.provider
    private val referer = if (provider == Provider.BAIDU)
        mapOf("Referer" to provider.web,"User-Agent" to Servers.BAIDU_DLINK_UA)
    else mapOf("Referer" to provider.web)
    private val credentials get() = referer + ("Cookie" to (account?.secret ?: throw UserProblem("请先连接${provider.label}")))
    private var token = ""
    private var baiduCookie = ""
    private var owner = ""
    private var share = ""
    private var bds = ""
    private val saved = java.util.concurrent.ConcurrentHashMap<String,RemoteFile>()
    private val offered = mutableSetOf<SharedItem>()
    private val submitted = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val preparing = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private suspend fun checkSession() {
        currentCoroutineContext().ensureActive()
        if (!current()) throw UserProblem("账号已变更，请重新打开分享")
    }

    // Guard each request, including folder creation and polling, even when an
    // earlier transport ignored cancellation. Only the transfer itself is final.
    private suspend fun send(url: String, headers: Map<String,String>, body: RequestBody?,
                             submit: String? = null): WebResult {
        checkSession()
        if (submit != null && !submitted.add(submit)) throw UserProblem("已提交过此文件，请到网盘查看结果")
        val result = http.request(url,headers,body)
        checkSession()
        return result
    }
    private fun drive(action: String): String = when (provider) {
        Provider.UC -> "https://pc-api.uc.cn/1/clouddrive/$action?pr=UCBrowser&fr=pc"
        Provider.QUARK -> "https://drive-pc.quark.cn/1/clouddrive/$action?pr=ucpro&fr=pc"
        else -> error("Unexpected provider")
    }
    private fun baidu(action: String) = "https://pan.baidu.com/$action?channel=chunlei&web=1&app_id=250528"
    private suspend fun json(url: String, headers: Map<String,String> = referer, body: RequestBody? = null,
                             submit: String? = null): JSONObject {
        val value = JSONObject(send(url,headers,body,submit).text())
        if (value.optInt("status",200) !in 200..299 || value.optInt("code",0) != 0 || value.optInt("errno",0) != 0)
            throw UserProblem("网盘未接受请求，请核对提取码、登录状态和分享权限")
        return value
    }

    suspend fun connect(code: String) {
        require(code.length <= 64 && code.none(Char::isISOControl))
        when (provider) {
            Provider.QUARK,Provider.UC -> {
                val body = JSONObject().put("pwd_id",link.id).put("passcode",code)
                token = json(drive("share/sharepage/token"),body = body.body()).optJSONObject("data")?.text("stoken").orEmpty()
            }
            Provider.ALI -> token = json("https://api.alipan.com/v2/share_link/get_share_token",
                body = JSONObject().put("share_id",link.id).put("share_pwd",code).body()).text("share_token")
            Provider.BAIDU -> {
                var cookie = credentials.getValue("Cookie").split(';').map(String::trim)
                    .filterNot { it.startsWith("BDCLND=",true) || it.isEmpty() }.joinToString("; ")
                if (cookie.isEmpty()) throw UserProblem("请先登录百度网盘")
                if (code.isNotEmpty()) {
                    val url = urlParams(baidu("share/verify"),"surl" to link.id.removePrefix("1"),"t" to System.currentTimeMillis())
                    val data = send(url,referer + ("Cookie" to cookie),FormBody.Builder().add("pwd",code).add("vcode","").add("vcode_str","").build())
                    if (JSONObject(data.text()).optInt("errno",-1) != 0) throw UserProblem("分享验证未通过，请在百度网盘确认")
                    val key = Cookie.parseAll(url.toHttpUrl(),data.headers).firstOrNull { it.name == "BDCLND" }?.value
                        ?: throw UserProblem("需要在百度网盘验证分享")
                    cookie += "; BDCLND=$key"
                }
                val response = send(link.official,referer + ("Cookie" to cookie),null)
                if (response.code in 300..399) {
                    val next = response.headers["Location"]?.let { link.official.toHttpUrl().resolve(it) }
                    if (next != null && next.isHttps && next.host == "pan.baidu.com" && next.port == 443 &&
                        next.encodedPath in setOf("/share/init","/wap/init"))
                        throw UserProblem("百度网盘要求验证此分享，请填写提取码或在官网确认")
                    throw UserProblem("百度网盘要求跳转，请在官网确认分享")
                }
                if (response.code != 200) throw UserProblem("百度网盘未返回分享页，请稍后重试")
                val page = response.text()
                owner = baiduField(page,"share_uk").ifEmpty { baiduField(page,"uk") }
                share = baiduField(page,"shareid")
                bds = baiduField(page,"bdstoken")
                if (!owner.matches(numericId) || !share.matches(numericId)) throw UserProblem("需要在百度网盘确认分享或完成验证")
                baiduCookie = cookie
                return
            }
            else -> throw UserProblem("暂不支持这个分享平台")
        }
        if (token.isBlank() || token.length > 8192 || token.any(Char::isISOControl))
            throw UserProblem("分享已失效或提取码不正确")
    }

    private fun baiduField(text: String, key: String) =
        Regex("""["']$key["']\s*:\s*["']?([a-zA-Z0-9_-]{1,160})""").find(text)?.groupValues?.get(1).orEmpty()

    suspend fun list(parent: SharedItem? = null, marker: String = ""): SharedPage {
        require(parent == null || parent in offered && parent.file.directory)
        return directory(parent?.file?.id.orEmpty(), parent?.path, marker)
    }

    /**
     * Resolve an exact advertised episode inside this share. A folder hint from
     * the component belongs only to a token-scoped public listing, never to the
     * user's personal drive. For services using paths, traverse official rows.
     * Stop early on broad shares and let the user navigate manually.
     */
    suspend fun open(episode: CloudEpisode?): ShareLanding {
        require(episode == null || episode.link === link)
        val root = list()
        if (episode == null) return ShareLanding(root)
        fun match(page: SharedPage) = page.items.singleOrNull(episode::matches)?.let { ShareLanding(root,it) }
        match(root)?.let { return it }
        val hint = episode.parent
        if (hint.isNotEmpty() && hint != "0" && hint != "root" && hint != link.folder &&
            provider in setOf(Provider.QUARK,Provider.UC,Provider.ALI)) {
            match(directory(hint,null,""))?.let { return it }
            return ShareLanding(root)
        }
        var budget = 4
        val folders = ArrayDeque<SharedItem>()
        val seen = mutableSetOf<String>()
        fun enqueue(page: SharedPage) {
            for (item in page.items) {
                if (item.file.directory && seen.add(item.file.id)) folders.addLast(item)
            }
        }
        enqueue(root)
        var parent: SharedItem? = null
        var marker = root.next
        while (budget-- > 0) {
            if (marker.isBlank()) {
                if (folders.size > budget + 1) break
                parent = folders.removeFirstOrNull() ?: break
            }
            val page = list(parent,marker)
            match(page)?.let { return it }
            enqueue(page)
            marker = page.next
        }
        return ShareLanding(root)
    }

    private suspend fun directory(id: String, path: String?, marker: String): SharedPage {
        require(marker.length < 4096)
        val page = (marker.toIntOrNull() ?: 1).coerceIn(1,100)
        val rows: List<JSONObject>
        val next: String
        when (provider) {
            Provider.QUARK,Provider.UC -> {
                val url = urlParams(drive("share/sharepage/detail"),"pwd_id" to link.id,"stoken" to token,
                    "pdir_fid" to id.ifEmpty { "0" },"force" to 0,"_size" to 200,"_page" to page,"_sort" to "file_type:asc,file_name:asc")
                val data = json(url).getJSONObject("data")
                rows = data.getJSONArray("list").objects()
                val meta = data.optJSONObject("metadata")
                val total = meta?.optInt("_total")?.takeIf { it > 0 } ?: meta?.optInt("total") ?: 0
                next = if (page < 100 && rows.isNotEmpty() && (total > page * 200 || total == 0 && rows.size == 200)) (page+1).toString() else ""
            }
            Provider.ALI -> {
                val params = JSONObject().put("share_id",link.id).put("parent_file_id",id.ifEmpty { link.folder.ifEmpty { "root" } })
                    .put("limit",200).put("order_by","name").put("order_direction","ASC")
                if (marker.isNotEmpty()) params.put("marker",marker)
                val data = json("https://api.alipan.com/adrive/v2/file/list_by_share",referer + ("x-share-token" to token),params.body())
                rows = data.getJSONArray("items").objects()
                next = data.text("next_marker").takeUnless { it == marker }.orEmpty()
            }
            Provider.BAIDU -> {
                if (id.isNotBlank() && (path.isNullOrBlank() || !path.startsWith("/") || path == "/"))
                    throw UserProblem("百度网盘未返回有效目录路径，请返回上一级刷新")
                val target = if (id.isBlank()) "root" to 1 else "dir" to path
                val url = urlParams(baidu("share/list"),"uk" to owner,"shareid" to share,target,
                    "order" to "name","desc" to 0,"showempty" to 0,"num" to 200,"page" to page)
                val result = json(url,referer + ("Cookie" to baiduCookie))
                val list = result.getJSONArray("list")
                rows = list.objects()
                next = if (page < 100) Servers.numberedDrivePage(result,page,list.length(),200) else ""
            }
            else -> error("Unexpected provider")
        }
        val items = rows.take(200).mapNotNull { row ->
            val file = when (provider) {
                Provider.ALI -> RemoteFile(row.text("file_id"),row.text("name").ifBlank { row.text("file_name") },
                    row.text("type",row.text("file_type")) == "folder",row.optLong("size"))
                Provider.BAIDU -> RemoteFile(row.text("fs_id"),row.text("server_filename"),row.optInt("isdir") == 1,row.optLong("size"))
                else -> RemoteFile(row.text("fid"),row.text("file_name"),row.optBoolean("dir") || row.optInt("dir") == 1,row.optLong("size"))
            }
            if (!file.id.matches(if (provider == Provider.BAIDU) numericId else cloudId) ||
                file.name.isBlank() || file.name.length > 512 || file.name.any(Char::isISOControl)) return@mapNotNull null
            SharedItem(file,row.text("share_fid_token"),row.text("path"),id.ifBlank { "0" })
        }.distinctBy { it.file.id }
        if (offered.size + items.size > 10_000) throw UserProblem("本次浏览的分享文件过多，请重新打开分享")
        offered.addAll(items)
        return SharedPage(items,next)
    }

    fun cached(item: SharedItem) = saved[item.file.id]
    fun pending(item: SharedItem) = item.file.id in submitted && cached(item) == null

    /** Called only after an explicit confirmation identifying both account and file. Do
     * not retry a transfer with an unknown outcome. The user can inspect their drive. */
    suspend fun save(item: SharedItem): RemoteFile {
        require(item in offered && !item.file.directory && account != null)
        val file = item.file
        if (!file.playable() || file.name.any { it == '/' || it == '\\' }) throw UserProblem("请选择视频或音频文件")
        checkSession()
        if (!preparing.add(file.id)) throw UserProblem("正在准备此文件，请稍候")
        try {
            saved[file.id]?.let { return it }
            if (file.id in submitted) throw UserProblem("已提交过此文件，请到网盘查看结果")
            val id = when (provider) {
                Provider.UC,Provider.QUARK -> saveDrive(item)
                Provider.BAIDU -> saveBaidu(file)
                else -> throw UserProblem("请在网盘官方页面保存此文件")
            }
            if (!id.matches(if (provider == Provider.BAIDU) numericId else cloudId))
                throw UserProblem("未能确认转存结果，请到个人网盘查看")
            return file.copy(id = id).also { saved[file.id] = it }
        } finally {
            preparing.remove(file.id)
        }
    }

    private suspend fun saveDrive(item: SharedItem): String {
        if (item.token.isBlank()) throw UserProblem("分享未提供文件转存权限")
        val root = urlParams(drive("file/sort"),"pdir_fid" to "0","_page" to 1,"_size" to 200,
            "_sort" to "file_type:asc,updated_at:desc")
        val rows = json(root,credentials).getJSONObject("data").getJSONArray("list").objects()
        val folder = rows.firstOrNull { it.text("file_name") == "流光影院" && (it.optBoolean("dir") || it.optInt("dir") == 1) }
        val dir = if (folder != null) folder.text("fid")
            else json(drive("file"),credentials,JSONObject().put("pdir_fid","0").put("file_name","流光影院")
                .put("dir_path","").put("dir_init_lock",false).body()).getJSONObject("data").text("fid")
        if (!dir.matches(cloudId) || dir == "0") throw UserProblem("请先在个人网盘中创建「流光影院」目录")
        val body = JSONObject().put("fid_list",JSONArray().put(item.file.id)).put("fid_token_list",JSONArray().put(item.token))
            .put("to_pdir_fid",dir).put("pwd_id",link.id).put("stoken",token).put("pdir_fid",item.parent).put("scene","link")
        val result = json(drive("share/sharepage/save"),credentials,body.body(),submit=item.file.id).getJSONObject("data")
        val task = result.text("task_id")
        fun value(data: JSONObject) = data.optJSONObject("save_as")?.optJSONArray("save_as_top_fids")?.optString(0).orEmpty()
        value(result).takeIf { it.isNotEmpty() }?.let { return it }
        if (task.isNotEmpty() && task.length <= 512) repeat(8) {
            delay(350L + it * 100L)
            val data = json(urlParams(drive("task"),"task_id" to task,"retry_index" to it), credentials).getJSONObject("data")
            value(data).takeIf { it.isNotEmpty() }?.let { return it }
        }
        throw UserProblem("网盘仍在处理，请稍后到个人网盘查看")
    }

    private suspend fun saveBaidu(file: RemoteFile): String {
        if (bds.isBlank()) throw UserProblem("请在百度网盘确认分享")
        val target = "/流光影院"
        val create = FormBody.Builder().add("path",target).add("isdir","1").add("block_list","[]").build()
        val folder = JSONObject(send(baidu("api/create"),credentials,create).text())
        if (folder.optInt("errno",-1) !in listOf(0,-8)) throw UserProblem("请先在个人网盘中创建「流光影院」目录")
        suspend fun findSaved(afterSubmit: Boolean): JSONObject? {
            val seen = hashSetOf<String>()
            var match: JSONObject? = null
            fun incomplete(): Nothing = throw UserProblem("目标目录未能完整核对，请在个人网盘查看")
            for (page in 1..25) {
                val items = urlParams(baidu("api/list"),"dir" to target,"order" to "name","desc" to 0,
                    "page" to page,"num" to 200)
                val reply = json(items,credentials)
                val list = reply.optJSONArray("list") ?: incomplete()
                if (reply.text("errno") != "0" || list.length() > 200) incomplete()
                for (i in 0 until list.length()) {
                    val row = list.optJSONObject(i) ?: incomplete()
                    val name = row.opt("server_filename") as? String ?: incomplete()
                    val id = row.text("fs_id")
                    if (name.isBlank() || !id.matches(numericId) || !seen.add(id)) incomplete()
                    if (!name.equals(file.name,true)) continue
                    if (!afterSubmit || match != null || name != file.name)
                        throw UserProblem("目标目录内已有同名文件，请在个人网盘查看")
                    match = row
                }
                if (Servers.numberedDrivePage(reply,page,list.length(),200,seen.size).isEmpty()) return match
            }
            incomplete()
        }
        findSaved(false)
        val save = FormBody.Builder().add("fsidlist","[${file.id}]").add("path",target).build()
        val url = urlParams(baidu("share/transfer"),"shareid" to share,"from" to owner,"bdstoken" to bds,"ondup" to "newcopy")
        val result = json(url, referer + ("Cookie" to baiduCookie),save,submit=file.id)
        if (result.optInt("errno",-1) != 0) throw UserProblem("网盘尚未确认转存")
        repeat(4) {
            delay(550)
            val row = findSaved(true)
            if (row != null && row.optInt("isdir",-1) == 0 && file.size > 0 && row.optLong("size") == file.size)
                return row.text("fs_id")
        }
        throw UserProblem("请在个人网盘查看转存的文件")
    }
}

internal fun RemoteFile.playable() = !directory && (audio || name.substringAfterLast('.', "").lowercase() in setOf(
    "mp4","m4v","mkv","mov","webm","ts","m2ts","avi","wmv","flv","mpg","mpeg","m3u8","mka","3gp","vob","rmvb","asf","ogv"))
