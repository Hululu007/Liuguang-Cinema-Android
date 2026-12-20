package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.*
import cn.liuguang.cinema.data.*
import okhttp3.Headers
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SiteCookieTest {
    @Test fun exactProviderNamespacesKeepProjectedSettingsInTheCorrectService() {
        fun mapped(space: String, field: String, provider: LoginSite, scalar: String? = null) {
            val key = requireNotNull(SiteAccounts.preferenceKey(space,field))
            assertEquals(provider,SiteAccounts.alias(key))
            assertEquals(scalar,SiteAccounts.individualField(key))
        }
        mapped("api.bilibili.com","SESSDATA",LoginSite.BILI,"SESSDATA")
        mapped("www.bilibili.com","cookie",LoginSite.BILI)
        mapped("pan.baidu.com","BDUSS",LoginSite.BAIDU,"BDUSS")
        mapped("pan.quark.cn","__puus",LoginSite.QUARK,"__puus")
        mapped("drive.uc.cn","__pus",LoginSite.UC,"__pus")
        mapped("QUARK","__pus",LoginSite.QUARK,"__pus")
        mapped("UC.pan","__puus",LoginSite.UC,"__puus")
        mapped("api.alipan.com","access_token",LoginSite.ALI)
        mapped("settings","uc_cookie",LoginSite.UC)
        for (bad in listOf("api.bilibili.com.invalid","alias.bilibili.com","https://api.bilibili.com/",
            "visitor@pan.baidu.com","uc.cn:443","drive.uc.cn/path","settings","account","bad-uc","")) {
            for (field in listOf("SESSDATA","BDUSS","cookie","__puus","__pus","access_token"))
                assertNull(SiteAccounts.preferenceKey(bad,field))
        }
        for ((space,field) in listOf("uc" to "quark_cookie","pan.baidu.com" to "bili_cookie",
            "api.bilibili.com" to "BDUSS","quark" to "ali_access_token","alipan.com" to "refresh_token",
            "bilibili" to "bili_jct","uc" to "__puus_backup","pan.baidu.com" to "__pus"))
            assertNull(SiteAccounts.preferenceKey(space,field))
    }

    @Test fun onlyCompleteUnambiguousNewCredentialsMayBeOfferedToTheHost() {
        val bili = LoginSite.BILI
        val drive = LoginSite.QUARK
        assertEquals("SESSDATA=fixture",SiteAccounts.candidate(bili,"cookie: SESSDATA=fixture",""))
        assertEquals("__puus=fixture; extra=a=b",SiteAccounts.candidate(drive," __puus=fixture; extra=a=b ",""))
        assertNull(SiteAccounts.candidate(bili,"SESSDATA=fixture","SESSDATA=fixture; buvid3=test"))
        assertNull(SiteAccounts.candidate(drive,"Cookie: extra=a=b; __puus=fixture;","__puus=fixture;extra=a=b"))
        for (input in listOf("SESSDATA=one; SESSDATA=two","SESSDATA=one; sessdata=two",
            "SESSDATA=one; BDUSS=two","SESSDATA=one; __puus=two","Cookie: Cookie: SESSDATA=one",
            "SESSDATA =one","SESSDATA=one\r\nX-Test: two","SESSDATA=one; not-a-cookie"," ",""))
            assertNull(SiteAccounts.candidate(bili,input,""))
        assertNull(SiteAccounts.candidate(drive,"__puus=test; BDUSS=other",""))
        assertNull(SiteAccounts.candidate(LoginSite.ALI,"access_token=fixture",""))
    }

    @Test fun scopedAccountFieldsNeedAnExactNamespaceAndCannotExposeRefreshTokens() {
        val names = mapOf("quark" to "cookie","uc.pan" to "Cookie","baiduPan" to "BDUSS",
            "bilibili" to "SESSDATA","alipan" to "access_token")
        val services = listOf(LoginSite.QUARK,LoginSite.UC,LoginSite.BAIDU,LoginSite.BILI,LoginSite.ALI)
        names.entries.forEachIndexed { index,(space,field) ->
            val key = requireNotNull(SiteAccounts.preferenceKey(space,field))
            assertEquals(services[index],SiteAccounts.alias(key))
            assertEquals(null,SiteAccounts.preferenceKey("other-$space",field))
            assertEquals(null,SiteAccounts.preferenceKey("settings",field))
        }
        assertEquals("SESSDATA",SiteAccounts.individualField("bili.sessdata"))
        assertEquals("BDUSS",SiteAccounts.individualField("baidu.bduss"))
        for (key in listOf("ali_refresh_token","aliToken","refresh_token","alipan.cookie","token","cookie_backup",
            "ali_access_token_old","AliyunDriveAuthorization","authorization","AccessKey"))
            assertNull(SiteAccounts.preferenceKey("ali",key))
        assertEquals("ali_access_token",SiteAccounts.preferenceKey("catvod","ali_access_token"))
    }

    @Test fun delegatedReferenceAcceptsClientPreferencesButNoAmbiguousMarkers() {
        val marker = "lg_site=" + "a".repeat(32)
        assertEquals(marker,SiteCookiePolicy.reference("visitor=first; $marker; ui=dark"))
        for (header in listOf("site=$marker","$marker; $marker","$marker; LG_SITE=other","$marker-extra",
            "prefix$marker","$marker\n","$marker;\r\nOther: value","")) assertNull(SiteCookiePolicy.reference(header))
    }

    @Test fun keysAreProviderSpecificAndNeverAcceptBearerOrArbitraryNames() {
        assertEquals(LoginSite.UC,SiteAccounts.alias("uc_cookie"))
        assertEquals(LoginSite.BILI,SiteAccounts.alias("cookie.Bilibili"))
        assertEquals(LoginSite.BAIDU,SiteAccounts.alias("baiduCookie"))
        assertEquals(LoginSite.QUARK,SiteAccounts.alias("QUARK-PAN-COOKIE"))
        listOf("cookie","account","ucCookieOld","aliyun_token","bili_cookie\n","cookie_password").forEach {
            assertNull(SiteAccounts.alias(it))
        }
        assertTrue(SiteAccounts.valid(LoginSite.QUARK,"__puus=fixture; name=x"))
        assertFalse(SiteAccounts.valid(LoginSite.UC,"BDUSS=fixture"))
        assertFalse(SiteAccounts.valid(LoginSite.BILI,"SESSDATA=fixture\r\nTest: value"))
        assertFalse(SiteAccounts.valid(LoginSite.BAIDU,"BDUSS="+"x".repeat(4096)))
        assertFalse(SiteAccounts.valid(LoginSite.ALI,"Bearer fixture"))
    }

    @Test fun allPathsAreRebuiltWithoutForeignArgumentsAndOnlyForTheCorrectProvider() {
        val lookup = mapOf(LoginSite.QUARK to "https://pan.quark.cn/account/info",
            LoginSite.UC to "https://drive.uc.cn/account/info",
            LoginSite.BAIDU to "https://pan.baidu.com/rest/2.0/xpan/nas?method=uinfo",
            LoginSite.BILI to "https://api.bilibili.com/x/web-interface/nav")
        for ((login,address) in lookup) {
            fun read(url: String, service: LoginSite = login) = SiteCookiePolicy.target(service,"GET",url,null,false,"")
            val extra = if ('?' in address) "&" else "?"
            assertEquals(address,read(address+extra+"callback=untrusted&access_token=test")!!.url)
            for (other in LoginSite.entries.filter { it != login }) assertNull(read(address,other))
            for (invalid in listOf(address.replace("https://","http://"),address.replace("https://","https://t@"),
                address.replace(".cn/",".cn.example/").replace(".com/",".com.example/"),
                address.replace(".cn/",".cn:8443/").replace(".com/",".com:8443/"),
                address+"#x","https://127.0.0.1/","https://drive-pc.quark.cn/1/clouddrive/file/delete"))
                assertNull(read(invalid))
            assertNull(SiteCookiePolicy.target(login,"DELETE",address,null,true,""))
        }
    }

    @Test fun driveRequiresForegroundPlaybackAndOneMatchingFile() {
        val endpoint = "https://pc-api.uc.cn/1/clouddrive/file/"
        fun route(path: String, data: String, player: Boolean = true) = SiteCookiePolicy.target(LoginSite.UC,
            "POST",endpoint+path,data.toByteArray(),player,"fixture")
        val file = """{"fids":["fixture"],"irrelevant":"omit"}"""
        assertNull(route("download",file,false))
        assertNull(route("delete",file))
        assertNull(route("download","""{"fids":["fixture","other"]}"""))
        assertNull(route("download","""{"fids":["other"]}"""))
        val download = route("download",file)!!
        assertTrue(download.playback)
        assertFalse(String(download.body!!).contains("irrelevant"))
        assertNull(route("v2/play","""{"fid":"wrong"}"""))
        assertNotNull(route("v2/play","""{"fid":"fixture"}"""))
        val bili = "https://api.bilibili.com/x/player/playurl?cid=123&avid=42&callback=f&qn=80"
        assertNull(SiteCookiePolicy.target(LoginSite.BILI,"GET",bili,null,false,""))
        assertFalse(SiteCookiePolicy.target(LoginSite.BILI,"GET",bili,null,true,"")!!.url.contains("callback"))
    }

    @Test fun officialDenialsKeepTheirMeaningButNeverDisplaceAComponentFallback() {
        fun reply(body: String, code: Int = 200) = WebResult(body.toByteArray(),Headers.Builder().build(),
            "https://api.bilibili.com/x/web-interface/nav",code)
        fun problem(body: String) = SiteCookiePolicy.biliProblem(reply(body))
        assertTrue(problem("""{"code":-101}""")?.expired == true)
        for (code in listOf(-403,-10403,53013)) assertTrue(problem("""{"code":$code}""")?.expired == false)
        assertNull(problem("""{"code":0,"data":{"isLogin":false}}"""))
        assertNull(problem("""{"code":-999}"""))
        assertThrows(BiliVerificationNeeded::class.java) { problem("""{"code":-101,"data":{"v_voucher":"test"}}""") }
        assertThrows(BiliVerificationNeeded::class.java) { SiteCookiePolicy.biliProblem(reply("{}",412)) }
        assertTrue(assertThrows(BiliPermissionProblem::class.java) {
            SiteCookiePolicy.biliProblem(reply("""{"code":-101}""",403))
        }.expired)
        val generic = assertThrows(UserProblem::class.java) { SiteCookiePolicy.biliProblem(reply("{}",403)) }
        assertFalse(generic is BiliPermissionProblem || generic is BiliVerificationNeeded)
        assertThrows(IllegalArgumentException::class.java) {
            SiteCookiePolicy.biliProblem(reply("""{"code":-101}""").copy(url="https://sample.invalid/check"))
        }
        for (empty in listOf(null,"","{}","null","[]","!directory/EMPTY_SEARCH","""{"list":[],"page":1}"""))
            assertTrue(SiteCookiePolicy.missingReply(empty))
        for (reply in listOf("!directory/CLOSED_DETAIL","""{"type":"msg","msg":"请扫码"}""","""{"list":[{}]}""",
            """{"url":"https://sample.invalid/play"}""","""{"list":[],"action":"login"}""","""{"code":-101}"""))
            assertFalse(SiteCookiePolicy.missingReply(reply))
    }

    @Test fun repliesAreProjectedAndCannotSetCookiesOrRedirect() {
        val target = SiteCookiePolicy.Target("https://api.bilibili.com/x/web-interface/nav")
        val raw = WebResult("""{"code":0,"data":{"mid":12,"isLogin":true,"name":"fixtureSecret","url":"hidden","token":"hidden"}}""".toByteArray(),
            Headers.Builder().add("Set-Cookie","new=value").build(),target.url)
        val cleaned = SiteCookiePolicy.clean(raw,target,"SESSDATA=fixtureSecret")
        assertNull(cleaned.headers["Set-Cookie"])
        assertFalse(cleaned.text().contains("hidden"))
        assertFalse(cleaned.text().contains("fixtureSecret"))
        assertEquals(12,JSONObject(cleaned.text()).getJSONObject("data").getInt("mid"))
        assertThrows(IllegalArgumentException::class.java) { SiteCookiePolicy.clean(raw.copy(code=302),target,"") }
    }
}
