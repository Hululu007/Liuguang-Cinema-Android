package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.*
import cn.liuguang.cinema.data.*
import okhttp3.Headers
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SiteCookieTest {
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
