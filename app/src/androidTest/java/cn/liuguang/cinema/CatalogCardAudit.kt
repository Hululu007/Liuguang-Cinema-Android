package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.requiresDirectory
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/** Read-only protocol inventory. Never call action/detail/player, expose provider
 * values or execute a file item. Only counts, closed vocabulary and shapes. */
internal object CatalogCardAudit {
    private val fields = listOf("id","name","title","picture","pic","poster","image","url","link","img","icon",
        "vod_id","vod_name","vod_pic","vod_pic_slide","vod_pic_thumb","vod_remarks","vod_content","vod_tag",
        "vod_play_url","vod_play_from","action","cate","type","actionId","style","ext","type_id","type_name")
    private val address = Regex("""(?i)https?://""")
    private fun localShape(raw: String): String {
        val uri = runCatching { java.net.URI(raw) }.getOrNull() ?: return "invalid"
        val port = when (uri.port) { -1 -> "absent"; 0 -> "zero"; 9978 -> "legacy"; else -> "other" }
        val prefix = when {
            uri.host == "127.0.0.1" -> "loop"
            uri.host == "localhost" -> "local"
            else -> "different"
        }
        val path = when(uri.path) {
            "/proxy" -> "proxy"
            "/image","/img","/pic","/proxy/image","/proxy/img" -> "image"
            else -> "other"
        }
        val args = uri.rawQuery.orEmpty().split('&').take(10).joinToString(",") {
            val key = it.substringBefore('=').takeIf { k -> k in setOf("do","url","id","pic","img","type","name","data","src","path","key") } ?: "other"
            val text = runCatching { java.net.URLDecoder.decode(it.substringAfter('=',""),"UTF-8") }.getOrDefault("")
            val shape = if (key=="do" && text.lowercase() in listOf("image","img","pic","wallpaper","poster","cover")) "image" else kind(text)
            "$key-$shape"
        }
        return "$prefix/$port/$path/$args"
    }
    private fun kind(text: String) = when {
        text.isBlank() -> "empty"
        text.startsWith("data:",true) -> "inline"
        text.web() && Net.isPublicEndpoint(text) -> "public"
        text.web() -> "restricted"
        text.contains("127.0.0.1") -> "loop"
        text.startsWith("{") -> "object"
        text.startsWith("[") -> "array"
        text.startsWith("/") -> "path"
        address.containsMatchIn(text) -> "wrapped"
        text.all(Char::isDigit) -> "digits"
        text.length>30 && text.matches(Regex("[A-Za-z0-9+/_=-]+")) -> "encoded"
        else -> "text"
    }
    suspend fun inspect(catalog: Catalog,site: Site,log: (String)->Unit) {
        check(!site.fromPeer && site.requiresDirectory)
        val ext = kind(site.ext?.toString().orEmpty())
        log("schema=${site.protocol} extra=$ext search=${site.offersSearch}")
        catalog.ensureLocal(site)
        val visited = mutableSetOf<String>()
        suspend fun read(stage: String, folder: String = ""): CatalogPage? {
            if (!visited.add(folder) || folder.length>8192) return null
            val raw = try { catalog.spiderCall(site,if (folder.isBlank()) "home" else "category",folder) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { log("shape=$stage failed=${e.javaClass.simpleName}"); return null }
            val rows = runCatching {
                if (raw.trimStart().startsWith("[")) JSONArray(raw) else {
                    val root = JSONObject(raw)
                    root.optJSONArray("list") ?: root.optJSONArray("data") ?: root.optJSONObject("data")?.optJSONArray("list")
                }
            }.getOrNull()
            val op = if (folder.isBlank()) CatalogRequest("home") else CatalogRequest("category",folder)
            val parsed = runCatching { CatalogCodec.directory(raw,site,op) }.getOrNull()
            val items = parsed?.films.orEmpty()
            val sample = if (rows!=null) (0 until minOf(rows.length(),32)).mapNotNull { rows.optJSONObject(it) } else emptyList()
            fun shapes(name:String) = sample.map { kind(it.text(name)) }.distinct().joinToString(",")
            val restricted = sample.map { it.text("vod_pic") }.filter { kind(it) == "restricted" }
            if (restricted.isNotEmpty()) log("localShape=$stage forms=" + restricted.map(::localShape).distinct().take(4).joinToString("|"))
            if (items.any { it.isCatalogAction }) {
                val forms = sample.map { card ->
                    val id = card.text("vod_id")
                    val action = card.text("action")
                    when {
                        action.isBlank() -> "empty"
                        action==id -> "same"
                        action.startsWith("{") -> "json"
                        id.isNotBlank() && action.contains(id) -> "wrapId"
                        else -> "separate"
                    }
                }.distinct().joinToString(",")
                log("buttons=$stage forms=$forms help=" + items.count { "帮助" in it.name || "说明" in it.name || "关于" in it.name })
            }
            val known = fields.filter { field -> sample.any { it.text(field).isNotEmpty() } }.joinToString(",")
            val hints = listOf("失效","更新","扫码","登录","加载失败","授权","设置","壁纸","安装","下载","软件","切换","文件","二维码","网盘")
                .filter { token -> sample.any { token in it.text("vod_name") || token in it.text("vod_remarks") } }
            log("shape=$stage raw=${rows?.length()} rows=${items.size} classes=${parsed?.categories?.size} " +
                "actions=${items.count { it.isCatalogAction }} folders=${items.count { it.isCatalogFolder }} " +
                "previews=${items.count { RoomWallpaper.candidates(it).isNotEmpty() }} icons=${items.count { it.directoryIcon != null }} fields=$known " +
                "id=${shapes("vod_id")} pic=${shapes("vod_pic")} act=${shapes("action")} hints=${hints.joinToString(",")}")
            return parsed
        }
        val home = read("home") ?: return
        val shelves = home.categories.filter { it.id.isNotBlank() && !it.id.trimStart().startsWith("{") }
        val count = if (site.wallpaperDirectory) 16 else 2
        for ((i,shelf) in shelves.take(count).withIndex()) {
            val page = read("category$i",shelf.id) ?: continue
            var folder = page.films.firstOrNull { it.isCatalogFolder }
            for (level in 1..2) {
                val current = folder ?: break
                val branch = read("category${i}depth$level",current.id) ?: break
                folder = branch.films.firstOrNull { it.isCatalogFolder }
            }
            if (page.films.isNotEmpty() && (!site.wallpaperDirectory || page.films.any { RoomWallpaper.candidates(it).isNotEmpty() })) break
        }
    }
}
