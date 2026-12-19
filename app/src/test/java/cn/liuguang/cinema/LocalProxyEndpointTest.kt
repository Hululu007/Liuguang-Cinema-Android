package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.LocalProxyEndpoint
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LocalProxyEndpointTest {
    private val prefix = "http://127.0.0.1:9978/proxy?do="
    private val handler = requireNotNull(LocalProxyEndpoint.fromProbe(prefix+LocalProxyEndpoint.PROBE))

    class Complete {
        companion object {
            var calls = 0
            @JvmStatic fun getProxyUrlDo(value: String): String {
                calls++
                return "http://127.0.0.1:9978/proxy?do=$value"
            }
            @JvmStatic fun proxy(params: Map<String,String>) = arrayOf<Any?>(200,"text/plain",params["do"])
        }
    }
    class BuilderOnly {
        companion object {
            @JvmStatic fun getProxyUrlDo(value: String) = "http://127.0.0.1:9978/proxy?do=$value"
        }
    }
    class WrongType {
        companion object {
            @JvmStatic fun getProxyUrlDo(value: String) = "http://localhost:9978/proxy?do=$value"
            @JvmStatic fun proxy(params: Map<String,String>) = params["do"]
        }
    }
    class External {
        companion object {
            @JvmStatic fun getProxyUrlDo(value: String) = "http://example.org:9978/proxy?do=$value"
            @JvmStatic fun proxy(params: Map<String,String>) = arrayOf(params["do"])
        }
    }
    class PortSdk {
        companion object {
            var base = "http://127.0.0.1:-1"
            var probes = 0
            @JvmStatic fun getUrl(): String { probes++; return base }
            @JvmStatic fun getPort() = -1
            @JvmStatic fun proxy(params: Map<String,String>) = arrayOf<Any?>(200,"text/plain",params["do"])
        }
    }
    class BooleanSdk {
        companion object {
            @JvmStatic fun getUrl(local: Boolean) = if (local) "http://localhost:9979/" else error("not local")
            @JvmStatic fun getPort() = 9979
            @JvmStatic fun proxy(params: Map<String,String>) = arrayOf<Any?>(200,"text/plain",params["do"])
        }
    }
    @Test fun ownBaseAndPortMustAgreeBeforeForwardingAnyRequest() {
        val type = PortSdk::class.java
        PortSdk.probes = 0
        assertNull(LocalProxyEndpoint.declaredBy(type) { false })
        assertEquals(0,PortSdk.probes)
        for (invalid in listOf("http://127.0.0.1:9978","http://127.0.0.1:-1/other","http://localhost.invalid:-1",
            "https://127.0.0.1:-1","http://127.0.0.1:-1/?extra=1","http://127.0.0.1:-1@media.example/")) {
            PortSdk.base = invalid
            assertNull(LocalProxyEndpoint.declaredBy(type) { true })
        }
        PortSdk.base = "http://127.0.0.1:-1"
        val sdk = requireNotNull(LocalProxyEndpoint.declaredBy(type) { true })
        val marker = prefix.replace("9978","-1")
        val good = "stream&url=aHR0cHM6Ly9tZWRpYS5leGFtcGxlL2E=&type=flv"
        assertEquals("proxy://do=$good",sdk.address.route(marker+good))
        assertEquals(prefix+good,sdk.address.route(prefix+good))
        assertEquals("stream",(sdk.handler.invoke(null,mapOf("do" to "stream")) as Array<*>).last())
        for (query in listOf("stream&do=other","stream&site=other","stream&url=file:///sdcard/private",
            "stream&url=aHR0cDovLzEyNy4wLjAuMS8=","stream&id=%00")) {
            assertEquals(marker+query,sdk.address.route(marker+query))
        }
        val alt = requireNotNull(LocalProxyEndpoint.declaredBy(BooleanSdk::class.java) { true })
        assertEquals("proxy://do=live&room=12",alt.address.route("http://localhost:9979/proxy?do=live&room=12"))
        assertEquals(marker+good,alt.address.route(marker+good))
    }

    class SplitEntry {
        companion object {
            @JvmStatic fun loader(): ClassLoader = error("detection cannot initialize the child")
            @JvmStatic fun proxyInvoke(params: Map<String,String>) = arrayOf<Any?>(200,"text/plain",params["do"])
        }
    }
    class Stub {
        companion object {
            @JvmStatic fun proxy(params: Map<String,String>) = arrayOf<Any?>(200,"text/plain",params["do"])
        }
    }
    class Extended {
        companion object {
            @JvmStatic fun proxy(params: Map<String,String>) = arrayOf<Any?>(200,"text/plain",params["do"])
            @JvmStatic fun getPort() = 9988
        }
    }
    @Test fun splitBuilderIsRecognizedByContractWithoutVendorNamesOrClassInitialization() {
        val entry = SplitEntry::class.java
        val facade = Stub::class.java
        val handler = requireNotNull(LocalProxyEndpoint.bootstrap(entry,facade) { true })
        assertEquals("list",(handler.invoke(null,mapOf("do" to "list")) as Array<*>).last())
        for (excluded in listOf(entry,facade)) assertNull(LocalProxyEndpoint.bootstrap(entry,facade) { it !== excluded })
        for (other in listOf(Complete::class.java,BuilderOnly::class.java,Extended::class.java,
            com.github.catvod.spider.Proxy::class.java)) {
            assertNull(LocalProxyEndpoint.bootstrap(entry,other) { true })
        }
        assertNull(LocalProxyEndpoint.bootstrap(facade,entry) { true })
    }

    @Test fun directArchiveRequiresAnOwnedPublicBuilderAndMatchingHandler() {
        Complete.calls = 0
        assertNull(LocalProxyEndpoint.declaredBy(Complete::class.java) { false })
        assertEquals(0,Complete.calls)
        for (type in listOf(BuilderOnly::class.java,WrongType::class.java,External::class.java,
            com.github.catvod.spider.Proxy::class.java)) {
            assertNull(LocalProxyEndpoint.declaredBy(type) { true })
        }
        val local = requireNotNull(LocalProxyEndpoint.declaredBy(Complete::class.java) { it == Complete::class.java })
        assertEquals(1,Complete.calls)
        assertEquals("proxy://do=player&id=42",local.address.route(prefix+"player&id=42"))
        assertEquals("player",(local.handler.invoke(null,mapOf("do" to "player")) as Array<*>).last())
    }

    @Test fun unboundPlayerUrlRequiresTheSameArchiveToOwnTheInstanceCallback() {
        open class Parent : com.github.catvod.crawler.Spider() {
            override fun proxyLocal(params: MutableMap<String,String>) = arrayOf<Any?>(200,"video/mp2t","ok")
        }
        class Concrete : Parent()
        val player = Concrete()
        val prefix = "http://127.0.0.1:-1/proxy?do="
        val trusted = "vod&url=https%3A%2F%2Fpublic.example%2Fvideo.m3u8&type=list"
        assertNull(LocalProxyEndpoint.instanceCallback(player) { it==Concrete::class.java })
        assertNull(LocalProxyEndpoint.instanceCallback(player) { it==Parent::class.java })
        assertNull(LocalProxyEndpoint.instanceCallback(object: com.github.catvod.crawler.Spider(){}) { true })
        val bounded = requireNotNull(LocalProxyEndpoint.instanceCallback(player) { true })
        assertEquals("proxy://do=$trusted",bounded.route(prefix+trusted))
        for (uri in listOf(prefix+"action&id=1",prefix+"vod&url=file:///clip",prefix+"vod&url=http://localhost/x",
            prefix+"vod&url=http://media.example/x&site=other",prefix+"vod&path=/data/media",
            prefix.replace("-1","9978")+trusted,prefix.replace("-1","0")+trusted)) {
            assertEquals(uri,bounded.route(uri))
        }
    }

    @Test fun splitSdkUsesOnlyItsOwnDispatchMarkersAndUnambiguousArguments() {
        val split = LocalProxyEndpoint.split()
        val unset = prefix.replace("9978","-1")
        val signed = "movie&url=https%3A%2F%2Fmedia.example%2Findex.m3u8%3Fsign%3Dx%252By%26v%3D3"
        for (address in listOf(prefix,unset)) {
            assertEquals("proxy://do=$signed",split.route(address+signed))
            assertEquals("proxy://do=vod&id=1&part=3",split.route(address+"vod&id=1&part=3"))
            assertEquals("#EXTM3U\nproxy://do=seg&id=1",split.playlist("#EXTM3U\n"+address+"seg&id=1"))
            for (bad in listOf("","x","&id=a","x&do=z","x&site=a","x&sit%65=a","x&url=file%3A%2Fabc",
                "x&url=http%3A%2F%2F127.0.0.1%3A8900","x&path=..%2Fprivate","x&id=%0A","x&id=a#tag",
                "x&url=http://u:p@media.example/test","x&id=%zx","x&id=1&id=2","x&next=//localhost",
                "x&path=%5C%5Cserver","x&url=javascript:bad")) {
                assertEquals(address+bad,split.route(address+bad))
            }
        }
        for (altered in listOf("0","-2","09978","9979","8080","443","12345")) {
            val other = prefix.replace("9978",altered)+signed
            assertEquals(other,split.route(other))
        }
        val remote = prefix.replace("127.0.0.1","localhost.example")+signed
        assertEquals(remote,split.route(remote))
        assertEquals(unset+signed,handler.route(unset+signed))
    }

    @Test fun encodedUrlIsValidatedAsAPublicDestinationAndRelayedUnchanged() {
        val marker = prefix.replace("9978","-1")
        val split = LocalProxyEndpoint.split()
        fun encoded(url: String) = java.util.Base64.getEncoder().encodeToString(url.toByteArray())
        val path = "https://media.example/video/index.m3u8?q=片名&sign=x%2By"
        val normal = encoded(path)
        val urlSafe = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(path.toByteArray())
        for (arg in listOf(normal,java.net.URLEncoder.encode(normal,"UTF-8"),urlSafe)) {
            val query = "stream&url=$arg&type=video"
            assertEquals("proxy://do=$query",split.route(marker+query))
        }
        for (arg in listOf(encoded("http://127.0.0.1/private"),encoded("http://user:secret@example.org/media"),
            encoded("http://[::1]/"),encoded("file:///mnt"),encoded("https://media.example/a\nB"),
            encoded("https://media.example/../file"),encoded("https://media.example/a\\b"),
            encoded("http://10.1.2.3/x"),encoded(encoded(path)),normal + "=",normal.dropLast(1) + "@","aHR0c")) {
            val actual = marker + "stream&url=$arg&type=video"
            assertEquals(actual,split.route(actual))
        }
    }

    @Test fun onlyAcceptsExactAdvertisedLocalEndpoint() {
        listOf("http://localhost.invalid:9978/proxy?do=","http://localhost:000/proxy?do=",
            "https://127.0.0.1:9978/proxy?do=","http://127.0.0.1:9978/other?do=",
            "http://localhost:65536/proxy?do=","http://user@localhost:9978/proxy?do=",
            "http://127.1:9978/proxy?do=","http://localhost:9978/proxy?x=1&do=").forEach {
            assertNull(LocalProxyEndpoint.fromProbe(it+LocalProxyEndpoint.PROBE))
        }
        assertNull(LocalProxyEndpoint.fromProbe(prefix+LocalProxyEndpoint.PROBE+"&foo=bar"))
        assertNull(LocalProxyEndpoint.fromProbe(prefix+"different"))
        val virtual = prefix.replace("9978","0")
        val endpoint = requireNotNull(LocalProxyEndpoint.fromProbe(virtual+LocalProxyEndpoint.PROBE))
        assertEquals("proxy://do=test",endpoint.route(virtual+"test"))
        assertEquals(virtual+"test",handler.route(virtual+"test"))
        val unset = prefix.replace("9978","-1")
        val signed = "playlist&url=https%3A%2F%2Fcdn.example%2Fseg.m3u8%3Fa%3D%252B%26q%3D1"
        val unbound = requireNotNull(LocalProxyEndpoint.fromProbe(unset+LocalProxyEndpoint.PROBE))
        assertEquals("proxy://do="+signed,unbound.route(unset+signed))
        assertEquals(unset+signed,handler.route(unset+signed))
        assertNull(LocalProxyEndpoint.fromProbe(prefix.replace("9978","-2")+LocalProxyEndpoint.PROBE))
        assertNull(LocalProxyEndpoint.fromProbe(prefix.replace("9978","-01")+LocalProxyEndpoint.PROBE))
        val other = prefix.replace("9978","9979")+"playlist"
        assertEquals(other,handler.route(other))
        assertEquals("proxy://do=video&id=a%26b",handler.route(prefix+"video&id=a%26b"))
    }

    @Test fun preservesLabelsHeadersAndSignedData() {
        val url = prefix+"movie&type=hd&data=%2B%26%3D"
        val remote = "https://video.example/path?next=$url"
        val obj = JSONObject().put("url",JSONArray().put("高清").put(url).put("低清").put(remote))
            .put("header",JSONObject().put("Origin",url)).put("msg",url)
        val response = JSONObject(handler.player(obj.toString()))
        assertEquals("高清",response.getJSONArray("url").getString(0))
        assertEquals("proxy://do=movie&type=hd&data=%2B%26%3D",response.getJSONArray("url").getString(1))
        assertEquals(remote,response.getJSONArray("url").getString(3))
        assertEquals(url,response.getJSONObject("header").getString("Origin"))
        assertEquals(url,response.getString("msg"))
    }

    @Test fun nestedPlaylistsAndKeysStayWithTheOriginalCatalog() {
        val raw = "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\""+prefix+"key\"\n"+prefix+"segment&n=3\nrelative.ts"
        assertEquals("#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"proxy://do=key\"\nproxy://do=segment&n=3\nrelative.ts",handler.playlist(raw))
    }
}
