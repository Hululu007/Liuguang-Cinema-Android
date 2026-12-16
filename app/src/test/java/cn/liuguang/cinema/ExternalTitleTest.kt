package cn.liuguang.cinema

import cn.liuguang.cinema.data.ExternalTitle
import org.junit.Assert.*
import org.junit.Test

class ExternalTitleTest {
    private val media = "content://media/external/video/media/19"
    private fun open(name: String?, path: String? = "19", mime: String? = "video/mp4") =
        ExternalTitle.playback(name, path, media, mime)

    @Test fun displayNameDoesNotChangeLocatorOrFilmIdentity() {
        val video = open("夏夜.S02E01.1080p.MP4")
        assertEquals("夏夜.S02E01.1080p",video.title)
        assertEquals(media,video.episode.url)
        assertEquals(open("改名.mp4").film.identity,video.film.identity)
        assertEquals("1917",open("1917.mp4").title)
        assertEquals("片名.第一集",open("片名.第一集").title)
        assertEquals("第一部: 序曲",open("第一部: 序曲.mp4").title)
    }

    @Test fun noOpaqueIdentifiersOrUnsafeText() {
        for (path in listOf(null,"19","video:19","8a0a.76ff-42c","private/42",".."))
            assertEquals("本地媒体",open(null, path).title)
        assertEquals("预告",open(" ","primary:Movies/预告.mp4").title)
        assertEquals("演出 片段",open("目录/演出\u202e\n片段.mkv").title)
        assertEquals("名称",open("D:\\私有\\名称.mp4").title)
        assertEquals("字".repeat(239),open("字".repeat(239)+"🎞.mp4").title)
    }

    @Test fun preserveMediaKind() {
        assertTrue(open("原声.flac",mime="audio/flac").audio)
        assertTrue(open("原声.flac",mime=null).audio)
        assertTrue(open("光盘.ISO",mime="application/octet-stream").discImage)
        assertTrue(open(null,mime="application/x-iso-image").discImage)
        assertFalse(open("带.iso.的标题.mp4").discImage)
        assertFalse(open("电影.iso",mime="audio/mp4").discImage)
    }
}
