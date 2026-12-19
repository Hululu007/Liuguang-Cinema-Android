package cn.liuguang.cinema.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.*
import kotlinx.coroutines.*
import org.json.JSONObject

internal val SUBTITLE_TARGETS = listOf(
    "中文" to "Chinese", "英语" to "English", "日语" to "Japanese", "韩语" to "Korean",
    "法语" to "French", "德语" to "German", "西班牙语" to "Spanish", "俄语" to "Russian","繁体中文" to "Traditional Chinese")

@Composable fun CaptionSettings(model: CinemaModel, screen: Screen) {
    if (screen == Screen.Ai) { Intelligence(model); return }
    SettingsPage(model,screen) { groups,_ ->
        if ("comments" in groups) {
            section("visible") {
                Section("弹幕")
                Panel { SavedToggle(model, "danmaku", "显示弹幕", "开启后按集自动加载与匹配，播放中可按 D 键切换", true) }
            }
            section("style") { DanmakuControls(model) }
        }
        if ("account" in groups) section("account") {
            Section("在线账号")
            CommentAccount(model)
        }
        if ("subtitles" in groups) section("captions") {
            Section("字幕")
            Panel { SavedToggle(model,"subtitleAuto","自动加载随片字幕","优先使用本集已保存的智能字幕，也可读取片源或同目录字幕",true) }
            Panel { Box(Modifier.padding(horizontal=10.dp,vertical=8.dp)) { SubtitleStyleControls(model) } }
            Panel { Entry("智能字幕", "实时转写、生成字幕、翻译与导出", Icons.Outlined.Translate) { model.go(Screen.Ai) } }
        }
    }
}

@Composable private fun CommentAccount(model: CinemaModel) {
    val context = LocalContext.current
    val store = model.store
    val scope = rememberCoroutineScope()
    var enabled by remember { mutableStateOf(store.string(CommentCatalog.KEY).isNotEmpty() || store.string(CommentCatalog.RELAY_KEY).isNotEmpty()) }
    var edit by remember { mutableStateOf(false) }
    var app by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    var relay by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    var testing by remember { mutableStateOf<Job?>(null) }
    fun savedConfig() = runCatching { JSONObject(store.string(CommentCatalog.KEY)) }.getOrNull()
    fun savedRelay() = store.string(CommentCatalog.RELAY_KEY).ifBlank { savedConfig()?.text("relay").orEmpty() }
    fun closeForm() {
        app = ""; secret = ""; status = ""; edit = false
    }
    Panel {
        Entry("弹弹play",
            when {
                savedRelay().isNotBlank() -> "已配置自定义签名中继 · 仅保存在此设备"
                enabled -> "已配置官方凭据 · 仅保存在此设备"
                else -> "默认签名中继已就绪 · 可选填官方凭据或自定义中继"
            },Icons.Outlined.Key) { relay = savedRelay(); edit = true }
        Entry("测试弹弹play 连接","通过当前凭据或签名中继实际请求一次并显示延迟",Icons.Outlined.NetworkCheck) {
            if (testing != null) return@Entry
            val config = store.string(CommentCatalog.KEY)
            val relayValue = savedRelay()
            testing = scope.launch {
                status = "正在测试连接…"
                try {
                    val result = CommentCatalog(credentials = { config }, relay = { relayValue }).testConnection()
                    status = result.message + if (result.target.isNotBlank()) " · ${result.target}" else ""
                } finally { if (isActive) testing = null }
            }
        }
        if (status.isNotEmpty()) Text(status,style=typography.bodySmall,color=palette.onSurfaceVariant)
    }
    if (edit) Form("弹弹play 开放弹幕网络", { closeForm() }) {
        Text("不配置也可使用其他来源。凭据只供本机签名，不会随片库同步或备份。")
        TextButton({ launchBrowser(context,model,"https://doc.dandanplay.com/open/") }) { Text("查看官方说明") }
        Text("默认签名中继：${CommentCatalog.DEFAULT_RELAY}。可填写多个 HTTPS 地址，用逗号分隔自动故障转移。",style=typography.bodySmall)
        Field("AppId",app,limit = 128,paste = true) { app = it.trim() }
        Field("AppSecret",secret,secret = true,limit = 512,paste = true) { secret = it.trim() }
        Field("签名中继地址（逗号分隔）",relay,limit = 1024,paste = true) { relay = it.trim() }
        if (status.isNotEmpty()) Text(status,style=typography.bodySmall,color=palette.onSurfaceVariant)
        Buttons {
            Action("保存",Icons.Outlined.Check,true,testing == null) {
                val existing = savedConfig()
                val nextApp = app.trim().ifEmpty { existing?.text("app").orEmpty() }
                val nextSecret = secret.trim().ifEmpty { existing?.text("secret").orEmpty() }
                val nextRelay = if (relay.trim().isEmpty()) "" else CommentCatalog.parseRelays(relay.trim(), strict = true).joinToString(",")
                when {
                    relay.trim().isNotEmpty() && nextRelay.isEmpty() -> {
                        status = "请输入有效的公网 HTTPS 中继地址，多个地址用逗号分隔"; return@Action
                    }
                    (nextApp.isNotEmpty() || nextSecret.isNotEmpty()) && !CommentCatalog.validAccount(nextApp, nextSecret) -> {
                        status = "请同时填写有效的 AppId 和 AppSecret"; return@Action
                    }
                }
                if (nextApp.isEmpty() && nextSecret.isEmpty() && nextRelay.isEmpty()) {
                    store.put(CommentCatalog.KEY, null)
                    store.put(CommentCatalog.RELAY_KEY, null)
                    enabled = false
                } else {
                    val config = JSONObject().put("app", nextApp).put("secret", nextSecret).put("relay", nextRelay)
                    store.put(CommentCatalog.KEY, config.toString())
                    store.put(CommentCatalog.RELAY_KEY, nextRelay)
                    enabled = true
                }
                app = ""; secret = ""; status = "已加密保存弹弹play设置"; edit = false
            }
            Action("测试连接",Icons.Outlined.NetworkCheck,enabled = testing == null) {
                if (testing != null) return@Action
                val config = store.string(CommentCatalog.KEY)
                val relayValue = relay.trim()
                testing = scope.launch {
                    status = "正在测试连接…"
                    try {
                        val result = CommentCatalog(credentials = { config }, relay = { relayValue }).testConnection()
                        status = result.message + if (result.target.isNotBlank()) " · ${result.target}" else ""
                    } finally { if (isActive) testing = null }
                }
            }
            if (enabled) TextButton({
                val keepRelay = savedRelay()
                if (keepRelay.isBlank()) store.put(CommentCatalog.KEY, null)
                else store.put(CommentCatalog.KEY, JSONObject().put("app","").put("secret","").put("relay",keepRelay).toString())
                if (keepRelay.isBlank()) store.put(CommentCatalog.RELAY_KEY, null) else store.put(CommentCatalog.RELAY_KEY, keepRelay)
                app = ""; secret = ""; enabled = keepRelay.isNotBlank(); status = "已移除官方凭据"; edit = false
            }) { Text("移除凭据") }
            TextButton({
                store.put(CommentCatalog.KEY,null)
                store.put(CommentCatalog.RELAY_KEY,null)
                app = ""; secret = ""; relay = ""; enabled = false; status = "已恢复默认弹弹play设置"
                edit = false
            }) { Text("恢复默认") }
        }
    }
}

@Composable private fun Intelligence(model: CinemaModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = model.store
    var saved by remember { mutableStateOf(store.string("ai.key").isNotEmpty()) }
    var key by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var input by remember { mutableStateOf<Uri?>(null) }
    var status by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf<Job?>(null) }
    var result by remember { mutableStateOf("") }
    val activity=androidx.activity.compose.LocalActivity.current as? MainActivity
    val service by PlaybackService.instance.collectAsState()
    val current=service?.current?.takeUnless { it.live || it.audio }
    val currentTrack=model.activeCaptions?.takeIf { it.key==current?.captionKey }
    val currentMedia=current?.takeIf { it.film.site=="local" }?.episode?.url?.takeIf { it.startsWith("content://") }
    var forPlayback by remember { mutableStateOf<String?>(null) }
    var pendingTrack by remember { mutableStateOf<LoadedCaptions?>(null) }
    var pendingKey by remember { mutableStateOf<String?>(null) }
    var translateAfter by remember { mutableStateOf(false) }
    var combine by remember { mutableStateOf(false) }
    fun resetInput() {
        confirm=""
        input=null
        pendingKey=null
        pendingTrack=null
        translateAfter=false
    }
    fun prompt(title:String,uri:Uri?=null,track:LoadedCaptions?=null,alsoTranslate:Boolean=false) {
        input=uri
        pendingTrack=track
        pendingKey=current?.captionKey
        translateAfter=alsoTranslate
        confirm=title
    }
    fun pick(launch:()->Unit) {
        activity?.returningFromFiles=true
        runCatching(launch).onFailure {
            activity?.returningFromFiles=false
            model.alert("设备没有可用的文件选择器")
        }
    }
    fun run(block: suspend () -> Unit) {
        if (busy != null) return
        busy = scope.launch {
            try { block() }
            catch (ex: Exception) { if (ex !is CancellationException) status = ex.forUser() }
            finally { if (isActive) busy = null }
        }
    }
    val selectMedia = rememberLauncherForActivityResult(ReadDocument()) { uri ->
        activity?.returningFromFiles=false
        if (uri!=null) prompt(if (combine) "生成并翻译字幕" else "提取音轨并生成字幕",uri,alsoTranslate=combine)
        combine=false
    }
    val selectText = rememberLauncherForActivityResult(ReadDocument()) { uri ->
        activity?.returningFromFiles=false
        if (uri!=null) prompt("翻译所选字幕",uri)
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/x-subrip")) { uri ->
        activity?.returningFromFiles=false
        if (uri?.scheme=="content") run {
            withContext(Dispatchers.IO) {
                val output = context.contentResolver.openOutputStream(uri, "wt") ?: throw UserProblem("无法保存到所选目录")
                output.use { it.write(result.toByteArray()) }
            }
            status = "已保存 SRT 字幕"
        }
    }
    SettingsPage(model,Screen.Ai) { groups,_ ->
        if ("setup" in groups) section("setup") {
            Section("阿里云百炼", action = "管理密钥") { launchBrowser(context, model,"https://bailian.console.aliyun.com/?apiKey=1#/api-key") }
            Text("使用个人 API Key，密钥只在本机加密保存。请核对计费区域和用量。")
            SavedChoice(model, "ai.international", "服务区域", listOf("中国内地","国际"), listOf("false","true"))
            Field(if (saved) "密钥已保存 · 可输入新密钥" else "API Key", key, secret = true, limit = 512) { key = it }
            Buttons {
                Action("加密保存", Icons.Outlined.Lock, true, key.isNotBlank() && busy == null) {
                    val config = SpeechConfig.from(store).copy(key = key.trim())
                    if (runCatching { config.validate() }.isFailure) status = "请核对密钥格式"
                    else { store.put("ai.key", config.key); key = ""; saved = true; status = "已在本机保存密钥" }
                }
                Action("验证连接", enabled = saved && busy == null) { run {
                    status = "验证临时存储授权"
                    SubtitleCloud.policy(SpeechConfig.from(store))
                    status = "密钥可用于申请临时存储"
                } }
                if (saved) Action("清除密钥", enabled = busy == null) {
                    PlaybackService.instance.value?.captions?.stop()
                    store.put("ai.key", null); saved = false; key = ""; status = "已清除密钥"
                }
            }
        }
        if ("language" in groups) section("language") {
            SavedChoice(model, "ai.asr","语音识别",listOf("Qwen3 ASR","Paraformer V2"),listOf("qwen3-asr-flash-filetrans","paraformer-v2"))
            SavedChoice(model, "ai.source","音频语言",listOf("自动","中文","英文","日文","韩文"),listOf("auto","zh","en","ja","ko"))
            SavedChoice(model, "ai.mt","翻译模型",listOf("Qwen MT Flash","Qwen MT Plus"),listOf("qwen-mt-flash","qwen-mt-plus"))
            SavedChoice(model, "ai.target","翻译目标",SUBTITLE_TARGETS.map { it.first },
                SUBTITLE_TARGETS.map { it.second }, "Chinese")
            Panel {
                SavedToggle(model, "ai.dual","双语字幕","保留翻译前的原文",true)
                SavedToggle(model, "ai.liveMt","实时字幕翻译","完整句子才提交翻译，产生额外费用")
            }
        }
        if ("export" in groups) section("export") {
            Section("生成与导出")
            Text("本地媒体只提取 AAC 或 MP3 音轨。在线视频可在播放器的「字幕与弹幕」中按集开启实时字幕。", style = typography.bodySmall)
            if (!saved) Hint("先在「服务」保存密钥，再提交转写或翻译。")
            Buttons {
                Action("转写音视频",Icons.Outlined.Audiotrack,true,saved && busy==null) {
                    combine=false
                    pick { selectMedia.launch(arrayOf("audio/*","video/*")) }
                }
                Action("生成并翻译",enabled=saved && busy==null) {
                    combine=true
                    pick { selectMedia.launch(arrayOf("audio/*","video/*")) }
                }
                Action("翻译字幕",Icons.Outlined.Translate,enabled=saved && busy==null) {
                    pick { selectText.launch(arrayOf("*/*")) }
                }
            }
            if (currentMedia!=null || currentTrack!=null) {
                Text(current?.title.orEmpty(),maxLines=2,style=typography.titleMedium)
                Buttons {
                    if (currentMedia!=null) {
                        Action("转写当前文件",enabled=saved && busy==null) { prompt("转写当前文件",Uri.parse(currentMedia)) }
                        Action("转写并翻译当前文件",enabled=saved && busy==null) {
                            prompt("转写并翻译当前文件",Uri.parse(currentMedia),alsoTranslate=true)
                        }
                    }
                    if (currentTrack!=null) Action("翻译当前字幕",enabled=saved && busy==null) { prompt("翻译当前字幕",track=currentTrack) }
                }
            }
        }
        if (busy != null || status.isNotEmpty() || result.isNotEmpty()) section("progress") {
            if (busy != null) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Action("停止等待") { busy?.cancel(); busy = null; status = "本机已停止等待。已提交的云端任务仍可能计费。" }
            }
            if (status.isNotEmpty()) Text(status, color = palette.secondary)
            if (result.isNotEmpty()) {
                Text(result.take(240), maxLines = 8, style = typography.bodySmall)
                Buttons {
                    Action("保存 SRT", Icons.Outlined.SaveAlt, true, busy == null) {
                        activity?.returningFromFiles=true
                        runCatching { save.launch("流光字幕.srt") }.onFailure {
                            activity?.returningFromFiles=false
                            model.alert(if (current!=null) "设备不支持另存文件，可选择「用于当前影片」" else "设备没有可用的文件保存器")
                        }
                    }
                    if (current!=null && forPlayback==current.captionKey) Action("用于当前影片", enabled = busy == null) {
                        if (service?.current?.captionKey!=forPlayback) return@Action
                        store.put("subtitle." + current.historyKey, result)
                        model.back()
                    }
                }
            }
        }
        if ("export" in groups) section("current") {
            if (current != null && store.string("subtitle." + current.historyKey).isNotEmpty()) {
                Action("移除本集智能字幕") { store.put("subtitle." + current.historyKey, null); model.alert("已移除本集字幕") }
            }
        }
    }
    if (confirm.isNotBlank()) {
        val translate=confirm.startsWith("翻译")
        val notice=when {
            translate -> "字幕文字将发给百炼，可能产生翻译费用。"
            translateAfter -> "将音轨上传至百炼临时存储，再提交识别文本翻译。转写和翻译均可能计费。"
            else -> "文件的音轨会上传到百炼临时存储，转写可能计费。"
        }
        Confirm("$confirm？",notice+"请确认你有权处理这些内容。","确认提交",::resetInput) {
            val selected=input
            val captions=pendingTrack
            val owner=pendingKey
            val timing=model.subtitleTiming
            val includeTranslation=translateAfter
            resetInput()
            if (owner!=current?.captionKey || captions!=null && captions!==currentTrack) {
                status="播放内容或字幕已更换，请重新选择"
            } else if (selected?.scheme=="content" || captions!=null) run {
                status="正在准备"
                result=""
                forPlayback=owner
                val config=SpeechConfig.from(store)
                val source=when {
                    captions!=null -> withContext(Dispatchers.Default) { timing.corrected(captions.cues) }
                    translate -> {
                        val raw=MediaExtras.readText(context,requireNotNull(selected))
                        withContext(Dispatchers.Default) { CaptionFiles.parse(raw) }
                    }
                    else -> SubtitleCloud.transcribe(context,requireNotNull(selected),config) { status=it }
                }
                currentCoroutineContext().ensureActive()
                val subtitles=if (translate || includeTranslation) SubtitleCloud.translateCues(source,config) { status=it } else source
                if (subtitles.isEmpty()) throw UserProblem("未识别到有效字幕")
                result=withContext(Dispatchers.Default) { SubtitleCloud.srt(subtitles) }
                status="已生成 ${subtitles.size} 条字幕，请保存后再离开"
            } else status="无法读取所选文件，请重新选择"
        }
    }
}
