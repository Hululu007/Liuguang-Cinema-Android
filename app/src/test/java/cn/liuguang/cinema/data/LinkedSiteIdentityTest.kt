package cn.liuguang.cinema.data

import cn.liuguang.cinema.link.HISTORY
import cn.liuguang.cinema.link.SyncRow
import org.junit.Assert.*
import org.junit.Test

class LinkedSiteIdentityTest {
    private val site = Site("https://例子.公司","one","目录",3,"https://EXAMPLE.org:443/搜索?页=1#详情")
    private val desktop = site.copy(source="https://例子.公司/",
        api="https://example.org/%E6%90%9C%E7%B4%A2?%E9%A1%B5=1#%E8%AF%A6%E6%83%85")

    @Test fun onlyWireIdentityChanges() {
        val hash = site.hash
        val index = LinkedSiteIndex(listOf(site))
        assertNotEquals(desktop.hash,hash)
        assertEquals(desktop.hash,site.linkHash)
        assertEquals(hash,site.hash)
        assertEquals(site.digest(site.source),site.hash)
        assertEquals(desktop.hash,index.outgoing(hash))
        assertSame(site,index.incoming(desktop.hash))
        assertSame(site,index.incoming(hash))
        assertSame(site,index.announce(listOf(site))[desktop.hash])
        assertTrue(index.announce(listOf(desktop)).isEmpty())
        val incoming = SyncRow(HISTORY,"ac",9,desktop.hash,"影片")
        val remote = index.incoming(incoming.site)!!
        assertEquals(SyncRow(HISTORY,"ac",9,hash,"影片").filmId,incoming.copy(site=remote.hash).filmId)
        assertNotEquals(incoming.filmId,incoming.copy(site=remote.hash).filmId)
    }

    @Test fun collisionsNeverSelectAnAuthorizedSubset() {
        val index = LinkedSiteIndex(listOf(site,desktop))
        assertTrue(index.announce(listOf(site)).isEmpty())
        assertTrue(index.announce(listOf(desktop)).isEmpty())
        assertNull(index.incoming(desktop.hash))
        assertNull(index.outgoing(site.hash))
        assertNull(index.outgoing(desktop.hash))
        assertSame(site,index.incoming(site.hash))
        val copy = site.copy(name="另一行")
        val identical = LinkedSiteIndex(listOf(site,copy))
        assertSame(site,identical.announce(listOf(site,copy))[desktop.hash])
        assertTrue(identical.announce(listOf(copy)).isEmpty())
    }

    @Test fun idnArchiveSpellingKeepsBothGrantAndIntegritySuffix() {
        val archive = "https://例子.公司/组件.jar;md5;kept"
        val doc = org.json.JSONObject().put("spider",archive).put("sites",
            org.json.JSONArray().put(org.json.JSONObject().put("api","csp_Check").put("key","sample")))
        val local = CatalogCodec.repository("https://example.org/sub","test",doc).sites.single()
        val remote = local.copy(jar="https://例子.公司/%E7%BB%84%E4%BB%B6.jar;md5;kept",declaredJarAddress="")
        assertTrue(local.jar.contains("xn--"))
        assertNotEquals(local.hash,remote.hash)
        assertEquals(remote.hash,local.linkHash)
        assertNotEquals(remote.hash,local.copy(jar=local.jar.replace("kept","replaced")).linkHash)
        val other = local.copy(jar="https://example.org/new.jar")
        assertEquals(other.hash,other.linkHash)
        val punycode = local.copy(declaredJarAddress="")
        assertEquals(punycode.hash,punycode.linkHash)
    }

    @Test fun escapedVerticalBarsDoNotChangeRawRequestOrOpaqueReferences() {
        val malformed = "https://EXAMPLE.org/path?a=字|b%2F%20c"
        assertEquals("https://example.org/path?a=%E5%AD%97%7Cb%2F%20c",linkAddress(malformed))
        for (bad in listOf("https://a|b.com/?a=1","https://x/a\nb","https://x/a\\b",
                "csp_Lookup?handler=one|two","https://user@EXAMPLE.org/?a=1|2")) assertEquals(bad,linkAddress(bad))
    }

    @Test fun queryPathAndPayloadStayBound() {
        val variants = listOf(site,site.copy(source="http://例子.公司"),site.copy(source="https://例子.公司:80"),
            site.copy(api=site.api+"2"),site.copy(type=0),site.copy(header="h"),site.copy(key="other"),
            site.copy(jar="jar"),site.copy(playUrl="host"),site.copy(ext="x"))
        assertEquals(variants.size,LinkedSiteIndex(variants).announce(variants).size)
        assertEquals("http://example.org/?a=1&b=%2f#f",linkAddress("HTTP://Example.org:80?a=1&b=%2f#f"))
        assertEquals("https://例子.公司:8433/%E7%AB%99%2F",linkAddress("https://例子.公司:8433/站%2F"))
        assertEquals("https://[::1]/",linkAddress("https://[::1]:443"))
        for (text in listOf("csp_ABC","file:/test","http://user@EXAMPLE.org","https://example.org/a%2Fb",
                "http://HOST:99999","https://X Y","https://X\\Y","link://Fake","https://a/CoDe?b=2&a=1"))
            assertEquals(text,linkAddress(text))
    }
}
