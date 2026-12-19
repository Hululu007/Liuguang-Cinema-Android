package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.CaptionSources
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BiliAccessTest {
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
}
