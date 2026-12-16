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

@Composable fun CaptionSettings(model: CinemaModel, screen: Screen) {
    val store = model.store
    if (screen == Screen.Ai) { Intelligence(model); return }
    var words by remember { mutableStateOf(store.string("blocked")) }
    var patterns by remember { mutableStateOf(store.string("regex")) }
    var warning by remember { mutableStateOf("") }
    FormPage(model, screen.title) {
        Section("字幕")
        SavedChoice(model, "subSize", "外部字幕字号", listOf("14","16","19","22","26","30"), initial = "19")
        Panel { Entry("智能字幕", "实时转写、生成字幕、翻译与导出", Icons.Outlined.Translate) { model.go(Screen.Ai) } }
        Section("在线匹配")
        CommentAccount(model)
        Section("弹幕")
        Panel {
            SavedToggle(model, "danmaku", "默认显示弹幕", "可在播放器内单独切换", true)
            SavedToggle(model, "filter", "基础屏蔽", "过滤整条招揽信息，不替换普通句子", true)
        }
        SavedChoice(model, "danmakuSize", "弹幕字号", listOf("14","16","18","21","24","28"), initial = "18")
        SavedChoice(model, "danmakuAlpha", "不透明度", listOf("40%","60%","80%","88%","100%"), listOf("102","153","204","224","255"),"224")
        Field("普通屏蔽词 · 换行或逗号分隔", words, lines = 3) { words = it }
        Field("正则表达式 · 每行一条", patterns, lines = 3) { patterns = it; warning = "" }
        Text("使用 RE2 语法，最多 64 条。已打开的播放页请重新载入弹幕。", style = typography.bodySmall)
        if (warning.isNotBlank()) Text(warning, color = palette.error)
        Action("保存屏蔽规则", Icons.Outlined.Check, true) {
            val rules = patterns.lines().map(String::trim).filter(String::isNotBlank)
            val bad = rules.indexOfFirst { runCatching { com.google.re2j.Pattern.compile(it) }.isFailure }
            when {
                rules.size > 64 -> warning = "最多保存 64 条规则"
                bad >= 0 -> warning = "第 ${bad+1} 条正则表达式有误"
                else -> { store.put("blocked", words); store.put("regex", rules.joinToString("\n")); model.alert("屏蔽规则已保存") }
            }
        }
    }
}

@Composable private fun CommentAccount(model: CinemaModel) {
    val context = LocalContext.current
    val store = model.store
    var enabled by remember { mutableStateOf(store.string(CommentCatalog.KEY).isNotEmpty()) }
    var edit by remember { mutableStateOf(false) }
    var app by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    Panel {
        Entry("弹弹play", if (enabled) "已配置 · 仅保存在此设备" else "可选 · 使用你获准使用的开放接口凭据",Icons.Outlined.Key) { edit = true }
    }
    if (edit) Form("弹弹play 开放弹幕网络", { secret = ""; app = ""; edit = false }) {
        Text("不配置也可使用其他来源。凭据只供本机签名，不会随片库同步或备份。")
        TextButton({ launchBrowser(context,model,"https://doc.dandanplay.com/open/") }) { Text("查看官方说明") }
        Field("AppId",app,limit = 128,paste = true) { app = it.trim() }
        Field("AppSecret",secret,secret = true,limit = 512,paste = true) { secret = it.trim() }
        Buttons {
            Action("保存",Icons.Outlined.Check,true,CommentCatalog.validAccount(app,secret)) {
                store.put(CommentCatalog.KEY,org.json.JSONObject().put("app",app).put("secret",secret).toString())
                app = ""; secret = ""; enabled = true; edit = false
            }
            if (enabled) TextButton({
                store.put(CommentCatalog.KEY,null)
                app = ""; secret = ""; enabled = false; edit = false
            }) { Text("移除凭据") }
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
    val current = model.playback
    fun run(block: suspend () -> Unit) {
        if (busy != null) return
        busy = scope.launch {
            try { block() }
            catch (ex: Exception) { if (ex !is CancellationException) status = ex.forUser() }
            finally { if (isActive) busy = null }
        }
    }
    val selectMedia = rememberLauncherForActivityResult(ReadDocument()) { uri ->
        if (uri != null) { input = uri; confirm = "提取音轨并生成字幕" }
    }
    val selectText = rememberLauncherForActivityResult(ReadDocument()) { uri ->
        if (uri != null) { input = uri; confirm = "翻译所选字幕" }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/x-subrip")) { uri ->
        if (uri != null) run {
            withContext(Dispatchers.IO) {
                val output = context.contentResolver.openOutputStream(uri, "wt") ?: throw UserProblem("无法保存到所选目录")
                output.use { it.write(result.toByteArray()) }
            }
            status = "已保存 SRT 字幕"
        }
    }
    FormPage(model, Screen.Ai.title) {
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
        SavedChoice(model, "ai.asr","语音识别",listOf("Qwen3 ASR","Paraformer V2"),listOf("qwen3-asr-flash-filetrans","paraformer-v2"))
        SavedChoice(model, "ai.source","音频语言",listOf("自动","中文","英文","日文","韩文"),listOf("auto","zh","en","ja","ko"))
        SavedChoice(model, "ai.mt","翻译模型",listOf("Qwen MT Flash","Qwen MT Plus"),listOf("qwen-mt-flash","qwen-mt-plus"))
        SavedChoice(model, "ai.target","翻译目标",listOf("中文","英语","日语","韩语","法语","西班牙语"),
            listOf("Chinese","English","Japanese","Korean","French","Spanish"))
        Panel {
            SavedToggle(model, "ai.dual","双语字幕","保留翻译前的原文",true)
            SavedToggle(model, "ai.liveMt","实时字幕翻译","完整句子才提交翻译，产生额外费用")
        }
        Section("生成与导出")
        Text("本地媒体只提取 AAC 或 MP3 音轨。在线视频可在播放器的「字幕与弹幕」中按集开启实时字幕。", style = typography.bodySmall)
        Buttons {
            Action("转写音视频", Icons.Outlined.Audiotrack, true, saved && busy == null) { runCatching { selectMedia.launch(arrayOf("audio/*","video/*")) }.onFailure { model.alert("找不到文件选择器") } }
            Action("翻译字幕", Icons.Outlined.Translate, enabled = saved && busy == null) { runCatching { selectText.launch(arrayOf("*/*")) }.onFailure { model.alert("找不到文件选择器") } }
        }
        if (busy != null) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Action("停止等待") { busy?.cancel(); busy = null; status = "本机已停止等待。已提交的云端任务仍可能计费。" }
        }
        if (status.isNotEmpty()) Text(status, color = palette.secondary)
        if (result.isNotEmpty()) {
            Text(result.take(240), maxLines = 8, style = typography.bodySmall)
            Buttons {
                Action("保存 SRT", Icons.Outlined.SaveAlt, true, busy == null) { save.launch("流光字幕.srt") }
                if (current != null) Action("用于当前影片", enabled = busy == null) {
                    store.put("subtitle." + current.historyKey, result)
                    model.back()
                }
            }
        }
        if (current != null && store.string("subtitle." + current.historyKey).isNotEmpty()) {
            Action("移除本集智能字幕") { store.put("subtitle." + current.historyKey, null); model.alert("已移除本集字幕") }
        }
    }
    if (confirm.isNotBlank()) Confirm("$confirm？", if (confirm.startsWith("翻译")) "字幕文字将发给百炼，可能产生翻译费用。" else
        "所选文件的音轨会上传到百炼临时存储并计费。确认你有权处理这份内容。", "确认提交", { confirm = ""; input = null }) {
        val translate = confirm.startsWith("翻译")
        val selected = input
        confirm = ""; input = null
        if (selected != null) run {
            status = "正在准备"
            result = ""
            val config = SpeechConfig.from(store)
            val subtitles = if (translate) {
                val raw = MediaExtras.readText(context, selected)
                val cues = withContext(Dispatchers.Default) { TimedText.captions(raw) }
                SubtitleCloud.translateCues(cues, config) { status = it }
            } else SubtitleCloud.transcribe(context, selected, config) { status = it }
            result = withContext(Dispatchers.Default) { SubtitleCloud.srt(subtitles) }
            status = "已生成 ${subtitles.size} 条字幕，请保存后再离开"
        }
    }
}
