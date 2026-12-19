package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class CloudEpisodeTest {
    private val fid = "2".repeat(32)
    private val parent = "3".repeat(32)
    private val public = "abcde1234567"
    private val token = "fixture_".repeat(5) + "abcd"
    private fun columns(separator: String, trailer: String) =
        listOf(fid,"b".repeat(32),public,token,trailer).joinToString(separator)
    private fun json(raw: String) = Base64.getEncoder().encodeToString(raw.toByteArray())

    @Test fun bothLayoutsIgnoreGuestSessionAndFileToken() {
        for (provider in listOf(Provider.UC,Provider.QUARK)) {
            val episode = requireNotNull(CloudEpisode.parse(columns("++",parent),provider))
            assertEquals(provider.web+"s/"+public,episode.link.official)
            assertEquals(parent,episode.parent)
            assertEquals(fid,episode.fileId)
            assertEquals("",episode.link.code)
            assertEquals(provider.label,episode.toString())
            val titled = requireNotNull(CloudEpisode.parse(columns("~~","第一集.mkv"),provider))
            assertEquals("",titled.parent)
            assertEquals(fid,titled.fileId)
        }
        assertNull(CloudEpisode.parse(columns("++",parent),null))
        assertNull(CloudEpisode.parse(columns("++","bad"),Provider.QUARK))
        assertNull(CloudEpisode.parse(columns("++",parent),Provider.ALI))
        assertNull(CloudEpisode.parse(columns("++",parent),Provider.DAV))
    }

    @Test fun wrappedOrPlainOfficialFilesPreserveOnlyOneShareAndItsPasscode() {
        val row = """{"share_url":"https://pan.baidu.com/s/1test?ref=unused","shareid":987,"fid":"12345678901234567","surl":"test","size":21,"pwd":"A23B","headers":{"Cookie":"never"}}"""
        for (input in listOf(row,json(row),"baidu@"+json(row))) {
            val e = requireNotNull(CloudEpisode.parse(input,Provider.BAIDU))
            assertEquals("12345678901234567",e.fileId)
            assertEquals("https://pan.baidu.com/s/1test",e.link.official)
            assertEquals("A23B",e.link.code)
            assertTrue(e.matches(SharedItem(RemoteFile(e.fileId,"1.flac",false,21))))
            assertFalse(e.matches(SharedItem(RemoteFile(e.fileId,"1.flac",false,20))))
            assertFalse(e.matches(SharedItem(RemoteFile("5","1.flac",false,21))))
            assertFalse(e.matches(SharedItem(RemoteFile(e.fileId,"1.flac",true,21))))
        }
        assertNull(CloudEpisode.parse(row,Provider.UC))
        assertNull(CloudEpisode.parse(row.replace("1test","1other"),Provider.BAIDU))
        assertNull(CloudEpisode.parse(row.replace("ref=unused","pwd=AA"),Provider.BAIDU))
        assertNull(CloudEpisode.parse(row.replace("pan.baidu.com","pan.baidu.com.invalid"),Provider.BAIDU))
        assertNull(CloudEpisode.parse(row.replace("987","987,\"fs_id\":51"),Provider.BAIDU))
    }

    @Test fun malformedInputsAndUnrelatedIdentifiersDoNotBecomeShares() {
        for (raw in listOf("https://pan.quark.cn/s/123", "abc123".repeat(1500), "{}".repeat(10),
            """{"fid":"other","sId":"../share"}""", """{"fid":"x","url":"https://pan.quark.cn/s/abc"}""",
            """{"fid":"x","sId":"abc","pwd_id":"other"}""", """{"fid":"x","sId":"abc","pwd":["other"]}""",
            """{"a":"quark","b":"opaque","c":1234}""","[".repeat(3000)+"{}"+"]".repeat(3000),
            """{"fid":"x","sId":"abc"}{}""","{".repeat(8192), "eybad")) {
            assertNull(CloudEpisode.parse(raw,Provider.QUARK))
        }
        assertNull(CloudEpisode.parse("""{"file_id":"x","drive_id":"y","parent_file_id":"a"}""",Provider.ALI))
        val ali = requireNotNull(CloudEpisode.parse("""{"file_id":"x","sId":"a","parent_file_id":"dir"}""",Provider.ALI))
        assertEquals("https://www.alipan.com/s/a",ali.link.official)
        assertEquals("dir",ali.parent)
    }

    @Test fun abbreviatedFlagsRespectServiceSpecificFieldsAndConflicts() {
        val row = JSONObject().put("sId",public).put("fid",fid).put("pdir_fid",parent)
        assertNull(CloudEpisode.parse(row.toString(),null))
        assertEquals(Provider.QUARK,CloudEpisode.parse(row.put("flag","夸父盘").toString(),null)?.link?.provider)
        assertNull(CloudEpisode.parse(row.toString(),Provider.UC))
        assertEquals(Provider.UC,CloudEpisode.parse(row.put("flag","优汐盘").toString(),null)?.link?.provider)
        assertEquals(LoginSite.UC,CloudEpisode.lineService("优视 01"))
        assertNull(LoginSite.detect("夸父追日"))
        assertNull(CloudEpisode.parse("夸父追日",null))
        val ali = JSONObject().put("sId",public).put("file_id","c".repeat(40))
            .put("drive_id",123).put("parent_file_id","d".repeat(40))
        assertEquals(Provider.ALI,CloudEpisode.parse(ali.toString(),null)?.link?.provider)
        assertNull(CloudEpisode.parse(ali.toString(),Provider.QUARK))
        val baidu = JSONObject().put("surl","1"+"b".repeat(22)).put("fs_id",123).put("uk",456).put("share_id",789)
        assertEquals(Provider.BAIDU,CloudEpisode.parse(baidu.toString(),null)?.link?.provider)
        assertNull(CloudEpisode.parse(baidu.put("flag","夸父盘").toString(),null))
    }

    @Test fun directLookupRequiresLocalConsentAndAccountAndUnresolvedPlayback() {
        val site = Site("https://catalog.example/box","id","测试",3,"csp_Media")
        val base = singleFilm("测试",columns("++",parent),site.hash)
        val play = Playback(base.copy(lines=listOf(base.lines.single().copy(name="夸克 01"))))
        fun route(authorized: Boolean = true, privateMode: Boolean = false, linked: Boolean = false,
                  value: Playback = play, provider: Provider? = Provider.QUARK) =
            CloudEpisode.linked(site.copy(fromPeer=linked),value,authorized,privateMode) { it == provider }
        assertEquals(fid,route()?.fileId)
        assertNull(route(provider=null))
        assertNull(route(provider=Provider.UC))
        assertNull(route(authorized=false))
        assertNull(route(privateMode=true))
        assertNull(route(linked=true))
        assertNull(route(value=play.copy(live=true)))
        assertNull(route(value=play.copy(cacheId="file")))
        assertNull(route(value=play.copy(stream="https://cdn.example.org/prepared")))
        assertNull(route(value=play.copy(film=base.copy(site="different"))))
    }

    @Test fun onlySimpleLocalLoginNoticesCanOfferACorrespondingFile() {
        val site = Site("https://catalog.example/box","id","测试",3,"csp_Media")
        val play = Playback(singleFilm("测试",columns("++",parent),site.hash))
        val login = """{"type":"msg","msg":"请配置夸克网盘Cookie"}"""
        fun interaction(text: String, linked: Boolean = false, action: Boolean = false, source: Playback = play) =
            SitePlaybackInteractionException(site.copy(fromPeer=linked),source,text,action).linkedEpisode()
        assertEquals(fid, interaction(login)?.fileId)
        assertNull(interaction(login,true))
        assertNull(interaction(login,action=true))
        assertNull(interaction(login,source=play.copy(live=true)))
        assertNull(interaction(login,source=play.copy(cacheId="other")))
        assertNull(interaction(login.replace("夸克","百度")))
        assertNull(interaction(login.replace("请配置","会员请配置")))
        assertNull(interaction(login.replace("请配置","")))
        for (key in listOf("qrcode","actionId","fields","options","imageUrl","url","action","pollAction","code"))
            assertNull(interaction(JSONObject(login).put(key,"other").toString()))
    }

    @Test fun officialDirectoryIsAuthoritativeAndThisLookupNeverSaves() = runBlocking {
        val episode = requireNotNull(CloudEpisode.parse(columns("++",parent),Provider.QUARK))
        val seen = mutableListOf<String>()
        val reader = ShareBrowser(episode.link, Account(Provider.QUARK,"测试",secret="local")) { raw,headers,body ->
            val url = raw.toHttpUrl()
            assertEquals("drive-pc.quark.cn",url.host)
            assertNull(headers["Cookie"])
            val encoded = body?.let { Buffer().also { itBuffer -> it.writeTo(itBuffer) }.readUtf8() }.orEmpty()
            assertFalse((raw+headers+encoded).contains(token))
            val json = when (val endpoint = url.pathSegments.last()) {
                "token" -> """{"data":{"stoken":"official"}}"""
                "detail" -> {
                    val key = requireNotNull(url.queryParameter("pdir_fid"))
                    seen.add(key)
                    assertEquals("official",url.queryParameter("stoken"))
                    if (key == "0") """{"data":{"list":[{"fid":"other","file_name":"同名.mkv"}]}}"""
                    else """{"data":{"list":[{"fid":"$fid","file_name":"同名.mkv","share_fid_token":"fresh"}]}}"""
                }
                else -> throw AssertionError(endpoint)
            }
            WebResult(json.toByteArray(),Headers.Builder().build(),raw)
        }
        reader.connect("")
        val opened = reader.open(episode)
        assertEquals(listOf("0",parent),seen)
        assertEquals("fresh",opened.selection?.token)
        assertEquals(parent,opened.selection?.parent)
        assertEquals("other",opened.root.items.single().file.id)
        val other = requireNotNull(CloudEpisode.parse(columns("++",parent),Provider.UC))
        assertTrue(runCatching { reader.open(other) }.exceptionOrNull() is IllegalArgumentException)
    }
}
