package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import javax.xml.parsers.DocumentBuilderFactory

class QualitySwitchTest {
    private fun QualityFeedback.frame(now: Long, height: Int, bitrate: Int = 4000000, automatic: Boolean = true) =
        rendered(now,height*16/9,height,bitrate,30f,null,-1,automatic)

    @Test fun showOnlyChangedOutputAndIsolateEpisodes() {
        val status = QualityFeedback()
        status.begin(false,false)
        status.frame(0,720)
        status.frame(100,720,4040000)
        assertNull(status.notice)
        status.frame(1000,1080)
        val first = requireNotNull(status.notice)
        assertEquals("自动 · 1080P",first.label)
        status.frame(1700,720)
        assertSame(first,status.notice)
        status.frame(1900,1080,automatic=false)
        status.clear(first)
        assertEquals("1080P",status.notice?.label)
        status.begin(false,false)
        assertFalse(status.hasPicture)
        status.frame(2800,480)
        assertNull(status.notice)
        status.frame(3200,480,1000000)
        assertTrue(status.notice?.label.orEmpty().contains("Mbps"))
    }

    @Test fun failedProbeIsNotASuccessAndManualActionsAreNeverThrottled() {
        val status = QualityFeedback()
        status.frame(0,720)
        status.failed(10,true,true)
        val first = requireNotNull(status.notice)
        assertTrue(first.failure && first.label.contains("保留"))
        status.failed(100,true,true)
        status.frame(110,480)
        assertSame(first,status.notice)
        status.failed(180,false,true)
        assertNotSame(first,status.notice)
        status.failed(220,false,false)
        assertTrue(status.notice?.label.orEmpty().contains("正在恢复"))
        status.begin(true,false,true)
        status.frame(1300,720)
        assertTrue(status.notice?.failure == true)
        assertTrue(status.notice?.label.orEmpty().contains("已恢复"))
        status.begin(false,false)
        status.unavailable(1400,false)
        assertEquals("未能切换画质",status.notice?.label)
        status.failed(25000,true,true)
        assertFalse(status.notice?.label.orEmpty().contains("保留"))
    }

    private fun entry(start: String = "0-499", range: String = "500-900", codec: String = "avc1.640028") =
        JSONObject().put("width",1280).put("codecs",codec).put("frame_rate","30000/1001")
            .put("SegmentBase",JSONObject().put("Initialization",start).put("indexRange",range))

    @Test fun rejectInconsistentOrUnboundedIndexes() {
        assertNull(VideoIndex.from(entry("1-499"),5000))
        assertNull(VideoIndex.from(entry(range="499-900"),5000))
        assertNull(VideoIndex.from(entry(range="501-900"),5000))
        assertNull(VideoIndex.from(entry(range="500-508"),5000))
        assertNull(VideoIndex.from(entry(range="500-2097152"),5000))
        assertNull(VideoIndex.from(entry(codec="avc1.4d\""),5000))
        assertNull(VideoIndex.from(entry(),0))
        assertNull(VideoIndex.from(entry(),86400001))
    }

    @Test fun preserveSignedQueryWithoutMixingColorAndDecoderFamilies() {
        val access = BiliAccess("one",0,true,false,"")
        val target = "https://cdn.example.net/v.mp4?x=1&y=a%2Bb"
        val primary = StreamChoice("HDR 真彩",target,15000000,2160,50f)
        fun sdr(height: Int, entry: JSONObject = entry()) =
            StreamChoice("SDR","$target&size=$height",height*1000L,height,25f,VideoIndex.from(entry,48050))
        val high = sdr(2160,entry().put("width",3840))
        val low = sdr(720)
        val hevc = sdr(1080,entry(codec="hev1.1.6.L120.90"))
        val all = listOf(primary,high,low,hevc,low.copy(url="https://127.0.0.1/v"))
        val play = Playback(singleFilm("测试",target,"bili"),stream=target,resolvedIndex=0,
            streams=all,publicOnly=true,biliAccess=access)
        val set = requireNotNull(IndexedVideo.build(play))
        assertEquals(listOf(high,low),set.choices)
        assertSame(high,set.choice("lgv0"))
        assertSame(low,set.choice("lgv1"))
        val explicit = requireNotNull(IndexedVideo.build(play.copy(stream=low.url),true))
        assertEquals("lgv1",explicit.idFor(low.url))
        assertSame(low,explicit.choice(explicit.idFor(low.url)))
        assertNull(explicit.idFor(hevc.url))
        assertNull(explicit.idFor(primary.url))
        assertSame(low,set.choice("0:lgv1"))
        assertNull(set.choice("1:lgv1"))
        assertNull(set.choice("0:0:lgv1"))
        assertNull(set.choice("lgv01"))
        assertNull(set.choice("lgv999"))
        val mpd = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(set.xml.byteInputStream())
        assertEquals("PT48.050S",mpd.documentElement.getAttribute("mediaPresentationDuration"))
        assertEquals(low.url,mpd.getElementsByTagName("BaseURL").item(1).textContent)
        assertNull(IndexedVideo.build(play,true))
        assertNull(IndexedVideo.build(play.copy(live=true)))
        assertNull(IndexedVideo.build(play.copy(biliAccess=null)))
        assertNull(IndexedVideo.build(play.copy(resolvedIndex=-1)))
        assertNull(IndexedVideo.build(play.copy(headers=mapOf("Cookie" to "never-transfer"))))
        assertNull(IndexedVideo.build(play.copy(streams=listOf(primary,low))))
        assertNull(IndexedVideo.build(play.copy(streams=listOf(primary,high,hevc))))
    }
}
