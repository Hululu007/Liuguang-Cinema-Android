package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AliSpacesTest {
    private val owner = Account(Provider.ALI,"",secret="fixture",userId="aa",id="local")
    private fun multi() = AliSpaces.verified(owner,JSONObject("""{"user_id":"u","default_drive_id":"aa",
        "data":{"resourceDriveId":"bb","backup_drive_id":"cc","userId":"u","defaultDriveId":"aa"}}"""))
    private fun rejected(block: suspend () -> Unit) {
        assertThrows(UserProblem::class.java) { runBlocking { block() } }
    }

    @Test fun personalDriveRolesAreLimitedToTheSameWebOwnerAndCompletePage() {
        val verified = AliSpaces.verified(owner.copy(refreshToken="rotation"),
            JSONObject("""{"user_id":"u","default_drive_id":"aa"}"""))
        val resource = """{"owner_type":"user","owner":"u","drive_type":"normal","category":"resource","drive_id":"bb"}"""
        val backup = """{"ownerType":"user","owner":"u","driveType":"normal","category":"backup","driveId":"aa","status":"enabled"}"""
        fun reply(vararg rows: String) = JSONObject("""{"items":[${rows.joinToString(",")}]}""")
        val complete = reply(resource,backup,resource.replace("bb","cc").replace("\"u\"","\"foreign\""))
        val both = AliSpaces.personalDrives(verified,JSONObject().put("data",complete))
        assertEquals(listOf("aa","bb"),AliSpaces.ids(both))
        assertEquals("资源库",AliSpaces.label(both,"bb"))
        assertEquals("备份盘",AliSpaces.label(both,"aa"))
        assertEquals("aa",AliSpaces.file(both,"history").driveId)
        assertEquals("bb",AliSpaces.file(both,AliSpaces.entry(both,"bb","history")).driveId)
        assertFalse(AliSpaces.needsPersonalDrives(both))
        assertFalse(AliSpaces.needsPersonalDrives(verified.copy(refreshToken="")))
        assertFalse(AliSpaces.needsPersonalDrives(verified.copy(aliSpaces=AliDriveSet(primary="aa"))))
        assertEquals(verified,AliSpaces.personalDrives(verified,reply(resource).put("next_marker","more")))
        assertEquals(verified,AliSpaces.personalDrives(verified,reply(resource.replace("user","group"),
            resource.replace("normal","team"),resource.replace("resource","album"),
            JSONObject(resource).put("status","disabled").toString())))
        rejected { AliSpaces.personalDrives(verified,reply(resource,resource.replace("bb","cc"))) }
        rejected { AliSpaces.personalDrives(verified,reply(resource,backup.replace("aa","bb"))) }
        rejected { AliSpaces.personalDrives(verified,reply(resource).put("success",false)) }
        rejected { AliSpaces.personalDrives(verified,reply(JSONObject(resource).put("driveId","cc").toString())) }
        rejected { AliSpaces.file(verified,AliSpaces.entry(both,"bb","history")) }
    }

    @Test fun aConfirmedLoginCannotRotateToAnotherOwnerOrDrive() {
        val grant = AliGrant.read("""{"pds_login_result":{"refreshToken":"fixture","userId":"first","defaultDriveId":"aa"}}""")
        for (payload in listOf(
            """{"access_token":"fixture","default_drive_id":"aa","user_id":"second"}""",
            """{"access_token":"fixture","default_drive_id":"bb","user_id":"first"}""",
            """{"accessToken":"a","data":{"access_token":"b","defaultDriveId":"aa"}}"""
        )) {
            var attempts = 0
            val http = LoginHttp(LoginSite.ALI,LoginTransport { request ->
                attempts++
                false to WebResult(payload.toByteArray(),okhttp3.Headers.Builder().build(),request.url.toString())
            })
            rejected { AliSession.exchange(http,grant.refresh,1,grant.drive,grant.nickname,grant.spaces) }
            assertEquals(1,attempts)
        }
    }

    @Test fun enabledBelongsOnlyToTheVerifiedAliIdentity() = runBlocking {
        val confirmed = """{"data":{"pdsLoginResult":{"status":"enabled","defaultDriveId":"aa","userId":"one","refreshToken":"fixture"}}}"""
        val grant = AliGrant.read(confirmed)
        val token = """{"status":"enabled","user_id":"one","access_token":"access","default_drive_id":"aa","expires_in":20}"""
        fun http(reply: String) = LoginHttp(LoginSite.ALI,LoginTransport { request ->
            false to WebResult(reply.toByteArray(),okhttp3.Headers.Builder().build(),request.url.toString())
        })
        val login = AliSession.exchange(http(token),grant.refresh,1000,grant.drive,spaceHint=grant.spaces)
        assertEquals(21_000,login.expiresAt)
        assertEquals(listOf("aa"),AliSpaces.ids(AliSpaces.verified(login,JSONObject(token))))
        rejected { AliSpaces.envelope(JSONObject(token)) }
        assertFalse(DrivePlayerReply.successful(JSONObject(token)))
        for (invalid in listOf(token.replace("enabled","disabled"),token.replace("enabled","pending"),
            token.replace("20}","0}"),token.replace("20}","20,\"expiresIn\":40}"),
            token.replace("20}","20,\"need_auth\":true}"),token.replace("20}","20,\"code\":403}"))) {
            rejected { AliSession.exchange(http(invalid),grant.refresh,1000,grant.drive,spaceHint=grant.spaces) }
        }
        rejected { AliGrant.read(confirmed.replaceFirst("{","{\"success\":false,")) }
        rejected { AliGrant.read(confirmed.replaceFirst("{","{\"pds_login_result\":{},")) }
    }

    @Test fun aliasesBindOneOwnerToDistinctRoles() {
        val profile = multi()
        assertEquals(listOf("aa","bb","cc"),AliSpaces.ids(profile))
        assertEquals(profile.aliSpaces,AliSpaces.saved(profile.json()))
        assertEquals("AliDriveSet",profile.aliSpaces.toString())
        assertEquals("AliFileRef",AliSpaces.file(profile,"legacy").toString())
        assertEquals("aa",AliSpaces.file(profile,"legacy").driveId)
        val one = AliSpaces.verified(owner,JSONObject("""{"defaultDriveId":"aa","resource_drive_id":"aa"}"""))
        assertEquals(listOf("aa"),AliSpaces.ids(one))
        for (reply in listOf("""{"defaultDriveId":"aa","default_drive_id":"bb"}""",
            """{"user_id":"u","data":{"userId":"other","defaultDriveId":"aa"}}""",
            """{"data":{"defaultDriveId":"aa","success":false}}""","""{"defaultDriveId":"bb","backupDriveId":"cc"}""",
            """{"defaultDriveId":"aa","backup_drive_id":"aa","data":{"backupDriveId":"cc"}}""",
            """{"defaultDriveId":"aa","resourceDriveId":{}}""","""{"userId":"aa"}""")) {
            rejected { AliSpaces.verified(owner,JSONObject(reply)) }
        }
        rejected { AliSpaces.verified(profile,JSONObject("""{"defaultDriveId":"aa","userId":"other"}""")) }
        rejected { AliSpaces.verified(profile,JSONObject("""{"defaultDriveId":"aa","backupDriveId":"other"}""")) }
        val newToken = Account.merge(profile.copy(refreshToken="old",expiresAt=123),owner.copy(secret="new"))
        assertFalse(newToken.aliWeb)
        assertNull(newToken.aliSpaces)
        assertEquals(0L,newToken.expiresAt)
    }

    @Test fun aliasesDoNotCombineWebAndOpenApiSessionsOrSplitOldHistory() = runBlocking {
        val web = multi().copy(refreshToken="web",secret="web-access",expiresAt=900,id="legacy")
        val open = owner.copy(secret="open-access",id="new")
        val openFirst = Account.dedupe(listOf(open,web)).single()
        assertEquals(open,openFirst)
        assertEquals(web,Account.dedupe(listOf(web,open)).single())
        assertEquals(open.copy(id="legacy"),Account.upsert(listOf(web),open).single())
        assertEquals(web,Account.merge(web,web.copy(secret="",refreshToken="",aliSpaces=null,expiresAt=0)))
        val spaces = requireNotNull(web.aliSpaces)
        val wrongOwner = web.copy(aliSpaces=spaces.copy(ownerTag="other".sha256()))
        assertFalse(web.sameIdentityAs(wrongOwner))
        rejected { Account.merge(web,wrongOwner) }
        assertEquals(2,Account.upsert(listOf(web),wrongOwner).distinctBy { it.id }.size)
        val renewed = spaces.forRenewal(web.userId)
        assertEquals(listOf("aa"),renewed.ids())
        assertEquals(spaces.ownerTag,renewed.ownerTag)
        val limited = web.copy(aliSpaces=renewed)
        rejected { AliSpaces.file(limited,AliSpaces.entry(web,"bb","same")) }
        rejected { AliSpaces.verified(limited,JSONObject("""{"userId":"other","defaultDriveId":"aa"}""")) }
        val publicFile = "https://media.example.org/file.mp4"
        for (account in listOf(web,open.copy(aliSpaces=web.aliSpaces))) {
            val expectedHost = if (account.aliWeb) "https://api.alipan.com/" else "https://openapi.alipan.com/"
            val references = mutableListOf<String>()
            for (drive in AliSpaces.ids(account)) {
                val reference = AliSpaces.entry(account,drive,"same")
                val resolved = DriveFileAddress.ali(account,RemoteFile(reference,"clip.mp4")) { url,body ->
                    assertTrue(url.startsWith(expectedHost))
                    assertEquals(drive,body.getString("drive_id"))
                    assertEquals("same",body.getString("file_id"))
                    JSONObject().put("data",JSONObject().put("driveId",drive).put("fileId","same")
                        .put("downloadUrl",publicFile))
                }
                references += resolved.file
                assertFalse(resolved.preview)
                assertFalse(resolved.credentialed)
                assertEquals(publicFile,resolved.address)
            }
            assertEquals("same",references.first())
            assertEquals(3,references.distinct().size)
        }
        Unit
    }

    @Test fun virtualRootsAndNestedPathsKeepTheirDrive() = runBlocking {
        val account = multi()
        val roots = Servers.driveFolder(account) { _,_ -> error("virtual roots are local") }
        assertEquals(listOf("默认盘","资源库","备份盘"),roots.items.map { it.name })
        val chosen = AliSpaces.root(account,"cc")
        assertEquals(chosen,roots.items.last().id)
        val folder = Servers.driveFolder(account,path=chosen) { _,body ->
            assertEquals("cc",requireNotNull(body).getString("drive_id"))
            assertEquals("root",body.getString("parent_file_id"))
            JSONObject("""{"data":{"items":[{"type":"folder","name":"dir","fileId":"sub","drive_id":"cc"}]}}""")
        }.items.single()
        assertTrue(folder.directory)
        val media = Servers.driveFolder(account,path=folder.id) { _,body ->
            assertEquals("cc",requireNotNull(body).getString("drive_id"))
            assertEquals("sub",body.getString("parent_file_id"))
            JSONObject("""{"items":[{"file_id":"f","parentFileId":"sub","name":"clip.mp4"}]}""")
        }.items.single()
        val ref = AliSpaces.file(account,media.id)
        assertEquals("cc",ref.driveId)
        assertEquals("f",ref.fileId)
        rejected { AliSpaces.file(account.copy(id="another"),media.id) }
        rejected { AliSpaces.file(owner,media.id) }
        rejected { AliSpaces.file(account,chosen) }
        rejected { Servers.driveFolder(account,path=folder.id) { _,_ ->
            JSONObject("""{"items":[{"file_id":"f","parent_file_id":"wrong","name":"clip.mp4"}]}""")
        } }
        Unit
    }

    @Test fun searchHasAnIndependentCursorForEveryDrive() = runBlocking {
        val account = multi()
        val calls = mutableListOf<String>()
        val result = Servers.driveFolder(account,term="clip") { _,body ->
            val drive = requireNotNull(body).getString("drive_id")
            calls += drive
            assertFalse(body.has("parent_file_id"))
            JSONObject().put("items",JSONArray().put(JSONObject().put("file_id","same").put("name","clip.mp4")))
                .put("nextMarker",if (drive == "bb") "" else "next-$drive")
        }
        assertEquals(3,result.items.distinctBy { it.id }.size)
        assertEquals(3,result.items.distinctBy { it.description }.size)
        assertTrue(result.next.isNotBlank())
        val last = Servers.driveFolder(account,term="clip",marker=result.next) { _,body ->
            val drive = requireNotNull(body).getString("drive_id")
            calls += drive
            assertEquals("next-$drive",body.getString("marker"))
            JSONObject("""{"items":[]}""")
        }
        assertEquals(listOf("aa","bb","cc","aa","cc"),calls)
        assertEquals("",last.next)
        rejected { Servers.driveFolder(account,term="other",marker=result.next) { _,_ -> error("wrong query") } }
        rejected { Servers.driveFolder(account.copy(id="other"),term="clip",marker=result.next) { _,_ -> error("wrong account") } }
        rejected { Servers.driveFolder(owner,marker="next") { _,_ -> JSONObject("""{"items":[],"next_marker":"next"}""") } }
        rejected { Servers.driveFolder(owner) { _,_ ->
            JSONObject("""{"items":[],"next_marker":"x","data":{"nextMarker":"y"}}""")
        } }
        Unit
    }

    @Test fun originalAddressChecksWrappedFileAndDriveBeforeThePlayerReceivesTheUrl() {
        val ref = AliFileRef("cc","file")
        val reply = JSONObject("""{"data":{"downloadUrl":"https://media.example.org/clip",
            "fileInfo":{"file_id":"file","driveId":"cc"}}}""")
        val result = requireNotNull(AliPlayback.original(reply,ref))
        assertEquals("https://media.example.org/clip",result.url)
        assertFalse(result.preview)
        assertNull(AliPlayback.original(JSONObject("""{"data":{"url":""}}"""),ref))
        rejected { AliPlayback.original(reply,AliFileRef("bb","file")) }
        rejected { AliPlayback.original(reply,AliFileRef("cc","other")) }
        rejected { AliPlayback.original(reply.put("url","https://media.example.org/other"),ref) }
    }

    @Test fun playbackUsesOnlySelectedDriveAndFileEvenForPreview() = runBlocking {
        val account = multi()
        val item = RemoteFile(AliSpaces.entry(account,"cc","file"),"clip.mp4")
        var calls = 0
        val result = DriveFileAddress.ali(account,item) { _,body ->
            assertEquals("cc",body.getString("drive_id"))
            assertEquals("file",body.getString("file_id"))
            if (++calls == 1) JSONObject("""{"data":{"url":""}}""")
            else JSONObject("""{"data":{"driveId":"cc","fileId":"file","videoPreviewPlayInfo":{
                "liveTranscodingTaskList":[{"status":"finished","templateId":"HD","url":"https://media.example.org/clip"}]}}}""")
        }
        assertEquals("https://media.example.org/clip",result.address)
        assertTrue(result.preview)
        assertFalse(result.credentialed)
        assertEquals(2,calls)
        for (reply in listOf("""{"fileId":"other"}""","""{"drive_id":"aa"}""",
            """{}""","""{"code":403}""","""{"needPay":true}""","""{"data":{"fileInfo":{"file_id":"wrong"}}}""",
            """{"need_pay":1,"url":"https://media.example.org/file"}""",
            """{"data":{"error_code":"denied","url":"https://media.example.org/file"}}""",
            """{"url":"https://127.0.0.1/file"}""")) {
            calls = 0
            rejected { DriveFileAddress.ali(account,item) { _,_ -> calls++; JSONObject(reply) } }
            assertEquals(1,calls)
        }
        Unit
    }

    @Test fun personalDriveDiscoveryCacheHonorsTtlAndAccountChanges() {
        val account = owner.copy(aliSpaces=AliDriveSet(primary="aa",ownerTag="owner-tag"))
        try {
            AliSpaces.clearDiscoveryCache()
            assertNull(AliSpaces.cachedDiscovery(account,1000))
            AliSpaces.rememberDiscovery(account,account.aliSpaces?.copy(resource="bb"),1000)
            val hit = AliSpaces.cachedDiscovery(account,1000)
            assertEquals(listOf("aa","bb"),hit?.spaces?.ids())
            assertNotNull(AliSpaces.cachedDiscovery(account,1000 + AliSpaces.DISCOVERY_TTL_MS - 1))
            assertNull(AliSpaces.cachedDiscovery(account,1000 + AliSpaces.DISCOVERY_TTL_MS))
            assertNull(AliSpaces.cachedDiscovery(account.copy(id="other"),1000))
            AliSpaces.rememberDiscovery(account,null,1000)
            val failedHit = AliSpaces.cachedDiscovery(account,1000 + AliSpaces.DISCOVERY_FAILURE_TTL_MS - 1)
            assertNotNull(failedHit)
            assertNull(failedHit?.spaces)
            assertNull(AliSpaces.cachedDiscovery(account,1000 + AliSpaces.DISCOVERY_FAILURE_TTL_MS))
            AliSpaces.rememberDiscovery(account,account.aliSpaces,1000)
            AliSpaces.clearDiscoveryCache()
            assertNull(AliSpaces.cachedDiscovery(account,1000))
        } finally { AliSpaces.clearDiscoveryCache() }
    }

    @Test fun tokenRenewalKeepsAccountMembershipAndDefaultSelectionStable() {
        val first = JSONArray()
            .put(JSONObject().put("type","ALI").put("id","a").put("secret","old"))
            .put(JSONObject().put("type","BAIDU").put("id","b").put("secret","old"))
            .toString()
        val renewed = JSONArray()
            .put(JSONObject().put("type","ALI").put("id","a").put("secret","new").put("expiresAt",9))
            .put(JSONObject().put("type","BAIDU").put("id","b").put("secret","old"))
            .toString()
        assertTrue(Vault.sameAccountMembership(first,renewed))
        assertTrue(Vault.sameAccountMembership("","[]"))
        assertFalse(Vault.sameAccountMembership(first,
            JSONArray().put(JSONObject().put("type","ALI").put("id","a")).toString()))
        assertFalse(Vault.sameAccountMembership(first,
            JSONArray().put(JSONObject().put("type","ALI").put("id","c")).toString()))
        assertTrue(Vault.sameAccountDefaults("""{"ALI":"a"}""","""{"ALI":"a"}"""))
        assertFalse(Vault.sameAccountDefaults("""{"ALI":"a"}""","""{"ALI":"b"}"""))
        assertFalse(Vault.sameAccountDefaults("""{"ALI":"a"}""","""{"ALI":"a","BAIDU":"b"}"""))
    }
}
