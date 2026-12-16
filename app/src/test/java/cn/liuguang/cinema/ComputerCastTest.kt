package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ComputerCastTest {
    private val host = "http://192.168.26.9:52523"
    private val path = "/media/${"C".repeat(40)}/"
    private val code = "$host/#${"A".repeat(48)}"
    private fun command() = JSONObject().put("version",1).put("sequence",4)
        .put("path",path+"0.mp4").put("title","当前媒体").put("music",false)
        .put("position",13620L).put("seek",2).put("pause",3).put("level",4).put("volume",0).put("paused",true)
    @Test fun receiverIsBoundToOneItem() {
        val item = ComputerCast(code).playback(CastCommand(command()))
        assertEquals("ephemeral:cast",item.film.site)
        assertEquals(13620L,item.start)
        assertEquals(CastStart(true,0),item.cast)
        assertEquals(host+path+"0.mp4",item.episode.url)
        val root = item.episode.url.toHttpUrl()
        assertTrue(CastStart.allows(root,(host+path+"525.m4s").toHttpUrl()))
        for (other in listOf("https://192.168.26.9:52523","http://10.40.30.12:52523","http://192.168.26.9:52524",
            "http://user@192.168.26.9:52523","http://127.0.0.1:52523"))
            assertFalse(CastStart.allows(root,(other+path+"1.ts").toHttpUrl()))
        for (file in listOf("0.mp4?url=a","0.mp4#tag","../2.ts","1.bin","a%2f2.ts"))
            assertFalse(CastStart.allows(root,(host+path+file).toHttpUrl()))
        assertFalse(CastStart.allows(root,(host+path.replace('C','D')+"1.ts").toHttpUrl()))
    }
    @Test fun reconnectAndChangeDoNotInheritPlayback() {
        val session = ComputerCast(code)
        val first = session.playback(CastCommand(command()))
        val repeat = session.playback(CastCommand(command().put("sequence",5)))
        val changed = session.playback(CastCommand(command().put("sequence",6).put("version",2)))
        val rebound = ComputerCast(code).playback(CastCommand(command()))
        assertEquals(first.historyKey,repeat.historyKey)
        assertNotEquals(first.historyKey,changed.historyKey)
        assertNotEquals(first.historyKey,rebound.historyKey)
        assertFalse(first.film.id.contains(path))
        val target = first.episode.url.toHttpUrl()
        assertFalse(CastStart.allows(target.newBuilder().addQueryParameter("private","1").build(),target))
    }
    @Test fun rejectStaleCommandsAndForeignPaths() {
        val first = CastCommand(command())
        assertTrue(CastCommand(command().put("sequence",5).put("seek",5)).after(first))
        assertFalse(first.after(first))
        assertFalse(CastCommand(command().put("sequence",5).put("path",path+"2.mp4")).after(first))
        assertFalse(CastCommand(command().put("sequence",5).put("seek",1)).after(first))
        for (file in listOf("file:///path",host+path+"0.mp4","//host/item.m3u8",path+"0/../1.ts",path+"foo"))
            assertTrue(runCatching { CastCommand(command().put("path",file)) }.isFailure)
        for ((key,bad) in listOf("level" to 5,"position" to -1,"volume" to 101,"version" to 0))
            assertTrue(runCatching { CastCommand(command().put(key,bad)) }.isFailure)
        assertTrue(runCatching { ComputerCast(code.replace("192.168.26.9","example.org")) }.isFailure)
    }
}
