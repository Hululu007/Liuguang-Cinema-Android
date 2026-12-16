package cn.liuguang.cinema.player

import android.content.Context
import android.graphics.ImageFormat
import android.media.*
import android.media.MediaCodecInfo.CodecCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import cn.liuguang.cinema.data.UserProblem
import kotlinx.coroutines.*
import java.io.File
import java.nio.ByteBuffer

/** A short, user-selected, local SDR clip. No network access, screen capture, overlays
 * or protected paths. Keep the decoded colour tags and copy the original AAC packets. */
internal object MovieClip {
    private const val AVC = MediaFormat.MIMETYPE_VIDEO_AVC
    private const val AAC = MediaFormat.MIMETYPE_AUDIO_AAC
    private const val FLEX = CodecCapabilities.COLOR_FormatYUV420Flexible
    data class Input(val width: Int,val height: Int,val rotation: Int,val fps: Int,val bitrate: Int,
                     val encoder: String,val roiEncoder: String?,val audio: String) {
        val aspect get() = if (rotation % 180 == 0) width.toFloat()/height else height.toFloat()/width
        val hasAudio get() = audio.isNotEmpty()
        val keepAudio get() = audio == AAC
    }
    data class Result(val frames: Int,val audio: Int,val roi: Boolean,val encoder: String)

    private inline fun <T> media(context: Context,uri: Uri, block: (MediaExtractor)->T): T {
        if (uri.scheme != "content") throw UserProblem("请选择系统文件或相册中的本地视频")
        val source = MediaExtractor()
        try {
            source.setDataSource(context,uri,null)
            if (source.drmInitData != null) throw UserProblem("受保护的视频无法导出")
            return block(source)
        } finally { source.release() }
    }
    private fun MediaFormat.read(key: String,default: Int = 0) = runCatching { getInteger(key) }.getOrDefault(default)
    private fun MediaExtractor.track(kind: String) = (0 until trackCount).firstOrNull {
        getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith(kind) == true
    }
    private fun videoInfo(source: MediaExtractor): Input {
        val format = source.getTrackFormat(source.track("video/") ?: throw UserProblem("没有视频轨道"))
        val w = format.read(MediaFormat.KEY_WIDTH)
        val h = format.read(MediaFormat.KEY_HEIGHT)
        val rotation = format.read(MediaFormat.KEY_ROTATION)
        val frameRate = format.read(MediaFormat.KEY_FRAME_RATE,30).coerceIn(1,120)
        if (w !in 16..4096 || h !in 16..4096 || w%2 != 0 || h%2 != 0 || rotation !in listOf(0,90,180,270))
            throw UserProblem("暂不支持这种尺寸或角度的视频")
        if (format.read(MediaFormat.KEY_COLOR_TRANSFER) in listOf(MediaFormat.COLOR_TRANSFER_ST2084,MediaFormat.COLOR_TRANSFER_HLG) ||
            format.containsKey(MediaFormat.KEY_HDR_STATIC_INFO)) throw UserProblem("为避免色彩失真，暂不转换 HDR 视频")
        val encoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.mapNotNull { info ->
            if (!info.isEncoder || !info.supportedTypes.contains(AVC)) return@mapNotNull null
            val cap = runCatching { info.getCapabilitiesForType(AVC) }.getOrNull() ?: return@mapNotNull null
            val video = cap.videoCapabilities ?: return@mapNotNull null
            if (FLEX !in cap.colorFormats || !video.isSizeSupported(w,h)) return@mapNotNull null
            val rate = video.bitrateRange.clamp((w.toLong()*h*frameRate/8).coerceIn(800_000,24_000_000).toInt())
            Triple(info.name,Build.VERSION.SDK_INT >= 35 && cap.isFeatureSupported(CodecCapabilities.FEATURE_Roi),rate)
        }
        val first = encoders.firstOrNull() ?: throw UserProblem("设备不支持该分辨率的 H.264 导出")
        val roi = encoders.firstOrNull { it.second }
        val audio = source.track("audio/")?.let { source.getTrackFormat(it).getString(MediaFormat.KEY_MIME) }.orEmpty()
        return Input(w,h,rotation,frameRate,first.third,first.first,roi?.first,audio)
    }

    suspend fun inspect(context: Context,uri: Uri) = withContext(Dispatchers.IO) { media(context,uri,::videoInfo) }

    suspend fun encode(context: Context,uri: Uri,out: File,startMs: Long,lengthMs: Long,region: ClipRegion?,keepAudio: Boolean,
                       progress: suspend (Float)->Unit = {}): Result = withContext(Dispatchers.IO) {
        require(startMs in 0L..86_400_000 && lengthMs in 300L..15000)
        require(out.canonicalFile.parentFile == context.cacheDir.canonicalFile && out.name.startsWith("cinema-clip-"))
        var success = false
        try {
            val result = media(context,uri) { source ->
                val info = videoInfo(source)
                if (keepAudio && info.hasAudio && !info.keepAudio) throw UserProblem("此音轨暂不支持直拷，请选择静音导出")
                val video = source.track("video/")!!
                val audio = if (keepAudio) source.track("audio/") else null
                val rects = region?.takeIf { info.roiEncoder != null }?.offsetRects(info.width,info.height,info.rotation)
                val name = if (rects != null) info.roiEncoder!! else info.encoder
                val start = startMs * 1000
                val end = start + lengthMs * 1000
                val track = source.getTrackFormat(video)
                val encoderFormat = MediaFormat.createVideoFormat(AVC,info.width,info.height).apply {
                    setInteger(MediaFormat.KEY_FRAME_RATE,info.fps)
                    setInteger(MediaFormat.KEY_COLOR_FORMAT,FLEX)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL,1)
                    setInteger(MediaFormat.KEY_BIT_RATE,info.bitrate)
                    for (key in listOf(MediaFormat.KEY_COLOR_STANDARD,MediaFormat.KEY_COLOR_RANGE,MediaFormat.KEY_COLOR_TRANSFER))
                        if (track.containsKey(key)) setInteger(key,track.read(key))
                    if (Build.VERSION.SDK_INT >= 35 && rects != null) setFeatureEnabled(CodecCapabilities.FEATURE_Roi,true)
                }
                val decoder = MediaCodec.createDecoderByType(requireNotNull(track.getString(MediaFormat.KEY_MIME)))
                try {
                    track.setInteger(MediaFormat.KEY_COLOR_FORMAT,FLEX)
                    track.setInteger(MediaFormat.KEY_ROTATION,0)
                    decoder.configure(track,null,null,0)
                    decoder.start()
                    val encoder = MediaCodec.createByCodecName(name)
                    try {
                        encoder.configure(encoderFormat,null,null,MediaCodec.CONFIGURE_FLAG_ENCODE)
                        encoder.start()
                        val mux = MediaMuxer(out.absolutePath,MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                        try {
                            mux.setOrientationHint(info.rotation)
                            val sound = audio?.let { mux.addTrack(source.getTrackFormat(it)) }
                            source.selectTrack(video)
                            source.seekTo(start,MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                            val stream = Writer(encoder,mux,info,rects)
                            stream.transfer(source,decoder,start,end,progress)
                            source.unselectTrack(video)
                            val samples = if (sound != null && audio != null) audioPackets(source,audio,mux,sound,stream.first,end) else 0
                            mux.stop()
                            Result(stream.frames,samples,rects != null,name)
                        } finally { mux.release() }
                    } finally { encoder.release() }
                } finally { decoder.release() }
            }
            currentCoroutineContext().ensureActive()
            success = true
            result
        } finally { if (!success) out.delete() }
    }

    private fun MediaExtractor.readClear(buffer: ByteBuffer): Int {
        if (sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED != 0 && sampleTime >= 0)
            throw UserProblem("受保护的媒体不能截取片段")
        return readSampleData(buffer,0)
    }
    private suspend fun audioPackets(source: MediaExtractor,track: Int,mux: MediaMuxer,target: Int,first: Long,end: Long): Int {
        source.selectTrack(track)
        source.seekTo(first,MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        val bytes = ByteBuffer.allocateDirect(256*1024)
        val meta = MediaCodec.BufferInfo()
        var count = 0
        var last = -1L
        while (source.sampleTime in 0 until end) {
            currentCoroutineContext().ensureActive()
            val pts = source.sampleTime-first
            if (pts > last) {
                bytes.clear()
                val size = source.readClear(bytes)
                if (size < 0) break
                meta.set(0,size,pts,MediaCodec.BUFFER_FLAG_KEY_FRAME)
                mux.writeSampleData(target,bytes,meta)
                last = pts
                count++
            }
            if (!source.advance()) break
        }
        return count
    }

    /** Drain before requesting an encoder input. Holding one decoded image is safe, holding
     * several while waiting for a full encoder causes back pressure on low-memory devices. */
    private class Writer(val encoder: MediaCodec,val mux: MediaMuxer,val info: Input,val rects: String?) {
        var frames = 0
        var first = -1L
        private var last = -1L
        private var trackId = -1
        private val encoded = MediaCodec.BufferInfo()
        private var changed = SystemClock.elapsedRealtime()
        private suspend fun guard() {
            currentCoroutineContext().ensureActive()
            if (SystemClock.elapsedRealtime()-changed > 7500) throw UserProblem("编码器没有响应，请换用普通导出或缩短片段")
        }
        private suspend fun drain(waitUs: Long): Boolean {
            guard()
            val id = encoder.dequeueOutputBuffer(encoded,waitUs)
            when {
                id == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    trackId = mux.addTrack(encoder.outputFormat)
                    mux.start()
                }
                id >= 0 -> {
                    try {
                        if (encoded.size > 0 && encoded.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            mux.writeSampleData(trackId,checkNotNull(encoder.getOutputBuffer(id)),encoded)
                            frames++
                        }
                        changed = SystemClock.elapsedRealtime()
                        return encoded.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    } finally { encoder.releaseOutputBuffer(id,false) }
                }
            }
            return false
        }
        private suspend fun input(): Int {
            while (true) {
                drain(0)
                val id = encoder.dequeueInputBuffer(4000)
                if (id >= 0) return id
            }
        }
        private fun feed(source: MediaExtractor,decoder: MediaCodec,slot: Int,end: Long): Boolean {
            val pts = source.sampleTime
            val size = if (pts < 0 || pts > end+1_000_000) -1 else source.readClear(checkNotNull(decoder.getInputBuffer(slot)))
            if (size < 0) {
                decoder.queueInputBuffer(slot,0,0,0,MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                return false
            }
            decoder.queueInputBuffer(slot,0,size,pts,0)
            source.advance()
            return true
        }
        suspend fun transfer(source: MediaExtractor,decoder: MediaCodec,start: Long,end: Long,progress: suspend (Float)->Unit) {
            val data = MediaCodec.BufferInfo()
            var more = true
            var reported = -1
            while (true) {
                guard()
                if (more) {
                    val slot = decoder.dequeueInputBuffer(1800)
                    if (slot >= 0) more = feed(source,decoder,slot,end)
                }
                val out = decoder.dequeueOutputBuffer(data,3000)
                if (out < 0) continue
                changed = SystemClock.elapsedRealtime()
                try {
                    val pts = data.presentationTimeUs
                    if (data.size > 0 && pts >= end) break
                    if (data.size > 0 && pts >= start && pts > last) {
                        if (first < 0) first = pts
                        val id = input()
                        val src = decoder.getOutputImage(out)
                        val dst = encoder.getInputImage(id)
                        if (src == null || dst == null) throw UserProblem("此设备无法在两个编解码器之间传递画面")
                        copy420(src,dst,info.width,info.height)
                        if (Build.VERSION.SDK_INT >= 35 && rects != null)
                            encoder.setParameters(Bundle().apply { putString(MediaCodec.PARAMETER_KEY_QP_OFFSET_RECTS,rects) })
                        encoder.queueInputBuffer(id,0,info.width*info.height*3/2,pts-first,0)
                        last = pts
                        val percent = ((pts-start)*100/(end-start)).toInt()
                        if (reported != percent) { progress(percent/100f); reported = percent }
                        drain(0)
                    }
                    if (data.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                } finally { decoder.releaseOutputBuffer(out,false) }
            }
            if (first < 0) throw UserProblem("当前位置没有可导出的画面，请向前拖动")
            encoder.queueInputBuffer(input(),0,0,last-first+1_000_000/info.fps,MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            while (!drain(8000)) { guard() }
            if (frames < 1) throw UserProblem("编码器未输出有效画面")
        }
    }

    private fun copy420(source: Image,dest: Image,w: Int,h: Int) {
        val crop = source.cropRect
        if (source.format != ImageFormat.YUV_420_888 || dest.format != ImageFormat.YUV_420_888 ||
            crop.width() != w || crop.height() != h || dest.width < w || dest.height < h)
            throw UserProblem("当前设备不支持这种视频像素格式")
        for (i in 0..2) {
            val div = if (i == 0) 1 else 2
            val a = source.planes[i]
            val b = dest.planes[i]
            val read = a.buffer.duplicate()
            val write = b.buffer.duplicate()
            val base = read.position() + crop.top/div*a.rowStride + crop.left/div*a.pixelStride
            val out = write.position()
            val cols = w/div
            for (row in 0 until h/div) {
                val first = base+row*a.rowStride
                val offset = out+row*b.rowStride
                if (a.pixelStride == 1 && b.pixelStride == 1) {
                    read.limit(first+cols).position(first)
                    write.position(offset)
                    write.put(read)
                } else for (x in 0 until cols) write.put(offset+x*b.pixelStride,read.get(first+x*a.pixelStride))
            }
        }
    }
}
