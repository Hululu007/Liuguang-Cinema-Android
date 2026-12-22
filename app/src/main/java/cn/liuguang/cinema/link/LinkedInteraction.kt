package cn.liuguang.cinema.link

import cn.liuguang.cinema.catalog.DirectoryGesture
import cn.liuguang.cinema.catalog.nativeForm
import cn.liuguang.cinema.catalog.settingsDirectory
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.ui.SpiderActionModel
import cn.liuguang.cinema.ui.SpiderActionParser
import cn.liuguang.cinema.ui.SpiderActionRequest
import cn.liuguang.cinema.ui.requiresClient
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.CancellationException

internal class LinkedInteraction(private val catalog: Catalog, private val store: Vault,
                                 private val requestLocal: (suspend (SpiderActionRequest, () -> Boolean) -> LinkedLocalEntry.Receipt)? = null,
                                 now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private class Check(val prior: SpiderActionModel) {
        private var used = false
        @Synchronized fun claim() {
            if (used) throw UserProblem("expired")
            used = true
        }
    }
    private class Entry(val kind: String, val value: String, val title: String, val view: SpiderActionModel?,
                        val check: Check?)
    private val entries = BoundHandles<Entry>(1024,2 * 1024 * 1024,now)
    private val generation = catalog.generation.value
    private val accounts = store.siteAccountRevision.value
    private val bili = store.biliRevision.value
    private val privacy = LinkedPrivacy(store.linkSensitiveValues())

    private fun current() = generation == catalog.generation.value &&
        accounts == store.siteAccountRevision.value && bili == store.biliRevision.value

    fun available(site: Site) = current() && catalog.actionsShared(site)
    val supportsLocalEntry get() = requestLocal != null

    fun awaitsPhone(site: Site, token: String) = entries.read(site.hash,token).kind == "phone"

    fun mayExport(data: JSONObject) = try {
        privacy.check(data)
        true
    } catch (_: UserProblem) { false }

    fun validate(site: Site, data: JSONObject, relay: LinkedMedia? = null) {
        if (relay?.validatedPacket(site,data) != true) privacy.check(data)
        catalog.checkShared(site)
        if (!current()) throw UserProblem("expired")
    }

    private fun remember(site: Site, kind: String, value: String, title: String,
                         view: SpiderActionModel? = null, weight: Int = value.length, check: Check? = null): String {
        if (value.length !in 1..(if (kind == "present" || kind == "card") 512 * 1024 else 16384)) throw UserProblem("large")
        val entry = Entry(kind,value,privacy.text(title,256),view,check)
        return MARKER + entries.issue(site.hash,entry,weight + entry.title.length + 64)
    }

    fun card(site: Site, film: Film): String? {
        if (!available(site) || film.site != site.hash) return null
        val kind: String
        val value: String
        when {
            film.isCatalogAction || film.linkedPresentation(site) -> {
                value = film.catalogAction?.payload ?: film.id
                kind = if (SpiderActionParser.isPresentation(value)) "card" else "preview"
            }
            film.isCatalogFolder -> { kind = "category"; value = film.id }
            (site.settingsDirectory || site.nativeForm(film)) && film.lines.isEmpty() -> { kind = "detail"; value = film.id }
            else -> return null
        }
        return remember(site,kind,value,film.name)
    }

    suspend fun execute(site: Site, token: String, fields: Map<String,String>, localEntry: Boolean = false): JSONObject {
        catalog.checkShared(site)
        if (!available(site)) throw UserProblem("interaction-permission")
        val entry = entries.read(site.hash,token)
        if (fields.size > 17 || fields.any { it.key.length > 128 || it.value.length > 2048 || it.value.any(Char::isISOControl) })
            throw UserProblem("unsupported")
        if (entry.kind != "action" && entry.kind != "phone" && fields.isNotEmpty()) throw UserProblem("unsupported")
        val view = entry.view
        val revision = catalog.playbackRevision
        val result = try {
            when (entry.kind) {
                "card" -> presentation(site,entry.value,entry.title,localCard = localEntry && supportsLocalEntry)
                "present" -> presentation(site,entry.value,entry.title)
                "phone" -> {
                    val ask = requestLocal?.takeIf { localEntry } ?: throw UserProblem("phone")
                    if (fields.size != 1 || fields[CONFIRMED] != "1") throw UserProblem("confirmation")
                    currentCoroutineContext().ensureActive()
                    entries.read(site.hash,token,consume=true)
                    val request = SpiderActionRequest(site,entry.title,entry.value)
                    val receipt = ask(request) { current() && available(site) && revision == catalog.playbackRevision }
                    JSONObject().put("interaction",JSONObject().put("title","手机接力")
                        .put("message",receipt.message).put("terminal",true))
                }
                "preview" -> JSONObject().put("interaction",JSONObject()
                    .put("title",entry.title).put("message","该操作由仓库提供，可能修改设置或账号状态。请核对后执行。")
                    .put("options",JSONArray().put(option(site,entry.title,entry.value))))
                "action" -> {
                    if (fields[CONFIRMED] != "1") throw UserProblem("confirmation")
                    val values = fields.filterKeys { it != CONFIRMED }
                    if (view == null && values.isNotEmpty()) throw UserProblem("unsupported")
                    // Poll/refresh handles are exact commands. They must never be
                    // rewritten through submitPayload, even if the current view
                    // carries a form or a submit action.
                    val command = if (view == null || entry.check != null) entry.value
                        else actionCommand(entry.value,view,false,privacy.submission(view,values))
                    if (command.isEmpty() || command.length > 65536) throw UserProblem("large")
                    // Consume before dispatch, even if the response is cancelled, lost or times out.
                    currentCoroutineContext().ensureActive()
                    entries.read(site.hash,token,consume=true)
                    if (!available(site)) throw UserProblem("expired")
                    // Poll and manual refresh can refer to the same code. Whichever
                    // the user confirms first invalidates its sibling handles.
                    entry.check?.claim()
                    val raw = withContext(DirectoryGesture.remote()) { catalog.spiderAction(site,command) }
                    presentation(site,raw,entry.title,entry.check?.prior)
                }
                "category", "detail" -> {
                    val request = CatalogRequest(entry.kind,entry.value)
                    val page = withContext(DirectoryGesture.remote()) { catalog.queryShared(site,request) }
                    catalogPage(site,page)
                }
                else -> throw UserProblem("unsupported")
            }
        } catch (ex: SiteCatalogInteractionException) {
            if (ex.site !== site) throw UserProblem("expired")
            presentation(site,ex.payload,entry.title,entry.check?.prior)
        }
        currentCoroutineContext().ensureActive()
        catalog.checkShared(site)
        if (!available(site) || revision != catalog.playbackRevision) throw UserProblem("expired")
        return result
    }

    private fun catalogPage(site: Site, page: CatalogPage): JSONObject {
        if (page.categories.size > 256 || page.films.size > 512) throw UserProblem("large")
        val data = JSONObject().put("list",JSONArray(page.films.map { film ->
            JSONObject().put("vod_name",privacy.text(film.name,256)).apply {
                card(site,film)?.let { put("vod_id",it).put("vod_tag","action") }
            }
        }))
        val categories = JSONArray(page.categories.take(256).map {
            JSONObject().put("type_id",remember(site,"category",it.id,it.name)).put("type_name",privacy.text(it.name,256))
        })
        data.put("class",categories)
        return JSONObject().put("catalog",data)
    }

    fun notice(site: Site, raw: String): JSONObject {
        if (!available(site)) throw UserProblem("interaction-permission")
        val id = remember(site,"present",raw,site.name)
        return JSONObject().put("list",JSONArray().put(JSONObject().put("vod_id",id)
            .put("vod_name",site.name.take(256)).put("vod_tag","action")))
    }

    suspend fun presentation(site: Site, raw: String, title: String = site.name,
                             prior: SpiderActionModel? = null, localCard: Boolean = false): JSONObject {
        if (!available(site) || raw.length > 512 * 1024) throw UserProblem("interaction-permission")
        val data = runCatching { JSONObject(raw) }.getOrNull()
        if (data != null && (data.optJSONArray("class")?.length() ?: 0) + (data.optJSONArray("list")?.length() ?: 0) > 0) {
            return catalogPage(site,CatalogCodec.directory(raw,site,CatalogRequest("home"),false))
        }
        val view = SpiderActionParser.parse(raw,title,previous=prior) { value -> catalog.mapProxy(value,site) }
            .afterPoll(prior)
        // Only an initial phone-owned card can be taken locally. Replies to
        // commands, polls, player challenges or detail queries are never replayed.
        val handoff = if (localCard && prior == null && SpiderActionRequest(site,title,raw).nativeEntry(view))
            remember(site,"phone",raw,title) else null
        val oversized = view.fields.size > 16 || view.options.size > 64
        // A partial form can update the wrong settings. Offer the complete
        // screen on the phone without exporting values or submission handles.
        val fields = if (oversized) JSONArray() else privacy.form(view)
        val blocked = oversized || (0 until fields.length()).any { fields.getJSONObject(it).optBoolean("private") }
        val checks = if (view.terminal) emptyList() else listOf(view.pollAction,view.refreshAction)
            .filter { it.isNotBlank() }.distinct()
        val check = Check(view)
        val options = if (view.terminal || oversized) emptyList() else view.options
        val buttons = JSONArray(options.map {
            option(site,it.name,it.action,check.takeIf { _ -> it.action in checks })
        })
        checks.filter { op -> options.none { it.action == op } }.forEach { op ->
            val label = if (op == view.pollAction) "检查授权状态" else "刷新"
            buttons.put(option(site,label,op,check))
        }
        val submit = if (!blocked && !view.terminal && (view.fields.isNotEmpty() || view.submitAction !in checks) &&
            (view.submitAction.isNotBlank() ||
            view.actionId.isNotBlank() && view.fields.isNotEmpty()))
            remember(site,"action",view.submitAction.ifBlank { JSONObject().put("actionId",view.actionId).toString() },
                view.submitLabel,view,raw.length) else ""
        val image = image(view.imageUrl,site)
        val qr = view.qrContent.takeUnless(privacy::confidential).orEmpty()
        return JSONObject().put("interaction",JSONObject().put("title",privacy.text(view.title,256))
            .apply { if (handoff != null) put("phoneEntry",handoff) }
            .put("message",privacy.text(view.message)).put("image",image).put("qr",qr)
            .put("fields",fields).put("options",buttons).put("submit",submit).put("submitName",privacy.text(view.submitLabel,120))
            .put("confirm",submit.isNotEmpty()).put("terminal",view.terminal).put("nextScan",view.replacesQr(prior))
            .put("phone",blocked || view.requiresClient || view.qrContent != qr || view.imageUrl.isNotBlank() && image.isEmpty()))
    }

    private fun option(site: Site, label: String, command: String, check: Check? = null): JSONObject {
        val view = check?.prior
        val weight = command.length + (view?.imageUrl?.length ?: 0) + (view?.qrContent?.length ?: 0)
        val handle = remember(site,"action",command,label,weight=weight,check=check)
        return JSONObject().put("name",privacy.text(label,256)).put("id",handle).put("confirm",true)
    }

    private suspend fun image(address: String, site: Site): String {
        if (address.isBlank() || privacy.confidential(address)) return ""
        return try {
            val bytes = if (address.substringBefore(',').lowercase() in setOf("data:image/png;base64","data:image/jpeg;base64")) {
                if (address.length > 350_000) return ""
                java.util.Base64.getDecoder().decode(address.substringAfter(','))
            } else {
                if (address.length > 16384) return ""
                val owned = catalog.ownsPlaybackProxy(address,site.hash)
                if (!owned && !Net.isPublicWeb(address)) return ""
                Net.read(address,limit=256*1024,publicOnly = !owned,timeoutSeconds=5,follow=!owned).bytes
            }
            if (bytes.size !in 1..256*1024) return ""
            val options = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(bytes,0,bytes.size,options)
            if (options.outWidth in 1..4096 && options.outHeight in 1..4096 &&
                options.outWidth.toLong()*options.outHeight <= 16_000_000 &&
                options.outMimeType in setOf("image/png","image/jpeg")) java.util.Base64.getEncoder().encodeToString(bytes) else ""
        } catch (ex: CancellationException) { throw ex }
          catch (_: Exception) { "" }
    }

    companion object {
        const val MARKER = "lgc-action:"
        const val CONFIRMED = "_confirmed"
        internal fun actionCommand(value: String, view: SpiderActionModel?, checked: Boolean,
                                   values: Map<String,String>): String =
            if (view == null || checked) value else SpiderActionParser.submitPayload(view,values)
    }
}
