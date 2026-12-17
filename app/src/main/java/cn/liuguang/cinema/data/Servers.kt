package cn.liuguang.cinema.data

import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.*
import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler
import java.net.URI
import java.util.UUID
import kotlinx.coroutines.*

enum class Provider(val label: String, val web: String = "", val realm: String = "") {
    DAV("WebDAV"), JELLY("Jellyfin"), EMBY("Emby"),
    ALI("阿里云盘","https://www.alipan.com/","alipan.com"),
    QUARK("夸克网盘","https://pan.quark.cn/","quark.cn"),
    UC("UC 网盘","https://drive.uc.cn/","uc.cn"),
    BAIDU("百度网盘","https://pan.baidu.com/","baidu.com");
    val server get() = web.isBlank()
    val basic get() = this == DAV
    val browser get() = !server && this != ALI
}
data class Account(val type: Provider, val name: String, val url: String = "", val login: String = "",
                   val secret: String = "", val userId: String = "", val id: String = UUID.randomUUID().toString(),
                   val refreshToken: String = "", val expiresAt: Long = 0L) {
    internal val aliWeb get() = type == Provider.ALI && refreshToken.isNotEmpty()
    val source get() = "server:$id"
    fun json() = JSONObject().put("type",type.name).put("name",name).put("url",url).put("login",login)
        .put("secret",secret).put("userId",userId).put("id",id)
        .apply { if (aliWeb) put("refreshToken",refreshToken).put("expiresAt",expiresAt) }
    override fun toString() = type.label
    companion object {
        fun read(store: Vault): List<Account> = store.array("accounts").objects().mapNotNull { row ->
            val type = Provider.entries.firstOrNull { it.name == row.text("type") } ?: return@mapNotNull null
            Account(type,row.text("name"),row.text("url"),row.text("login"),row.text("secret"),row.text("userId"),row.text("id"),
                if (type == Provider.ALI) row.text("refreshToken") else "",row.optLong("expiresAt",0))
        }
        fun save(store: Vault, accounts: List<Account>) = store.put("accounts", JSONArray(accounts.map { it.json() }))
    }
}
data class RemoteFile(val id: String, val name: String, val directory: Boolean = false, val size: Long = 0,
                      val music: Boolean = false, val description: String = "", val picture: String = "") {
    val audio get() = music || name.substringAfterLast('.').lowercase() in setOf("mp3","m4a","wav","flac","aac","opus","ogg","amr")
}
data class Folder(val items: List<RemoteFile>, val next: String = "")
fun JSONObject.body() = toString().toRequestBody("application/json; charset=utf-8".toMediaType())
fun urlParams(url: String, vararg params: Pair<String, Any?>): String {
    val out = url.toHttpUrl().newBuilder()
    params.forEach { (key, value) -> if (value != null) out.addQueryParameter(key, value.toString()) }
    return out.build().toString()
}
fun String.domain(name: String) = this == name || endsWith(".$name")
private const val aliRoot = "https://openapi.alipan.com/adrive/v1.0/"
private const val baiduRoot = "https://pan.baidu.com/api/"

/** Local-only cloud settings; all values stay in the encrypted Vault. */
internal object CloudSettings {
    const val ACCEL = "cloud.accel"
    const val THREADS = "cloud.threads"
    const val CHUNK = "cloud.chunkMb"
    const val PANSOO_KEY = "cloud.panSoo.apiKey"
    const val DEFAULT_ACCEL = true
    const val DEFAULT_THREADS = 3
    const val DEFAULT_CHUNK = 2
    data class Accel(val enabled: Boolean = DEFAULT_ACCEL, val threads: Int = DEFAULT_THREADS, val chunkMb: Int = DEFAULT_CHUNK)

    fun threads(raw: String?): Int = raw?.toIntOrNull()?.coerceIn(1, 6) ?: DEFAULT_THREADS
    fun chunkMb(raw: String?): Int = raw?.toIntOrNull()?.coerceIn(1, 8) ?: DEFAULT_CHUNK
    fun parse(enabledRaw: String?, threadsRaw: String?, chunkRaw: String?): Accel =
        Accel(enabledRaw?.lowercase() !in setOf("false", "0"), threads(threadsRaw), chunkMb(chunkRaw))
    fun read(store: Vault): Accel = parse(
        store.string(ACCEL, DEFAULT_ACCEL.toString()),
        store.string(THREADS, DEFAULT_THREADS.toString()),
        store.string(CHUNK, DEFAULT_CHUNK.toString()))
    fun reset(store: Vault) {
        store.put(ACCEL, null)
        store.put(THREADS, null)
        store.put(CHUNK, null)
    }
    fun validPanSooKey(value: String): Boolean =
        value.length in 12..512 && value.all { it.code < 128 && (it.isLetterOrDigit() || it in "-_.") }
    fun panSooConfigured(store: Vault): Boolean = validPanSooKey(store.string(PANSOO_KEY).trim())
    fun savePanSooKey(store: Vault, raw: String): Boolean {
        val key = raw.trim()
        if (!validPanSooKey(key)) return false
        store.put(PANSOO_KEY, key)
        return true
    }
    fun removePanSooKey(store: Vault) { store.put(PANSOO_KEY, null) }
}

/** Keeps the cloud account list as the single local encrypted credential store. */
internal object CloudCredentials {
    fun secret(store: Vault, type: Provider): String =
        Account.read(store).firstOrNull { it.type == type && it.secret.isNotBlank() }?.secret.orEmpty()
    fun saved(store: Vault, type: Provider): Boolean = secret(store, type).isNotBlank()
    fun replace(store: Vault, account: Account) {
        val all = Account.read(store)
        val index = all.indexOfFirst { it.id == account.id || it.type == account.type && it.name.equals(account.name, true) }
        val next = all.toMutableList()
        if (index >= 0) next[index] = account else next.add(0, account)
        Account.save(store, next)
    }
    fun remove(store: Vault, type: Provider): Boolean {
        val all = Account.read(store)
        val next = all.filterNot { it.type == type }
        if (next.size == all.size) return false
        Account.save(store, next)
        return true
    }
}

object Servers {
    private fun origin(url: String) = url.toHttpUrl().let { Triple(it.scheme,it.host,it.port) }
    private fun jellyAuth(account: Account) = "MediaBrowser Client=\"LiuguangCinema\", Device=\"Android\", DeviceId=\"${account.id}\", Version=\"3.0\""
    private fun headers(a: Account): Map<String,String> = when (a.type) {
        Provider.DAV -> if (a.login.isNotBlank()) mapOf("Authorization" to Credentials.basic(a.login,a.secret,Charsets.UTF_8)) else emptyMap()
        Provider.JELLY, Provider.EMBY -> mapOf("X-Emby-Token" to a.secret, "Authorization" to jellyAuth(a))
        Provider.ALI -> mapOf("Authorization" to "Bearer ${a.secret}", "Referer" to a.type.web, "Origin" to a.type.web.trimEnd('/'))
        else -> mapOf("Cookie" to a.secret, "Referer" to a.type.web)
    }
    private suspend fun json(url: String, headers: Map<String,String>, value: JSONObject? = null): JSONObject {
        val cloud = url.toHttpUrl().host in setOf("openapi.alipan.com","api.alipan.com","drive-pc.quark.cn",
            "drive.quark.cn","pc-api.uc.cn","pan.baidu.com")
        val data = Net.read(url,headers,method = if (value != null) "POST" else "GET", body = value?.body(),
            publicOnly = cloud, follow = !cloud)
        return JSONObject(data.text())
    }
    private fun JSONObject.requireCloud(): JSONObject {
        if (optInt("errno",0) != 0 || optInt("status",200) !in 200..299 || optInt("code",0) != 0)
            throw UserProblem("网盘拒绝了这次请求，请检查登录状态和账户权限")
        return this
    }
    suspend fun verify(input: Account): Account {
        if (input.type.server && !input.url.web()) throw UserProblem("请填写完整的服务器地址")
        if (input.type.server && input.url.toHttpUrl().let { it.query != null || it.fragment != null })
            throw UserProblem("服务器地址不能包含请求参数")
        if (input.secret.any(Char::isISOControl)) throw UserProblem("凭据格式异常")
        val a = input.copy(url = input.url.trimEnd('/'))
        return when (a.type) {
            Provider.DAV -> { folder(a); a }
            Provider.JELLY,Provider.EMBY -> {
                val reply = json("${a.url}/Users/AuthenticateByName", mapOf("Authorization" to jellyAuth(a),"X-Emby-Authorization" to jellyAuth(a)),
                    JSONObject().put("Username",a.login).put("Pw",a.secret))
                val result = a.copy(userId = reply.getJSONObject("User").getString("Id"), secret = reply.getString("AccessToken"))
                if (result.secret.isBlank() || result.userId.isBlank()) throw UserProblem("媒体服务器未提供会话")
                result
            }
            Provider.ALI -> {
                if (a.aliWeb) {
                    if (a.secret.isBlank() || a.userId.isBlank()) loginError()
                    folder(a)
                    a
                } else {
                    val reply = json(aliRoot + "user/getDriveInfo",headers(a),JSONObject())
                    a.copy(userId = reply.requireLogin("default_drive_id"))
                }
            }
            else -> { folder(a); a }
        }
    }
    suspend fun folder(account: Account, path: String = "", term: String = "", marker: String = "", store: Vault? = null): Folder {
        val a = AliSession.active(account,store)
        val auth = headers(a)
        val page = marker.toIntOrNull()?.coerceIn(1,10000) ?: 1
        return when(a.type) {
            Provider.DAV -> {
                val root = a.url.trimEnd('/') + "/"
                val target = path.ifBlank { root }.trimEnd('/') + "/"
                if (!allowedDav(root, target)) throw UserProblem("目录超出已授权服务器")
                val body = """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:displayname/><d:getcontentlength/><d:resourcetype/></d:prop></d:propfind>"""
                val data = Net.read(target, auth + ("Depth" to "1"), method = "PROPFIND",
                    body = body.toRequestBody("application/xml; charset=utf-8".toMediaType()))
                val files = withContext(Dispatchers.Default) { dav(data.text(), root, target) }
                Folder(files.filter { it.name.contains(term,true) })
            }
            Provider.JELLY,Provider.EMBY -> {
                val url = urlParams("${a.url}/Users/${a.userId}/Items", "ParentId" to path.ifBlank { null },
                    "SearchTerm" to term.ifBlank { null }, "Recursive" to term.isNotEmpty(), "StartIndex" to ((page-1)*100),
                    "Limit" to 100, "SortBy" to "IsFolder,SortName", "SortOrder" to "Descending,Ascending",
                    "Fields" to "Overview,MediaSources,RunTimeTicks", "EnableImages" to false)
                val data = json(url,auth)
                val entries = data.objects("Items").mapNotNull { row ->
                    val id = row.text("Id")
                    if (!id.matches(Regex("[a-zA-Z0-9_-]{1,128}"))) return@mapNotNull null
                    RemoteFile(id,row.text("Name"),row.optBoolean("IsFolder"),
                        row.objects("MediaSources").firstOrNull()?.optLong("Size") ?: 0,
                        row.text("MediaType") == "Audio",row.text("Overview").take(1024))
                }
                Folder(entries, if (data.optInt("TotalRecordCount") > page * 100) (page + 1).toString() else "")
            }
            Provider.ALI -> {
                val body = JSONObject().put("drive_id",a.userId).put("limit",100).put("marker",marker)
                if (term.isEmpty()) body.put("parent_file_id",path.ifBlank { "root" })
                else body.put("query","name match \"${term.replace("\"","").replace("\\","")}\"")
                val reply = json(AliSession.url(a,if (term.isEmpty()) "list" else "search"),auth,body)
                if (reply.optJSONArray("items") == null) throw UserProblem("阿里云盘未返回文件目录，请重新授权")
                Folder(reply.objects("items").map { RemoteFile(it.text("file_id"), it.text("name"), it.text("type") == "folder", it.optLong("size")) },
                    reply.text("next_marker"))
            }
            Provider.BAIDU -> {
                val url = urlParams(baiduRoot + if (term.isEmpty()) "list" else "search", "web" to 1, "app_id" to 250528,
                    "dir" to if (term.isEmpty()) path.ifBlank { "/" } else "/", "key" to term.ifBlank { null },
                    "recursion" to 1,"page" to page,"num" to 100,"order" to "name","desc" to 0)
                val entries = json(url,auth).requireCloud().getJSONArray("list").objects().map {
                    val dir = it.optInt("isdir") == 1
                    RemoteFile(it.text(if (dir) "path" else "fs_id"), it.text("server_filename"), dir, it.optLong("size"))
                }
                Folder(entries, if (entries.size == 100) (page + 1).toString() else "")
            }
            Provider.UC,Provider.QUARK -> {
                val url = urlParams(uc(a,if (term.isEmpty()) "sort" else "search"),
                    "pdir_fid" to if (term.isEmpty()) path.ifBlank { "0" } else null, "q" to term.ifBlank { null },
                    "_page" to page,"_size" to 100,"_sort" to "file_type:asc,file_name:asc")
                val data = json(url,auth).requireCloud().getJSONObject("data")
                val entries = data.getJSONArray("list").objects().map {
                    RemoteFile(it.text("fid"),it.text("file_name"),it.optBoolean("dir"),it.optLong("size"))
                }
                val total = data.optJSONObject("metadata")?.optInt("_total") ?: 0
                Folder(entries, if (total > page * 100 || total == 0 && entries.size == 100) (page + 1).toString() else "")
            }
        }
    }
    private fun uc(account: Account, action: String) = if (account.type == Provider.UC)
        "https://pc-api.uc.cn/1/clouddrive/file/$action?pr=UCBrowser&fr=pc"
        else "https://${if (action == "download") "drive" else "drive-pc"}.quark.cn/1/clouddrive/file/$action?pr=ucpro&fr=pc"
    suspend fun play(account: Account, item: RemoteFile, store: Vault): Playback {
        val a = AliSession.active(account,store)
        if (item.directory || item.id.isBlank()) throw UserProblem("请选择媒体文件")
        val credentials = headers(a)
        val url = when (a.type) {
            Provider.DAV -> item.id.takeIf { allowedDav(a.url + "/", it) } ?: throw UserProblem("链接超出 WebDAV 目录")
            Provider.JELLY,Provider.EMBY -> {
                if (!item.id.matches(Regex("[a-zA-Z0-9_-]{1,128}"))) throw UserProblem("媒体 ID 无效")
                "${a.url}/${if (item.audio) "Audio" else "Videos"}/${item.id}/stream?static=true"
            }
            Provider.ALI -> json(AliSession.url(a,"getDownloadUrl"), credentials,
                JSONObject().put("drive_id",a.userId).put("file_id",item.id)).text("url")
            Provider.BAIDU -> json(urlParams(baiduRoot+"filemetas", "fsids" to "[${item.id}]","dlink" to 1, "web" to 1,"app_id" to 250528,
                "channel" to "chunlei"),credentials).requireCloud().objects("list").firstOrNull()?.text("dlink").orEmpty()
            Provider.UC,Provider.QUARK -> {
                val reply = json(uc(a,"download"), credentials, JSONObject().put("fids",JSONArray().put(item.id))).requireCloud()
                (reply.objects("data").firstOrNull() ?: reply.optJSONObject("data"))?.text("download_url").orEmpty()
            }
        }
        if (!url.web()) throw UserProblem("服务未提供有权播放的媒体地址")
        val stream = if (!a.type.server && url.startsWith("http://")) "https://" + url.removePrefix("http://") else url
        val headers = when {
            a.type.server && origin(stream) == origin(a.url) -> credentials
            a.type.browser && stream.toHttpUrl().host.domain(a.type.realm) -> credentials
            else -> mapOf("Referer" to a.type.web)
        }
        val film = singleFilm(item.name,stream,a.source,id = item.id).copy(remark = if (item.audio) "音乐" else a.name)
        val mark = store.resume(film)
        return Playback(film, start = if (mark.finished) 0L else mark.position, headers = headers, audio = item.audio)
    }

    private fun allowedDav(root: String, url: String): Boolean = runCatching {
        val base = root.toHttpUrl()
        val next = url.toHttpUrl()
        url.web() && origin(root) == origin(url) && next.encodedPath.startsWith(base.encodedPath.trimEnd('/') + "/") &&
            next.pathSegments.none { it == "." || it == ".." || '/' in it || '\\' in it } && next.query == null
    }.getOrDefault(false)
    fun dav(raw: String, root: String, target: String): List<RemoteFile> {
        val files = mutableListOf<RemoteFile>()
        var path = ""
        var title = ""
        var size = 0L
        var directory = false
        val value = StringBuilder()
        CatalogCodec.secureXml(raw, object: DefaultHandler() {
            override fun startElement(uri: String, local: String, tag: String, attrs: Attributes) {
                value.clear()
                when (tag.substringAfter(':').lowercase()) {
                    "response" -> { path = ""; title = ""; size = 0; directory = false }
                    "collection" -> directory = true
                }
            }
            override fun characters(ch: CharArray, start: Int, length: Int) { if (value.length < 8192) value.append(ch,start,length) }
            override fun endElement(uri: String, local: String, tag: String) {
                val text = value.toString().trim()
                when (tag.substringAfter(':').lowercase()) {
                    "href" -> path = target.toHttpUrl().resolve(text)?.toString().orEmpty()
                    "displayname" -> title = text
                    "getcontentlength" -> size = text.toLongOrNull() ?: 0
                    "response" -> if (path.trimEnd('/') != target.trimEnd('/') && allowedDav(root, path) && files.size < 10000) {
                        val name = title.ifBlank { URI(path).path.trimEnd('/').substringAfterLast('/') }
                        files.add(RemoteFile(path,name,directory,size))
                    }
                }
            }
        })
        return files.distinctBy { it.id }.sortedWith(compareByDescending<RemoteFile> { it.directory }.thenBy { it.name.lowercase() })
    }
}
