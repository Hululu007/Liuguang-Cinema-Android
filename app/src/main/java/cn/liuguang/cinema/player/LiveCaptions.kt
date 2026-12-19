@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema.player

import android.util.Base64
import androidx.media3.common.C
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.*
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** The audio thread only copies into a bounded queue. No microphone or system capture is used. */
class LiveCaptions : TeeAudioProcessor.AudioBufferSink {
    val text = MutableStateFlow("")
    val active = MutableStateFlow(false)
    private data class Format(val hz: Int, val channels: Int, val encoding: Int)
    private data class Block(val bytes: ByteArray, val format: Format)
    private class Session(val config: SpeechConfig) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val channel = Channel<Block>(48)
        val seq = AtomicLong(0)
        val revision = AtomicLong(0)
        @Volatile var socket: WebSocket? = null
        @Volatile var ready = false
        fun send(type: String, key: String, data: Any): Boolean {
            val msg = JSONObject().put("event_id", "m${seq.incrementAndGet()}").put("type",type).put(key, data)
            val client = socket ?: return false
            return client.queueSize() < 256 * 1024 && client.send(msg.toString())
        }
    }
    @Volatile private var current: Session? = null
    @Volatile private var format = Format(0, 0, 0)
    override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) {
        format = Format(sampleRateHz, channelCount, encoding)
    }
    override fun handleBuffer(buffer: ByteBuffer) {
        val run = current ?: return
        if (!run.ready || buffer.remaining() <= 0) return
        val fmt = format
        if (fmt.encoding != C.ENCODING_PCM_16BIT || fmt.hz <= 0 || fmt.channels !in 1..32) {
            run.scope.launch { finish(run,"这条音轨没有提供兼容的 PCM 数据") }
            return
        }
        val bytes = ByteArray(buffer.remaining())
        buffer.duplicate().get(bytes)
        if (!run.channel.trySend(Block(bytes, fmt)).isSuccess) {
            run.ready = false
            run.scope.launch { finish(run, "网络繁忙，已停止实时转写") }
        }
    }
    @Synchronized fun stop() {
        current?.let { finish(it, "") }
        text.value = ""
    }
    @Synchronized private fun finish(run: Session, message: String) {
        if (current !== run) return
        current = null
        active.value = false
        run.ready = false
        run.channel.close()
        run.scope.cancel()
        run.socket?.cancel()
        text.value = message
    }
    @Synchronized fun start(config: SpeechConfig) {
        config.validate()
        stop()
        val run = Session(config)
        active.value = true
        current = run
        text.value = "正在连接实时字幕"
        val model = "qwen3-asr-flash-realtime"
        val endpoint = config.base.replace("https://","wss://") + "/api-ws/v1/realtime?model=$model"
        val request = Request.Builder().url(endpoint).header("Authorization","Bearer ${config.key}").header("OpenAI-Beta","realtime=v1").build()
        val socket = Net.publicClient.newBuilder().pingInterval(20, TimeUnit.SECONDS).build().newWebSocket(request, object: WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (current !== run) { webSocket.cancel(); return }
                run.socket = webSocket
                val input = JSONObject().put("model", model)
                if (config.source != "auto") input.put("language", config.source)
                val vad = JSONObject().put("type","server_vad").put("threshold", .4).put("silence_duration_ms",450)
                val payload = JSONObject().put("modalities", JSONArray().put("text")).put("input_audio_format","pcm16")
                    .put("sample_rate",16000).put("input_audio_transcription", input).put("turn_detection",vad)
                if (!run.send("session.update","session",payload)) finish(run,"实时字幕连接失败")
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (current !== run) return
                val data = runCatching { JSONObject(text) }.getOrNull() ?: return
                val kind = data.text("type")
                when {
                    kind == "error" -> finish(run, "转写出错，请检查模型、区域和账号")
                    kind == "session.updated" -> { if (current === run) { run.ready = true; this@LiveCaptions.text.value = "正在识别播放音轨" } }
                    kind.endsWith("input_audio_transcription.completed") || kind.endsWith("input_audio_transcription.text") ||
                        kind.endsWith("input_audio_transcription.delta") -> {
                        val line = data.text("transcript").ifBlank { data.text("text") + data.text("stash") }.ifBlank { data.text("delta") }
                        if (line.isBlank() || current !== run) return
                        val token = run.revision.incrementAndGet()
                        this@LiveCaptions.text.value = line
                        val end = kind.endsWith(".completed")
                        if (end && config.liveTranslation) run.scope.launch {
                            try {
                                val translated = SubtitleCloud.translate(line, config)
                                if (current === run && token == run.revision.get()) this@LiveCaptions.text.value = if (config.dual) "$line\n$translated" else translated
                            } catch (ex: Exception) {
                                if (ex !is CancellationException && current === run && token == run.revision.get()) this@LiveCaptions.text.value = "$line\n翻译暂不可用"
                            }
                        }
                        if (end) run.scope.launch { delay(6000); if (current === run && token == run.revision.get()) this@LiveCaptions.text.value = "" }
                    }
                }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { finish(run,"实时字幕连接中断") }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { finish(run,"实时字幕已结束") }
        })
        run.socket = socket
        run.scope.launch { delay(18000); if (!run.ready) finish(run,"实时字幕连接超时") }
        run.scope.launch {
            val output = ByteBuffer.allocate(3200).order(ByteOrder.LITTLE_ENDIAN)
            var phase = 0
            for (block in run.channel) {
                val frame = ByteBuffer.wrap(block.bytes).order(ByteOrder.LITTLE_ENDIAN)
                val count = block.format.channels
                while (frame.remaining() >= count * 2) {
                    var sum = 0
                    repeat(count) { sum += frame.short }
                    phase += 16000
                    while (phase >= block.format.hz) {
                        phase -= block.format.hz
                        output.putShort((sum / count).toShort())
                        if (!output.hasRemaining()) {
                            val encoded = Base64.encodeToString(output.array(), Base64.NO_WRAP)
                            if (!run.send("input_audio_buffer.append", "audio", encoded)) {
                                finish(run,"实时转写积压，连接已停止")
                                return@launch
                            }
                            output.clear()
                        }
                    }
                }
            }
        }
    }
}
