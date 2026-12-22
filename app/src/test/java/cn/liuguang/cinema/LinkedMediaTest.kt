package cn.liuguang.cinema

import cn.liuguang.cinema.data.UserProblem
import cn.liuguang.cinema.link.LinkedMedia
import org.junit.Assert.*
import org.junit.Test

class LinkedMediaTest {
    @Test fun onlyExactBoundedBytePositionsCanBeRequested() {
        val limit = LinkedMedia.LIMIT
        fun request(offset: String,size: String) = mapOf("offset" to offset,"length" to size)
        assertEquals(0L to limit,LinkedMedia.window(request("0","$limit")))
        assertEquals(LinkedMedia.MAX_SIZE - 1 to 1,LinkedMedia.window(request((LinkedMedia.MAX_SIZE-1).toString(),"1")))
        for (invalid in listOf(
            request("-1","1"), request("0","0"), request("0",(limit+1).toString()),
            request("00","1"),request("1","+2"),request(Long.MAX_VALUE.toString(),"1"),
            request((LinkedMedia.MAX_SIZE-1).toString(),"2"),request("1","1") + ("url" to "extra"),
            mapOf("offset" to "2"),mapOf("length" to "2")
        )) assertThrows(UserProblem::class.java) { LinkedMedia.window(invalid) }
    }

    @Test fun onlyRecognizedSingleFileContainersAreForwarded() {
        fun block(text: String) = text.toByteArray().copyOf(512)
        for (media in listOf("\u0000\u0000\u0000\u0018ftypisom","RIFF0123WAVE","RIFF0123AVI ","fLaC","OggS","ID3","FLV"))
            assertTrue(LinkedMedia.recognize(block(media)))
        assertTrue(LinkedMedia.recognize(ByteArray(512).also { it[0]=0x47;it[188]=0x47;it[376]=0x47 }))
        assertTrue(LinkedMedia.recognize(byteArrayOf(0x1a,0x45,0xdf.toByte(),0xa3.toByte()).copyOf(32)))
        for (data in listOf("#EXTM3U\n#EXTINF","<html>","<MPD>", "{\"url\":","RIFF0123WEBP","xxxxftyp","GiB"))
            assertFalse(LinkedMedia.recognize(block(data)))
        for (size in 0..15) assertFalse(LinkedMedia.recognize(block("ID3").copyOf(size)))
    }

    @Test fun segmentedBlocksMustMatchRequestedBytesAndCurrentVersionSize() {
        assertTrue(LinkedMedia.consistentBlock(0,10,100,100,10))
        assertTrue(LinkedMedia.consistentBlock(90,10,100,100,10))
        assertFalse("short read",LinkedMedia.consistentBlock(0,10,100,100,9))
        assertFalse("oversized read",LinkedMedia.consistentBlock(0,10,100,100,11))
        assertFalse("file shortened",LinkedMedia.consistentBlock(0,10,100,90,10))
        assertFalse("file grew",LinkedMedia.consistentBlock(0,10,100,110,10))
        assertFalse("past end",LinkedMedia.consistentBlock(95,10,100,100,10))
    }
}
