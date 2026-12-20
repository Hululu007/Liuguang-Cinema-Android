package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.ScriptSettingsNotSaved
import cn.liuguang.cinema.catalog.ScriptVisit
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.ui.SiteActionStop
import cn.liuguang.cinema.ui.SpiderActionRequest
import org.junit.Assert.*
import org.junit.Test

class ScriptVerificationTest {
    private val site = Site("https://example.org/sub","k","目录",3,"https://example.org/catalog.js")
    private val visit = ScriptVisit(site,3,"home")
    private val failure = BiliVerificationNeeded()
    private val page = PageState(problem=BiliDirectory.verification)

    @Test fun onlyTheSameFailedExplicitHomeCanResume() {
        val pending = requireNotNull(HomeVerification.pending(site,page,failure,3,visit))
        assertSame(visit,pending.visit)
        assertEquals("",pending.query)
        assertTrue(pending.current(site,page,3))
        assertFalse(pending.current(site.copy(),page,3))
        assertFalse(pending.current(site,page.copy(),3))
        assertFalse(pending.current(site,page,4))
        assertNull(HomeVerification.pending(site,page,UserProblem(BiliDirectory.verification),3,visit))
        assertNull(HomeVerification.pending(site,page,failure,3,null))
        assertNull(HomeVerification.pending(site,page,failure,4,visit))
        assertNull(HomeVerification.pending(site,page.copy(more=true),failure,3,visit))
        assertNull(HomeVerification.pending(site,page.copy(category="private-id"),failure,3,visit))
        assertNull(HomeVerification.pending(site,page,failure,3,ScriptVisit(site,3,"action")))
    }

    @Test fun opaqueThirdPartyCategoriesNeverReachTheOfficialVerifier() {
        val source = site.copy(api="csp_Test")
        val otherPage = page.copy(category="private-category",filters=mapOf("opaque" to "private-token"))
        val pending = requireNotNull(HomeVerification.pending(source,otherPage,failure,3,null))
        assertEquals("",pending.query)
        assertNull(pending.visit)
        assertNull(HomeVerification.pending(source.copy(fromPeer=true),otherPage,failure,3,null))
        val bili = source.copy(api="csp_Bili")
        val official = requireNotNull(HomeVerification.pending(bili,page.copy(category="动画"),failure,3,null))
        assertEquals("动画",official.query)
    }

    @Test fun aConfirmedSettingNeverReplaysAfterVerificationOrRefusal() {
        val failures = listOf(
            failure to SiteActionStop.Verify,
            ScriptSettingsNotSaved() to SiteActionStop.Unsaved,
            BiliPermissionProblem("private-response") to SiteActionStop.Denied,
            BiliPermissionProblem("private-response",true) to SiteActionStop.Expired)
        for ((error,stop) in failures) {
            assertEquals(stop,SiteActionStop.from(error,site,true,false))
            assertNull(SiteActionStop.from(error,site,true,true))
            assertNull(SiteActionStop.from(error,site,false,false))
            assertNull(SiteActionStop.from(error,site.copy(fromPeer=true),true,false))
        }
        assertNull(SiteActionStop.from(UserProblem(BiliDirectory.verification),site,true,false))
        for (stop in SiteActionStop.entries) {
            val card = stop.card("操作")
            assertTrue(card.terminal)
            assertFalse("private" in card.message)
            assertTrue(card.submitAction.isEmpty() && card.refreshAction.isEmpty() && card.pollAction.isEmpty())
            assertTrue(card.options.isEmpty() && card.fields.isEmpty() && !card.hasQr)
        }
    }

    @Test fun recreationKeepsOnlyLocalPresentationAndNeverRepeatsANativeOrScriptCommand() {
        for (source in listOf(site,site.copy(api="csp_Test"))) {
            val presentation = SpiderActionRequest(source,"提示","local-display",initialResponse=true)
            assertNull(presentation.resume)
            presentation.dispatched(polling=true)
            assertNull(presentation.resume)
            assertTrue(presentation.polled)
            val request = SpiderActionRequest(source,"操作","private-action")
            request.bindScript("first",3)
            request.bindScript("replaced",4)
            if (source.script) {
                assertEquals("first",request.scriptDigest)
                assertEquals(3L,request.scriptRevision)
            } else {
                assertNull(request.scriptDigest)
                assertNull(request.scriptRevision)
            }
            request.dispatched(polling=false)
            assertEquals(SiteActionStop.Interrupted,request.resume)
            request.dispatched(polling=true)
            assertEquals(SiteActionStop.Interrupted,request.resume)
            request.stopped(SiteActionStop.Verified)
            val restored = requireNotNull(request.resume).card("待核对")
            assertTrue(restored.terminal)
            assertTrue(restored.submitAction.isEmpty() && restored.pollAction.isEmpty() && restored.options.isEmpty())
            assertFalse("private-action" in request.toString())
            assertNull(SpiderActionRequest(source,"操作","private-action").resume)
        }
    }
}
