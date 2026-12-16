package cn.liuguang.cinema

import android.content.ContentValues
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.PlaybackService
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Generated, silent, non-contiguous feature. Never import an existing file from the device. */
class DiscDeviceTest {
    @get:Rule val ui=createAndroidComposeRule<MainActivity>()
    private val instrumentation=InstrumentationRegistry.getInstrumentation()
    private fun report(message:String)=instrumentation.sendStatus(0,Bundle().apply { putString("stream","\nQA $message\n") })
    private fun sample():ByteArray {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disc")=="1")
        check(BuildConfig.DEBUG && ui.activity.packageName.endsWith(".debug") && Build.FINGERPRINT.contains("sdk"))
        val model=ui.activity.model
        ui.waitUntil(16000) { model.ready }
        check(model.catalog.entries.value.isEmpty() && !model.store.flag("link.enabled"))
        val id=UUID.randomUUID().toString().take(8)
        val payload=runBlocking { Net.read("http://10.0.2.2:41791/normal/$id/silent.mp4",limit=16*1024*1024).bytes }
        val split=payload.size/4096*2048
        require(split>0)
        val raw=ByteArray(128*2048+payload.size)
        val writer=ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        fun entry(at:Int,name:String,block:Int,count:Int,flags:Int) {
            writer.position(at)
            writer.put(48).putInt(at+2,block).putInt(at+10,count).put(at+25,flags.toByte()).put(at+32,name.length.toByte())
            writer.position(at+33)
            writer.put(name.toByteArray())
        }
        val p=16*2048
        writer.position(p)
        writer.put(1).put("CD001".toByteArray()).put(1).putShort(p+128,2048)
        entry(p+156,"\u0000",20,2048,2)
        entry(20*2048,"FILM.MP4;1",40,split,128)
        entry(20*2048+48,"FILM.MP4;1",100+split/2048,payload.size-split,0)
        payload.copyInto(raw,40*2048,0,split)
        payload.copyInto(raw,100*2048+split,split)
        return raw
    }

    private fun play(film:Film,kind:String,tag:String) {
        val model=ui.activity.model
        val privateMode=model.store.flag("private")
        val engine=model.store.string("engine")
        val decoder=model.store.string("decoder")
        val request=Playback(if(film.lines.isEmpty()) film.copy(lines=listOf(Line("原画",listOf(Episode(film.name,film.id))))) else film)
        assertTrue(request.discImage)
        ui.runOnIdle {
            model.store.put("engine",kind)
            model.store.put("decoder","soft")
            model.store.put("private",true)
            model.play(request)
        }
        val services=PlaybackService.instance
        fun waitFor(from:Long) {
            ui.waitUntil(18000) {
                ui.runOnUiThread {
                    val s=services.value ?: return@runOnUiThread false
                    assertEquals("",s.failure)
                    val player=s.player
                    player.isPlaying && player.currentPosition in from..(from+8_000) && player.videoSize.width>0
                }
            }
        }
        try {
            waitFor(700)
            ui.runOnIdle {
                val service=checkNotNull(services.value)
                assertEquals(kind=="exo",service.exo!=null)
                assertTrue(service.player.duration in 27_000..29_000)
                service.player.seekTo(20_000)
            }
            waitFor(20_500)
            ui.runOnIdle {
                val player=checkNotNull(services.value).player
                report("Disc $tag engine=$kind width=${player.videoSize.width} duration=${player.duration} seek=${player.currentPosition}")
            }
        } finally {
            ui.runOnIdle {
                services.value?.end()
                model.store.put("private",privateMode)
                model.store.put("engine",engine)
                model.store.put("decoder",decoder)
            }
        }
    }
    private fun local(engine:String) {
        assumeTrue(Build.VERSION.SDK_INT>=29)
        val raw=sample()
        val resolver=ui.activity.contentResolver
        val uri=checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME,"qa-${UUID.randomUUID()}.iso")
            put(MediaStore.MediaColumns.MIME_TYPE,"application/x-iso9660-image")
            put(MediaStore.MediaColumns.IS_PENDING,1)
        }))
        try {
            checkNotNull(resolver.openOutputStream(uri)).use { it.write(raw) }
            val film=runBlocking { LocalFiles.selected(resolver,listOf(uri)).single() }
            assertEquals("光盘镜像",film.remark)
            play(film,engine,"content")
        } finally { check(resolver.delete(uri,null,null)==1) }
    }

    private fun network(engine:String) {
        val raw=sample()
        val path="/${UUID.randomUUID()}.iso"
        val requests=AtomicInteger()
        val invalid=AtomicInteger()
        val socket=ServerSocket(0,4,InetAddress.getByName("127.0.0.1"))
        val worker=thread(name="iso-test",isDaemon=true) {
            val range=Regex("Range: bytes=([0-9]+)-([0-9]+)",RegexOption.IGNORE_CASE)
            while(!socket.isClosed) {
                try {
                    socket.accept().use { client ->
                        client.soTimeout=2500
                        val reader=client.getInputStream().bufferedReader()
                        if(reader.readLine()!="GET $path HTTP/1.1") return@use
                        var header:MatchResult?=null
                        while (true) {
                            val line=reader.readLine() ?: return@use
                            if(line.isEmpty()) break
                            range.matchEntire(line)?.let { header=it }
                        }
                        val values=header?.groupValues
                        if(values==null) { invalid.incrementAndGet(); return@use }
                        val start=values[1].toInt()
                        val end=values[2].toInt()
                        if(start !in raw.indices || end !in start until raw.size) { invalid.incrementAndGet(); return@use }
                        requests.incrementAndGet()
                        val count=end-start+1
                        val out=client.getOutputStream()
                        val reply="HTTP/1.1 206 Partial Content\r\nContent-Length: $count\r\n"+
                            "Content-Range: bytes $start-$end/${raw.size}\r\nETag: \"qa\"\r\nConnection: close\r\n\r\n"
                        out.write(reply.toByteArray())
                        out.write(raw,start,count)
                    }
                } catch (_:IOException) { /* A seek can close a previous range before EOF. */ }
            }
        }
        try {
            play(singleFilm("镜像","http://127.0.0.1:${socket.localPort}$path","direct"),engine,"http")
            assertEquals(0,invalid.get())
            assertTrue(requests.get() in 4..64)
            report("Disc $engine HTTP 206 count=${requests.get()} unbounded=${invalid.get()}")
        } finally {
            socket.close()
            worker.join(3000)
        }
    }

    @Test fun exoDocument()=local("exo")
    @Test fun ijkDocument()=local("ijk")
    @Test fun exoHttp()=network("exo")
    @Test fun ijkHttp()=network("ijk")
}
