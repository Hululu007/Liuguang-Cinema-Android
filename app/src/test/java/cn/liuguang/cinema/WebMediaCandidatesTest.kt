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

    @Test fun frameMediaRequiresSameOriginAtDeclarationNavigationAndPlayback() {
        val rules = listOf(SniffRule(hosts=listOf("media.example.org"),exclude=listOf("/skip/")))
        val page = "https://media.example.org/frame/player"
        val movie = "https://media.example.org/frame/movie.mp4"
        fun result(src: String, address: String, target: String) =
            WebSniffer.domMedia("""[[],[],0,1,[["$src","$address",["$target"]]]]""",base,rules,true)
        assertEquals(movie,result(page,page,movie))
        for (other in listOf("https://other.example.org/frame/a.mp4", "https://media.example.org:8443/a.mp4",
            "http://media.example.org/a.mp4", "https://media.example.org/skip/a.mp4",
            "https://media.example.org/a.mp4?access_token=value", "https://media.example.org/a.mp4?lg_site=value",
            "https://media.example.org/account/a.mp4", "https://media.example.org/%61uth/a.mp4",
            "http://127.0.0.1/a.mp4","data:text/html,a.mp4","file:///tmp/a.mp4")) {
            assertNull(result(other,page,movie))
            assertNull(result(page,other,movie))
            assertNull(result(page,page,other))
        }
        assertNull(WebSniffer.domMedia("""[[],[],0,5,[[],[],[],[],["$page","$page",["$movie"]]]]""",base,rules,true))
        val audio = "https://media.example.org/frame/track.m4a"
        assertEquals(audio,WebSniffer.domMedia(
            """[[],["/preload.mp4"],0,1,[["$page","$page",["$audio"]]]]""",base,rules,true))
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
