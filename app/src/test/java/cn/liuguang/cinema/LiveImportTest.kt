package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LiveImportTest {
    private val origin = "https://example.org/config/live/main.m3u"
    private fun source(text: String, peer: Boolean = false): LiveSource {
        val doc = RepositoryInput.document(text,origin)
        return CatalogCodec.repository("https://first.invalid/gateway","示例",doc,peer,origin).lives.single()
    }

    @Test fun m3uDoesNotSplitQuotedOrVisibleCommasOrLeakThePreviousGroup() {
        val text = """#EXTM3U x-tvg-url="file:///ignored, ../guide.xml"
#EXTINF:-1 tvg-id='a1' tvg-logo="./logo one.png" tvg-name="City, TV",City, TV
#EXTGRP:本地
one.m3u8
#EXTINF:-1 group-title='本地',City, TV
./alt.m3u8
#EXTINF:-1 tvg-name=备用,
../b.m3u8"""
        val listing = LiveCodec.parse("\uFEFF"+text,origin)
        assertEquals("https://example.org/config/guide.xml",listing.guide)
        assertEquals(2,listing.channels.size)
        val first = listing.channels.first()
        assertEquals("a1",first.tvgId)
        assertEquals("City, TV",first.name)
        assertEquals("本地",first.group)
        assertEquals("https://example.org/config/live/logo%20one.png",first.logo)
        assertEquals(listOf("https://example.org/config/live/one.m3u8","https://example.org/config/live/alt.m3u8"),first.urls)
        assertEquals("备用",listing.channels.last().name)
        assertNotEquals("本地",listing.channels.last().group)
    }

    @Test fun txtSupportsUngroupedFullwidthMultilineAndSignedRoutes() = runBlocking {
        val dollar = '$'
        val text = """示例，https://example.org/a.m3u8?sig=a${dollar}b#chapter
体育，#genre#
示例，./a.m3u8${dollar}高清#../b.m3u8${dollar}备用
示例,./a.m3u8
危险,http://user:pass@example.org/live
本地,file:///private/live"""
        val listing = LiveCodec.channels(source(text))
        assertEquals(2,listing.channels.size)
        assertEquals(text.lineSequence().first().substringAfter('，'),listing.channels.first().urls.single())
        val channel = listing.channels.last()
        assertEquals("体育",channel.group)
        assertEquals(listOf("https://example.org/config/live/a.m3u8","https://example.org/config/b.m3u8"),channel.urls)
        assertEquals(listOf("高清","备用"),LiveCodec.playback(channel).film.lines.map { it.name })
        assertEquals(1,LiveCodec.channels(source("电视\thttps://example.org/1")).channels.size)
    }

    @Test fun nestedChannelsResolveAgainstTheActualRepositoryAndPreserveLineNames() = runBlocking {
        val text = """{"lives":[[{"name":"电视","header":{"user-agent":"Sample/1","Cookie":"ignore","Authorization":"ignore"},
           "channels":[{"name":"新闻","channels":[{"name":"一,二","tvg-id":"abc","logo":"logo.png","urls":[
             {"name":"主线","url":"./a.m3u8"},"./a.m3u8",{"label":"备用","url":"//stream.example.org/b.m3u8"}]}]},
            {"name":"体育","list":[{"name":"一,二","urls":{"直播":"../c.m3u8"}}]}]}]]}"""
        val listing = LiveCodec.channels(source(text))
        assertEquals(listOf("新闻","体育"),listing.channels.map { it.group })
        val channel = listing.channels.first()
        assertEquals("abc",channel.tvgId)
        assertEquals("https://example.org/config/live/logo.png",channel.logo)
        assertEquals(listOf("https://example.org/config/live/a.m3u8","https://stream.example.org/b.m3u8"),channel.urls)
        assertEquals("备用",channel.lineName(1))
        assertEquals("直播",listing.channels.last().lineName(0))
        assertEquals(mapOf("User-Agent" to "Sample/1"),LiveCodec.playback(channel).headers)
        assertTrue(LiveCodec.requestHeaders(source(text,true)).isEmpty())
        assertTrue(LiveCodec.requestHeaders(source(text).copy(ua = "Bad\r\nX-Other: evil")).isEmpty())
    }

    @Test fun standaloneJsonIsNotMistakenForARepositorySubscription() = runBlocking {
        val text = """[{"name":"一","group":"新闻","url":"./live.m3u8"},{"title":"二","play_url":"https://example.org/2"}]"""
        assertEquals(2,LiveCodec.channels(source(text)).channels.size)
        assertEquals(2,LiveCodec.channels(source("""{"data":{"groups":[{"name":"新闻","channels":$text}]}}""")).channels.size)
        val doc = RepositoryInput.document("""[{"name":"仓库","url":"../child.json"}]""",origin)
        assertEquals("https://example.org/config/child.json",RepositoryInput.children(origin,doc).single().first)
    }

    @Test fun commentedRepositoriesKeepTheirOwnSyntaxWhenStringsLookLikePlaylists() {
        for (prefix in listOf("// example","/* example */")) {
            val doc = RepositoryInput.document(prefix + "\n" + """{"sites":[
                {"name":"一,https://example.org/news.m3u8","api":"https://example.org/?a=,//","type":1}
            ]}""",origin)
            assertEquals(1,doc.objects("sites").size)
            assertFalse(doc.has("lives"))
        }
    }

    @Test fun nativeStreamingSchemesAndWrappedPublicListsUseSeparateRules() {
        val text = "频道,rtsp://example.org/live#rtmp://example.org/play#rtmps://example.org/backup"
        val routes = LiveCodec.parse(text).channels.single().urls
        assertEquals(listOf("rtsp","rtmp","rtmps"),routes.map { it.substringBefore(':') })
        val wrapper = "proxy://do=live&type=txt&ext=https://example.org/list?play=a+b&sig=keep%2B"
        val list = source("""{"lives":[{"url":"$wrapper","ua":"Ignore/1"}]}""")
        assertEquals("https://example.org/list?play=a+b&sig=keep%2B",list.url)
        assertTrue(list.publicOnly && LiveCodec.requestHeaders(list).isEmpty())
        assertEquals("",LivePlaylist.legacyAddress(wrapper+"&ext=https://other.example.org"))
        assertEquals("",LivePlaylist.legacyAddress("proxy://do=live&ext=http://127.0.0.1/list"))
    }

    @Test fun untrustedInlineChannelsAndGuideStayPublicOnly() = runBlocking {
        val listing = LiveCodec.channels(LiveSource("测试","",inline = """#EXTM3U x-tvg-url="http://127.0.0.1/guide"
#EXTINF:-1 tvg-logo="http://192.168.1.10/logo",一
https://example.org/a.m3u8#http://localhost/b.m3u8
本地,rtsp://10.0.0.2/live""",fromPeer = true,ua = "NoForward"))
        val channel = listing.channels.single()
        assertEquals(listOf("https://example.org/a.m3u8"),channel.urls)
        assertTrue(channel.fromPeer && channel.logo.isEmpty() && listing.guide.isEmpty())
        val playback = LiveCodec.playback(channel)
        assertTrue(playback.publicOnly && playback.headers.isEmpty())
    }

    @Test fun rejectMediaManifestsInvalidAddressesAndUnboundedNesting() {
        for (value in listOf("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=123\nlow.m3u8",
            "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,segment\n1.ts",
            "一,rtsp://name:pw@stream.example.org/one", "一,http://a@stream.example.org/live",
            "一,content://external/b", "一,file:///secret", "一,https://example.org/video?lg_site%3Dtoken",
            """{"lives":[{"name":"合集","url":"./live.txt"}]}""",
            """{"groups":"""+"[".repeat(11)+"1"+"]".repeat(11)+"}")) {
            assertThrows(UserProblem::class.java) { LiveCodec.parse(value,origin) }
        }
    }

    @Test fun xmltvChannelDisplayNamesAndIptvEndlistAndVlcUaWorkCleanly() {
        val m3u = """#EXTM3U
#EXTINF:-1 tvg-id="" group-title="央视",CCTV-1 高清
#EXTVLCOPT:http-user-agent=CustomPlayer/2.0
https://example.org/cctv1.m3u8
#EXT-X-ENDLIST"""
        val listing = LiveCodec.parse(m3u, origin)
        assertEquals(1, listing.channels.size)
        val ch = listing.channels.single()
        assertEquals("CustomPlayer/2.0", ch.userAgent)
        assertEquals(mapOf("User-Agent" to "CustomPlayer/2.0"), LiveCodec.playback(ch).headers)

        val xml = """<tv>
<channel id="1042"><display-name>CCTV1</display-name><display-name>CCTV-1 综合</display-name></channel>
<programme channel="1042" start="20261222190000 +0800" stop="20261222193000 +0800"><title>新闻联播</title></programme>
</tv>"""
        val indexed = LiveCodec.guideIndex(xml)
        val matched = LiveCodec.programmesFor(indexed, ch)
        assertEquals(1, matched.size)
        assertEquals("新闻联播", matched.single().title)

        // Custom catchup template ${(b)yyyyMMddHHmmss}
        val withReplay = ch.copy(replay = "?start=\${(b)yyyyMMddHHmmss}&end=\${(e)yyyyMMddHHmmss}")
        val url = LiveCodec.replay(withReplay, matched.single(), matched.single().end + 60_000L)
        assertNotNull(url)
        assertTrue(url!!.contains("start=") && url.contains("end="))
    }
}
