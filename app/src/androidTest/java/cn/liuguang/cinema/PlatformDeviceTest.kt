package cn.liuguang.cinema

import android.app.Activity
import android.content.*
import android.media.*
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.player.*
import cn.liuguang.cinema.ui.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.URL
import java.util.UUID

class PlatformDeviceTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val context = runner.targetContext
    private fun report(message: String) = runner.sendStatus(0,Bundle().apply { putString("stream","\nQA $message\n") })

    @Test fun filePickerAndPlainPasteAreExplicit() {
        val single = ReadDocument()
        val one = single.createIntent(context,arrayOf("audio/*"))
        assertEquals(Intent.ACTION_OPEN_DOCUMENT,one.action)
        assertTrue(one.hasCategory(Intent.CATEGORY_OPENABLE))
        assertEquals("audio/*",one.type)
        assertEquals(0,one.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        assertEquals(0,one.flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        val multi = ReadMedia()
        val media = multi.createIntent(context,arrayOf("audio/*","video/*"))
        assertEquals("*/*",media.type)
        assertTrue(media.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE,false))
        assertTrue(media.flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION != 0)
        val a = Uri.parse("content://fixture/media/1")
        val b = Uri.parse("content://fixture/media/2")
        val result = Intent().setData(a).apply {
            clipData = ClipData.newRawUri("a",a).apply {
                addItem(ClipData.Item(Uri.parse("file:///untrusted")))
                addItem(ClipData.Item(b))
            }
        }
        assertEquals(listOf(a,b),multi.parseResult(Activity.RESULT_OK,result))
        assertTrue(multi.parseResult(Activity.RESULT_CANCELED,result).isEmpty())
        assertEquals(a,single.parseResult(Activity.RESULT_OK,result))
        assertNull(pasteText(result.clipData,100))
        assertNull(pasteText(ClipData.newRawUri("item",a),100))
        assertNull(pasteText(ClipData.newIntent("other",Intent(Intent.ACTION_SEND)),100))
        assertNull(pasteText(ClipData.newPlainText("text","1234"),3))
        assertEquals("流光",pasteText(ClipData.newPlainText("text"," 流光 "),10))
    }

    @Test fun exportFramesAndAudio() {
        assumeTrue(Build.VERSION.SDK_INT >= 29 && InstrumentationRegistry.getArguments().getString("media") == "1")
        check(BuildConfig.DEBUG && context.packageName.endsWith(".debug") && Build.FINGERPRINT.contains("sdk"))
        val dir = context.cacheDir
        val file = File.createTempFile("cinema-clip-",".mp4",dir)
        val resolver = context.contentResolver
        val uri = checkNotNull(resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME,"cinema-test-${UUID.randomUUID()}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE,"video/mp4")
            put(MediaStore.Video.Media.IS_PENDING,1)
        }))
        try {
            checkNotNull(resolver.openOutputStream(uri)).use { target ->
                URL("http://10.0.2.2:41791/normal/export/cinema.mp4").openConnection().apply {
                    connectTimeout = 10000; readTimeout = 20000
                }.getInputStream().use { it.copyTo(target) }
            }
            val input = runBlocking { MovieClip.inspect(context,uri) }
            report("Clip input $input")
            val start = SystemClock.elapsedRealtime()
            val result = runBlocking {
                withTimeout(80000) { MovieClip.encode(context,uri,file,3270,2300,ClipRegion(.45f,.56f),true) }
            }
            report("Clip $result in ${SystemClock.elapsedRealtime()-start}ms size=${file.length()}")
            assertEquals(input.roiEncoder != null,result.roi)
            assertTrue(result.frames >= 50)
            assertTrue(result.audio >= 90)
            val reader = MediaMetadataRetriever()
            try {
                reader.setDataSource(file.path)
                val ms = checkNotNull(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)).toLong()
                assertTrue("duration $ms",ms in 2200..2400)
                assertEquals("yes",reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO))
                val bitmap = checkNotNull(reader.getFrameAtTime(1_100_000,MediaMetadataRetriever.OPTION_CLOSEST))
                assertEquals(input.width,bitmap.width)
                assertEquals(input.height,bitmap.height)
                val previous = bitmap.getPixel(bitmap.width/8,bitmap.height/3)
                val following = bitmap.getPixel(bitmap.width*3/4,bitmap.height/3)
                assertNotEquals(previous,following)
                report("Reopened $ms ms audio+video decoded ${bitmap.width}x${bitmap.height}")
                bitmap.recycle()
            } finally { reader.release() }
            val demux = MediaExtractor()
            try {
                demux.setDataSource(file.path)
                assertEquals(2,demux.trackCount)
                for (i in 0 until 2) {
                    demux.selectTrack(i)
                    assertTrue("track $i start ${demux.sampleTime}",demux.sampleTime in 0..45_000)
                    demux.unselectTrack(i)
                }
            } finally { demux.release() }
            val aborted = File.createTempFile("cinema-clip-",".mp4",dir)
            try {
                runBlocking {
                    val job = launch {
                        MovieClip.encode(context,uri,aborted,2251,6000,null,false) {
                            if (it > .05f) throw CancellationException("cancel stored output")
                        }
                    }
                    job.join()
                    assertTrue(job.isCancelled)
                }
                assertFalse(aborted.exists())
                report("Cancelled clip removed")
            } finally { aborted.delete() }
        } finally {
            file.delete()
            resolver.delete(uri,null,null)
        }
    }
}
