package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.util.Base64
import java.util.zip.GZIPOutputStream
import okhttp3.HttpUrl.Companion.toHttpUrl

class RepositoryInputTest {
    @Test fun batchOnlyAcceptsWholeLinksAndPreservesUserOrder() {
        val one="https://例子.测试/链接"
        val two="http://天幕.测试:25678/config.json"
        assertEquals(listOf(one,two),RepositoryInput.addresses(" \uFEFF$one\r\n\n$two\n$one\u200B"))
        for (text in listOf("推荐 $two", "$one\n$two#失 效", "$one\n#EXTM3U",
                """{"url":"$one"}""", "$one\ncontent://video", "$one\nhttp://guest@例子.测试/"))
            assertTrue(RepositoryInput.addresses(text).isEmpty())
        assertEquals(50, RepositoryInput.ADDRESS_LIMIT)
        assertEquals(16 * 1024 * 1024, RepositoryInput.LIMIT)
        val many=(1..(RepositoryInput.ADDRESS_LIMIT+1)).joinToString("\n") { "https://example.org/$it" }
        assertEquals(RepositoryInput.ADDRESS_LIMIT+1,RepositoryInput.addresses(many).size)
    }

    @Test fun preferDirectForFirstOpenButKeepExplicitSelection() {
        val source="https://example.org/config"
        val first=Site(source,"none","占位",3,"unknown")
        val extension=Site(source,"review","待核对",3,"csp_Fixture")
        val online=Site(source,"direct","目录",1,"https://example.org/list")
        fun result(vararg sites: Site) = ImportResult(listOf(Repository(source,"例",JSONObject(),sites.toList(),emptyList())),0)
        assertEquals(online,result(first,extension,online).preferred(null))
        assertEquals(extension,result(first,extension,online).preferred(extension.copy(name="此前选择")))
        assertEquals(extension,result(first,extension).preferred(null))
        assertNull(result().preferred(online))
    }

    @Test fun syncedMediaKeepsItsScopeAcrossBookmarksAndReplay() {
        val linked = Film("public","42","星光",picture = "https://example.org/a.jpg",publicOnly = true)
        val saved = CatalogCodec.film(linked.bookmark(),linked.site)
        assertTrue(saved!!.publicOnly)
        assertFalse(CatalogCodec.film(linked.copy(publicOnly = false).bookmark(),linked.site)!!.publicOnly)
        val channel = Channel("组","测试",listOf("https://example.org/video.m3u8"),
            replay = "?utc={utc}&end={utcend}",fromPeer = true)
        val show = Programme("test","节目",1000L,2000L)
        assertTrue(LiveCodec.playback(channel).publicOnly)
        assertTrue(LiveCodec.playback(channel).film.publicOnly)
        assertEquals("https://example.org/video.m3u8?utc=1&end=2",LiveCodec.replay(channel,show,3000L))
        for (url in listOf("https://127.0.0.1/","http://192.168.0.10/","http://[::1]/","http://nas.local/")) {
            assertNull(LiveCodec.replay(channel.copy(replay = url + "{utc}"),show,3000L))
            assertFalse(Net.isPublicWeb(url))
        }
        assertEquals("http://192.168.0.10/1",
            LiveCodec.replay(channel.copy(replay = "http://192.168.0.10/{utc}",fromPeer = false),show,3000L))
    }
    private val origin = "https://example.org/movie/config.json"
    private fun repository(input: String) = CatalogCodec.repository(origin,"QA", RepositoryInput.document(input,origin))

    @Test fun exactAddressAndQuotedContent() {
        val repo = repository("""
            // comment
            { "name":"QA", /* multi
             line */ "sites": [
             {"api":"https://example.org/a?string=/*hello*/&x=,//", "type":1,
                "name":"灯塔, \"电影\" //", "categories":["电影","音乐",],}, // note
            ], "msg":"ok",}
        """)
        val site = repo.sites.single()
        assertEquals("灯塔, \"电影\" //",site.name)
        assertEquals("https://example.org/a?string=/*hello*/&x=,//",site.directApi)
        assertEquals(listOf("电影","音乐"),site.categories)
        listOf("[".repeat(60) + "]".repeat(60), "{ /* unterminated", "javascript:bad()","{ \"test\":\"").forEach {
            assertThrows(UserProblem::class.java) { RepositoryInput.document(it,origin) }
        }
    }

    private fun gzip(input: ByteArray): ByteArray = ByteArrayOutputStream().also { out ->
        GZIPOutputStream(out).use { it.write(input) }
    }.toByteArray()

    @Test fun encodingAndSizeGuards() {
        val raw = """[{"key":"site","name":"流光影院","api":"./api","type":1}]"""
        val utf16 = byteArrayOf(-1,-2) + raw.toByteArray(Charsets.UTF_16LE)
        val gbk = raw.toByteArray(Charset.forName("GB18030"))
        val zipped = gzip(gbk)
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(zipped)
        for (data in listOf(RepositoryInput.text(utf16),RepositoryInput.text(gbk),RepositoryInput.text(zipped),
            "base64://$encoded","prefix**$encoded")) {
            val site = repository(data).sites.single()
            assertEquals("流光影院",site.name)
            assertEquals("https://example.org/movie/api",site.directApi)
        }
        assertThrows(UserProblem::class.java) { RepositoryInput.text(gzip(ByteArray(4096)),limit = 96) }
    }

    @Test fun internationalHostIsAnAddressAndNeverUserInfo() {
        val original = "http://示例.测试:8800/节目/列表"
        assertTrue(original.web())
        assertTrue(absolute(original,"../电影").startsWith("http://xn--"))
        assertTrue(absolute(original,"../电影").web())
        assertTrue(absolute(origin,original).web())
        assertFalse(Net.isPublicWeb(original))
        for (address in listOf("http://user@示例.测试/","http://@示例.测试/","http://地址.测试:80000/",
                "https://地址.测试/\n","https://地址.测试\\@example.org","http:///示例.测试","file://示例.测试/"))
            assertFalse(address,address.web())
    }

    @Test fun binaryPrefixesAndEmbeddedConfigFields() {
        val sample = """{"sites":[{"key":"a","name":"示例","api":"./api","type":1}]}"""
        val key = "fixture"
        fun hex(data: ByteArray) = data.joinToString("") { "%02x".format(it.toInt() and 255) }
        fun envelope(iv: String, binary: Boolean): String {
            val header = "$#$key#$"
            val cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(javax.crypto.Cipher.ENCRYPT_MODE,
                javax.crypto.spec.SecretKeySpec(key.padEnd(16,'0').toByteArray(),"AES"),
                javax.crypto.spec.IvParameterSpec(iv.padEnd(16,'0').toByteArray()))
            val body = hex(cipher.doFinal(sample.toByteArray()))
            return if (binary) hex(header.toByteArray()) + body + hex(iv.toByteArray()) else header+body+iv
        }
        val encoded = Base64.getEncoder().encodeToString(sample.toByteArray())
        val jpeg = byteArrayOf(-1,-40,1,42,42,3,-1,-39)
        for (data in listOf(envelope("1234567890123",false),envelope("example-test1",true).chunked(18).joinToString("\n"),
            RepositoryTransport.content(jpeg+sample.toByteArray()),RepositoryTransport.content(jpeg+"any**$encoded".toByteArray()),
            "unused**other**$encoded")) assertEquals("示例",repository(data).sites.single().name)
        for (bad in listOf(envelope("example-test1",true).dropLast(1), "2423zz2324"+"0".repeat(58),
            envelope("1234567890123",false).replaceRange(13,14,"?")))
            assertThrows(UserProblem::class.java) { repository(bad) }
    }

    @Test fun childrenAndPlaylists() {
        val root = RepositoryInput.document("""{"storeHouse":[{"sourceName":"甲","sourceUrl":"./a.json"}],
            "仓库":[{"名称":"乙","地址":"../b.json"},"./a.json","javascript:bad()"]}""",origin)
        assertEquals(listOf("https://example.org/movie/a.json" to "甲","https://example.org/b.json" to "乙"),RepositoryInput.children(origin,root))
        val direct = repository("#EXTM3U\n#EXTINF:-1,电影\n./a.m3u8")
        val channel = LiveCodec.parse(direct.lives.single().inline,origin).channels.single()
        assertEquals("https://example.org/movie/a.m3u8",channel.urls.single())
        val legacy = Base64.getEncoder().encodeToString("https://example.org/live.txt".toByteArray())
        assertEquals("https://example.org/live.txt",repository("""{"lives":[{"channels":[{"urls":["proxy://do=live&type=txt&ext=$legacy"]}]}]}""").lives.single().url)
        assertTrue(repository("""{"lives":[{"url":"proxy://do=live&type=txt&ext=http://127.0.0.1/list"}]}""").lives.isEmpty())
    }
    @Test fun structuredAndT4() {
        val site = repository("""{"sites":[{"key":"t4","api":"csp_T4","ext":{"url":"./service?keep=1"}}]}""").sites.single()
        val request = Catalog.buildUrl(site,CatalogRequest("category","A&B",2,mapOf("year" to "2026"))).toHttpUrl()
        assertEquals("A&B",request.queryParameter("t"))
        assertNull(request.queryParameter("extend"))
        assertEquals("1",request.queryParameter("keep"))
        assertEquals("2026", JSONObject(String(Base64.getDecoder().decode(request.queryParameter("ext")))).getString("year"))
        val movie = CatalogCodec.parse("""{"data":{"list":[{"id":1,"name":"一","vod_play_list":[{"from":"原画",
            "urls":[{"name":"正片","url":"../clip.mp4"}]},{"from":"备选","urls":[{"name":"正片","url":"opaque&+"}]}]}]}}""",site.hash,base=origin).films.single()
        assertEquals("https://example.org/clip.mp4",movie.lines[0].episodes.single().url)
        assertEquals("opaque&+",movie.lines[1].episodes.single().url)
        assertFalse(movie.wire(true).toString().contains("opaque"))
        val endpoint = EpisodeAddress.endpoint(site,"备选","opaque&+").toHttpUrl()
        assertEquals("opaque&+",endpoint.queryParameter("play"))
        assertEquals("备选",endpoint.queryParameter("flag"))
        assertNull(endpoint.queryParameter("extend"))
        val play = Playback(movie,1)
        val resolved = EpisodeAddress.result(site,play,origin,
            """{"url":"./clip.mp4","header":{"Cookie":"secret","Authorization":"secret","User-Agent":"test"}}""")
        assertEquals(mapOf("Cookie" to "secret", "Authorization" to "secret", "User-Agent" to "test"),resolved.headers)
        assertEquals("https://example.org/movie/clip.mp4",resolved.episode.url)
        assertEquals("https://example.org/clip.mp4",resolved.selectEpisode(0,0).episode.url)
        for (unsafe in listOf("""{"parse":1,"url":"/clip.mp4"}""","""{"url":"http://127.0.0.1/clip.mp4"}""",
                """{"jx":1,"url":"https://example.org/clip.mp4"}""","""{"url":"file:///clip.mp4"}""","<html></html>")) {
            assertThrows(UserProblem::class.java) { EpisodeAddress.result(site.copy(fromPeer=true),play,origin,unsafe) }
        }
    }
}
