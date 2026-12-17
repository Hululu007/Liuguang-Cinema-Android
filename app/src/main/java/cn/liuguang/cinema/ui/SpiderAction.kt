package cn.liuguang.cinema.ui

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import coil3.compose.AsyncImage
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeEncoder
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

internal data class SpiderActionRequest(
    val site: Site,
    val title: String,
    val payload: String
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
    val suggestedLogin: LoginSite? = null
)

internal object SpiderActionParser {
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

    fun detectLoginSite(text: String): LoginSite? {
        val lower = text.lowercase()
        return when {
            "夸克" in text || "quark" in lower -> LoginSite.QUARK
            "uc" in lower && ("盘" in text || "cookie" in lower || "登录" in text || "扫码" in text) -> LoginSite.UC
            "阿里" in text || "alipan" in lower || "aliyun" in lower -> LoginSite.ALI
            "百度" in text || "baidu" in lower -> LoginSite.BAIDU
            "哔哩" in text || "b站" in lower || "bilibili" in lower -> LoginSite.BILI
            else -> null
        }
    }

    fun parse(raw: String, fallbackTitle: String = "", proxyMapper: (String) -> String = { it }): SpiderActionModel {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return SpiderActionModel(title = fallbackTitle.ifBlank { "站点配置" }, message = "操作已完成")
        }
        val json = runCatching {
            if (trimmed.startsWith("{")) JSONObject(RepositoryInput.normalizeJson(trimmed)) else null
        }.getOrNull()
        if (json == null) {
            val isUrl = trimmed.web() || trimmed.startsWith("proxy://", true)
            val mapped = if (trimmed.startsWith("proxy://", true)) proxyMapper(trimmed) else trimmed
            return SpiderActionModel(
                type = if (isUrl) "qrcode" else "msg",
                title = fallbackTitle.ifBlank { "站点提示" },
                message = if (isUrl) "请使用对应客户端扫描二维码" else trimmed.take(2048),
                imageUrl = if (isUrl && (mapped.contains("qr", true) || mapped.contains("image", true) || mapped.endsWith(".png", true))) mapped else "",
                qrContent = if (isUrl && !mapped.endsWith(".png", true)) mapped else "",
                suggestedLogin = detectLoginSite("$fallbackTitle $trimmed")
            )
        }
        val actionId = json.text("actionId").ifBlank { json.text("id") }
        val title = json.text("title").ifBlank { json.text("name") }.ifBlank { fallbackTitle.ifBlank { "站点交互" } }
        val rawType = json.text("type").lowercase()
        val rawImage = listOf("imageUrl", "image", "img", "pic", "qrcodeUrl", "qrUrl")
            .firstNotNullOfOrNull { json.text(it).takeIf(String::isNotBlank) }.orEmpty()
        val mappedImage = if (rawImage.startsWith("proxy://", true)) proxyMapper(rawImage) else rawImage
        val qrContent = listOf("qrcode", "qr", "code", "qrcodeContent")
            .firstNotNullOfOrNull { json.text(it).takeIf(String::isNotBlank) }.orEmpty()
        val options = ArrayList<SpiderActionOption>()
        (json.optJSONArray("option") ?: json.optJSONArray("options"))?.objects().orEmpty().take(64).forEach { row ->
            val name = row.text("name").ifBlank { row.text("title") }
            val action = row.text("action").ifBlank { row.text("value") }.ifBlank { row.text("id") }
            if (name.isNotBlank() && action.isNotBlank()) options += SpiderActionOption(name, action)
        }
        val fields = ArrayList<SpiderActionField>()
        val msgVal = json.opt("msg")
        val textMsg = when (msgVal) {
            is String -> msgVal.trim()
            is JSONArray -> {
                msgVal.objects().take(16).forEachIndexed { idx, row ->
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
        val desc = listOf(textMsg, json.text("desc"), json.text("tip"), json.text("help"))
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
            suggestedLogin = detectLoginSite("$title $desc $actionId")
        )
    }
}

@Composable
internal fun SpiderActionSheet(model: CinemaModel, request: SpiderActionRequest) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf("") }
    var current by remember { mutableStateOf<SpiderActionModel?>(null) }
    val values = remember { mutableStateMapOf<String, String>() }
    var activeJob by remember { mutableStateOf<Job?>(null) }

    fun applyParsed(parsed: SpiderActionModel) {
        current = parsed
        values.clear()
        parsed.fields.forEach { field -> values[field.id] = field.value }
    }

    fun dispatch(payload: String, fallbackTitle: String) {
        activeJob?.cancel()
        busy = true
        error = ""
        activeJob = scope.launch {
            try {
                val trimmed = payload.trim()
                val raw = try {
                    model.catalog.spiderAction(request.site, trimmed)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (trimmed.startsWith("{") && trimmed.contains("actionId")) trimmed else throw e
                }
                val parsed = SpiderActionParser.parse(raw, fallbackTitle) { url ->
                    model.catalog.mapProxy(url, request.site)
                }
                applyParsed(parsed)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.forUser()
            } finally {
                if (isActive) busy = false
            }
        }
    }

    LaunchedEffect(request) {
        dispatch(request.payload, request.title)
    }

    fun close() {
        activeJob?.cancel()
        model.dismissSpiderAction()
    }

    val view = current
    Form(view?.title ?: request.title.ifBlank { "站点配置" }, { close() }) {
        if (busy) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text("正在加载站点交互界面…", style = typography.bodySmall, color = palette.onSurfaceVariant)
        }
        if (error.isNotBlank()) {
            Hint(error, "重试") { dispatch(request.payload, request.title) }
        }
        if (view != null) {
            if (view.imageUrl.isNotBlank() || view.qrContent.isNotBlank()) {
                val decodedBitmap by produceState<ImageBitmap?>(null, view.imageUrl, view.qrContent) {
                    value = withContext(Dispatchers.Default) {
                        when {
                            view.imageUrl.startsWith("data:image", true) -> {
                                val b64 = view.imageUrl.substringAfter("base64,", "")
                                runCatching {
                                    val bytes = Base64.decode(b64, Base64.DEFAULT)
                                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                                }.getOrNull()
                            }
                            view.qrContent.isNotBlank() -> runCatching {
                                BarcodeEncoder().encodeBitmap(view.qrContent, BarcodeFormat.QR_CODE, 600, 600).asImageBitmap()
                            }.getOrNull()
                            else -> null
                        }
                    }
                }
                Box(
                    Modifier.align(Alignment.CenterHorizontally)
                        .size(216.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(Color.White)
                        .padding(10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    val bmp = decodedBitmap
                    when {
                        bmp != null -> Image(bmp, "站点二维码", Modifier.fillMaxSize(), filterQuality = FilterQuality.None)
                        view.imageUrl.web() -> AsyncImage(view.imageUrl, "站点二维码", Modifier.fillMaxSize())
                        else -> CircularProgressIndicator(Modifier.size(28.dp))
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
                Action(view.submitLabel, Icons.Outlined.CheckCircle, primary = true, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                    val payload = JSONObject().apply {
                        if (view.actionId.isNotBlank()) put("actionId", view.actionId)
                        values.forEach { (k, v) -> put(k, v) }
                    }.toString()
                    dispatch(payload, view.title)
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
                Text(
                    "也可使用流光影院内置${loginSite.label}授权，登录后将自动共享凭据给本机站点。",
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
                    close()
                    if (loginSite == LoginSite.BILI) {
                        model.go(Screen.Bili)
                    } else {
                        model.pendingDrive = loginSite.provider
                        model.go(Screen.Cloud)
                    }
                }
            }
            if (view.fields.isEmpty() && view.options.isEmpty() && view.actionId.isNotBlank()) {
                Action("刷新状态", Icons.Outlined.Refresh, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                    dispatch(request.payload, view.title)
                }
            }
        }
    }
}
