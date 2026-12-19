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

    @Test fun shareFirstUsesOnlyTheOfficialShareAndFileIds() {
        val row = listOf(public+"8",fid,parent,"原画",token+"+extra").joinToString("+")
        for (service in listOf(Provider.UC,Provider.QUARK)) {
            val file = requireNotNull(CloudEpisode.parse(row,service))
            assertEquals(service.web+"s/"+public+"8",file.link.official)
            assertEquals(fid,file.fileId)
            assertEquals("",file.link.code)
            assertEquals("",file.parent)
            assertFalse(file.toString().contains(token))
        }
        for (bad in listOf(row.replace(fid,"too-short"),row.replace(public,"oops"),row.replace(parent,"?"),
            row.replace("原画",""),row.replace(token,"\n"),row.substringBeforeLast(token))) {
            assertNull(CloudEpisode.parse(bad,Provider.UC))
        }
        for (hint in listOf(Provider.ALI,Provider.BAIDU,Provider.DAV,null)) assertNull(CloudEpisode.parse(row,hint))
    }

    @Test fun compactDirectoryUsesOnlyOfficialShareAndFileIds() {
        fun pack(type:String,inner:Any)=JSONObject().put("a",type).put("b",inner)
            .put("c","metadata").put("d","display name")
        val drive=JSONObject().put("a",fid).put("b",parent).put("c",public).put("d",token).put("e","01.mp4")
        for (type in listOf(Provider.QUARK,Provider.UC)) {
            val raw=pack(type.name.lowercase(),drive.toString()).toString()
            for (entry in listOf(raw,json(raw),pack(type.name.lowercase(),drive).toString())) {
                val found=requireNotNull(CloudEpisode.parse(entry,type))
                assertEquals(type,found.link.provider)
                assertEquals(fid,found.fileId)
                assertEquals(public,found.link.id)
                assertEquals("",found.link.code)
                assertFalse(found.link.official.contains(token))
                assertNull(CloudEpisode.parse(entry,null))
                assertNull(CloudEpisode.parse(entry,Provider.BAIDU))
            }
            assertNull(CloudEpisode.parse(pack(type.name,drive).put("share_url","https://example.org").toString(),type))
            assertNull(CloudEpisode.parse(pack(type.name,JSONObject(drive.toString()).put("c","../")).toString(),type))
        }
        val row=JSONObject().put("a",123456789012345L).put("b","/public/a.mp4").put("c",13579L)
            .put("d","888").put("e","x".repeat(22)).put("f","a2BC").put("g","01.mp4")
        val part=requireNotNull(CloudEpisode.parse(json(pack("baidu",row.toString()).toString()),Provider.BAIDU))
        assertEquals("123456789012345",part.fileId)
        assertEquals("1"+"x".repeat(22),part.link.id)
        assertEquals("a2BC",part.link.code)
        assertNull(CloudEpisode.parse(pack("baidu",row.put("f","a&b?")).toString(),Provider.BAIDU))
        assertNull(CloudEpisode.parse(pack("quark",row).toString(),Provider.QUARK))
    }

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
        val uc = play.copy(film=base.copy(lines=listOf(base.lines.single().copy(name="UC 网盘 · 原画"))))
        assertNull(route(value=uc,provider=Provider.UC))
        val implicit = JSONObject().put("provider","uc").put("fid",fid).put("pwd_id",public)
        assertNull(route(value=Playback(singleFilm("测试",implicit.toString(),site.hash)),provider=Provider.UC))
        fun challenge(message: String) = SitePlaybackInteractionException(site,uc,
            JSONObject().put("type","msg").put("msg",message).toString(),false).linkedEpisode()
        assertNull(challenge("UC 网盘请登录，会员可用"))
        assertEquals(fid,challenge("请登录 UC 网盘")?.fileId)
    }

    @Test fun copiesAreScopedToAccountAndAnUnchangedVerifiedShare() {
        val account = Account(Provider.QUARK,"测试")
        val share = requireNotNull(CloudShare.parse("https://pan.quark.cn/s/$public"))
        val file = RemoteFile(fid,"1.mkv",size=901L)
        val key = requireNotNull(DriveCopies.index(account,share,file))
        assertEquals(key,DriveCopies.index(account.copy(secret="rotated"),share,file))
        assertNotEquals(key,DriveCopies.index(account.copy(id="other"),share,file))
        assertNotEquals(key,DriveCopies.index(account,requireNotNull(CloudShare.parse("https://pan.quark.cn/s/bbbbb1111111")),file))
        assertNotEquals(key,DriveCopies.index(account,share,file.copy(id=parent)))
        assertNotEquals(key,DriveCopies.index(account,share,file.copy(size=200)))
        assertNull(DriveCopies.index(account,share,file.copy(size=0)))
        assertNull(DriveCopies.index(account.copy(type=Provider.UC),share,file))
    }

    @Test fun verifiedFileRetainsOriginalPlaylistButNeverPassesHeadersToAnotherEpisode() {
        val a = singleFilm("测试",columns("++",parent),"catalog")
        val series = a.copy(lines=listOf(Line("夸克",listOf(Episode("第一集","a"),Episode("第二集","b")))))
        val start = Playback(series,index=1,start=45,savedDuration=600,headers=mapOf("Referer" to "site"))
        val file = Playback(singleFilm("2.mkv","https://files.example.org/v","server:local"),headers=mapOf("Cookie" to "private"))
        val current = start.withCloudFile(file)
        assertSame(series,current.film)
        assertEquals("第二集",current.episode.name)
        assertEquals(45L,current.start)
        assertEquals(600L,current.savedDuration)
        assertEquals("server:local",current.cloudSource)
        assertEquals("b",current.currentLine.episodes[1].url)
        assertEquals(file.episode.url,current.episode.url)
        assertEquals(file.headers,current.headers)
        val next = current.selectEpisode(0,0)
        assertEquals("a",next.episode.url)
        assertTrue(next.headers.isEmpty() && next.cloudSource.isEmpty() && next.stream.isEmpty())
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
