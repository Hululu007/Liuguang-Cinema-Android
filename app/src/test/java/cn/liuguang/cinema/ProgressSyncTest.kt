package cn.liuguang.cinema

import cn.liuguang.cinema.link.*
import cn.liuguang.cinema.data.Playback
import cn.liuguang.cinema.data.handoffPosition
import cn.liuguang.cinema.data.singleFilm
import cn.liuguang.cinema.player.EpisodeTiming
import cn.liuguang.cinema.player.ProgressSchedule
import cn.liuguang.cinema.player.UserSeekProgress
import cn.liuguang.cinema.player.ViewingPlan
import java.util.concurrent.FutureTask
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProgressSyncTest {
    @Test fun initialSelectionNeverReopensAnExistingOrDisabledGrant() {
        assertEquals(SyncOptions(HISTORY),SyncOptions.selected("",paired=false))
        assertEquals(0,SyncOptions.selected("",paired=true).scopes)
        for (paired in listOf(true,false)) {
            assertEquals(0,SyncOptions.selected("0",paired).scopes)
            assertEquals(SyncOptions(FAVORITES),SyncOptions.selected("$FAVORITES",paired))
            assertEquals(SyncOptions(HISTORY,SyncDirection.PHONE_TO_COMPUTER),SyncOptions.selected("v2:1:2",paired))
            assertEquals(SyncDirection.NONE,SyncOptions.selected("v2:9:2",paired).direction)
        }
    }

    @Test fun historyRequiresMutualConsentAndPreservesOneWayGrants() {
        for (direction in SyncDirection.choices) {
            val options = SyncOptions(HISTORY or FAVORITES,direction)
            val auth = JSONObject()
            options.authorize(auth,true,true)
            assertTrue(auth.getBoolean("progressSync"))
            val reply = JSONObject().put("scopes",HISTORY).put("syncDirection",direction.bits).put("progressSync",true)
            val grant = options.agree(reply,true,true)
            assertTrue(grant.progress && grant.history)
            assertFalse(options.agree(reply,true,false).progress)
            assertFalse(options.agree(reply,false,true).progress)
            assertFalse(options.agree(reply.put("scopes",FAVORITES),true,true).progress)
            assertFalse(options.agree(reply.put("scopes",HISTORY).put("progressSync","true"),true,true).progress)
            assertFalse(SyncOptions().agree(reply,true,true).history)
            val off = JSONObject()
            SyncOptions(FAVORITES,direction).authorize(off,true,true)
            assertFalse(off.has("progressSync"))
        }
    }

    @Test fun aProgressExchangeCannotReadOtherCategoriesOrReplayAnotherDirection() {
        fun frame(rows: JSONArray = JSONArray()) = JSONObject().put("progress",true).put("scopes",HISTORY)
            .put("syncDirection",3).put("rows",rows)
        val grant = SyncGrant(ALL,SyncDirection.BOTH,false,true)
        assertEquals(HISTORY,grant.checkRequest(frame()))
        val full = frame().put("scopes",ALL).apply { remove("progress") }
        assertEquals(ALL,grant.checkRequest(full))
        for (bad in listOf(frame().put("scopes",ALL),frame().put("progress","true"),frame().put("syncDirection",1),
            frame(JSONArray().put(JSONObject().put("scope",FAVORITES))),
            frame(JSONArray((0..RECENT_ROWS).map { JSONObject().put("scope",HISTORY) })))) {
            assertThrows(IllegalArgumentException::class.java) { grant.checkRequest(bad) }
        }
        assertThrows(IllegalArgumentException::class.java) { grant.copy(progress=false).checkRequest(frame()) }
        assertThrows(IllegalArgumentException::class.java) { grant.copy(legacy=true).checkRequest(frame()) }
        val outgoing = grant.copy(direction=SyncDirection.PHONE_TO_COMPUTER)
        val incoming = grant.copy(direction=SyncDirection.COMPUTER_TO_PHONE)
        assertThrows(IllegalArgumentException::class.java) {
            outgoing.checkRequest(frame(JSONArray().put(JSONObject().put("scope",HISTORY))).put("syncDirection",1))
        }
        assertThrows(IllegalArgumentException::class.java) { incoming.checkRequest(frame().put("syncDirection",2)) }
        assertEquals(HISTORY,incoming.checkRequest(frame().put("syncDirection",2).put("skipReplyRows",true)))
    }

    @Test fun portableHistoryExcludesCredentialsPathsAndEncodedHandles() {
        val row = SyncRow(HISTORY,"work",1,"a".repeat(64),"进度 100%","主线","第一集",2000,8000)
        assertTrue(row.valid(HISTORY,2))
        val privacy = LinkedPrivacy(setOf("fixture-only-credential"))
        assertTrue(row.copy(title="name fixture-only-credential").confidential(privacy))
        assertFalse(row.confidential(privacy))
        for (text in listOf("lg_site = marker","LG_SITE%3Dmarker","Cookie%253A value",
            "https%3A%2F%2Fexample.org","lgc-phone%3Atemporary","C:\\Users\\example","Authorization = value")) {
            assertFalse(row.copy(episode=text).valid(HISTORY,2))
        }
    }

    @Test fun acceleratedPlaybackStillUsesElapsedTimeForSaving() {
        assertTrue(ProgressSchedule.due(true,15,-1,0))
        assertFalse(ProgressSchedule.due(true,0,-1,0))
        assertFalse(ProgressSchedule.due(true,30_500,500,1_999))
        assertTrue(ProgressSchedule.due(true,30_500,500,2_000))
        assertFalse(ProgressSchedule.due(true,500,500,5_000))
        assertFalse(ProgressSchedule.due(false,9_999,-1,12_000))
        assertTrue(ProgressSchedule.due(false,10_000,0,500))
    }

    @Test fun seekToZeroSurvivesDisconnectOrExitBeforeTheDebounceAndOnlyFlushesOnce() {
        val seeks = UserSeekProgress()
        val item = Playback(singleFilm("片名","https://media.example.invalid/a",site="b".repeat(64),id="catalog-work"))
        val grant = SyncOptions(HISTORY,SyncDirection.PHONE_TO_COMPUTER)
        assertTrue(UserSeekProgress.eligible(item,true,grant,false))
        val older = seeks.begin(21,8_000,4,7)
        val zero = seeks.begin(21,0,4,7)
        assertNull(seeks.take(older,21,4,7))
        assertSame(zero,seeks.current)
        val mark = seeks.current?.targetFor(21,4,7) ?: 8_000L
        assertEquals(0L,item.copy(start=8_000).handoffPosition(mark,prepared=true,rolling=false))
        assertNull(seeks.current?.targetFor(22,4,7))
        assertNull(seeks.current?.targetFor(21,5,7))
        assertNull(seeks.current?.targetFor(21,4,8))
        // No new requests may be armed after loss of the link. A seek already
        // accepted by the old selection can still flush its target locally.
        assertFalse(UserSeekProgress.eligible(item,false,grant,false))
        val target = seeks.take(zero,21,4,7)
        assertEquals(0L,ProgressSchedule.positionToSave(8_000,8_000,false,target))
        assertNull(seeks.take(zero,21,4,7))
        assertNull(ProgressSchedule.positionToSave(0,0,false,target))
        assertNull(ProgressSchedule.positionToSave(0,8_000,false,null))
    }

    @Test fun seekCannotOutliveSelectionConsentAccountOrCancellation() {
        val seeks = UserSeekProgress()
        assertNull(seeks.take(seeks.begin(1,0,2,3),2,2,3))
        assertNull(seeks.take(seeks.begin(1,0,2,3),1,4,3))
        assertNull(seeks.take(seeks.begin(1,0,2,3),1,2,5))
        val cancelled = seeks.begin(1,0,2,3)
        seeks.clear()
        assertNull(seeks.take(cancelled,1,2,3))
        val next = seeks.begin(2,6_000,2,3)
        assertNull(seeks.take(cancelled,1,2,3))
        assertEquals(6_000L,seeks.take(next,2,2,3))
    }

    @Test fun failedCancelledOrPendingControllerCommandsNeverSaveTheRequestedPosition() {
        val seeks = UserSeekProgress()
        val cancelled = FutureTask { 0 }
        val failed = FutureTask<Int> { error("rejected") }
        val pending = FutureTask { 0 }
        val done = FutureTask { 0 }
        cancelled.cancel(false)
        failed.run()
        done.run()
        for (command in listOf(cancelled,failed,pending))
            assertNull(seeks.take(seeks.begin(1,0,2,3,command),1,2,3))
        assertEquals(0L,seeks.take(seeks.begin(1,0,2,3,done),1,2,3))
        pending.run()
        assertNull(seeks.current)
    }

    @Test fun preparationIntroAndAutomaticLoopNeverMintAUserRewind() {
        val seeks = UserSeekProgress()
        assertNull(ProgressSchedule.positionToSave(0,-1,false,null))
        assertEquals(8_000L,EpisodeTiming(intro=8_000).introTarget(0,60_000))
        val viewing = ViewingPlan()
        viewing.markA(0)
        assertTrue(viewing.markB(12_000))
        val loop = requireNotNull(viewing.repeatAt(12_000,3_000))
        assertEquals(0L,loop)
        assertNull(seeks.current)
        assertNull(ProgressSchedule.positionToSave(loop,12_000,false,null))
        assertNull(ProgressSchedule.positionToSave(-1,12_000,false,null))
        assertEquals(9_000L,ProgressSchedule.positionToSave(9_000,8_000,false,null))
    }

    @Test fun privateLocalLiveOrUnapprovedSeeksCannotOverrideTheZeroGuard() {
        val film = singleFilm("片名","https://media.example.invalid/a",site="b".repeat(64),id="work")
        val item = Playback(film)
        val grant = SyncOptions(HISTORY)
        assertFalse(UserSeekProgress.eligible(item,true,grant,true))
        assertFalse(UserSeekProgress.eligible(item,true,SyncOptions(FAVORITES),false))
        assertFalse(UserSeekProgress.eligible(item,true,SyncOptions(HISTORY,SyncDirection.COMPUTER_TO_PHONE),false))
        assertFalse(UserSeekProgress.eligible(item.copy(live=true),true,grant,false))
        assertFalse(UserSeekProgress.eligible(item.copy(film=film.copy(site="local")),true,grant,false))
        assertFalse(UserSeekProgress.eligible(item.copy(film=film.copy(id="lgc-phone:private")),true,grant,false))
    }
}
