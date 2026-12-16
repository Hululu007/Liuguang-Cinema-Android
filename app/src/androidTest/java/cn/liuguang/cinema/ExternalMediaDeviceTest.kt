package cn.liuguang.cinema

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.database.MatrixCursor
import android.provider.OpenableColumns
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.LocalFiles
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.UUID

class ExternalMediaDeviceTest {
    private val resolver get() = InstrumentationRegistry.getInstrumentation().targetContext.contentResolver

    @Test fun providerTitleAndFallback() {
        assumeTrue(Build.VERSION.SDK_INT >= 29)
        val title = "测试片段-" + UUID.randomUUID().toString()
        val uri = checkNotNull(resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "$title.mp4")
            put(MediaStore.MediaColumns.MIME_TYPE,"video/mp4")
            put(MediaStore.MediaColumns.IS_PENDING,1)
        }))
        try {
            val media = runBlocking { LocalFiles.external(resolver,uri,"video/mp4") }
            assertEquals(title, media.title)
            assertEquals(uri.toString(), media.episode.url)
        } finally { check(resolver.delete(uri,null,null) == 1) }
        val missing = runBlocking { LocalFiles.external(resolver,uri,"video/mp4") }
        assertEquals("本地媒体", missing.title)
        assertEquals(uri.toString(), missing.episode.url)
    }

    @Test fun unresponsiveProviderDoesNotHoldUpOpeningOrPublishAfterCancellation() {
        assumeTrue(Build.VERSION.SDK_INT >= 29)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = "video/mp4"
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
            override fun insert(uri: Uri, values: ContentValues?) = null
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                               selectionArgs: Array<out String>?, sortOrder: String?): MatrixCursor {
                if (uri.lastPathSegment != "new") {
                    entered.countDown()
                    release.await(5,TimeUnit.SECONDS)
                }
                return MatrixCursor(arrayOf("_id", OpenableColumns.DISPLAY_NAME)).apply {
                    addRow(arrayOf("19","${uri.lastPathSegment}.mp4"))
                }
            }
        }
        val wrapped = ContentResolver.wrap(provider)
        suspend fun title(id: String) =
            LocalFiles.external(wrapped, Uri.parse("content://cinema.qa/$id"), "video/mp4").title
        try {
            runBlocking {
                val pending = async(Dispatchers.Default) { title("old") }
                assertTrue(entered.await(2,TimeUnit.SECONDS))
                withTimeout(1000) { pending.cancelAndJoin() }
                assertTrue(pending.isCancelled)
                assertEquals("new",title("new"))
                withTimeout(2500) { assertEquals("本地媒体",title("slow")) }
            }
        } finally { release.countDown() }
    }

    @Test fun missingProviderDoesNotLeakIdentifiers() {
        val uri = Uri.parse("content://cn.liuguang.cinema.missing/document/video%3A19")
        val media = runBlocking { LocalFiles.external(resolver,uri,"video/mp4") }
        assertEquals("本地媒体",media.title)
        assertEquals(uri.toString(),media.episode.url)
    }
}
