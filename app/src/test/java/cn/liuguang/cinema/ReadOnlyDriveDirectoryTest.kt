package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Request and response contracts only. No credentials, live traffic or playback. */
class ReadOnlyDriveDirectoryTest {
    @Test fun aliDirectoryNeverRefreshesAndOnlyUsesTheSelectedApi() = runBlocking {
        val web = Account(Provider.ALI,"",userId="drive",refreshToken="expired-test",expiresAt=1)
        val open = web.copy(refreshToken="",expiresAt=0)
        for (account in listOf(web,open)) {
            val root = if (account === web) "https://api.alipan.com/adrive/v3/file/"
                else "https://openapi.alipan.com/adrive/v1.0/openFile/"
            val result = Servers.driveFolder(account,path="parent",marker="page") { url,payload ->
                assertEquals(root+"list",url)
                val json = requireNotNull(payload)
                assertEquals("drive",json.getString("drive_id"))
                assertEquals("parent",json.getString("parent_file_id"))
                assertEquals("page",json.getString("marker"))
                assertFalse(json.has("query"))
                assertFalse(json.toString().contains("expired-test"))
                JSONObject("""{"items":[{"file_id":"id","name":"sample.mp4","type":"file","size":1920}],"next_marker":"next"}""")
            }
            assertEquals("next",result.next)
            assertEquals(RemoteFile("id","sample.mp4",size=1920),result.items.single())
            val search = Servers.driveFolder(account,term="sample") { url,payload ->
                assertEquals(root+"search",url)
                assertEquals("name match \"sample\"",requireNotNull(payload).getString("query"))
                assertFalse(payload.has("parent_file_id"))
                JSONObject("""{"items":[]}""")
            }
            assertTrue(search.items.isEmpty())
        }
    }

    @Test fun cloudDirectoryReadsOnlyOnePageAndRejectsProviderDenials() = runBlocking {
        val hosts = mapOf(Provider.BAIDU to "pan.baidu.com",Provider.UC to "pc-api.uc.cn",
            Provider.QUARK to "drive-pc.quark.cn")
        for ((provider,host) in hosts) {
            val account = Account(provider,"",secret="local-test")
            var calls = 0
            val file = Servers.driveFolder(account,term="sample",marker="2") { url,body ->
                calls++
                assertNull(body)
                val address = url.toHttpUrl()
                assertTrue(address.isHttps)
                assertEquals(host,address.host)
                assertFalse(url.contains("local-test"))
                if (provider == Provider.BAIDU) {
                    assertEquals("/api/search",address.encodedPath)
                    assertEquals("sample",address.queryParameter("key"))
                    assertEquals("2",address.queryParameter("page"))
                    JSONObject("""{"errno":0,"list":[{"fs_id":1234,"server_filename":"sample.mp4","size":512}]}""")
                } else {
                    assertEquals("/1/clouddrive/file/search",address.encodedPath)
                    assertEquals("sample",address.queryParameter("q"))
                    assertEquals("2",address.queryParameter("_page"))
                    JSONObject("""{"code":0,"data":{"list":[{"fid":"1234","file_name":"sample.mp4","size":512}]}}""")
                }
            }
            assertEquals(1,calls)
            assertEquals(RemoteFile("1234","sample.mp4",size=512),file.items.single())
            val denied = runCatching {
                Servers.driveFolder(account) { _,_ ->
                    JSONObject("""{"errno":-1,"code":401,"list":[],"data":{"list":[]}}""")
                }
            }
            assertTrue(denied.exceptionOrNull() is UserProblem)
        }
    }
}
