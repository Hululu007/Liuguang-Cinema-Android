package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ShareBrowserTest {
    private fun response(url: String, text: String, cookie: String? = null) = WebResult(
        text.toByteArray(),Headers.Builder().apply { if (cookie != null) add("Set-Cookie",cookie) }.build(),url)

    @Test fun parsesExactlyOneKnownLinkWithoutSendingTheOriginalQuery() {
        val link = requireNotNull(CloudShare.parse("分享：https://pan.quark.cn/s/test_123?ref=demo 提取码：WP19"))
        assertEquals(Provider.QUARK,link.provider)
        assertEquals("WP19",link.code)
        assertEquals("https://pan.quark.cn/s/test_123",link.official)
        assertEquals("folderX",CloudShare.parse("http://aliyundrive.com/s/abc/folder/folderX?share_pwd=abcd")?.folder)
        assertEquals("1xYz",CloudShare.parse("https://yun.baidu.com/share/init?surl=xYz")?.id)
        assertEquals("abcd",CloudShare.parse("https://drive.uc.cn/s/A_-9?pwd=abcd")?.code)
        assertEquals(link.provider.label,link.toString())
        for (host in listOf("pan.quark.cn.example","user@pan.quark.cn","pan.quark.cn:8123","other.example")) {
            assertNull(CloudShare.parse("https://$host/s/abc"))
        }
        assertNull(CloudShare.parse("https://pan.baidu.com/s/1z https://drive.uc.cn/s/item"))
        assertNull(CloudShare.parse("https://pan.quark.cn/s/test%2fsecret"))
        assertNull(CloudShare.parse("https://drive.uc.cn/s/item?pwd=abc%0D%0Aother"))
        assertNull(CloudShare.parse("https://example.org/box.json"))
    }

    @Test fun tokensAreScopedAndOnlyTheChosenItemCanBeSavedOnce() = runBlocking {
        for ((target,host) in listOf("pan.quark.cn" to "drive-pc.quark.cn","drive.uc.cn" to "pc-api.uc.cn")) {
            val link = requireNotNull(CloudShare.parse("https://$target/s/fixture"))
            val account = Account(link.provider,"测试",secret = "sample=local")
            var copies = 0
            val client = ShareBrowser(link,account) { raw,headers,body ->
                val url = raw.toHttpUrl()
                assertEquals(host,url.host)
                assertTrue(url.isHttps)
                val path = url.encodedPath
                if (path.endsWith("/token") || path.endsWith("/detail")) assertNull(headers["Cookie"])
                else assertEquals(account.secret,headers["Cookie"])
                val data = when {
                    path.endsWith("/token") -> """{"data":{"stoken":"sample+token"}}"""
                    path.endsWith("/detail") -> {
                        assertEquals("sample+token",url.queryParameter("stoken"))
                        if (url.queryParameter("pdir_fid") == "0")
                            """{"data":{"list":[{"fid":"directory","file_name":"第一季","dir":true}]}}"""
                        else """{"data":{"list":[{"fid":"first","file_name":"第一集.mkv","share_fid_token":"file"}]}}"""
                    }
                    path.endsWith("/sort") -> """{"data":{"list":[{"fid":"personal","file_name":"流光影院","dir":true}]}}"""
                    path.endsWith("/save") -> {
                        copies++
                        val posted = JSONObject(Buffer().also { body!!.writeTo(it) }.readUtf8())
                        assertEquals("personal",posted.getString("to_pdir_fid"))
                        assertEquals("directory",posted.getString("pdir_fid"))
                        assertEquals("first",posted.getJSONArray("fid_list").getString(0))
                        """{"data":{"save_as":{"save_as_top_fids":["saved_id"]}}}"""
                    }
                    else -> throw AssertionError(path)
                }
                response(raw,data)
            }
            client.connect("code")
            val root = client.list().items.single()
            val entry = client.list(root).items.single()
            assertEquals(0,copies)
            assertTrue(runCatching { client.save(SharedItem(entry.file)) }.isFailure)
            assertTrue(runCatching { client.save(root) }.isFailure)
            assertEquals("saved_id",client.save(entry).id)
            assertEquals("saved_id",client.save(entry).id)
            assertEquals(1,copies)
        }
    }

    @Test fun accountAndDirectoryAreSeparatedOnAli() = runBlocking {
        val link = requireNotNull(CloudShare.parse("https://www.alipan.com/s/fixture/folder/album"))
        val client = ShareBrowser(link,Account(link.provider,"测试",secret="local")) { raw,headers,body ->
            assertEquals("api.alipan.com",raw.toHttpUrl().host)
            assertFalse(headers.containsKey("Authorization"))
            if (raw.endsWith("get_share_token")) response(raw,"""{"share_token":"t"}""")
            else {
                assertEquals("t",headers["x-share-token"])
                assertEquals("album",JSONObject(Buffer().also { body!!.writeTo(it) }.readUtf8()).getString("parent_file_id"))
                response(raw,"""{"items":[{"file_id":"one","name":"短片.mp4","type":"file"}],"next_marker":"next"}""")
            }
        }
        client.connect("")
        assertEquals("next",client.list().next)
    }

    @Test fun baiduDoesNotReuseShareCookiesOrFollowRedirectsWithAccountHeaders() = runBlocking {
        val share = requireNotNull(CloudShare.parse("https://pan.baidu.com/s/1abc"))
        val account = Account(Provider.BAIDU,"测试",secret="BDCLND=old; local=fixture")
        for ((target,expected) in listOf("/wap/init?surl=abc" to "提取码",
                "/share/init?surl=abc" to "提取码","https://other.example/share/init" to "跳转")) {
            var calls = 0
            val client = ShareBrowser(share,account) { raw,headers,_ ->
                calls++
                assertEquals("pan.baidu.com",headers["User-Agent"])
                assertEquals("local=fixture",headers["Cookie"])
                WebResult(byteArrayOf(),Headers.Builder().add("Location",target).build(),raw,302)
            }
            val error = runCatching { client.connect("") }.exceptionOrNull()
            assertTrue(error is UserProblem && error.message.orEmpty().contains(expected))
            assertEquals(1,calls)
        }
    }

    @Test fun ownerIsExplicitAndWrongPasscodeCannotOpenBaidu() = runBlocking {
        val link = requireNotNull(CloudShare.parse("https://pan.baidu.com/s/1abc"))
        val account = Account(Provider.BAIDU,"测试",secret = "local=fixture")
        val client = ShareBrowser(link,account) { raw,headers,_ ->
            val url = raw.toHttpUrl()
            when (url.encodedPath) {
                "/share/verify" -> response(raw,"""{"errno":0}""","BDCLND=share; Path=/; Secure")
                "/s/1abc" -> response(raw,"""{"uk":100,"share_uk":200,"shareid":300,"bdstoken":"test"}""")
                "/share/list" -> {
                    assertEquals("200",url.queryParameter("uk"))
                    assertEquals("300",url.queryParameter("shareid"))
                    assertEquals("1",url.queryParameter("root"))
                    assertNull(url.queryParameter("dir"))
                    assertEquals("local=fixture; BDCLND=share",headers["Cookie"])
                    response(raw,"""{"errno":0,"list":[{"fs_id":55,"server_filename":"测试.mp4"}]}""")
                }
                else -> throw AssertionError()
            }
        }
        client.connect("demo")
        assertEquals("55",client.list().items.single().file.id)
        val rejected = ShareBrowser(link,account) { raw,_,_ -> response(raw,"""{"errno":-9}""") }
        assertTrue(runCatching { rejected.connect("bad") }.exceptionOrNull() is UserProblem)
    }

    @Test fun replacedAccountCannotCreateFoldersOrSubmitWithPreviousSession() = runBlocking {
        val link = requireNotNull(CloudShare.parse("https://drive.uc.cn/s/fixture"))
        var active = true
        var requests = 0
        val client = ShareBrowser(link,Account(link.provider,"测试",secret="fixture"), current={ active }) { url,_,_ ->
            requests++
            when (url.toHttpUrl().pathSegments.last()) {
                "token" -> response(url,"""{"data":{"stoken":"sample"}}""")
                "detail" -> response(url,"""{"data":{"list":[{"fid":"first","file_name":"一.mkv","share_fid_token":"f"}]}}""")
                "sort" -> {
                    active = false
                    response(url,"""{"data":{"list":[]}}""")
                }
                else -> throw AssertionError()
            }
        }
        client.connect("")
        val item = client.list().items.single()
        assertTrue(runCatching { client.save(item) }.exceptionOrNull() is UserProblem)
        assertFalse(client.pending(item))
        assertTrue(runCatching { client.list() }.exceptionOrNull() is UserProblem)
        assertEquals(3,requests)
    }

    @Test fun lookupFailureDoesNotPretendThatATransferWasSent() = runBlocking {
        val link = requireNotNull(CloudShare.parse("https://pan.quark.cn/s/fixture"))
        var reads = 0
        var saves = 0
        val client = ShareBrowser(link,Account(link.provider,"测试",secret="fixture")) { url,_,_ ->
            when (url.toHttpUrl().pathSegments.last()) {
                "token" -> response(url,"""{"data":{"stoken":"sample"}}""")
                "detail" -> response(url,"""{"data":{"list":[{"fid":"first","file_name":"一.mkv","share_fid_token":"f"}]}}""")
                "sort" -> {
                    if (reads++ == 0) throw java.io.IOException()
                    response(url,"""{"data":{"list":[{"fid":"folder","file_name":"流光影院","dir":true}]}}""")
                }
                "save" -> { saves++; response(url,"""{"data":{"save_as":{"save_as_top_fids":["ok"]}}}""") }
                else -> throw AssertionError()
            }
        }
        client.connect("")
        val item = client.list().items.single()
        assertTrue(runCatching { client.save(item) }.exceptionOrNull() is java.io.IOException)
        assertFalse(client.pending(item))
        assertEquals("ok",client.save(item).id)
        assertEquals(1,saves)
    }

    @Test fun cancelledTransferIsNotResubmitted() = runBlocking {
        val link = requireNotNull(CloudShare.parse("https://drive.uc.cn/s/fixture"))
        var saves = 0
        val client = ShareBrowser(link,Account(Provider.UC,"测试",secret = "fixture")) { raw,_,_ ->
            when (raw.toHttpUrl().pathSegments.last()) {
                "token" -> response(raw,"""{"data":{"stoken":"sample"}}""")
                "detail" -> response(raw,"""{"data":{"list":[{"fid":"first","file_name":"第一集.mkv","share_fid_token":"f"}]}}""")
                "sort" -> response(raw,"""{"data":{"list":[{"fid":"personal","file_name":"流光影院","dir":true}]}}""")
                "save" -> { saves++; throw CancellationException() }
                else -> throw AssertionError()
            }
        }
        client.connect("")
        val item = client.list().items.single()
        assertTrue(runCatching { client.save(item) }.exceptionOrNull() is CancellationException)
        assertTrue(client.pending(item))
        assertTrue(runCatching { client.save(item) }.exceptionOrNull() is UserProblem)
        assertEquals(1,saves)
    }
}
