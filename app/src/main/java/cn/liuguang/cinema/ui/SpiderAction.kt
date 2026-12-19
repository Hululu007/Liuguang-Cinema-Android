package cn.liuguang.cinema.ui

import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import cn.liuguang.cinema.platform.AuthorizationService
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
import org.json.JSONArray
import org.json.JSONObject

internal data class SpiderActionRequest(
    val site: Site,
    val title: String,
    val payload: String,
    // playerContent has already run: render its response, never call action with that response.
    val initialResponse: Boolean = false,
    val onAuthorized: (() -> Unit)? = null
)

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
    val result: SiteResult? = null
)

internal object SpiderActionParser {
    private fun document(raw: String): JSONObject? = runCatching {
        JSONObject(RepositoryInput.normalizeJson(raw.trim()))
    }.getOrNull()

    /** An actionId alone is a command, not a presentation. Never classify normal player URLs as UI. */
    fun isPresentation(raw: String): Boolean = sitePresentation(raw)

    private fun action(value: Any?): String = when (value) {
        is String -> value.trim().take(16384)
        is JSONObject -> value.toString().takeIf { it.length <= 16384 }.orEmpty()
        else -> ""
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

    private fun parseSelectData(raw: String): List<Pair<String, String>> {
        if (raw.isBlank()) return emptyList()
        return raw.split(',').mapNotNull { entry ->
            val trimmed = entry.trim()
            if (trimmed.isEmpty()) return@mapNotNull null
            val parts = trimmed.split(":=", limit = 2)
            val label = parts[0].trim()
            val value = parts.getOrNull(1)?.trim().orEmpty().ifBlank { label }
            if (label.isEmpty()) null else label to value
        }
    }

    fun detectLoginSite(text: String): LoginSite? = LoginSite.detect(text)

    fun parse(raw: String, fallbackTitle: String = "", proxyMapper: (String) -> String = { it }): SpiderActionModel {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return SpiderActionModel(title = fallbackTitle.ifBlank { "站点配置" }, message = "操作已完成")
        }
        val json = document(trimmed)
        if (json == null) {
            val isUrl = trimmed.web() || trimmed.startsWith("proxy://", true)
            val mapped = if (trimmed.startsWith("proxy://", true)) proxyMapper(trimmed) else trimmed
            return SpiderActionModel(
                type = if (isUrl) "qrcode" else "msg",
                title = fallbackTitle.ifBlank { "站点提示" },
                message = if (isUrl) "请使用对应客户端扫描二维码" else trimmed.take(2048),
                imageUrl = if (isUrl && image(trimmed)) mapped else "",
                qrContent = if (isUrl && !image(trimmed)) trimmed.take(4096) else "",
                suggestedLogin = detectLoginSite("$fallbackTitle $trimmed")
            )
        }
        val actionId = json.text("actionId").ifBlank { json.text("id") }
        val title = json.text("title").ifBlank { json.text("name") }.ifBlank { fallbackTitle.ifBlank { "站点交互" } }
        val rawType = json.text("type").lowercase()
        val qrType = rawType in setOf("qrcode", "qr", "image", "img")
        val msgString = (json.opt("msg") as? String)?.trim().orEmpty()
        val explicitImage = listOf("imageUrl", "image", "img", "pic", "qrcodeUrl", "qrUrl")
            .firstNotNullOfOrNull { (json.opt(it) as? String)?.trim()?.takeIf(String::isNotBlank) }.orEmpty()
        val explicitQr = listOf("qrcode", "qr", "qrcodeContent")
            .firstNotNullOfOrNull { (json.opt(it) as? String)?.trim()?.takeIf(String::isNotBlank) }.orEmpty()
            .ifBlank { if (qrType) (json.opt("code") as? String)?.trim().orEmpty() else "" }
        val qrValue = explicitQr.ifBlank { if (qrType) msgString else "" }
        val rawImage = explicitImage.ifBlank {
            qrValue.takeIf { image(it) || rawType in setOf("image", "img") && it.web() }.orEmpty()
        }
        val mappedImage = when {
            rawImage.startsWith("proxy://", true) -> proxyMapper(rawImage)
            rawImage.web() || rawImage.startsWith("data:image/", true) -> rawImage
            else -> "" // No repository file://, content://, intent:// or arbitrary deep links.
        }
        val qrContent = if (rawImage.isBlank()) qrValue.take(4096) else ""
        val options = ArrayList<SpiderActionOption>()
        (json.optJSONArray("option") ?: json.optJSONArray("options") ?:
            if (rawType in setOf("menu", "select")) json.optJSONArray("msg") else null)
            ?.objects().orEmpty().take(64).forEach { row ->
                val name = row.text("name").ifBlank { row.text("title") }.ifBlank { row.text("label") }
                val command = action(row.opt("action")).ifBlank { action(row.opt("value")) }.ifBlank { row.text("id") }
                if (name.isNotBlank() && command.isNotBlank() && options.none { it.name == name && it.action == command })
                    options += SpiderActionOption(name.take(256), command)
            }
        val fields = ArrayList<SpiderActionField>()
        val msgVal = json.optJSONArray("fields") ?: json.opt("msg")
        val textMsg = when (msgVal) {
            is String -> if (qrType && (mappedImage.isNotBlank() || qrContent.isNotBlank()) && explicitImage.isBlank() && explicitQr.isBlank()) "" else msgVal.trim()
            is JSONArray -> {
                msgVal.objects().take(16).filter { rawType !in setOf("menu", "select") }.forEachIndexed { idx, row ->
                    val id = row.text("id").ifBlank { "field_$idx" }
                    val name = row.text("name").ifBlank { row.text("title") }.ifBlank { id }
                    fields += SpiderActionField(
                        id = id,
                        label = name,
                        value = row.text("value"),
                        tip = row.text("tip").ifBlank { row.text("hint") },
                        choices = parseSelectData(row.text("selectData"))
                    )
                }
                ""
            }
            else -> ""
        }
        val desc = listOf(textMsg.ifBlank { json.text("message") }, json.text("desc"), json.text("tip"), json.text("help"))
            .filter(String::isNotBlank).distinct().joinToString("\n")
        if (fields.isEmpty() && rawType in setOf("edit", "input")) {
            val id = json.text("valueId").ifBlank { "value" }
            fields += SpiderActionField(
                id = id,
                label = json.text("tip").ifBlank { title },
                value = json.text("value"),
                tip = json.text("hint"),
                choices = parseSelectData(json.text("selectData"))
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
        val result = when (json.text("status").lowercase()) {
            "success" -> SiteResult.SUCCESS
            "failed", "cancelled", "canceled" -> SiteResult.FAILED
            "expired" -> SiteResult.EXPIRED
            "completed" -> SiteResult.CHECK
            else -> if (json.optBoolean("completed")) SiteResult.CHECK else null
        }
        val terminal = result != null
        return SpiderActionModel(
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
            pollAction = if (terminal) "" else pollAction,
            pollIntervalMs = interval.coerceIn(1500L, 10000L),
            terminal = terminal, result = result
        )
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
    var polls by remember { mutableIntStateOf(0) }
    var pollStarted by remember { mutableLongStateOf(0L) }
    var checking by remember { mutableStateOf(false) }
    val host = LocalActivity.current as? ComponentActivity
    var handedTo by remember { mutableStateOf<LoginSite?>(null) }
    var watch by remember { mutableStateOf<AuthorizationService.Watch?>(null) }
    fun endHandoff(status: SiteResult? = null) {
        val app = handedTo
        watch?.close()
        watch = null
        handedTo = null
        if (status != null && app != null && host != null && !foreground && !model.store.flag("private")) {
            FocusIslandNotifier.showSiteResult(host,model.store,app,status)
            if (status == SiteResult.SUCCESS) SystemIntegration.returnToApp(host,host)
        }
    }

    fun parse(raw: String, title: String): SpiderActionModel {
        if (model.catalog.find(request.site.hash) !== request.site || !model.catalog.authorized(request.site))
            throw UserProblem("站点或授权已变化，请重新打开")
        val parsed = SpiderActionParser.parse(raw, title) { model.catalog.mapProxy(it, request.site) }
        if (request.site.publicOnly && parsed.imageUrl.web() && !Net.isPublicEndpoint(parsed.imageUrl) &&
            !model.catalog.isOwnProxy(parsed.imageUrl)) throw UserProblem("站点交互未返回公开地址")
        return parsed
    }

    fun applyParsed(parsed: SpiderActionModel) {
        current = parsed
        values.clear()
        parsed.fields.forEach { field -> values[field.id] = field.value }
    }

    fun dispatch(payload: String, fallbackTitle: String, polling: Boolean = false) {
        if (payload.isBlank()) return
        activeJob?.cancel()
        val stamp = ++generation
        lastPayload = payload
        if (!polling) { polls = 0; pollStarted = 0L; endHandoff() }
        checking = polling
        busy = true
        error = ""
        activeJob = scope.launch {
            try {
                val raw = if (polling) model.catalog.spiderAction(request.site,payload.trim())
                    else withContext(cn.liuguang.cinema.catalog.DirectoryGesture()) {
                        model.catalog.spiderAction(request.site, payload.trim())
                    }
                ensureActive()
                if (generation != stamp) return@launch
                if (polling && raw.isBlank()) throw UserProblem("站点未返回状态，请手动刷新后重试")
                val parsed = parse(raw, fallbackTitle)
                val previous = current
                // Some spiders return only a waiting message from poll, not another QR schema.
                if (polling && previous != null && !parsed.terminal && parsed.type == "msg" &&
                    parsed.fields.isEmpty() && parsed.options.isEmpty()) {
                    current = previous.copy(message = parsed.message)
                } else applyParsed(parsed)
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
                    error = e.forUser()
                    if (polling) endHandoff(SiteResult.CHECK)
                }
            } finally {
                if (isActive && generation == stamp) busy = false
            }
        }
    }

    LaunchedEffect(request) {
        if (request.initialResponse || SpiderActionParser.isPresentation(request.payload)) {
            try { applyParsed(parse(request.payload, request.title)) }
            catch (e: Exception) {
                if (e is CancellationException) throw e
                error = e.forUser()
            } finally { busy = false }
        } else dispatch(request.payload, request.title)
    }
    DisposableEffect(request) { onDispose { activeJob?.cancel(); watch?.close() } }
    LifecycleResumeEffect(request) {
        foreground = true
        if (handedTo != null) endHandoff()
        onPauseOrDispose { foreground = false }
    }

    fun close() {
        generation++
        activeJob?.cancel()
        model.dismissSpiderAction()
    }

    val view = current
    LaunchedEffect(view?.pollAction,busy,foreground,authorization,error,handedTo) {
        if (view == null || view.pollAction.isBlank() || busy || (!foreground && handedTo == null) ||
            authorization != null || error.isNotBlank()) return@LaunchedEffect
        val now = android.os.SystemClock.elapsedRealtime()
        if (pollStarted == 0L) pollStarted = now
        if (polls >= 40 || now - pollStarted >= 120000L) {
            endHandoff(SiteResult.CHECK)
            return@LaunchedEffect
        }
        delay(view.pollIntervalMs)
        polls++
        dispatch(view.pollAction, view.title, polling = true)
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
                    model.alert("已完成${login.label}授权")
                    val retry = request.onAuthorized
                    if (retry != null) { close(); retry() }
                    else {
                        val refresh = current?.refreshAction.orEmpty()
                        if (refresh.isNotBlank()) dispatch(refresh, current?.title ?: request.title)
                        else current = current?.copy(message = "授权已完成，请关闭提示后重新播放或刷新站点。", pollAction = "")
                    }
                }
            }
        }
    } else Form(view?.title ?: request.title.ifBlank { "站点配置" }, { close() }) {
        if (busy && !checking) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text("正在加载站点交互界面…", style = typography.bodySmall, color = palette.onSurfaceVariant)
        }
        if (error.isNotBlank()) {
            Hint(error, "重试") {
                if (current == null && (request.initialResponse || SpiderActionParser.isPresentation(request.payload))) {
                    runCatching { applyParsed(parse(request.payload, request.title)); error = "" }
                        .onFailure { error = it.forUser() }
                } else dispatch(lastPayload, view?.title ?: request.title)
            }
        }
        if (view != null) {
            if (view.imageUrl.isNotBlank() || view.qrContent.isNotBlank()) {
                key(view.imageUrl, view.qrContent, view.suggestedLogin) {
                    var attempt by remember { mutableIntStateOf(0) }
                    var failed by remember { mutableStateOf(false) }
                    val graphic by produceState<SiteQr?>(null,attempt) {
                        failed = false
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
                        val sender = remember(host,qr) {
                            SiteQrLauncher(host,qr,
                                valid = {
                                    foreground && model.spiderAction === request && graphic === qr &&
                                        current?.imageUrl == view.imageUrl && current?.qrContent == view.qrContent &&
                                        model.catalog.find(request.site.hash) === request.site &&
                                        model.catalog.authorized(request.site)
                                },
                                reminders = { !current?.pollAction.isNullOrBlank() && !model.store.flag("private") },
                                beforeLaunch = { provider ->
                                    endHandoff()
                                    if (!current?.pollAction.isNullOrBlank() && !model.store.flag("private")) {
                                        watch = AuthorizationService.Watch(host,provider)
                                        watch?.begin()
                                    }
                                },
                                delivered = { provider ->
                                    if (!current?.pollAction.isNullOrBlank()) handedTo = provider
                                    else endHandoff()
                                },
                                aborted = { endHandoff() })
                        }
                        DisposableEffect(sender) { onDispose { sender.close() } }
                        Text("请核对站点和授权内容，确认后返回此页。",style = typography.bodySmall)
                        Action(qr.button,Icons.AutoMirrored.Outlined.OpenInNew,primary = true,
                            modifier = Modifier.fillMaxWidth(),enabled = foreground && (!busy || checking)) { sender.open() }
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
                    dispatch(SpiderActionParser.submitPayload(view, values), view.title)
                }
            }
            if (view.options.isNotEmpty()) {
                Panel {
                    view.options.forEachIndexed { idx, opt ->
                        if (idx > 0) HorizontalDivider(Modifier.padding(horizontal = 14.dp), color = palette.outlineVariant.copy(.5f))
                        Entry(opt.name, "", Icons.Outlined.Tune) {
                            if (!busy) dispatch(opt.action, opt.name)
                        }
                    }
                }
            }
            val loginSite = view.suggestedLogin
            if (loginSite != null) {
                HorizontalDivider(color = palette.outlineVariant.copy(.45f))
                if (loginSite != LoginSite.ALI && model.catalog.siteGrant(request.site) != null && !model.store.flag("private")) {
                    Action("管理本站账号",Icons.Outlined.VerifiedUser,enabled=!busy,modifier=Modifier.fillMaxWidth()) {
                        model.managingSite = request.site
                    }
                }
                Text(
                    "内置${loginSite.label}授权使用官方二维码和已校验客户端。登录信息仅存本机；无痕和跨端联动不复用，站点专用登录仍可能需要单独扫码。",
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
            if (view.fields.isEmpty() && view.options.isEmpty() && view.submitAction.isNotBlank()) {
                Action(view.submitLabel, Icons.Outlined.CheckCircle, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                    dispatch(view.submitAction, view.title)
                }
            }
            val refresh = view.refreshAction.ifBlank { view.pollAction }.ifBlank {
                if (view.fields.isEmpty() && view.options.isEmpty()) SpiderActionParser.submitPayload(view, emptyMap()) else ""
            }
            if (refresh.isNotBlank() && refresh != view.submitAction) {
                Action("刷新状态", Icons.Outlined.Refresh, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                    dispatch(refresh, view.title)
                }
            }
            if (view.pollAction.isNotBlank() && (polls >= 40 || pollStarted > 0L && android.os.SystemClock.elapsedRealtime() - pollStarted >= 120000L)) {
                Text("自动查询已暂停，请手动刷新状态。", style = typography.bodySmall, color = palette.onSurfaceVariant)
            }
        }
    }
}
