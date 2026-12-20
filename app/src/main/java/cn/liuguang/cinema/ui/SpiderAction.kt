package cn.liuguang.cinema.ui

import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import cn.liuguang.cinema.platform.AuthorizationService
import cn.liuguang.cinema.platform.AuthorizationPhase
import cn.liuguang.cinema.platform.FocusIslandNotifier
import cn.liuguang.cinema.platform.FocusIslandNotifier.SiteResult
import cn.liuguang.cinema.platform.SystemIntegration
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject

// A repeated click can have an identical payload but is a different session.
// Keep reference equality and avoid logging the request body via toString().
internal class SpiderActionRequest(
    val site: Site,
    val title: String,
    val payload: String,
    // playerContent has already run: render its response, never call action with that response.
    val initialResponse: Boolean = false,
    scriptDigest: String? = null,
    scriptRevision: Long? = null,
    val onAuthorized: (() -> Unit)? = null
) {
    var scriptDigest = scriptDigest
        private set
    var scriptRevision = scriptRevision
        private set
    fun bindScript(digest: String?, revision: Long) {
        if (!site.script || site.fromPeer || scriptRevision != null) return
        scriptDigest = digest
        scriptRevision = revision
    }

    // Retained with this one model request across a dialog recreation (for
    // example after PiP). Never keep a reply, form value or request copy.
    var resume: SiteActionStop? = null
        private set
    var polled = false
        private set

    fun dispatched(polling: Boolean) {
        if (polling) polled = true else resume = SiteActionStop.Interrupted
    }
    fun stopped(reason: SiteActionStop) { resume = reason }

    // A menu may advertise a command through a placeholder message. Keep
    // the original parameters only on its initial, user-selected card.
    fun nativeEntry(view: SpiderActionModel): Boolean =
        !initialResponse && !polled && resume == null && site.isSpider && !site.fromPeer && !site.script &&
            view.requiresClient && view.actionId.isNotBlank() && payload.length in 1..8192 &&
            runCatching { JSONObject(payload).optString("actionId") == view.actionId }.getOrDefault(false)
}

/** An action may already have written to the site before an official
 * lookup was interrupted. Never attach the original command to this card. */
internal enum class SiteActionStop(val message: String) {
    Interrupted("此操作可能已经发出。为避免重复提交，请重新打开站点核对结果。"),
    Changed("站点或账号授权已变化，请重新打开站点。"),
    Verify("哔哩哔哩需要人工验证。验证完成后请核对站点状态，本次操作不会自动重发。"),
    Verified("已完成验证。本次操作未重发，请重新打开站点核对结果。"),
    Expired("哔哩哔哩登录已过期，请重新登录并核对站点状态。"),
    Denied("当前哔哩哔哩账号没有访问权限，请核对站点状态。"),
    Unsaved("已读取账号状态，未保存脚本本地设置。请先核对站点上的操作结果。");

    fun card(title: String) = SpiderActionModel(title=title,message=message,terminal=true,result=SiteResult.CHECK)

    companion object {
        fun from(error: Throwable, site: Site, manual: Boolean, polling: Boolean): SiteActionStop? {
            if (!manual || polling || !site.script || site.fromPeer) return null
            return when (error) {
                is BiliVerificationNeeded -> Verify
                is BiliPermissionProblem -> if (error.expired) Expired else Denied
                is cn.liuguang.cinema.catalog.ScriptSettingsNotSaved -> Unsaved
                else -> null
            }
        }
    }
}

internal data class SpiderActionField(
    val id: String,
    val label: String,
    val value: String = "",
    val tip: String = "",
    val choices: List<Pair<String, String>> = emptyList()
)

internal data class SpiderActionOption(
    val name: String,
    val action: String
)

internal data class SpiderActionModel(
    val actionId: String = "",
    val type: String = "msg",
    val title: String = "",
    val message: String = "",
    val imageUrl: String = "",
    val qrContent: String = "",
    val fields: List<SpiderActionField> = emptyList(),
    val options: List<SpiderActionOption> = emptyList(),
    val submitLabel: String = "确定",
    val suggestedLogin: LoginSite? = null,
    val submitAction: String = "",
    val refreshAction: String = "",
    val pollAction: String = "",
    val pollIntervalMs: Long = 2500L,
    val terminal: Boolean = false,
    val result: SiteResult? = null,
    val scanStep: String = "",
    val pollSpecified: Boolean = false,
    val progress: AuthorizationPhase? = null
) {
    override fun toString() = "SpiderActionModel(hasQr=$hasQr,terminal=$terminal)"
    val hasQr get() = qrContent.isNotBlank() || imageUrl.isNotBlank()
    fun replacesQr(previous: SpiderActionModel?) = hasQr && previous?.hasQr == true &&
        (qrContent != previous.qrContent || imageUrl != previous.imageUrl ||
            scanStep.isNotBlank() && scanStep != previous.scanStep)

    /** A text-only wait must not discard the displayed code. Never reuse an
     * earlier ticket's poll command for a different QR or an explicit stop. */
    fun afterPoll(previous: SpiderActionModel?): SpiderActionModel {
        if (previous == null || previous.terminal || terminal || replacesQr(previous)) return this
        val waiting = type in setOf("msg","qr","qrcode","image","img","waiting","pending","scanned") &&
            !hasQr && fields.isEmpty() && options.isEmpty() && submitAction.isBlank()
        if (!waiting && (!hasQr || !previous.hasQr)) return this
        val next = if (waiting) previous.copy(message=message.ifBlank { previous.message }) else this
        return next.copy(
            pollAction=if (pollSpecified) pollAction else previous.pollAction,
            pollIntervalMs=if (pollSpecified) pollIntervalMs else previous.pollIntervalMs,
            refreshAction=refreshAction.ifBlank { previous.refreshAction },
            scanStep=next.scanStep.ifBlank { previous.scanStep },
            suggestedLogin=next.suggestedLogin ?: previous.suggestedLogin
        )
    }
}

/** Bound the complete interaction, including servers rotating codes on every reply.
 * Each explicit user check can begin another bounded session. */
internal class SitePollBudget {
    private var started: Long? = null
    private var polls = 0
    private var replaced = 0
    fun reset() { started = null; polls = 0; replaced = 0 }
    fun newChallenge() { started = null; polls = 0; replaced++ }
    fun available(now: Long): Boolean {
        val since = started ?: now.also { started = it }
        return replaced < 8 && polls < 40 && now - since < 120_000L
    }
    fun take(now: Long): Boolean {
        if (!available(now)) return false
        polls++
        return true
    }
}

private val clientActionNotice = Regex(
    """(?i)(?:请|需|需要|仅可|仅能|仅支持|请先)?(?:在|使用|返回|前往)(?:本|原|手机)?(?:应用|软件|客户端|app)(?:中|内|端)?(?:进行|完成|继续|手动)?(?:操作|设置|配置|管理|办理|处理|打开)"""
)

internal val SpiderActionModel.requiresClient: Boolean get() = !terminal && !hasQr &&
    fields.isEmpty() && options.isEmpty() && submitAction.isBlank() && pollAction.isBlank() && refreshAction.isBlank() &&
    message.length in 3..180 && clientActionNotice.containsMatchIn(message.filter(Char::isLetterOrDigit))

internal object SpiderActionParser {
    private fun document(raw: String): JSONObject? = runCatching {
        JSONObject(RepositoryInput.normalizeJson(raw.trim()))
    }.getOrNull()

    /** An actionId alone is a command, not a presentation. Never classify normal player URLs as UI. */
    fun isPresentation(raw: String): Boolean = sitePresentation(raw)

    private fun bounded(value: String, max: Int): String {
        if (value.length > max) throw UserProblem("站点返回的操作内容过长，请重新打开后核对")
        return value
    }

    // Never turn a rejected command into a different action via ifBlank.
    private fun action(value: Any?): String = when (value) {
        is String -> bounded(value.trim(),16384)
        is JSONObject -> bounded(value.toString(),16384)
        else -> ""
    }

    private fun invalidForm(): Nothing = throw UserProblem("站点表单包含不完整或冲突的字段，未提交任何设置")

    private fun fieldKey(id: String, existing: List<SpiderActionField>): String {
        if (id.length !in 1..256 || id.any(Char::isISOControl) || id.equals("actionId",true) ||
            existing.any { it.id == id }) invalidForm()
        return id
    }

    private fun image(value: String): Boolean = value.startsWith("data:image/", true) ||
        value.startsWith("proxy://", true) ||
        Regex("(?i)\\.(png|jpe?g|gif|webp|bmp)$").containsMatchIn(value.substringBefore('?').substringBefore('#'))

    fun submitPayload(view: SpiderActionModel, values: Map<String, String>): String {
        if (values.isEmpty()) return view.submitAction.ifBlank {
            if (view.actionId.isBlank()) "" else JSONObject().put("actionId", view.actionId).toString()
        }
        val json = document(view.submitAction) ?: JSONObject().apply {
            val id = view.submitAction.ifBlank { view.actionId }
            if (id.isNotBlank()) put("actionId", id)
        }
        values.forEach { (key, value) -> json.put(key, value) }
        return json.toString()
    }

    private fun choices(row: JSONObject): List<Pair<String,String>> {
        val raw = row.opt("selectData") ?: row.opt("choices") ?: row.opt("options")
        val array = when (raw) {
            is JSONArray -> raw
            is String -> if (raw.trimStart().startsWith("[")) runCatching { JSONArray(raw) }.getOrElse { invalidForm() }
                else return parseSelectData(raw)
            null, JSONObject.NULL -> return emptyList()
            else -> invalidForm()
        }
        if (array.length() > 256) throw UserProblem("站点提供的选项过多，请在原站核对")
        return (0 until array.length()).map { index ->
            val entry = array.opt(index)
            val value = when (entry) {
                is JSONObject -> entry.text("value").ifBlank { entry.text("id") }.ifBlank { entry.text("key") }
                is String, is Number, is Boolean -> entry.toString()
                else -> invalidForm()
            }
            val label = if (entry is JSONObject) entry.text("label").ifBlank { entry.text("name") }
                .ifBlank { entry.text("title") }.ifBlank { value } else value
            if (value.isEmpty() || value.length > 2048 || label.isBlank() || label.length > 256) invalidForm()
            label to value
        }.distinct()
    }

    private fun parseSelectData(raw: String): List<Pair<String, String>> {
        if (raw.isBlank()) return emptyList()
        val options = raw.split(',',limit=258)
        if (options.size > 257) invalidForm()
        return options.mapNotNull { entry ->
            val trimmed = entry.trim()
            if (trimmed.isEmpty()) return@mapNotNull null
            val parts = trimmed.split(":=", limit = 2)
            val label = parts[0].trim()
            val value = parts.getOrNull(1)?.trim().orEmpty().ifBlank { label }
            if (label.isEmpty() || value.length > 2048 || label.length > 256) invalidForm()
            label to value
        }.also { if (it.isEmpty() || it.size > 256) invalidForm() }
    }

    fun detectLoginSite(text: String): LoginSite? = LoginSite.detect(text)

    private fun result(row: JSONObject): SiteResult? {
        if (row.text("code") in setOf("401","403")) return SiteResult.FAILED
        return when (row.text("status").lowercase()) {
            "failed","failure","error","cancelled","canceled","rejected","denied","401","403" -> SiteResult.FAILED
            "expired","timeout" -> SiteResult.EXPIRED
            "success" -> if (row.opt("success") == false) SiteResult.FAILED else SiteResult.SUCCESS
            "completed" -> if (row.opt("success") == false) SiteResult.FAILED else SiteResult.CHECK
            else -> if (row.optBoolean("completed")) SiteResult.CHECK else null
        }
    }

    private fun nextQr(row: JSONObject): JSONObject? {
        if (result(row) in setOf(SiteResult.FAILED,SiteResult.EXPIRED) ||
            row.text("code") in setOf("401","403") || row.opt("success") == false) return null
        val direct = listOf("qrcode","qr","qrcodeContent","qrUrl","qrcodeUrl","imageUrl","img","image")
            .any { row.text(it).isNotBlank() }
        return listOf("next","nextStep","data").firstNotNullOfOrNull { name ->
            if (direct && name == "data") return@firstNotNullOfOrNull null
            row.optJSONObject(name)?.takeIf { child ->
                listOf("qrcode","qr","qrcodeContent","qrUrl","qrcodeUrl").any { child.text(it).isNotBlank() } ||
                    child.text("type").lowercase() in setOf("qr","qrcode","image","img") &&
                    listOf("imageUrl","img","image","msg").any { child.text(it).isNotBlank() }
            }
        }
    }

    fun parse(raw: String, fallbackTitle: String = "", previous: SpiderActionModel? = null,
              proxyMapper: (String) -> String = { it }): SpiderActionModel {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return SpiderActionModel(title = fallbackTitle.ifBlank { "站点配置" }, message = "站点未返回操作结果，请刷新核对")
        }
        val root = document(trimmed)
        if (root == null) {
            val isUrl = trimmed.web() || trimmed.startsWith("proxy://", true)
            val mapped = if (trimmed.startsWith("proxy://", true)) proxyMapper(trimmed) else trimmed
            return SpiderActionModel(
                type = if (isUrl) "qrcode" else "msg",
                title = fallbackTitle.ifBlank { "站点提示" },
                message = if (isUrl) "请使用对应客户端扫描二维码" else trimmed.take(2048),
                imageUrl = if (isUrl && image(trimmed)) mapped else "",
                qrContent = if (isUrl && !image(trimmed)) bounded(trimmed,4096) else "",
                suggestedLogin = detectLoginSite("$fallbackTitle $trimmed")
            )
        }
        val json = nextQr(root) ?: root
        val actionId = bounded(json.text("actionId").ifBlank { json.text("id") },8192)
        val title = json.text("title").ifBlank { json.text("name") }.ifBlank { root.text("title") }
            .ifBlank { fallbackTitle.ifBlank { "站点交互" } }
        val rawType = json.text("type").lowercase()
        val qrType = rawType in setOf("qrcode", "qr", "image", "img")
        val msgString = (json.opt("msg") as? String)?.trim().orEmpty()
        val explicitImage = listOf("imageUrl", "image", "img", "pic", "qrcodeUrl", "qrUrl")
            .firstNotNullOfOrNull { (json.opt(it) as? String)?.trim()?.takeIf(String::isNotBlank) }.orEmpty()
        val explicitQr = listOf("qrcode", "qr", "qrcodeContent")
            .firstNotNullOfOrNull { (json.opt(it) as? String)?.trim()?.takeIf(String::isNotBlank) }.orEmpty()
            .ifBlank { if (qrType) (json.opt("code") as? String)?.trim().orEmpty() else "" }
        val statusOnly = previous?.hasQr == true && !msgString.web() && !image(msgString) &&
            (json.text("status").lowercase() in setOf("pending","waiting","scanned","confirming") ||
                result(json) != null)
        val qrValue = explicitQr.ifBlank { if (qrType && !statusOnly) msgString else "" }
        val rawImage = explicitImage.ifBlank {
            qrValue.takeIf { image(it) || rawType in setOf("image", "img") && it.web() }.orEmpty()
        }
        val mappedImage = when {
            rawImage.startsWith("proxy://", true) -> proxyMapper(rawImage)
            rawImage.web() || rawImage.startsWith("data:image/", true) -> rawImage
            else -> "" // No repository file://, content://, intent:// or arbitrary deep links.
        }
        val qrContent = if (rawImage.isBlank()) bounded(qrValue,4096) else ""
        val options = ArrayList<SpiderActionOption>()
        (json.optJSONArray("option") ?: json.optJSONArray("options") ?:
            if (rawType in setOf("menu", "select")) json.optJSONArray("msg") else null)
            ?.also { if (it.length() > 128) invalidForm() }?.objects().orEmpty().forEach { row ->
                val name = row.text("name").ifBlank { row.text("title") }.ifBlank { row.text("label") }
                val command = action(row.opt("action")).ifBlank { action(row.opt("value")) }.ifBlank { bounded(row.text("id"),16384) }
                if (name.isNotBlank() && command.isNotBlank() && options.none { it.name == name && it.action == command })
                    options += SpiderActionOption(bounded(name,256), command)
            }
        val fields = ArrayList<SpiderActionField>()
        val msgVal = json.optJSONArray("fields") ?: json.opt("msg")
        val textMsg = when (msgVal) {
            is String -> if (qrType && (mappedImage.isNotBlank() || qrContent.isNotBlank()) && explicitImage.isBlank() && explicitQr.isBlank()) "" else msgVal.trim()
            is JSONArray -> {
                if (rawType !in setOf("menu","select") || json.optJSONArray("fields") != null) {
                    if (msgVal.length() > 64) invalidForm()
                    for (idx in 0 until msgVal.length()) {
                        val row = msgVal.optJSONObject(idx) ?: invalidForm()
                        val id = row.text("id").ifBlank { row.text("key") }.ifBlank { row.text("valueId") }.ifBlank { "field_$idx" }
                        val name = row.text("name").ifBlank { row.text("title") }.ifBlank { id }
                        fields += SpiderActionField(
                            id = fieldKey(id,fields),
                            label = row.text("label").ifBlank { name },
                            value = row.text("value"),
                            tip = row.text("tip").ifBlank { row.text("hint") },
                            choices = choices(row)
                        )
                    }
                }
                ""
            }
            else -> ""
        }
        val desc = listOf(textMsg.ifBlank { json.text("message") }, json.text("desc"), json.text("tip"), json.text("help"))
            .filter(String::isNotBlank).distinct().joinToString("\n")
        if (fields.isEmpty() && rawType in setOf("edit", "input")) {
            val id = fieldKey(json.text("valueId").ifBlank { "value" },fields)
            fields += SpiderActionField(
                id = id,
                label = json.text("tip").ifBlank { title },
                value = json.text("value"),
                tip = json.text("hint"),
                choices = choices(json)
            )
        }
        val effectiveType = when {
            fields.isNotEmpty() -> "input"
            options.isNotEmpty() -> "menu"
            mappedImage.isNotBlank() || qrContent.isNotBlank() -> "qrcode"
            rawType.isNotBlank() -> rawType
            else -> "msg"
        }
        val buttonLabel = when (json.optInt("button", -1)) {
            1 -> "保存"
            2 -> "确认"
            else -> json.text("confirm").ifBlank { if (fields.isNotEmpty()) "提交" else "确认" }
        }
        val submitAction = action(json.opt("action"))
        val fallbackAction = submitAction.ifBlank {
            if (actionId.isBlank()) "" else JSONObject().put("actionId", actionId).toString()
        }
        val refreshAction = action(json.opt("refresh")).ifBlank {
            if (json.opt("refresh") == true) fallbackAction else ""
        }
        val pollValue = json.opt("poll")
        val pollAction = when (pollValue) {
            is JSONObject -> when {
                pollValue.has("action") -> action(pollValue.opt("action"))
                pollValue.has("actionId") || pollValue.has("id") -> action(pollValue)
                else -> ""
            }
            true -> fallbackAction
            else -> action(pollValue)
        }
        val interval = (pollValue as? JSONObject)?.optLong("interval", 0)?.takeIf { it > 0 }
            ?: json.optLong("interval", 2500L)
        val step = listOf("step","stage","qrId","qrVersion","challengeId").mapNotNull { key ->
            json.text(key).takeIf { it.length in 1..256 }?.let { key+"="+it }
        }.joinToString("\u0000").let { if (it.isBlank()) "" else it.sha256() }
        val view = SpiderActionModel(
            actionId = actionId,
            type = effectiveType,
            title = title,
            message = desc,
            imageUrl = mappedImage,
            qrContent = qrContent,
            fields = fields,
            options = options,
            submitLabel = buttonLabel,
            suggestedLogin = detectLoginSite("$title $desc $actionId $qrContent"),
            submitAction = submitAction,
            refreshAction = refreshAction,
            pollAction = pollAction,
            pollIntervalMs = interval.coerceIn(1500L, 10000L),
            scanStep = step, pollSpecified = json.has("poll"),
            progress = when (json.text("status").lowercase()) {
                "scanned","confirming","awaiting_confirmation" -> AuthorizationPhase.SCANNED
                "checking","verifying","authorizing" -> AuthorizationPhase.EXCHANGING
                "retrying" -> AuthorizationPhase.RETRYING
                else -> null
            }
        )
        val state = result(json) ?: return view
        // A successful first step may carry a second challenge. Keep that
        // distinct from an echo of the already redeemed code at final success.
        if (state in setOf(SiteResult.SUCCESS,SiteResult.CHECK) && view.hasQr &&
            (view.replacesQr(previous) || previous == null && pollAction.isNotBlank())) return view
        return view.copy(terminal=true,result=state,pollAction="",qrContent="",imageUrl="",
            fields=emptyList(),options=emptyList(),submitAction="",refreshAction="",actionId="",
            message=view.message.ifBlank { state.label })
    }
}

@Composable
internal fun SpiderActionSheet(model: CinemaModel, request: SpiderActionRequest) = key(request) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf("") }
    var current by remember { mutableStateOf<SpiderActionModel?>(null) }
    val values = remember { mutableStateMapOf<String, String>() }
    var activeJob by remember { mutableStateOf<Job?>(null) }
    var generation by remember { mutableIntStateOf(0) }
    var lastPayload by remember { mutableStateOf(request.payload) }
    var authorization by remember { mutableStateOf<LoginSite?>(null) }
    var foreground by remember { mutableStateOf(false) }
    val pollBudget = remember { SitePollBudget() }
    val resumePoll = remember { Channel<Unit>(Channel.CONFLATED) }
    var paused by remember { mutableStateOf(false) }
    var scanRound by remember { mutableIntStateOf(0) }
    var challengeRevision by remember { mutableLongStateOf(-1L) }
    var challengeJar by remember { mutableStateOf<String?>(null) }
    var scriptRevision by remember { mutableStateOf(request.scriptRevision) }
    var scriptDigest by remember { mutableStateOf(request.scriptDigest) }
    var waitingForBili by remember { mutableStateOf(false) }
    var activeSender by remember { mutableStateOf<SiteQrLauncher?>(null) }
    var checking by remember { mutableStateOf(false) }
    val host = LocalActivity.current as? ComponentActivity
    var handedTo by remember { mutableStateOf<LoginSite?>(null) }
    var watch by remember { mutableStateOf<AuthorizationService.Watch?>(null) }
    fun endHandoff(status: SiteResult? = null) {
        val app = handedTo
        val previous = watch
        watch = null
        handedTo = null
        if (status != null && app != null && host != null && !foreground && !model.store.flag("private")) {
            previous?.complete {
                FocusIslandNotifier.showSiteResult(host,model.store,app,status)
                if (status == SiteResult.SUCCESS) SystemIntegration.returnToApp(host,host)
            }
        }
        previous?.close()
    }

    fun parse(raw: String, title: String): SpiderActionModel {
        if (model.catalog.find(request.site.hash) !== request.site || !model.catalog.authorized(request.site))
            throw UserProblem("站点或授权已变化，请重新打开")
        val parsed = SpiderActionParser.parse(raw, title, previous = current) { model.catalog.mapProxy(it, request.site) }
        if (request.site.publicOnly && parsed.imageUrl.web() && !Net.isPublicEndpoint(parsed.imageUrl) &&
            !model.catalog.isOwnProxy(parsed.imageUrl)) throw UserProblem("站点交互未返回公开地址")
        return parsed
    }

    fun applyParsed(parsed: SpiderActionModel, polling: Boolean = false) {
        val previous = current
        val changed = parsed.replacesQr(previous)
        if (changed || !parsed.hasQr || parsed.terminal) {
            activeSender?.close()
            activeSender = null
        }
        if (changed) {
            scanRound++
            pollBudget.newChallenge()
            endHandoff(SiteResult.NEXT_SCAN)
        } else if (!parsed.hasQr) scanRound = 0
        else if (scanRound == 0) scanRound = 1
        if (parsed.hasQr && (!polling || previous?.hasQr != true)) {
            challengeRevision = model.store.siteAccountRevision.value
            challengeJar = model.catalog.siteGrant(request.site)
        }
        current = parsed
        if (polling && parsed.fields == previous?.fields) return
        values.clear()
        parsed.fields.forEach { field -> values[field.id] = field.value }
    }

    fun validChallenge(): Boolean {
        if (scriptRevision != null && (scriptRevision != model.store.siteAccountRevision.value ||
                scriptDigest == null || scriptDigest != model.catalog.siteGrant(request.site))) return false
        return current?.hasQr != true ||
            (model.catalog.find(request.site.hash) === request.site && model.catalog.authorized(request.site) &&
                challengeJar == model.catalog.siteGrant(request.site) &&
                (challengeJar == null || challengeRevision == model.store.siteAccountRevision.value))
    }

    fun retireChallenge(message: String) {
        if (current?.hasQr != true && scriptRevision == null) return
        request.stopped(SiteActionStop.Changed)
        generation++
        activeJob?.cancel()
        busy = false
        error = ""
        waitingForBili = false
        endHandoff(SiteResult.CHECK)
        applyParsed(SpiderActionModel(title=current?.title ?: request.title,message=message,
            terminal=true,result=SiteResult.CHECK))
    }

    fun dispatch(payload: String, fallbackTitle: String, polling: Boolean = false, manual: Boolean = false) {
        if (payload.isBlank()) return
        if (manual && !polling && request.site.script && scriptRevision == null) {
            request.bindScript(model.catalog.siteGrant(request.site),model.store.siteAccountRevision.value)
            scriptRevision = request.scriptRevision
            scriptDigest = request.scriptDigest
        }
        if (!validChallenge()) {
            retireChallenge("站点或账号授权已变化，请重新打开站点。")
            return
        }
        activeJob?.cancel()
        val stamp = ++generation
        lastPayload = payload
        if (!polling || manual) {
            pollBudget.reset()
            paused = false
            endHandoff()
        }
        checking = polling
        busy = true
        error = ""
        val revision = model.store.siteAccountRevision.value
        request.dispatched(polling)
        activeJob = scope.launch {
            try {
                val raw = if (polling) model.catalog.spiderAction(request.site,payload.trim())
                    else if (manual && request.site.script) withContext(cn.liuguang.cinema.catalog.DirectoryGesture() +
                        cn.liuguang.cinema.catalog.ScriptVisit(request.site,revision,"action")) {
                        model.catalog.spiderAction(request.site,payload.trim())
                    }
                    else withContext(cn.liuguang.cinema.catalog.DirectoryGesture()) {
                        model.catalog.spiderAction(request.site, payload.trim())
                    }
                ensureActive()
                if (generation != stamp || model.spiderAction !== request) return@launch
                if (!validChallenge()) {
                    retireChallenge("站点或账号授权已变化，请重新打开站点。")
                    return@launch
                }
                if (polling && raw.isBlank()) throw UserProblem("站点未返回状态，请手动刷新后重试")
                val parsed = parse(raw, fallbackTitle)
                if (polling && !parsed.terminal && !parsed.replacesQr(current))
                    watch?.update(parsed.progress ?: AuthorizationPhase.SITE)
                applyParsed(if (polling) parsed.afterPoll(current) else parsed, polling)
                if (polling && (parsed.terminal || current?.pollAction.isNullOrBlank()))
                    endHandoff(parsed.result ?: SiteResult.CHECK)
            } catch (e: cn.liuguang.cinema.catalog.DirectoryHost.DirectoryDismissed) {
                ensureActive()
                if (generation == stamp && model.spiderAction === request) {
                    endHandoff()
                    model.dismissSpiderAction()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (generation == stamp) {
                    val stop = SiteActionStop.from(e,request.site,manual,polling)
                    if (stop == null) {
                        error = e.forUser()
                        if (polling) endHandoff(SiteResult.CHECK)
                    } else if (!validChallenge()) {
                        retireChallenge("站点或账号授权已变化，请重新打开站点。")
                    } else {
                        endHandoff(SiteResult.CHECK)
                        request.stopped(stop)
                        waitingForBili = stop == SiteActionStop.Verify
                        applyParsed(stop.card(fallbackTitle))
                    }
                }
            } finally {
                if (isActive && generation == stamp) busy = false
            }
        }
    }

    LaunchedEffect(request) {
        val previous = request.resume
        if (!validChallenge()) {
            retireChallenge(SiteActionStop.Changed.message)
        } else if (previous != null) {
            waitingForBili = previous == SiteActionStop.Verify
            applyParsed(previous.card(request.title))
            busy = false
        } else if (request.initialResponse || SpiderActionParser.isPresentation(request.payload)) {
            paused = request.polled
            try { applyParsed(parse(request.payload, request.title)) }
            catch (e: Exception) {
                if (e is CancellationException) throw e
                error = e.forUser()
            } finally { busy = false }
        } else dispatch(request.payload, request.title,manual=request.scriptRevision != null)
    }
    DisposableEffect(request) { onDispose {
        generation++
        waitingForBili = false
        activeJob?.cancel()
        activeSender?.close()
        watch?.close()
    } }
    LaunchedEffect(request) {
        combine(model.store.siteAccountRevision, model.catalog.generation) { _,_ -> Unit }.collect {
            if (authorization == null && model.spiderAction === request && !validChallenge())
                retireChallenge("站点或账号授权已变化，请重新打开站点。")
        }
    }
    LifecycleResumeEffect(request) {
        foreground = true
        if (handedTo != null) {
            endHandoff()
            resumePoll.trySend(Unit)
        }
        onPauseOrDispose { foreground = false }
    }

    fun close() {
        generation++
        activeJob?.cancel()
        activeSender?.close()
        endHandoff()
        model.dismissSpiderAction()
    }

    val view = current
    var openNative by remember(view) { mutableStateOf(false) }
    if (openNative && view != null && request.nativeEntry(view)) {
        Confirm("在本站继续？","将由「${request.site.name.take(64)}」执行这项操作，可能修改本站设置或账号状态。","继续",{ openNative=false }) {
            openNative = false
            if (!busy && current === view && model.spiderAction === request && validChallenge() &&
                request.nativeEntry(view)) dispatch(request.payload,view.title,manual=true)
        }
    }
    LaunchedEffect(request) {
        fun ready() = current?.takeIf {
            it.pollAction.isNotBlank() && !it.terminal && !busy && !paused && (foreground || handedTo != null) &&
                authorization == null && model.managingSite == null && error.isBlank() && model.spiderAction === request
        }
        fun pausePolling() {
            paused = true
            activeSender?.clearAlbum()
            endHandoff(SiteResult.CHECK)
        }
        // One serial loop stays alive across a client handoff. A lifecycle
        // resume can wake it once, never race a second request or replay submit.
        while (isActive) {
            val scheduled = snapshotFlow { ready() }.filterNotNull().first()
            val stamp = generation
            if (!pollBudget.available(android.os.SystemClock.elapsedRealtime())) {
                pausePolling()
                continue
            }
            withTimeoutOrNull(scheduled.pollIntervalMs) { resumePoll.receive() }
            if (ready() !== scheduled || generation != stamp) continue
            if (!pollBudget.take(android.os.SystemClock.elapsedRealtime())) {
                pausePolling()
                continue
            }
            dispatch(scheduled.pollAction, scheduled.title, polling = true)
            activeJob?.join()
        }
    }

    val login = authorization
    if (login != null) {
        androidx.compose.ui.window.Dialog(onDismissRequest = { authorization = null },
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
            Box(Modifier.fillMaxSize().background(palette.surface)) {
                AuthorizationPage(model, login, { authorization = null }, { account ->
                    // The existing cloud page owns its WebView login flow; never open repository URLs here.
                    authorization = null
                    close()
                    model.pendingDrive = account.type
                    model.go(Screen.Cloud)
                }) { result ->
                    if (result !is LoginStep.Drive && result !is LoginStep.Bili) return@AuthorizationPage
                    authorization = null
                    if (model.spiderAction !== request) return@AuthorizationPage
                    retireChallenge("本机已登录，请重新打开站点核对授权。")
                    model.alert("本机已登录${login.label}")
                    val retry = request.onAuthorized
                    val access = model.catalog.siteAccounts.status(request.site,login)
                    if (model.catalog.siteGrant(request.site) != null && !model.store.flag("private") &&
                        access !in setOf(SiteAccess.SHARED,SiteAccess.LINKED)) {
                        // Host sign-in and granting a component access are distinct
                        // user choices. Don't replay a failing player request here.
                        current = current?.copy(message = "本机已登录。请为本站选择授权方式，再重试原线路。",pollAction = "")
                        model.managingSite = request.site
                    } else if (retry != null) { close(); retry() }
                    else {
                        val refresh = current?.refreshAction.orEmpty()
                        if (refresh.isNotBlank()) dispatch(refresh, current?.title ?: request.title)
                        else current = current?.copy(message = "授权已完成，请关闭提示后重新播放或刷新站点。", pollAction = "")
                    }
                }
            }
        }
    } else Form(view?.title ?: request.title.ifBlank { "站点配置" }, { close() }) {
        if (waitingForBili) Action("到 B 站验证",primary=true) {
            val stamp = generation
            fun currentRequest() = waitingForBili && generation == stamp &&
                model.spiderAction === request && validChallenge()
            model.startBiliVerification("",valid=::currentRequest) {
                if (currentRequest()) {
                    waitingForBili = false
                    request.stopped(SiteActionStop.Verified)
                    applyParsed(SiteActionStop.Verified.card(request.title))
                }
            }
        }
        if (busy && !checking) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text("正在加载站点交互界面…", style = typography.bodySmall, color = palette.onSurfaceVariant)
        }
        if (error.isNotBlank()) {
            Hint(error, "重试") {
                if (current == null && (request.initialResponse || SpiderActionParser.isPresentation(request.payload))) {
                    runCatching { applyParsed(parse(request.payload, request.title)); error = "" }
                        .onFailure { error = it.forUser() }
                } else dispatch(lastPayload, view?.title ?: request.title, polling=checking, manual=true)
            }
        }
        if (view != null) {
            if (view.hasQr && !view.terminal) {
                if (scanRound > 1) Text("站点已更新二维码，请完成第 ${scanRound} 次扫码。请核对新图及授权内容。",
                    style = typography.bodyMedium, color = palette.primary)
                key(view.imageUrl, view.qrContent, view.suggestedLogin, view.scanStep, scanRound) {
                    var attempt by remember { mutableIntStateOf(0) }
                    var failed by remember { mutableStateOf(false) }
                    val graphic by produceState<SiteQr?>(null,attempt) {
                        failed = false
                        value = null
                        value = SiteQr.load(view,view.imageUrl.web() && model.catalog.isOwnProxy(view.imageUrl))
                        failed = value == null
                    }
                    Box(Modifier.align(Alignment.CenterHorizontally).size(216.dp)
                        .clip(RoundedCornerShape(18.dp)).background(Color.White).padding(10.dp),
                        contentAlignment = Alignment.Center) {
                        val qr = graphic
                        when {
                            qr != null -> Image(qr.bitmap.asImageBitmap(),"站点二维码",Modifier.fillMaxSize(),filterQuality = FilterQuality.None)
                            failed -> TextButton({ attempt++ }) { Text("二维码加载失败，点击重试",color = Color.DarkGray) }
                            else -> CircularProgressIndicator(Modifier.size(28.dp))
                        }
                    }
                    val qr = graphic
                    if (host != null && qr?.readable == true) {
                        val round = scanRound
                        val sender = remember(host,qr,attempt) {
                            SiteQrLauncher(host,qr,
                                valid = {
                                    foreground && model.spiderAction === request && graphic === qr && validChallenge() &&
                                        round == scanRound && current?.scanStep == view.scanStep && current?.terminal == false &&
                                        current?.imageUrl == view.imageUrl && current?.qrContent == view.qrContent &&
                                        model.catalog.find(request.site.hash) === request.site &&
                                        model.catalog.authorized(request.site)
                                },
                                reminders = { !current?.pollAction.isNullOrBlank() && !model.store.flag("private") },
                                beforeLaunch = { provider ->
                                    endHandoff()
                                    if (!current?.pollAction.isNullOrBlank() && !model.store.flag("private")) {
                                        watch = AuthorizationService.Watch(host,provider)
                                        watch?.begin(if (round > 1) AuthorizationPhase.REPEAT else AuthorizationPhase.SITE)
                                    }
                                },
                                delivered = { provider ->
                                    if (paused) { pollBudget.reset(); paused = false }
                                    if (!current?.pollAction.isNullOrBlank()) handedTo = provider
                                    else endHandoff()
                                },
                                aborted = { if (round == scanRound && graphic === qr) endHandoff() })
                        }
                        DisposableEffect(sender) {
                            activeSender = sender
                            onDispose {
                                if (activeSender === sender) activeSender = null
                                sender.close()
                            }
                        }
                        Text("确认后请返回此页。若需再扫同一张图，可再次打开客户端。",style = typography.bodySmall)
                        Action(qr.button,Icons.AutoMirrored.Outlined.OpenInNew,primary = true,
                            modifier = Modifier.fillMaxWidth(),enabled = foreground && (!busy || checking)) { sender.open() }
                    }
                    if (view.imageUrl.web() && qr != null) {
                        Action("重新读取二维码图片", Icons.Outlined.Refresh, enabled = foreground && !busy,
                            modifier = Modifier.fillMaxWidth()) {
                            activeSender?.close()
                            endHandoff()
                            attempt++
                        }
                    }
                }
            }
            if (view.message.isNotBlank()) {
                Text(view.message, style = typography.bodyMedium, color = palette.onSurface)
            }
            if (view.fields.isNotEmpty()) {
                view.fields.forEach { field ->
                    val currentVal = values[field.id] ?: field.value
                    Field(field.label, currentVal, paste = true, limit = 4096) { values[field.id] = it }
                    if (field.choices.isNotEmpty()) {
                        val labels = field.choices.map { it.first }
                        val idx = field.choices.indexOfFirst { it.second == currentVal }
                        Tags(labels, idx) { picked -> values[field.id] = field.choices[picked].second }
                    }
                    if (field.tip.isNotBlank() && field.tip != field.label) {
                        Text(field.tip, style = typography.bodySmall, color = palette.onSurfaceVariant)
                    }
                }
                Action(view.submitLabel, Icons.Outlined.CheckCircle, primary = true,
                    enabled = !busy && (view.actionId.isNotBlank() || view.submitAction.isNotBlank()), modifier = Modifier.fillMaxWidth()) {
                    dispatch(SpiderActionParser.submitPayload(view, values), view.title,manual=true)
                }
            }
            if (view.options.isNotEmpty()) {
                Panel {
                    view.options.forEachIndexed { idx, opt ->
                        if (idx > 0) HorizontalDivider(Modifier.padding(horizontal = 14.dp), color = palette.outlineVariant.copy(.5f))
                        Entry(opt.name, "", Icons.Outlined.Tune) {
                            if (!busy) dispatch(opt.action, opt.name,manual=true)
                        }
                    }
                }
            }
            val loginSite = view.suggestedLogin
            if (model.catalog.siteGrant(request.site) != null && !model.store.flag("private") &&
                (loginSite != null || request.onAuthorized != null)) {
                Action("管理本站账号",Icons.Outlined.VerifiedUser,enabled=!busy,modifier=Modifier.fillMaxWidth()) {
                    model.managingSite = request.site
                }
            }
            if (loginSite != null) {
                HorizontalDivider(color = palette.outlineVariant.copy(.45f))
                Text(
                    "内置${loginSite.label}授权使用官方二维码和已校验客户端。登录后由你选择是否向本站授权，无痕时不复用。部分组件需要独立扫码。",
                    style = typography.bodySmall,
                    color = palette.onSurfaceVariant
                )
                Action(
                    "使用内置${loginSite.label}授权",
                    if (loginSite == LoginSite.BILI) Icons.Outlined.SmartDisplay else Icons.Outlined.Cloud,
                    primary = view.fields.isEmpty() && view.options.isEmpty(),
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    generation++
                    activeJob?.cancel()
                    busy = false
                    error = ""
                    endHandoff()
                    authorization = loginSite
                }
            }
            if (!view.terminal && view.fields.isEmpty() && view.options.isEmpty() && view.submitAction.isNotBlank()) {
                Action(view.submitLabel, Icons.Outlined.CheckCircle, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                    dispatch(view.submitAction, view.title,manual=true)
                }
            }
            if (request.nativeEntry(view)) {
                Action("在本站继续", Icons.AutoMirrored.Outlined.OpenInNew, enabled = !busy,modifier=Modifier.fillMaxWidth()) {
                    openNative = true
                }
            }
            val refresh = if (view.requiresClient) "" else view.refreshAction.ifBlank { view.pollAction }.ifBlank {
                if (!view.hasQr && !view.terminal && view.fields.isEmpty() && view.options.isEmpty())
                    SpiderActionParser.submitPayload(view, emptyMap()) else ""
            }
            if (refresh.isNotBlank() && refresh != view.submitAction) {
                Action("刷新状态", Icons.Outlined.Refresh, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                    dispatch(refresh, view.title, polling = refresh == view.pollAction, manual = true)
                }
            }
            if (view.pollAction.isNotBlank() && paused) {
                Text("自动查询已暂停，请手动刷新状态。", style = typography.bodySmall, color = palette.onSurfaceVariant)
            }
        }
    }
}
