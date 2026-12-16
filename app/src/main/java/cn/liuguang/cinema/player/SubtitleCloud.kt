package cn.liuguang.cinema.player

import android.content.Context
import android.media.*
import android.net.Uri
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.*
import java.io.*
import java.nio.ByteBuffer
import java.util.*

data class SpeechConfig(val key: String, val international: Boolean, val asr: String, val translation: String,
                        val target: String, val source: String, val dual: Boolean, val liveTranslation: Boolean) {
    val base get() = if (international) "https://dashscope-intl.aliyuncs.com" else "https://dashscope.aliyuncs.com"
    val auth get() = mapOf("Authorization" to "Bearer $key")
    fun validate() {
        if (!key.startsWith("sk-") || key.length < 12 || key.any { it.code !in 33..126 }) throw UserProblem("请先保存有效的百炼密钥")
    }
    companion object {
        fun from(store: Vault) = SpeechConfig(store.string("ai.key"), store.flag("ai.international"),
            store.string("ai.asr", "qwen3-asr-flash-filetrans"), store.string("ai.mt", "qwen-mt-flash"),
            store.string("ai.target", "Chinese"), store.string("ai.source", "auto"), store.flag("ai.dual", true), store.flag("ai.liveMt"))
    }
    override fun toString() = "SpeechConfig($asr, $translation, $target)"
}
object SubtitleCloud {
    private fun json(body: JSONObject) = body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
    private fun checked(address: String): String {
        val url = address.toHttpUrl()
        if (!url.isHttps || !url.host.endsWith(".aliyuncs.com") || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty())
            throw UserProblem("转写服务返回了未授权的存储地址")
        return address
    }
    suspend fun policy(config: SpeechConfig): JSONObject {
        config.validate()
        return JSONObject(Net.read("${config.base}/api/v1/uploads?action=getPolicy&model=${config.asr}", config.auth,
            publicOnly = true).text()).getJSONObject("data")
    }
    suspend fun translate(value: String, config: SpeechConfig): String {
        config.validate()
        val row = JSONObject().put("role", "user").put("content", value)
        val options = JSONObject().put("source_lang","auto").put("target_lang",config.target)
        val data = JSONObject().put("model", config.translation).put("messages", JSONArray().put(row)).put("translation_options",options)
        val raw = Net.read("${config.base}/compatible-mode/v1/chat/completions", config.auth, publicOnly = true,
            method = "POST", body = json(data))
        val text = JSONObject(raw.text()).getJSONArray("choices").getJSONObject(0).getJSONObject("message").text("content")
        if (text.isEmpty()) throw UserProblem("翻译结果为空")
        return text
    }
    suspend fun translateCues(cues: List<TimedText.Cue>, config: SpeechConfig, progress: (String) -> Unit): List<TimedText.Cue> {
        if (cues.isEmpty() || cues.size > 5000) throw UserProblem("单次可翻译 1 至 5000 条字幕")
        val output = mutableListOf<TimedText.Cue>()
        for (group in cues.chunked(8)) {
            currentCoroutineContext().ensureActive()
            progress("翻译 ${output.size} / ${cues.size}")
            val parts = translate(group.joinToString("\n") { it.text.replace('\n',' ') }, config).lines().filter { it.isNotBlank() }
            for ((index,cue) in group.withIndex()) {
                val text = if (parts.size == group.size) parts[index] else translate(cue.text,config)
                output.add(TimedText.Cue(cue.start, cue.end, if (config.dual) "${cue.text}\n$text" else text, cue.color))
            }
        }
        return output
    }
    suspend fun transcribe(context: Context, uri: Uri, config: SpeechConfig, progress: (String) -> Unit): List<TimedText.Cue> {
        config.validate()
        progress("提取音轨")
        val directory = File(context.cacheDir, "audio-" + UUID.randomUUID())
        if (!directory.mkdir()) throw UserProblem("无法创建临时音频文件")
        try {
            val audio = extract(context, uri, directory)
            progress("上传 ${audio.length() / 1024} KB 音轨")
            val info = policy(config)
            val key = info.getString("upload_dir").trimEnd('/') + "/" + audio.name
            val body = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("OSSAccessKeyId", info.getString("oss_access_key_id"))
                .addFormDataPart("policy", info.getString("policy"))
                .addFormDataPart("Signature", info.getString("signature"))
                .addFormDataPart("key", key)
                .addFormDataPart("x-oss-object-acl", "private")
                .addFormDataPart("x-oss-forbid-overwrite", "true")
                .addFormDataPart("success_action_status","200")
                .addFormDataPart("file", audio.name, audio.asRequestBody("application/octet-stream".toMediaType())).build()
            Net.read(checked(info.getString("upload_host")), method = "POST", body = body, publicOnly = true, timeoutSeconds = 600)
            progress("提交语音转写")
            val input = JSONObject()
            val params = JSONObject().put("channel_id", JSONArray().put(0))
            if (config.asr == "paraformer-v2") {
                input.put("file_urls", JSONArray().put("oss://$key"))
                params.put("timestamp_alignment_enabled", true)
                if (config.source != "auto") params.put("language_hints", JSONArray().put(config.source))
            } else {
                input.put("file_url","oss://$key")
                params.put("enable_words", true).put("enable_itn",true)
                if (config.source != "auto") params.put("language", config.source)
            }
            val payload = JSONObject().put("model",config.asr).put("input", input).put("parameters", params)
            val task = Net.read("${config.base}/api/v1/services/audio/asr/transcription",
                config.auth + mapOf("X-DashScope-Async" to "enable","X-DashScope-OssResourceResolve" to "enable"), method = "POST",
                body = json(payload), publicOnly = true)
            val id = JSONObject(task.text()).getJSONObject("output").getString("task_id")
            if (!id.matches(Regex("[a-zA-Z0-9_-]{1,120}"))) throw UserProblem("转写任务标识无效")
            repeat(600) { index ->
                delay(3000)
                progress("等待转写完成 · ${(index + 1) * 3} 秒")
                val out = JSONObject(Net.read("${config.base}/api/v1/tasks/$id", config.auth, publicOnly = true).text()).getJSONObject("output")
                when (out.text("task_status")) {
                    "FAILED", "CANCELED", "UNKNOWN" -> throw UserProblem("转写任务失败，请核对区域、模型和账户额度")
                    "SUCCEEDED" -> {
                        val address = out.optJSONObject("result")?.text("transcription_url").orEmpty().ifBlank {
                            out.objects("results").firstNotNullOfOrNull { it.text("transcription_url").takeIf(String::isNotBlank) }.orEmpty()
                        }
                        val raw = Net.read(checked(address), publicOnly = true, limit = 16_777_216).text()
                        return withContext(Dispatchers.Default) { fromResult(raw) }
                    }
                }
            }
            throw UserProblem("转写尚未完成，请在百炼控制台查看任务")
        } finally {
            directory.listFiles()?.forEach { it.delete() }
            directory.delete()
        }
    }
    fun fromResult(raw: String): List<TimedText.Cue> = JSONObject(raw).objects("transcripts").flatMap { it.objects("sentences") }
        .mapNotNull {
            val begin = it.optLong("begin_time").coerceAtLeast(0)
            val end = it.optLong("end_time").takeIf { t -> t > begin } ?: begin + 1500L
            val content = it.text("text")
            if (content.isBlank()) null else TimedText.Cue(begin, end, content, -1)
        }.sortedBy { it.start }.ifEmpty { throw UserProblem("没有识别到带时间戳的语音") }

    /** Remux the selected audio track only. A video container is never uploaded as a fallback. */
    suspend fun extract(context: Context, uri: Uri, directory: File): File = withContext(Dispatchers.IO) {
        if (uri.scheme != "content") throw UserProblem("请通过文件选择器授权需要转写的媒体")
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var mp3: FileOutputStream? = null
        try {
            extractor.setDataSource(context, uri, null)
            val index = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) in setOf(MediaFormat.MIMETYPE_AUDIO_AAC, MediaFormat.MIMETYPE_AUDIO_MPEG)
            } ?: throw UserProblem("仅支持 AAC 或 MP3 音轨，也可使用播放器中的实时字幕")
            extractor.selectTrack(index)
            val format = extractor.getTrackFormat(index)
            val isMp3 = format.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_MPEG
            val target = File(directory, UUID.randomUUID().toString() + if (isMp3) ".mp3" else ".m4a")
            var track = 0
            if (isMp3) mp3 = FileOutputStream(target)
            else {
                muxer = MediaMuxer(target.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                track = muxer.addTrack(format)
                muxer.start()
            }
            val data = ByteBuffer.allocate(1024 * 1024)
            val info = MediaCodec.BufferInfo()
            var bytes = 0L
            while (true) {
                ensureActive()
                data.clear()
                val count = extractor.readSampleData(data, 0)
                if (count < 0) break
                bytes += count
                if (bytes > 400L * 1024 * 1024) throw UserProblem("音轨超过 400 MB，请选取较短的媒体")
                if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED != 0) throw UserProblem("无法提取受保护音轨")
                if (mp3 != null) mp3.write(data.array(), data.arrayOffset(), count)
                else {
                    info.set(0,count,extractor.sampleTime,MediaCodec.BUFFER_FLAG_KEY_FRAME)
                    muxer!!.writeSampleData(track, data, info)
                }
                if (!extractor.advance()) break
            }
            if (bytes <= 0) throw UserProblem("没有可读的音轨")
            muxer?.stop()
            target
        } finally {
            runCatching { muxer?.release() }; mp3?.close(); extractor.release()
        }
    }
    fun srt(cues: List<TimedText.Cue>): String {
        fun clock(ms: Long) = "%02d:%02d:%02d,%03d".format(Locale.ROOT, ms/3600000, ms/60000 % 60, ms/1000 % 60, ms % 1000)
        return cues.mapIndexed { index, cue ->
            val end = if (cue.end == Long.MAX_VALUE) cues.getOrNull(index + 1)?.start ?: cue.start + 5000 else cue.end
            "${index + 1}\n${clock(cue.start)} --> ${clock(end)}\n${cue.text}\n"
        }.joinToString("\n")
    }
}
