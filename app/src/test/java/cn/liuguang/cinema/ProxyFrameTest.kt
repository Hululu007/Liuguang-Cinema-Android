package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.DirectoryProxyFrame
import java.io.ByteArrayOutputStream
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProxyFrameTest {
    @Test fun splitHeaderAndLargeBinaryPayloadNeverUseTextEncoding() {
        val bytes = ByteArray(7*1024*1024+11) { (it%256).toByte() }
        val wire = ByteArrayOutputStream()
        DirectoryProxyFrame(JSONObject().put("status",206).put("type","视频"),bytes).write(wire)
        assertTrue(wire.size() < bytes.size+128)
        val raw = wire.toByteArray()
        val reader = DirectoryProxyFrame.Reader()
        for (i in 0..63) reader.append(byteArrayOf(raw[i]),1)
        var n = 64
        while (n < raw.size) {
            val end = minOf(n+16384,raw.size)
            reader.append(raw.copyOfRange(n,end),end-n)
            n = end
        }
        var seen = false
        val doc = JSONObject(reader.finish { assertArrayEquals(bytes,it); seen=true })
        assertTrue(seen)
        assertEquals(206,doc.getInt("status"))
        assertEquals("视频",doc.getString("type"))
    }
    @Test fun truncationOverflowAndCancellationAreNotPublishable() {
        fun failure(raw: String) {
            val input=raw.toByteArray()
            val reader=DirectoryProxyFrame.Reader()
            assertThrows(java.io.IOException::class.java) {
                reader.append(input,input.size)
                reader.finish { fail("should not publish partial bodies") }
            }
        }
        failure("{\"bytes\":4}\nabc")
        failure("{\"bytes\":1}\nabc")
        failure("{\"bytes\":99999999999}\n")
        failure("{\"bytes\":-1}\n")
        val error = "!directory/QUERY".toByteArray()
        val reader = DirectoryProxyFrame.Reader()
        reader.append(error,error.size)
        assertEquals("!directory/QUERY",reader.finish { fail() })
    }
}
