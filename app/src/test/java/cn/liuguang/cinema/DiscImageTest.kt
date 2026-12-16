package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.DiscRanges
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DiscImageTest {
    private val raw=ByteArray(600*2048)
    private fun page(block:Int)=ByteBuffer.wrap(raw,block*2048,2048).slice().order(ByteOrder.LITTLE_ENDIAN)
    private fun selected()=DiscImage(raw.size.toLong()) { at,count->raw.copyOfRange(at.toInt(),at.toInt()+count) }.mainFeature()
    private fun ByteBuffer.record(position:Int,name:String,start:Int,size:Int,flags:Int=0):Int {
        val text=name.toByteArray()
        val length=(34+text.size) and -2
        put(position,length.toByte())
        putInt(position+2,start)
        putInt(position+10,size)
        put(position+25,flags.toByte())
        put(position+32,text.size.toByte())
        position(position+33)
        put(text)
        return position+length
    }
    private fun iso() {
        val p=page(16)
        p.put(1).put("CD001".toByteArray()).put(1)
        p.putShort(128,2048)
        p.record(156,"\u0000",20,2048,2)
    }

    @Test fun dvdMenusAreSkippedAndScrubbingCrossesPhysicalExtents() {
        iso()
        page(20).record(0,"VIDEO_TS",21,2048,2)
        val dir=page(21)
        var at=dir.record(0,"VTS_01_0.VOB;1",24,8000)
        at=dir.record(at,"VTS_02_1.VOB;1",51,3000)
        at=dir.record(at,"VTS_01_2.VOB;1",33,2500)
        at=dir.record(at,"VTS_01_1.VOB;1",28,3000)
        dir.record(at,"VTS_03_2.VOB;1",55,12000)
        val title=selected()
        assertEquals("DVD",title.format)
        assertEquals(5500L,title.length)
        assertEquals(listOf(DiscExtent(28L*2048+2998,2),DiscExtent(33L*2048,5)),title.portion(2998,7))
        assertTrue(title.portion(5500,0).isEmpty())
        assertThrows(DiscProblem::class.java) { title.portion(Long.MAX_VALUE,100) }
        assertThrows(DiscProblem::class.java) { title.portion(5499,2) }
    }

    @Test fun preferBluRayOverDataAndRetainMultipleExtents() {
        iso()
        val root=page(20)
        var at=root.record(0,"BDMV",22,2048,2)
        at=root.record(at,"trailer.mkv",60,100000)
        root.record(at,"cycle",20,2048,2)
        page(22).record(0,"STREAM",23,2048,2)
        val streams=page(23)
        at=streams.record(0,"00001.M2TS",25,4096,128)
        at=streams.record(at,"00001.M2TS",49,60)
        streams.record(at,"00002.M2TS",35,4000)
        val title=selected()
        assertEquals("Blu-ray",title.format)
        assertEquals(4156L,title.length)
        assertEquals(2,title.ranges.size)
    }

    @Test fun malformedImagesAndOutOfBoundsRecordsNeverBecomePlayback() {
        assertThrows(DiscProblem::class.java){selected()}
        iso()
        page(20).record(0,"VTS_01_1.VOB;1",-1,500)
        assertThrows(DiscProblem::class.java){selected()}
        page(16).putInt(166,Int.MAX_VALUE)
        assertThrows(DiscProblem::class.java){selected()}
        page(16).putInt(166,2048)
        page(20).put(0,4)
        assertThrows(DiscProblem::class.java){selected()}
    }

    private fun udf(metadata:Boolean,extended:Boolean) {
        page(256).putShort(0,2).putInt(16,6144).putInt(20,257)
        page(257).putShort(0,5).putShort(22,3).putInt(188,300).putInt(192,300)
        val v=page(258)
        val ref:Short=if(metadata) 1 else 0
        v.putShort(0,6).putInt(212,2048).putInt(252,1).putShort(256,ref)
            .putInt(264,if(metadata)70 else 6).putInt(268,if(metadata) 2 else 1)
            .put(440,1).put(441,6).putShort(444,3)
        page(259).putShort(0,8)
        if (metadata) {
            v.put(446,2).put(447,64).putShort(484,3).putInt(486,4)
            v.position(451)
            v.put("*UDF Metadata Partition".toByteArray())
            page(304).putShort(0,261).putLong(56,20480).putInt(172,8).putInt(176,20480).putInt(180,30)
        }
        val start=if(metadata) 330 else 300
        page(start+1).putShort(0,256).putInt(404,2).putShort(408,ref)
        val root=page(start+2)
        val name="主片.mkv".toByteArray(Charsets.UTF_16BE)
        root.putShort(0,261).putShort(34,3).putLong(56,64).putInt(172,64)
            .putShort(176,257).put(195,(name.size+1).toByte()).putInt(200,3).putShort(204,ref)
            .put(214,16)
        root.position(215)
        root.put(name)
        val file=page(start+3)
        val at=if(extended) 216 else 176
        file.putShort(0,if(extended) 266 else 261).putShort(34,1).putLong(56,4050)
            .putInt(at-4,32).putInt(at,2048).putInt(at+4,80)
            .putInt(at+16,2048).putInt(at+20,99)
    }

    @Test fun udfResolvesPhysicalAndMetadataPartitionsWithBothFileEntrySizes() {
        for (metadata in listOf(true,false)) for(extended in listOf(true,false)) {
            raw.fill(0)
            udf(metadata,extended)
            val title=selected()
            assertEquals("主片.mkv",title.path)
            assertEquals("UDF",title.format)
            assertEquals(4050L,title.length)
            assertEquals(listOf(DiscExtent(380L*2048,2048),DiscExtent(399L*2048,2002)),title.ranges)
        }
    }

    @Test fun rejectHolesOutOfPartitionAndUnsupportedMaps() {
        udf(false,false)
        page(303).putInt(176,0x40000800)
        assertThrows(DiscProblem::class.java){selected()}
        udf(false,false)
        page(303).putInt(180,500)
        assertThrows(DiscProblem::class.java){selected()}
        udf(false,false)
        page(258).put(440,2)
        assertThrows(DiscProblem::class.java){selected()}
    }

    @Test fun repeatedMetadataReferencesUseTheSameBudgetAsPhysicalSegments() {
        udf(true,false)
        // Each reference maps to 100 small pieces, shared by 30 names.
        val map=page(304).putLong(56,20480L+51200L).putInt(172,8*101)
        for (i in 1..100) map.putInt(176+8*i,512).putInt(180+8*i,70+i)
        val root=page(332).putLong(56,30L*52).putInt(172,30*52)
        val first=raw.copyOfRange(332*2048+176,332*2048+228)
        for(i in 1..29) { root.position(176+i*52); root.put(first) }
        val file=page(333).putLong(56,51200L*12).putInt(172,12*16)
        for (i in 0..11) file.putInt(176+16*i,51200).putInt(180+16*i,10).putShort(184+16*i,1)
        assertTrue(assertThrows(DiscProblem::class.java){ selected() }.message.orEmpty().contains("分段过多"))
        root.putLong(56,52).putInt(172,52)
        assertEquals(1200,selected().ranges.size)
    }

    @Test fun rangeReadsRejectWrongOffsetsFullDownloadsAndChangingImages() {
        val guard=DiscRanges()
        guard.verify(206,"bytes=0-0","bytes 0-0/5000000","a")
        assertEquals(5_000_000L,guard.size)
        assertThrows(DiscProblem::class.java){guard.verify(200,"bytes=6-8",null,"a")}
        assertThrows(DiscProblem::class.java){guard.verify(206,"bytes=6-8","bytes 0-2/5000000","a")}
        assertThrows(DiscProblem::class.java){guard.verify(206,"bytes=6-8","bytes 6-8/5000000","b")}
        assertThrows(DiscProblem::class.java){guard.verify(206,"bytes=6-8","bytes 6-8/5000001","a")}
        guard.verify(206,"bytes=6-8","bytes 6-8/5000000","a")
        assertTrue(Playback(singleFilm("视频.ISO","https://server.invalid/opaque","server:123")).discImage)
        assertTrue(Playback(singleFilm("电影","https://server.invalid/file.iso?q=x","direct")).discImage)
        assertFalse(Playback(singleFilm("电影","https://server.invalid/file.mp4?q=movie.iso","direct")).discImage)
    }
}
