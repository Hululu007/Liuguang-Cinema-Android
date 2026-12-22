package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.CaptionSources
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BiliAccessTest {
    private fun jsonReply(url: String, body: String, cookies: List<String> = emptyList()): Pair<Boolean, WebResult> {
        val headers = Headers.Builder().apply {
            add("Content-Type","application/json")
            cookies.forEach { add("Set-Cookie",it) }
        }.build()
        return false to WebResult(body.toByteArray(Charsets.UTF_8),headers,url)
    }
    private val advert = """{"support_formats":[{"quality":32,"need_login":true},
        {"quality":80,"need_login":1},{"quality":120,"need_vip":true,"need_login":true},
        {"quality":9999,"need_login":true,"new_description":"spoof"}],
        "dash":{"video":[{"id":32,"base_url":"https://example.org/480.m4s"}],
        "audio":[{"id":30216,"base_url":"https://example.org/64.m4s"}]}}"""

    @Test fun advertisedTiersAreHintsNotPlayableTracks() {
        val doc = JSONObject(advert)
        val guest = BiliClient.parsePlayback(doc,"120","hires")
        assertEquals(listOf("480P 清晰"),guest.video.map { it.name })
        assertEquals(listOf("64K"),guest.audio.map { it.name })
        assertEquals("1080P 高清需登录 · 4K 超高清需会员",BiliClient.accessHint(doc,guest,false))
        assertEquals("4K 超高清需会员",BiliClient.accessHint(doc,guest,true))
        assertEquals("https://example.org/480.m4s",guest.primaryVideo)
    }

    @Test fun authorizedDashCanAddVideoAndAudioButNeverCopiesUnavailableOptions() {
        val doc = JSONObject(advert)
        val dash = doc.getJSONObject("dash")
        dash.getJSONArray("video").put(JSONObject("""{"id":120,"baseUrl":"https://example.org/2160.m4s","height":2160}"""))
        dash.put("flac",JSONObject("""{"audio":{"id":30251,"base_url":"https://example.org/lossless.m4s"}}"""))
        dash.put("dolby",JSONObject("""{"audio":[{"id":30250,"base_url":"https://example.org/atmos.m4s"}]}"""))
        val member = BiliClient.parsePlayback(doc,"120","dolby")
        assertEquals(2,member.video.size)
        assertEquals(3,member.audio.size)
        assertEquals("https://example.org/2160.m4s",member.primaryVideo)
        assertEquals("https://example.org/atmos.m4s",member.primaryAudio)
        assertEquals("",BiliClient.accessHint(doc,member,true))
        assertEquals("https://example.org/lossless.m4s",BiliClient.parsePlayback(doc).primaryAudio)
    }

    @Test fun permissionIsDistinctFromRateLimitOrMissingStream() {
        listOf(-101,-10403,-403,53013).forEach { code ->
            val denied=assertThrows(BiliPermissionProblem::class.java) { BiliClient.data(JSONObject().put("code",code)) }
            assertEquals(code == -101,denied.expired)
        }
        val blocked=assertThrows(UserProblem::class.java) { BiliClient.data(JSONObject().put("code",-412)) }
        assertFalse(blocked is BiliPermissionProblem)
        assertThrows(BiliPermissionProblem::class.java) { BiliClient.parsePlayback(JSONObject(advert).put("is_preview",1)) }
        assertFalse(assertThrows(UserProblem::class.java) { BiliClient.parsePlayback(JSONObject()) } is BiliPermissionProblem)
    }

    @Test fun receiptIsEphemeralAndBoundToOneAccountAndEpisode() {
        val access=BiliAccess("bili:32:98:1",4,true,true,"")
        assertTrue(access.usable(4,false))
        assertFalse(access.usable(5,false))
        assertFalse(access.usable(4,true))
        assertFalse(access.toString().contains("98"))
        val item=Playback(singleFilm("星河","opaque","repository"),biliAccess=access,
            headers=mapOf("Referer" to "https://www.bilibili.com/"),stream="https://example.org/track",resolvedIndex=0)
        assertEquals("bili:32:98:1",CaptionSources.reference(item))
        val next=item.selectEpisode(0,0)
        assertNull(next.biliAccess)
        assertTrue(next.headers.isEmpty())
        assertNull(CaptionSources.reference(next))
        assertTrue(BiliAccess("bili:1:2:0",2,false,false,"").usable(5,true))
        assertFalse(BiliAccess("bili:1:2:0",2,false,true,"").usable(2,false))
    }

    @Test fun qrLoginReusesVisitorTicketAndOrdinaryCacheClearKeepsProof() = runBlocking {
        val reuse = BiliDirectory.Credentials(
            "buvid3=existing3; buvid4=existing4; bili_ticket=existing-ticket",
            "existing3","existing4","a".repeat(64),"OldAgent")
        val visitor = BiliDirectory.loginVisitor(
            "session-new","SESSDATA=session-new; bili_jct=csrf",BiliClient.BROWSER_UA,null,reuse)
        assertNotNull(visitor)
        assertEquals("existing3",visitor!!.buvid3)
        assertEquals("existing4",visitor.buvid4)
        assertTrue("SESSDATA=session-new" in visitor.cookie)
        assertTrue("buvid3=existing3" in visitor.cookie)
        assertTrue("bili_ticket=existing-ticket" in visitor.cookie)
        assertFalse("bili_jct" in visitor.cookie)
        assertNull(BiliDirectory.loginVisitor("session-new","SESSDATA=session-new",BiliClient.BROWSER_UA,null,null))

        val directory = BiliDirectory { url,_ -> error("unexpected $url") }
        directory.acceptLogin(LoginStep.Bili(BiliClient.Profile(7,"测试"),"session-new","",visitor))
        val marker = directory.proofRevision()
        assertTrue(marker > 0)
        assertEquals("existing3",directory.cachedVisitor()?.buvid3)
        assertNotNull(directory.verifiedCredentials("session-new"))
        directory.clearCache()
        assertEquals(marker,directory.proofRevision())
        assertNotNull(directory.verifiedCredentials("session-new"))
        directory.clearCache(keepVerification=false)
        assertNull(directory.verifiedCredentials("session-new"))
    }

    @Test fun qrLoginSessionInstallsReusedVisitorForNewSession() = runBlocking {
        val transport = LoginTransport { request ->
            val url = request.url.toString()
            when {
                request.url.encodedPath.endsWith("/generate") -> jsonReply(url,
                    """{"code":0,"data":{"qrcode_key":"bkey123","url":"https://account.bilibili.com/h5/account-h5/auth/scan-web?navhide=1&qrcode_key=bkey123"}}""")
                request.url.encodedPath.endsWith("/poll") -> jsonReply(url,
                    """{"code":0,"data":{"code":0}}""",
                    listOf("SESSDATA=new-session; Domain=.bilibili.com; Path=/; Secure"))
                request.url.encodedPath == "/x/web-interface/nav" -> {
                    val cookie = request.header("Cookie").orEmpty()
                    assertTrue("buvid3=existing3" in cookie)
                    assertTrue("SESSDATA=new-session" in cookie)
                    jsonReply(url,
                        """{"code":0,"data":{"isLogin":true,"mid":12,"uname":"测试","wbi_img":{"img_url":"https://i0.hdslb.com/bfs/wbi/${"a".repeat(32)}.png","sub_url":"https://i0.hdslb.com/bfs/wbi/${"b".repeat(32)}.png"}}}""")
                }
                else -> error("unexpected $url")
            }
        }
        val reuse = BiliDirectory.Credentials("buvid3=existing3; buvid4=existing4",
            "existing3","existing4","r".repeat(64),"OldAgent")
        val session = LoginSession(LoginSite.BILI,transport,{ 4_000_000L },visitorSource = { reuse })
        session.start()
        val step = session.poll() as LoginStep.Bili
        assertEquals(12L,step.profile.id)
        assertNotNull(step.visitor)
        assertEquals("existing3",step.visitor!!.buvid3)
        assertTrue("SESSDATA=new-session" in step.visitor!!.cookie)
        assertFalse("bili_jct" in step.visitor!!.cookie)
    }

    @Test fun signedCdnPlaybackIsRefreshableOnlyForResolvedBiliAccess() {
        val media = singleFilm("作品","https://cdn.example.org/v.m4s","bili")
        val signed = BiliAccess("bili:1:2:0",1,true,true,"")
        val play = Playback(media,stream="https://cdn.example.org/v.m4s",resolvedIndex=0,biliAccess=signed)
        assertTrue(BiliClient.refreshable(play))
        assertTrue(BiliClient.refreshable(play.copy(biliAccess=BiliAccess("bili:1:2:0",1,true,false,""))))
        assertFalse(BiliClient.refreshable(play.copy(resolvedIndex=-1)))
        assertFalse(BiliClient.refreshable(play.copy(live=true)))
        assertFalse(BiliClient.refreshable(play.copy(cacheId="cached")))
        assertFalse(BiliClient.refreshable(play.copy(biliAccess=null)))
    }
}
