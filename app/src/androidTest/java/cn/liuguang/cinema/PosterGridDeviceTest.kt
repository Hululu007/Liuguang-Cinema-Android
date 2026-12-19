package cn.liuguang.cinema

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.CoverArt
import cn.liuguang.cinema.data.Film
import cn.liuguang.cinema.ui.Artwork
import cn.liuguang.cinema.ui.Daylight
import cn.liuguang.cinema.ui.LocalDaylight
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/** Check actual painted pixels after cell recycling. Never contacts a movie site. */
class PosterGridDeviceTest {
    @get:Rule val ui = createEmptyComposeRule()

    private fun color(index: Int) = Color.rgb(25 + index%4*56, 39 + index/4*58, 202-index*9)
    private fun image(index: Int): ByteArray {
        val poster = Bitmap.createBitmap(160,240,Bitmap.Config.ARGB_8888)
        return try {
            poster.eraseColor(color(index))
            ByteArrayOutputStream().apply { check(poster.compress(Bitmap.CompressFormat.PNG,100,this)) }.toByteArray()
        } finally { poster.recycle() }
    }

    @Test fun recycledGridKeepsCorrectVisibleCovers() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("coverQA")=="1")
        val runner = InstrumentationRegistry.getInstrumentation()
        val app = runner.targetContext
        check(BuildConfig.BUILD_TYPE=="debug" && BuildConfig.APPLICATION_ID==app.packageName &&
            app.packageName=="cn.liuguang.cinema.inventoryqa.debug")
        // Some phones deny background launches from instrumentation. Let the
        // host explicitly foreground this one isolated test component, if needed.
        runner.sendStatus(0,Bundle().apply { putString("stream","\nQA foreground-request\n") })
        app.startActivity(Intent(app,ComponentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        var resumed: ComponentActivity? = null
        val deadline = SystemClock.elapsedRealtime()+25_000
        while (resumed == null && SystemClock.elapsedRealtime() < deadline) {
            runner.runOnMainSync {
                resumed = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<ComponentActivity>().firstOrNull {
                        it.javaClass == ComponentActivity::class.java && it.hasWindowFocus()
                    }
            }
            if (resumed == null) SystemClock.sleep(125)
        }
        val activity = requireNotNull(resumed)
        runner.sendStatus(0,Bundle().apply { putString("stream","\nQA foreground-ready\n") })
        try { inspectGrid(activity) } finally { runner.runOnMainSync { activity.finish() } }
    }

    private fun inspectGrid(activity: ComponentActivity) {
        val runner = InstrumentationRegistry.getInstrumentation()
        val app = runner.targetContext
        val tokens = app.assets.open("tokens.json").bufferedReader().use { JSONObject(it.readText()) }
        val day = Daylight(tokens.getJSONObject("themes").getJSONObject("classicLight"),"classicLight")
        CoverArt.installImageLoader(app)
        val images = List(12,::image)
        val requests = ConcurrentHashMap<Int,AtomicInteger>()
        MockWebServer().use { host ->
            host.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val id = request.requestUrl?.encodedPath?.substringAfterLast('/')?.toIntOrNull()
                        ?: return MockResponse().setResponseCode(404)
                    requests.getOrPut(id) { AtomicInteger() }.incrementAndGet()
                    return MockResponse().setHeader("Cache-Control","public,max-age=600")
                        .setHeader("Content-Type","image/png").setBody(Buffer().write(images[id]))
                        .setHeadersDelay(85,TimeUnit.MILLISECONDS)
                }
            }
            host.start(InetAddress.getByName("127.0.0.1"),0)
            fun id(i: Int) = i/12*6 + i%6
            val films = List(24) { i -> Film("qa","$i","Grid $i","http://127.0.0.1:${host.port}/poster/${id(i)}") }
            val grid = ui.onNodeWithTag("covers")
            fun verify(start: Int, initial: Long): Long {
                ui.waitUntil(6500) {
                    val frame = grid.captureToImage().toPixelMap()
                    (0 until 12).all { i ->
                        val actual = frame[(2*(i%3)+1)*frame.width/6,(2*(i/3)+1)*frame.height/8].toArgb()
                        val wanted = color(id(start+i))
                        abs(Color.red(actual)-Color.red(wanted))<=4 &&
                            abs(Color.green(actual)-Color.green(wanted))<=4 &&
                            abs(Color.blue(actual)-Color.blue(wanted))<=4
                    }
                }
                return SystemClock.elapsedRealtime()-initial
            }
            val first = SystemClock.elapsedRealtime()
            runner.runOnMainSync {
                activity.setContent {
                    MaterialTheme {
                        CompositionLocalProvider(LocalDaylight provides day) {
                            LazyVerticalGrid(GridCells.Fixed(3),Modifier.size(180.dp,280.dp).testTag("covers")) {
                                items(films.size) { i -> Artwork(films[i],false,Modifier.height(70.dp)) }
                            }
                        }
                    }
                }
            }
            val cold = verify(0,first)
            val next = SystemClock.elapsedRealtime()
            grid.performScrollToIndex(12)
            val moved = verify(12,next)
            val back = SystemClock.elapsedRealtime()
            grid.performScrollToIndex(0)
            val warm = verify(0,back)
            val total = requests.values.sumOf { it.get() }
            runner.sendStatus(0,Bundle().apply {
                putString("stream","\nQA artwork cells=36 visibleMs=$cold nextMs=$moved returnMs=$warm requests=$total\n")
            })
            assertEquals(12,requests.size)
            assertEquals(12,total)
        }
    }
}
