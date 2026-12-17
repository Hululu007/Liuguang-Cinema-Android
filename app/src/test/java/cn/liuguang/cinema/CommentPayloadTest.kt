package cn.liuguang.cinema

import cn.liuguang.cinema.player.CommentPayload
import cn.liuguang.cinema.data.UserProblem
import java.io.ByteArrayOutputStream
import java.util.zip.*
import org.junit.Assert.*
import org.junit.Test

class CommentPayloadTest {
    private val xml="""<i><d p="3,5,25,123,0,0,0">流光</d></i>"""
    private fun pack(raw: Boolean, text: String=xml): ByteArray {
        val deflater=Deflater(6,raw)
        val out=ByteArrayOutputStream()
        try { DeflaterOutputStream(out,deflater).use { it.write(text.toByteArray()) } }
        finally { deflater.end() }
        return out.toByteArray()
    }
    @Test fun decodesKnownEnvelopeTypesWithoutGuessingWithJson() {
        val out=ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(xml.toByteArray()) }
        for (data in listOf(pack(false),pack(true),out.toByteArray(),xml.toByteArray(),("\uFEFF"+xml).toByteArray()))
            assertEquals(xml,CommentPayload.decode(data))
        assertEquals("[]",CommentPayload.decode("[]".toByteArray()))
    }
    @Test fun rejectsDamagedAndOversizeDocuments() {
        assertThrows(UserProblem::class.java) { CommentPayload.decode(byteArrayOf(0,2,3)) }
        val bytes=pack(true, "<i>"+"好".repeat(8000)+"</i>")
        assertTrue(bytes.size<1024)
        assertThrows(UserProblem::class.java) { CommentPayload.decode(bytes,1024) }
    }
}
