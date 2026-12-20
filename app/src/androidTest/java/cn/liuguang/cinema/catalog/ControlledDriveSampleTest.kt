package cn.liuguang.cinema.catalog

import cn.liuguang.cinema.data.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Runs offline. These checks do not qualify any provider as playable. */
class ControlledDriveSampleTest {
    @Test fun explicitSelectorIsNeverInterpretedAsAPatternOrPath() {
        for (id in listOf("","abcd","ABC123DEF123","0123456789ab ","../0123456789ab","0123456789ab.mp4"))
            assertTrue(runCatching { ControlledDriveSample.Exact.from(id) }.isFailure)
        for (size in listOf("","-1","0","1024.0","268435457"," 1024"))
            assertTrue(runCatching { ControlledDriveSample.Exact.from("0123456789ab",size) }.isFailure)
        val sample = ControlledDriveSample.Exact.from("0123456789ab","1024")
        val valid = RemoteFile("123",sample.filename,size=1024)
        assertTrue(ControlledDriveSample.eligible(Provider.ALI,valid,sample))
        for (row in listOf(valid.copy(size=1025),valid.copy(directory=true),valid.copy(music=true),
            valid.copy(name="sample.mp4"),valid.copy(name=sample.filename.lowercase()),valid.copy(name=sample.filename+" ")))
            assertFalse(ControlledDriveSample.eligible(Provider.ALI,row,sample))
    }

    @Test fun exactLookupUsesOnlyOfficialAccountSearchAndRequiresUniqueCompleteIdentity() = runBlocking {
        val sample = ControlledDriveSample.Exact.from("0123456789ab","1024")
        val filename = sample.filename
        for (provider in listOf(Provider.ALI,Provider.UC,Provider.QUARK,Provider.BAIDU)) {
            val account = Account(provider,"",userId="drive")
            suspend fun lookup(names: List<String>,size: Long = 1024L,more: Boolean = false) =
                ControlledDriveSample.findExact(account,sample) { url,body ->
                    val address = url.toHttpUrl()
                    assertTrue(address.isHttps && address.encodedPath.endsWith("/search"))
                    val items = JSONArray(names.mapIndexed { index,name ->
                        val id = (index+100).toString()
                        JSONObject().put("name",name).put("server_filename",name).put("file_name",name)
                            .put("file_id",id).put("fs_id",id).put("fid",id).put("size",size)
                    })
                    when (provider) {
                        Provider.ALI -> {
                            assertEquals("name match \"$filename\"",requireNotNull(body).getString("query"))
                            assertFalse(body.has("parent_file_id"))
                            val next = more && (body.getString("marker").isEmpty() || names.isEmpty())
                            JSONObject().put("items",items).put("next_marker",if (next) "again" else "")
                        }
                        Provider.BAIDU -> {
                            assertEquals(filename,address.queryParameter("key"))
                            assertEquals("1",address.queryParameter("recursion"))
                            JSONObject().put("list",items).put("errno",0).put("has_more",more)
                        }
                        else -> {
                            assertEquals(filename,address.queryParameter("q"))
                            assertNull(address.queryParameter("pdir_fid"))
                            JSONObject().put("code",0).put("data",JSONObject().put("list",items))
                                .put("has_more",more)
                        }
                    }
                }
            val result = lookup(listOf("sample.mp4",filename,"test.mp4"))
            assertEquals("101",result.file)
            assertEquals("exact-empty",lookup(emptyList()).issue)
            assertEquals("exact-not-found",lookup(listOf(filename+" ","sample.mp4")).issue)
            assertEquals("exact-size",lookup(listOf(filename),size=4096).issue)
            assertEquals("exact-ambiguous",lookup(listOf(filename,filename)).issue)
            assertEquals("exact-ambiguous",lookup(listOf(filename),more=true).issue)
            assertEquals("exact-incomplete",lookup(emptyList(),more=true).issue)
        }
    }

    @Test fun independentChecksRequireNameAndSizeAndNeverTurnAliIntoCookieDelegation() {
        val exact = ControlledDriveSample.Exact.from("0123456789ab","1024")
        val noBytes = ControlledDriveSample.Exact.from("0123456789ab")
        for (path in ControlledDriveSample.Path.entries) {
            assertTrue(runCatching { ControlledDriveSample.path(path.name,Provider.BAIDU,noBytes) }.isFailure)
            assertEquals(path,ControlledDriveSample.path(path.name,Provider.BAIDU,exact))
            if (path != ControlledDriveSample.Path.ALL)
                assertTrue(runCatching { ControlledDriveSample.path(path.name,Provider.ALI,null) }.isFailure)
        }
        assertTrue(runCatching { ControlledDriveSample.path("LINKED",Provider.ALI,exact) }.isFailure)
        assertTrue(runCatching { ControlledDriveSample.path("unknown",Provider.ALI,exact) }.isFailure)
        assertNull(ControlledDriveSample.issue(JSONObject("""{"errno":0,"list":[]}""")))
        assertEquals("provider-denied",ControlledDriveSample.issue(JSONObject("""{"errno":-1,"list":[]}""")))
        assertEquals("session-required",ControlledDriveSample.issue(JSONObject("""{"data":{"need_login":1}}""")))
        assertEquals("payment-required",ControlledDriveSample.issue(JSONObject("""{"needPay":true}""")))
    }

    @Test fun aliChecksEveryAuthorizedSpaceAndRetainsTheSelectedDriveAcrossPages() = runBlocking {
        val exact = ControlledDriveSample.Exact.from("0123456789ab","1024")
        val account = Account(Provider.ALI,"",userId="primary",id="local",refreshToken="fixture")
        val confirmed = AliSpaces.verified(account,JSONObject("""{"data":{
            "resourceDriveId":"resources","default_drive_id":"primary","backupDriveId":"backup"}}"""))
        val roots = Servers.driveFolder(confirmed) { _,_ -> error("No request for virtual roots") }
        assertEquals(3,roots.items.count(AliSpaces::isRoot))
        for (root in listOf(false,true)) {
            val requests = mutableListOf<String>()
            val result = ControlledDriveSample.findExact(confirmed,exact,root=root) { url,raw ->
                val body = requireNotNull(raw)
                val drive = body.getString("drive_id")
                val next = body.getString("marker")
                requests += drive + next
                if (root) {
                    assertTrue(url.endsWith("/list"))
                    assertEquals("root",body.getString("parent_file_id"))
                    assertFalse(body.has("query"))
                } else {
                    assertTrue(url.endsWith("/search"))
                    assertFalse(body.has("parent_file_id"))
                }
                val items = JSONArray()
                if (drive == "resources" && next == "next") items.put(
                    JSONObject().put("driveId",drive).put("fileId","selected").put("fileName",exact.filename)
                        .put("type","file").put("size",1024))
                JSONObject().put("data",JSONObject().put("items",items)
                    .put("nextMarker",if (drive == "resources" && next.isEmpty()) "next" else ""))
            }
            assertEquals(listOf("primary","resources","resourcesnext","backup"),requests)
            val ref = requireNotNull(result.file)
            val target = ControlledDriveSample.target(confirmed,ref)
            val body = JSONObject(requireNotNull(target.body).toString(Charsets.UTF_8))
            assertEquals("resources",body.getString("drive_id"))
            assertEquals("selected",body.getString("file_id"))
            assertTrue(runCatching { ControlledDriveSample.target(confirmed.copy(id="changed"),ref) }.isFailure)
        }
    }

    @Test fun conflictingOrPartialDrivePagesDoNotChooseTheFirstMatchingName() = runBlocking {
        val exact = ControlledDriveSample.Exact.from("0123456789ab","1024")
        val owner = Account(Provider.ALI,"",userId="x",aliSpaces=AliDriveSet("x","y"))
        suspend fun lookup(bad: String) = ControlledDriveSample.findExact(owner,exact) { _,raw ->
            val drive = requireNotNull(raw).getString("drive_id")
            val doc = JSONObject().put("items",JSONArray().put(
                JSONObject().put("name",exact.filename).put("fileId","same").put("size",1024)))
            if (drive == "y") when (bad) {
                "more" -> doc.put("has_more",true)
                "wrong" -> doc.put("driveId","x")
                "denied" -> doc.put("code",403)
            }
            doc
        }
        assertEquals("exact-ambiguous",lookup("").issue)
        assertEquals("exact-incomplete",lookup("more").issue)
        assertTrue(runCatching { lookup("wrong") }.isFailure)
        assertTrue(runCatching { lookup("denied") }.isFailure)
    }

    @Test fun baiduUsesExactFileIdAndByteCountAndRejectsAnIncompleteListing() = runBlocking {
        val exact = ControlledDriveSample.Exact.from("0123456789ab","1024")
        val owner = Account(Provider.BAIDU,"")
        suspend fun lookup(id: Any, size: Any, count: Int = 1) = ControlledDriveSample.findExact(owner,exact) { _,_ ->
            val item = JSONObject().put("fs_id",id).put("server_filename",exact.filename)
                .put("size",size).put("isdir",0)
            JSONObject().put("errno",0).put("list",JSONArray().put(item))
                .put("has_more",false).put("total",count)
        }
        assertEquals("123",lookup(123,1024).file)
        assertEquals("exact-size",lookup(123,1024.5).issue)
        assertEquals("exact-metadata",lookup("123 ",1024).issue)
        assertEquals("exact-incomplete",lookup(123,1024,2).issue)
    }

    @Test fun rootOnlyRequiresSizeAndDoesNotSearchOrWalkDirectories() = runBlocking {
        val sample = ControlledDriveSample.Exact.from("0123456789ab","1024")
        val withoutSize = ControlledDriveSample.Exact.from("0123456789ab")
        for (provider in listOf(Provider.ALI,Provider.UC,Provider.QUARK,Provider.BAIDU)) {
            val owner = Account(provider,"",userId="drive")
            var calls = 0
            suspend fun root(exact: ControlledDriveSample.Exact) =
                ControlledDriveSample.findExact(owner,exact,root=true) { url,body ->
                    calls++
                    val parsed = url.toHttpUrl()
                    assertFalse(parsed.encodedPath.endsWith("/search"))
                    val name = sample.filename
                    val row = JSONObject().put("name",name).put("server_filename",name).put("file_name",name)
                        .put("file_id","123").put("fs_id","123").put("fid","123").put("size",1024)
                    val rows = JSONArray().put(row)
                    when (provider) {
                        Provider.ALI -> {
                            assertEquals("root",requireNotNull(body).getString("parent_file_id"))
                            JSONObject().put("items",rows)
                        }
                        Provider.BAIDU -> {
                            assertEquals("/",parsed.queryParameter("dir"))
                            JSONObject().put("errno",0).put("list",rows)
                        }
                        else -> {
                            assertEquals("0",parsed.queryParameter("pdir_fid"))
                            JSONObject().put("code",0).put("data",JSONObject().put("list",rows))
                        }
                    }
                }
            assertTrue(runCatching { root(withoutSize) }.isFailure)
            assertEquals(0,calls)
            assertEquals("123",root(sample).file)
            assertEquals(1,calls)
        }
    }

    @Test fun eligibilityNeverFallsBackToGeneralPersonalMedia() {
        val row = RemoteFile("123","sample.mp4",size=1234)
        for (provider in listOf(Provider.ALI,Provider.UC,Provider.QUARK,Provider.BAIDU)) {
            for (name in listOf("sample.mp4","测试视频 720p.mp4","流光影院-样片.webm","Big_Buck_Bunny-1080p.mkv"))
                assertTrue(ControlledDriveSample.eligible(provider,row.copy(name=name)))
            for (name in listOf("IMG_20240101.mp4","个人测试视频.mp4","my sample.mp4","test-张三.mp4",
                "sample.txt.mp4","sample.m3u8","sample.mp3","test.mp4/other","../sample.mp4"))
                assertFalse(ControlledDriveSample.eligible(provider,row.copy(name=name)))
            for (invalid in listOf(row.copy(directory=true),row.copy(size=0),row.copy(size=268435457),
                row.copy(music=true),row.copy(id="https://example.invalid/a")))
                assertFalse(ControlledDriveSample.eligible(provider,invalid))
        }
        assertFalse(ControlledDriveSample.eligible(Provider.BAIDU,row.copy(id="not-numeric")))
        assertFalse(ControlledDriveSample.eligible(Provider.DAV,row))
    }

    @Test fun requestsCarryExactlyOneFileAndNeverTheRefreshToken() {
        for (provider in listOf(Provider.ALI,Provider.UC,Provider.QUARK,Provider.BAIDU)) {
            val owner = Account(provider,"",userId="drive",secret="fixture",refreshToken="fixture-refresh")
            val target = ControlledDriveSample.target(owner,"123")
            val url = target.url.toHttpUrl()
            val body = target.body?.toString(Charsets.UTF_8).orEmpty()
            assertTrue(target.playback && url.isHttps && url.port == 443)
            assertFalse((target.url + body).contains("fixture"))
            when (provider) {
                Provider.ALI -> {
                    assertEquals("api.alipan.com",url.host)
                    assertEquals("123",JSONObject(body).getString("file_id"))
                    assertEquals("drive",JSONObject(body).getString("drive_id"))
                }
                Provider.BAIDU -> {
                    assertEquals("pan.baidu.com",url.host)
                    assertEquals("[123]",url.queryParameter("fsids"))
                    assertTrue(body.isEmpty())
                }
                else -> {
                    assertEquals(if (provider == Provider.UC) "pc-api.uc.cn" else "drive-pc.quark.cn",url.host)
                    val files = JSONObject(body).getJSONArray("fids")
                    assertEquals(1,files.length())
                    assertEquals("123",files.getString(0))
                }
            }
        }
    }
}
