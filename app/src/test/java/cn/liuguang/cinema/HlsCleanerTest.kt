package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.*
import java.io.ByteArrayInputStream
import org.junit.Assert.*
import org.junit.Test

class HlsCleanerTest {
    private val root="https://video.example.org/vod/main.m3u8"
    private val header="#EXTM3U\n#EXT-X-TARGETDURATION:6\n"
    private val end="#EXT-X-ENDLIST\n"
    private val media="#EXTINF:5,\ncontent-a.ts\n"
    private val inserted="#EXT-X-CUE-OUT:6\n#EXTINF:6,\ninsert.ts\n#EXT-X-CUE-IN:tag\n"
    private val sample=header+media+inserted+media.replace("-a","-b")+end
    private fun inspect(text:String)=HlsCleaner.inspect(root,text)

    @Test fun completeCueAndPositionConversion() {
        val result=inspect(sample)!!
        assertFalse(result.playlist.contains("insert"))
        assertTrue(result.playlist.contains("content-a.ts\n#EXT-X-DISCONTINUITY\n#EXTINF:5,\ncontent-b.ts"))
        assertFalse(result.playlist.contains("#EXT-X-CUE"))
        with(result.timeline) {
            assertEquals(1,breaks)
            assertEquals(16_000L,originalMs)
            assertEquals(10_000L,cleanMs)
            assertEquals(5_000L,resume(8500,16_000,true))
            assertEquals(6_000L,resume(12_000,16_000,true))
            assertEquals(12_000L,resume(6_000,10_000,false))
            assertEquals(11_000L,resume(5_000,10_000,false))
            assertEquals(12_000L,resume(12_000,0,true))
            assertEquals(12_000L,resume(12_000,18_000,true))
            assertEquals(6_000L,resume(6_000,10_000,true))
        }
    }

    @Test fun fmp4RestoresSequenceMapAndScopedTags() {
        val doc=header+"#EXT-X-MEDIA-SEQUENCE:20\n#EXT-X-CUE-OUT\n#EXT-X-DISCONTINUITY\n"+
            "#EXT-X-MAP:URI=\"ad-init.mp4\"\n#EXT-X-CUE-OUT-CONT:ElapsedTime=0,Duration=6\n#EXT-X-GAP\n"+
            "#EXTINF:6,\nad.m4s\n#EXT-X-CUE-IN\n#EXT-X-MAP:URI=\"program-init.mp4\"\n#EXTINF:5,\nprogram.m4s\n"+end
        val clean=inspect(doc.replace("\n","\r\n"))!!.playlist
        assertTrue(clean.contains("#EXT-X-MEDIA-SEQUENCE:21"))
        assertTrue(clean.contains("#EXT-X-DISCONTINUITY-SEQUENCE:1"))
        assertTrue(clean.contains("program-init.mp4"))
        for (word in listOf("ad-init","ad.m4s","GAP","CUE-OUT")) assertFalse(clean.contains(word))
    }

    @Test fun timedSpliceRequiresAlignedEndpointsAndPreservesChapters() {
        val data=header+"""
            #EXT-X-PROGRAM-DATE-TIME:2026-12-02T00:00:00Z
            #EXT-X-DATERANGE:ID="chapter",CLASS="chapter",START-DATE="2026-12-02T00:00:00Z"
            #EXT-X-DATERANGE:ID="splice",START-DATE="2026-12-02T00:00:05Z",SCTE35-OUT=0xFC01
            #EXT-X-DATERANGE:ID="schedule",CLASS="com.apple.hls.interstitial",START-DATE="2026-12-02T00:00:02Z",X-ASSET-URI="insert,1.m3u8"
            #EXTINF:5,
            before.ts
            #EXTINF:6,
            splice.ts
            #EXT-X-DATERANGE:ID="splice",START-DATE="2026-12-02T00:00:05Z",END-DATE="2026-12-02T00:00:11Z",SCTE35-IN=0xFC02
            #EXTINF:5,
            after.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        val clean=inspect(data)!!
        assertEquals(2,clean.timeline.breaks)
        assertTrue("chapter" in clean.playlist && "00:00:11Z" in clean.playlist)
        assertFalse("splice.ts" in clean.playlist || "insert," in clean.playlist)
        for (doc in listOf(data.replace("05Z","05.400Z"),data.replace("IN=0xFC02","IN=oops"),
                data.replace("after.ts","#EXT-X-PROGRAM-DATE-TIME:2026-12-02T00:00:01Z\nafter.ts"))) {
            val keep=inspect(doc)!!
            assertEquals(1,keep.timeline.breaks)
            assertTrue("splice.ts" in keep.playlist)
        }
    }

    @Test fun keepsAmbiguousEncryptedPartialAndRollingListsIntact() {
        listOf("#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\"","#EXT-X-BYTERANGE:14@0","#EXT-X-PART:DURATION=0.5,URI=\"x\"",
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\"","#EXT-X-SKIP:SKIPPED-SEGMENTS=1",
            "#EXT-X-MAP:URI=\"init\",BYTERANGE=\"20@0\"","#EXT-X-SERVER-CONTROL:CAN-BLOCK-RELOAD=YES",
            "#EXT-X-PLAYLIST-TYPE:EVENT","#EXT-X-MEDIA-SEQUENCE:9223372036854775807").forEach {
            assertNull(it,inspect(sample.replace(header,header+it+"\n")))
        }
        listOf(sample.removeSuffix(end),sample+end,sample.replace("#EXT-X-CUE-IN:tag",""),
            sample.replace("6,\ninsert","NaN,\ninsert"),header+inserted+end,sample.replace("insert.ts",""),
            sample.replace("#EXT-X-CUE-OUT:6","#EXT-X-CUE-OUT\n#EXT-X-CUE-OUT"),
            sample+" ".repeat(2_097_152),sample+"\n".repeat(66_000)).forEach { assertNull(inspect(it)) }
    }

    @Test fun unreviewedRepeatsOnlyOfferSkipInsideTheExactOccurrence() {
        val mark="#EXT-X-DISCONTINUITY\n"
        val other="#EXTINF:2,\n../other/1.ts\n#EXTINF:2,\n../other/2.ts\n"
        val video="#EXTINF:25,\nmain.ts\n"
        val doc=header.replace(":6",":25")+video+mark+other+mark+video+mark+other+end
        val repeat=inspect(doc)!!
        assertEquals(doc,repeat.playlist)
        assertEquals(listOf(HlsBreak(25000,29000),HlsBreak(54000,58000)),repeat.timeline.suggestions)
        assertTrue(25000L in repeat.timeline.suggestions.first())
        assertFalse(29000L in repeat.timeline.suggestions.first())
        assertEquals(43000L,repeat.timeline.resume(43000L,58000L,true))
        assertNull(inspect(doc.replaceFirst("other/1.ts","other/3.ts")))
        assertNull(inspect(doc.replaceFirst(":2,",":3,")))
        assertNull(inspect(doc.replace("other/1.ts","other/1.ts?token=1")))
        assertNull(inspect(doc.replace(mark,"")))
        assertNull(inspect(doc.replaceFirst(video,"")))
        assertNull(HlsCleaner.inspect(root+"?a=b",doc))
        assertNull(inspect(doc.replace(mark,mark+"#EXT-X-KEY:METHOD=NONE,URI=\"x\"\n")))
    }

    @Test fun protectedPlaybackAndInputBounds() {
        val item=Playback(singleFilm("test",root))
        assertTrue(HlsPlayback.eligible(item))
        listOf(item.copy(live=true),item.copy(cacheId="x"),item.copy(audioStream="external"),item.copy(subtitle="subtitle"),
            item.copy(film=item.film.copy(sidecar="other"))).forEach { assertFalse(HlsPlayback.eligible(it)) }
        val input=ByteArrayInputStream(ByteArray(2_097_199))
        assertEquals(2_097_153,HlsPlayback.read(input).size)
        assertEquals(46,input.available())
    }
}
