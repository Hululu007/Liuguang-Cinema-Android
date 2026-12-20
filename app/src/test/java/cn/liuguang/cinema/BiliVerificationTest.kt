package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.ui.isAllowedBiliVerifyHost
import cn.liuguang.cinema.ui.withBrowserOrNull
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** No browser, real credentials or network calls. Real UI and endpoint checks run separately. */
class BiliVerificationTest {
    private val session = "selected-test-account"
    private val visitor = "buvid3=fixture3; bili_ticket=test-ticket"
    private val query = CatalogRequest("search","演示")
    private fun site(repository: String) = Site(repository,"v","目录",3,"csp_Bili")
    private fun response(url: String): String = when {
        "/spi" in url -> """{"code":0,"data":{"b_3":"fixture3","b_4":"fixture4"}}"""
        "/nav" in url -> """{"code":0,"data":{"wbi_img":{"img_url":"https://example.org/${"a".repeat(32)}.png","sub_url":"https://example.org/${"b".repeat(32)}.png"}}}"""
        "/view?" in url -> """{"code":0,"data":{"aid":"10"}}"""
        else -> """{"code":0,"data":{"result":[],"numResults":0,"numPages":1}}"""
    }

    @Test fun twoRepositoriesUseVerifiedOfficialApiButNeverExportItToGuests() = runBlocking {
        val seen = mutableListOf<Map<String,String>>()
        val directory = BiliDirectory { url,headers ->
            if ("search/type" in url) seen += headers
            response(url)
        }
        assertTrue(directory.completeVerification("$visitor; bili_jct=private; unknown=value","Browser-A","演示",session))
        val marker = directory.proofRevision()
        assertTrue(marker > 0)
        directory.query(site("first"),query,userSession=session)
        directory.clearCache(keepVerification=true)
        assertEquals(marker,directory.proofRevision())
        directory.query(site("second"),query,userSession=session)
        assertEquals(3,seen.size)
        assertTrue(seen.all { it["User-Agent"] == "Browser-A" && it["Cookie"] == "$visitor; SESSDATA=$session" })
        directory.query(site("paired").copy(fromPeer=true),query,userSession=session)
        val linked = seen.last()["Cookie"].orEmpty()
        assertFalse("test-ticket" in linked || "SESSDATA" in linked)
        assertFalse("test-ticket" in directory.credentials().cookie)
        assertFalse("SESSDATA" in directory.credentials().cookie)
        assertNotNull(directory.verifiedCredentials(session))
        assertNull(directory.verifiedCredentials("other-test-account"))
        directory.clearSession()
        assertNull(directory.verifiedCredentials(session))
        assertNotEquals(0L,directory.proofRevision())
        assertNotEquals(marker,directory.proofRevision())
    }

    @Test fun pendingLoginRechecksTheExactAccountOnceWithoutReplacingTheOldProof() = runBlocking {
        val old = "old-account"
        val candidate = PendingBiliLogin(session,"qr-only")
        val directory = BiliDirectory { url,headers ->
            if (url.endsWith("/nav") && headers["Cookie"].orEmpty().contains("SESSDATA=$session"))
                response(url).replace("\"data\":{","\"data\":{\"mid\":4,\"isLogin\":true,")
            else response(url)
        }
        assertTrue(directory.completeVerification(visitor,"OldAgent","演示",old))
        assertFalse(candidate.review(directory,"$visitor; SESSDATA=$old","NewAgent") { true })
        assertTrue(candidate.review(directory,"$visitor; bili_jct=untrusted","NewAgent") { true })
        assertNotNull(directory.verifiedCredentials(old))
        assertNull(directory.verifiedCredentials(session))
        candidate.confirm()
        val next = candidate.await()
        assertEquals(4L,next.profile.id)
        assertEquals(session,next.session)
        assertEquals("qr-only",next.syncProof)
        assertNotNull(directory.verifiedCredentials(old))
        directory.clearSession()
        directory.acceptLogin(next)
        assertEquals("NewAgent",directory.verifiedCredentials(session)?.userAgent)
        assertFalse(directory.verifiedCredentials(session)!!.cookie.contains("bili_jct"))
        assertNull(directory.verifiedCredentials(old))
        assertTrue(runCatching { candidate.await() }.isFailure)
    }

    @Test fun pendingLoginCannotOutliveCancellationExpiryOrAnotherChallenge() = runBlocking {
        var now = 1000L
        val pending = PendingBiliLogin(session,clock={ now })
        val risky = BiliDirectory { _,_ -> """{"code":0,"data":{"v_voucher":"still required","isLogin":true,"mid":1}}""" }
        assertFalse(pending.review(risky,visitor,"Browser") { true })
        now += 180_001L
        val never = BiliDirectory { _,_ -> error("expired candidate made a request") }
        assertFalse(pending.review(never,visitor,"Browser") { true })
        assertTrue(runCatching { pending.await() }.isFailure)
        val cancelled = PendingBiliLogin(session)
        val during = BiliDirectory { _,_ ->
            cancelled.cancel()
            """{"code":0,"data":{"mid":2,"isLogin":true}}"""
        }
        assertFalse(cancelled.review(during,visitor,"Browser") { true })
        assertTrue(runCatching { cancelled.await() }.isFailure)
    }

    @Test fun rejectCrossLoginAndMalformedProofWithoutAnyRequest() = runBlocking {
        var requests = 0
        val directory = BiliDirectory { _,_ -> requests++; error("unexpected") }
        for (raw in listOf("SESSDATA=$session","$visitor; SESSDATA=other","$visitor; buvid3=other",
            "$visitor\r\nAnother: bad","csrf=secret","visitor=unrelated","$visitor; sEsSdAtA=other")) {
            assertFalse(directory.completeVerification(raw,"Browser-A","演示",session))
        }
        assertFalse(directory.completeVerification(visitor,"bad\nagent","演示",session))
        assertFalse(directory.completeVerification(visitor,"Browser-A","演示","bad; login"))
        assertEquals(0,requests)
    }

    @Test fun validStatusStillRequiresMatchingApiDataAndNoPendingChallenge() = runBlocking {
        var answer = ""
        val directory = BiliDirectory { url,_ -> if ("/nav" in url) response(url) else answer }
        for (body in listOf("""{"code":0}""","""{"code":0,"data":{}}""",
            """{"code":0,"data":{"result":[],"v_voucher":"open"}}""",
            """{"code":0,"v_voucher":"open","data":{"numResults":0}}""",
            """{"code":-101}""","""{"code":-352}""","""{"code":-412}""")) {
            answer = body
            assertFalse(directory.completeVerification(visitor,"Browser-A","演示",session))
            assertNull(directory.verifiedCredentials(session))
        }
        answer = """{"code":0,"data":{"aid":"11"}}"""
        assertFalse(directory.completeVerification(visitor,"Browser-A","",session,"av10"))
        answer = """{"code":0,"data":{"aid":"10"}}"""
        assertTrue(directory.completeVerification(visitor,"Browser-A","",session,"av10"))
    }

    @Test fun cancelledOrLateProofNeverReplacesAnotherLogin() = runBlocking {
        for (change in 0..2) {
            val waiting = CompletableDeferred<Unit>()
            val answer = CompletableDeferred<Unit>()
            var valid = true
            val directory = BiliDirectory { url,_ ->
                if ("search/type" in url) { waiting.complete(Unit); answer.await() }
                response(url)
            }
            val work = async { directory.completeVerification(visitor,"Browser-A","演示",session) { valid } }
            withTimeout(3_000) { waiting.await() }
            when(change) {
                0 -> valid = false
                1 -> directory.clearSession()
                else -> work.cancel()
            }
            answer.complete(Unit)
            if (change == 2) work.join() else assertFalse(work.await())
            assertNull(directory.verifiedCredentials(session))
        }
    }

    @Test fun aliasesExposeChallengeWhileEntitlementFailureStaysSeparate() {
        listOf("""{"code":-352}""","""{"code":-412}""",
            """{"code":0,"result":{"v_voucher":"pending"}}""").forEach {
            assertTrue(runCatching { BiliClient.data(JSONObject(it)) }.exceptionOrNull() is BiliVerificationNeeded)
        }
        for (code in listOf(-101,-403,-10403,53013)) {
            assertTrue(runCatching { BiliClient.data(JSONObject().put("code",code)) }.exceptionOrNull() is BiliPermissionProblem)
        }
        assertEquals("",BiliDirectory.verificationVideo("https://other.example/video/av10"))
        assertEquals("av10",BiliDirectory.verificationVideo("https://www.bilibili.com/video/av10?from=test"))
        assertFalse("from=test" in BiliDirectory.verificationUrl("","av10"))
        assertFalse(isAllowedBiliVerifyHost("bilibili.com.example.org"))
    }

    @Test fun providerFailureDoesNotEscapeInitialization() {
        assertNull(withBrowserOrNull<Unit> { throw IllegalStateException("missing provider") })
        assertNull(withBrowserOrNull<Unit> { throw UnsatisfiedLinkError("missing native library") })
        assertTrue(withBrowserOrNull { true } == true)
    }
}
