package cn.liuguang.cinema

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.*
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.*
import java.util.UUID
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** A disposable emulator, no account or external service. Includes a real media clock and Canvas. */
class DanmakuDeviceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    @get:Rule val settings = PlaybackTestSettings()
    private val model get() = ui.activity.model
    private val player get() = checkNotNull(PlaybackService.instance.value).player
    private fun report(message:String) = InstrumentationRegistry.getInstrumentation()
        .sendStatus(0,Bundle().apply { putString("stream","\nQA $message\n") })
    private fun await(block: ()->Boolean) = ui.waitUntil(20000) { ui.runOnUiThread(block) }
    private fun find(v: View): DanmakuView? {
        if (v is DanmakuView) return v
        if (v is ViewGroup) repeat(v.childCount) { find(v.getChildAt(it))?.let { found -> return found } }
        return null
    }
    private fun painted(): Int {
        val view=find(ui.activity.window.decorView) ?: return 0
        if (view.width<=0 || view.height<=0) return 0
        val bitmap=Bitmap.createBitmap(view.width,view.height,Bitmap.Config.ARGB_8888)
        return try {
            view.draw(Canvas(bitmap))
            val pixels=IntArray(view.width*view.height)
            bitmap.getPixels(pixels,0,view.width,0,0,view.width,view.height)
            pixels.count { (it ushr 24)>64 }
        } finally { bitmap.recycle() }
    }
    private fun select(matcher: SemanticsMatcher) {
        if (ui.onAllNodes(matcher).fetchSemanticsNodes().isEmpty())
            ui.onNodeWithTag("playback-options").performScrollToNode(matcher)
        ui.onNode(matcher).performScrollTo().assertIsDisplayed().performClick()
        ui.waitForIdle()
    }

    private fun runVideo(kind:String, test: ()->Unit) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("transport")=="1")
        check(BuildConfig.DEBUG && ui.activity.packageName.endsWith(".debug") && Build.FINGERPRINT.contains("sdk"))
        ui.waitUntil(15000) { model.ready }
        check(model.catalog.entries.value.isEmpty() && !model.store.flag("link.enabled"))
        val id=UUID.randomUUID().toString().take(8)
        val film=Film("ephemeral:ui","comments$id","流光测试 · 星光",lines=listOf(
            Line("测试",listOf(Episode("第1集","http://10.0.2.2:41791/normal/$id/cinema.mp4")))))
        val xml="<i>"+(0..59).joinToString("") { i ->
            """<d p="$i,5,25,16777215,0,0">顶部测试 $i</d><d p="$i,1,25,16760000,0,0">流光测试</d>"""
        }+"</i>"
        ui.runOnIdle {
            settings.set(model.store,"private" to true,"engine" to kind,"speed" to "1.0","decoder" to "soft",
                "backgroundMode" to "pause","routes" to "manual","danmaku" to false,"dm.auto" to false,
                "dm.order" to CommentPreference.orders.first(),"dm.color" to 0,"dm.advance" to 0,"dm.speed" to 1f,"dm.area" to 50,"dm.density" to 1,
                "dm.top" to true,"dm.scroll" to true,"dm.colorful" to true,"dm.rules" to CommentRules().encode(),
                "danmakuAlpha" to 217,"danmakuSize" to 22)
            model.play(Playback(film,danmaku=xml))
        }
        try {
            await { PlaybackService.instance.value?.player?.let { it.isPlaying && it.currentPosition>=500 }==true }
            test()
        } finally { ui.runOnIdle { PlaybackService.instance.value?.end() } }
    }

    @Test fun drawerAndRenderer() = runVideo("exo") {
        ui.onNodeWithContentDescription("暂停").performClick()
        await { !player.playWhenReady }
        assertEquals(0,ui.runOnUiThread { painted() })
        ui.onNodeWithText("弹幕").performClick()
        select(hasText("显示弹幕"))
        await { find(ui.activity.window.decorView)!=null }
        ui.waitForIdle()
        var count=0
        await { count=painted(); count>150 }
        report("embedded rendered while paused pixels=$count")
        select(hasContentDescription("增大弹幕字号"))
        select(hasContentDescription("减小不透明度"))
        select(hasContentDescription("增大时间轴偏移"))
        select(hasText("3/4 屏"))
        select(hasText("暖金色"))
        select(hasText("密集"))
        val style=DanmakuStyle.read(model.store)
        assertEquals(24,style.size)
        assertEquals(204,style.alpha)
        assertEquals(500,style.advanceMs)
        assertEquals(75,style.area)
        assertEquals(2,style.color)
        assertEquals(2,style.density)
        select(hasText("类型"))
        select(hasText("顶部弹幕"))
        select(hasText("滚动弹幕"))
        assertFalse(DanmakuStyle.read(model.store).scroll)
        await { painted()==0 }
        select(hasText("恢复默认样式"))
        await { painted()>100 }
        assertEquals(DanmakuStyle(),DanmakuStyle.read(model.store))
        select(hasText("匹配"))
        select(hasContentDescription("下移哔哩哔哩"))
        select(hasContentDescription("下移哔哩哔哩"))
        select(hasContentDescription("上移弹弹play"))
        assertEquals(CommentPreference.orders.last(),CommentPreference.read(model.store).order)
        select(hasText("屏蔽"))
        select(hasText("正则表达式"))
        ui.onNode(hasSetTextAction() and hasText("RE2 正则",substring=true)).performScrollTo().performTextInput("测试")
        select(hasText("添加"))
        await { CommentRules.read(model.store).entries().singleOrNull()==BlockRule("测试",true) }
        await { painted()==0 }
        select(hasContentDescription("删除规则 1"))
        await { CommentRules.read(model.store).entries().isEmpty() }
        await { painted()>100 }
        ui.onNodeWithContentDescription("关闭面板").performClick()
        report("individual styles, filters, order, reversible block and restore while paused OK")
    }

    private fun speed(kind:String) = runVideo(kind) {
        ui.onNodeWithText("倍速").performClick()
        ui.onNodeWithText("3.0×").performClick()
        await { player.playbackParameters.speed==3f && player.isPlaying }
        fun sample() = ui.runOnUiThread { SystemClock.elapsedRealtime() to player.currentPosition }
        fun buffer()=ui.runOnUiThread { "pos=${player.currentPosition} buffered=${player.totalBufferedDuration} state=${player.playbackState}" }
        val first=buffer()
        val start=sample()
        SystemClock.sleep(1400)
        val mid=sample()
        val second=buffer()
        SystemClock.sleep(3500)
        val end=sample()
        val early=(mid.second-start.second).toDouble()/(mid.first-start.first)
        val steady=(end.second-mid.second).toDouble()/(end.first-mid.first)
        val overall=(end.second-start.second).toDouble()/(end.first-start.first)
        report("$kind $first -> $second -> ${buffer()}")
        report("$kind 3x early=$early steady=$steady overall=$overall media=${end.second-start.second}")
        assertTrue(steady in 2.8..3.2)
        assertTrue(overall in 2.65..3.25)
    }
    @Test fun exoSteadySpeed() = speed("exo")
    @Test fun ijkSteadySpeed() = speed("ijk")
}
