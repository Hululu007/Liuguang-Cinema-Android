package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.WebSniffer
import cn.liuguang.cinema.data.SniffRule
import org.junit.Assert.*
import org.junit.Test

class WebMediaCandidatesTest {
    private val base = "https://media.example.org/play/episode"

    @Test fun ignoreMalformedExcludedAndOutOfScopeElementsAndCheckResourcePaths() {
        val rules = listOf(SniffRule(hosts=listOf("media.example.org"),exclude=listOf("/skip/")))
        val result = """[["/skip/prev.mp4","http://127.0.0.1/private.mp4",null,"/ok.m4a?a=1\u0026b=2"],[]]"""
        assertEquals("https://media.example.org/ok.m4a?a=1&b=2",WebSniffer.domMedia(result,base,rules,true))
        assertEquals("https://media.example.org/next.m3u8",
            WebSniffer.domMedia("""[[],["/skip/prev.mp4","/sound.mp3","/next.m3u8"]]""",base,rules,true))
        assertEquals("https://media.example.org/track.flac",
            WebSniffer.extractMedia("""<audio data-src="/skip/a.aac"></audio><source src="/track.flac">""",base,rules,true))
        assertNull(WebSniffer.domMedia("""[["file:///abc.mp4","javascript:foo","/a.php?x=.mp4"],["/click.wav"]]""",base,rules,true))
        assertNull(WebSniffer.domMedia("not an array",base,rules,true))
        assertNull(WebSniffer.extractMedia("""<video src="http://localhost:1234/test.m3u8"></video>""",base,rules,true))
    }

    @Test fun invalidFirstTagDoesNotHideTheNextMediaSource() {
        val html = """<video src="/watch?item=first.m3u8"><source src="stream.m3u8?part=2&amp;k=3"></video>"""
        assertEquals("https://media.example.org/play/stream.m3u8?part=2&k=3",WebSniffer.extractMedia(html,base))
        assertNull(WebSniffer.extractMedia("""<video src="/login?next=video.mp4"></video>""",base))
        assertNull(WebSniffer.extractMedia("""<div data-src="/clip.mp4"></div>""",base))
    }

    @Test fun explicitAudioAndLazyLoadingAreSupportedWithoutScanningForBackgroundSounds() {
        for (suffix in listOf("mp3","m4a","flac","ogg","aac","opus","wav")) {
            val html = """<audio preload="none" data-src="/story/part.$suffix?x=1&amp;y=2"></audio>"""
            assertEquals("https://media.example.org/story/part.$suffix?x=1&y=2",WebSniffer.extractMedia(html,base))
            assertNull(WebSniffer.extractMedia("var effect='https://static.example.org/hover.$suffix'",base))
        }
        assertEquals("https://media.example.org/movie.m3u8",
            WebSniffer.extractMedia("""<video src="blob:temporary" data-src="/movie.m3u8"></video>""",base))
    }
}
