package cn.liuguang.cinema

import android.os.Build
import android.os.SystemClock
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.link.*
import cn.liuguang.cinema.player.PlaybackHealth
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Empty disposable profile only. Keep even the synthetic secrets out of every transport. */
class LibraryTransferTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    @Test fun encryptedRoundTripAndRedaction() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("library") == "1")
        val runner = InstrumentationRegistry.getInstrumentation()
        val model = ui.activity.model
        check(BuildConfig.DEBUG && runner.targetContext.packageName.endsWith(".debug") && Build.FINGERPRINT.contains("sdk"))
        ui.waitUntil(10000) { model.ready }
        val store = model.store
        val catalog = model.catalog
        check(catalog.entries.value.isEmpty() && store.array("history").length() == 0 && store.array("favorites").length() == 0)
        val privateOrigin = "https://example.org/box.json?token=synthetic-marker"
        val image = "https://example.org/img?synthetic-marker"
        val source = """{"sites":[{"key":"movie","name":"测试站","type":1,"api":"http://10.0.2.2:41792/cms/0"}]}"""
        val pass = "本机测试-pass 38".toCharArray()
        val start = SystemClock.elapsedRealtime()
        runBlocking(Dispatchers.IO) {
            val repo = catalog.import(privateOrigin,source).entries.single()
            val key = repo.sites.first().hash
            val film = singleFilm("夜航","https://example.org/synthetic-marker",key,image,"voyage")
            val play = Playback(film)
            store.put("theme","summerNight")
            store.put("speed","3.0")
            store.put("ua","synthetic-marker")
            store.put("directory.fixture","synthetic-marker")
            store.put("backup.secret","synthetic-marker")
            store.put("link.secret","synthetic-marker")
            store.record(play,45000L,120000L)
            store.toggleFavorite(film)
            store.toggleFavorite(singleFilm("私有文件","content://local/synthetic-marker"))
            val snapshot = PortableLibrary.capture(store,catalog)
            assertEquals(1,snapshot.history)
            assertEquals(1,snapshot.favorites)
            assertTrue(snapshot.repositories.isEmpty())
            assertFalse(snapshot.toString().contains("synthetic-marker"))
            val sealed = snapshot.seal(pass)
            val checked = PortableLibrary.open(sealed,pass)
            assertEquals(snapshot,checked)
            store.removeBookmarks("history",setOf(film.identity))
            store.removeBookmarks("favorites",setOf(film.identity))
            store.put("theme","system")
            store.put("speed","1.0")
            store.put("ua","keep-me")
            val first = checked.restore(store,catalog)
            assertTrue(first.applied >= 4)
            assertEquals(45000,store.resume(film).position)
            assertEquals("3.0",store.string("speed"))
            assertEquals("keep-me",store.string("ua"))
            assertEquals(2,store.array("favorites").length())
            store.record(play,87000L,120000L)
            assertEquals(0,checked.restore(store,catalog).applied)
            assertEquals(87000,store.resume(film).position)
            assertEquals(87000,store.resume(film,play.episode.name).position)
            PlaybackHealth.clear()
            repeat(14) { PlaybackHealth.open(true,false,false,false,false); PlaybackHealth.ready(); PlaybackHealth.underrun() }
            PlaybackHealth.open(false,true,false,true,true)
            val report = deviceReport(runner.targetContext,catalog)
            assertEquals(12,report.getJSONArray("playback").length())
            assertEquals(1,report.getJSONArray("playback").getJSONObject(11).getInt("audioUnderruns"))
            for (term in listOf("synthetic-marker","夜航","私有文件","voyage","example.org",key,pass.concatToString()))
                assertFalse(report.toString().contains(term))
        }
        ui.waitUntil(10000) { model.appearance == "summerNight" }
        ui.runOnIdle { model.go(Screen.Mine) }
        ui.onNodeWithText("查找设置").assertDoesNotExist()
        ui.onAllNodesWithContentDescription("查找设置").onFirst().performClick()
        ui.onNodeWithText("输入功能或设置名称").performTextInput("备份")
        ui.onNodeWithText("数据管理").performClick()
        ui.waitUntil(10000) { model.screen == Screen.Data }
        ui.onNodeWithText("创建加密备份").performScrollTo().performClick()
        ui.waitUntil(10000) { ui.onAllNodesWithText("备份密码").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("备份密码").performTextReplacement(pass.concatToString())
        ui.onNodeWithText("再次输入").performTextReplacement("different")
        ui.onNodeWithText("选择保存位置").performScrollTo().performClick()
        ui.onNodeWithText("两次输入的密码不同").assertExists()
        ui.onNodeWithContentDescription("关闭").performClick()
        ui.onNodeWithTag("topic-Data-report").performClick()
        ui.onNodeWithText("预览并导出").performScrollTo().performClick()
        ui.waitUntil(10000) { ui.onAllNodesWithText("保存诊断文件").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithContentDescription("关闭").performClick()
        runner.sendStatus(0,android.os.Bundle().apply {
            putString("stream","\nQA Backup timeMs=${SystemClock.elapsedRealtime()-start} history=1 favorite=1 settings=2 newProgressKept=true health=12 privateIgnored=true\n")
        })
    }
}
