package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.needsWindow
import cn.liuguang.cinema.catalog.nativeForm
import cn.liuguang.cinema.catalog.DirectoryGesture
import cn.liuguang.cinema.catalog.settingsDirectory
import cn.liuguang.cinema.data.*
import org.junit.Assert.*
import org.junit.Test

class DirectoryProtocolTest {
    private fun directory(id: String) = Site("repo",id,"任意名称",3,"csp_$id",jar="https://example.org/sub.jar")

    @Test fun mixedNativeFormsDoNotGrantOwnershipOrTreatRegularVideosAsTools() {
        val site = directory("Unlisted2027")
        val card = Film(site.hash,"a","线程设置")
        assertTrue(site.nativeForm(card))
        assertTrue(site.nativeForm(card.copy(name="附加功能",vodTag="dialog")))
        assertFalse(site.nativeForm(card.copy(vodTag="folder")))
        assertFalse(site.nativeForm(card.copy(vodTag="video")))
        assertFalse(site.nativeForm(card.copy(year="2024")))
        assertFalse(site.nativeForm(card.copy(site="foreign")))
        assertFalse(site.nativeForm(card.copy(lines=listOf(Line("A",listOf(Episode("1","a")))))))
        assertFalse(site.copy(fromPeer=true).nativeForm(card))
        assertFalse(site.settingsDirectory)
        assertTrue(DirectoryGesture.card().local)
        assertFalse(DirectoryGesture.remote().local)
        assertFalse(DirectoryGesture.remote().form)
    }

    @Test fun commonAdaptersDoNotDependOnRepositoryOrDisplayName() {
        for (suffix in listOf("","GuArD","CAT","Amns")) {
            assertEquals(SiteTool.Push,directory("PushAgent$suffix").hostTool())
            assertEquals(SiteTool.Cloud,directory("MyPan$suffix").hostTool())
            assertTrue(directory("FishConfig$suffix").settingsDirectory)
            assertFalse(directory("ConfigCenter$suffix").offersSearch)
            assertTrue(directory("FishDrive$suffix").offersSearch)
            assertTrue(directory("PianDan$suffix").recommendationShelf)
            assertTrue(directory("NewDouBan$suffix").ownRecommendations)
            val wallpaper = directory("Wallpaper$suffix")
            assertTrue(wallpaper.wallpaperDirectory)
            assertFalse(wallpaper.offersSearch)
            assertFalse(wallpaper.copy(fromPeer=true).wallpaperDirectory)
            assertTrue(directory("Mogg$suffix").needsWindow("player","线路1"))
            assertFalse(directory("Mogg$suffix").needsWindow("home","网盘"))
            assertFalse(directory("Mogg$suffix").copy(fromPeer=true).needsWindow("player","网盘"))
        }
    }

    @Test fun emptyProviderShortcutsOnlyOpenTheirOwnLocalAccountManager() {
        for ((family,provider) in mapOf("PanAli" to Provider.ALI,"PanUC" to Provider.UC,"PanBaidu" to Provider.BAIDU,
            "PanQuark" to Provider.QUARK,"Emby" to Provider.EMBY,"EmbyDiy" to Provider.EMBY,
            "Jellyfin" to Provider.JELLY,"AList" to Provider.DAV,"WebDAV" to Provider.DAV)) {
            for (suffix in listOf("","Guard","Amns","CAT")) {
                val site=directory(family+suffix)
                assertEquals(provider,site.protocol.provider)
                assertEquals(if (provider.server) SiteTool.Server else SiteTool.Cloud, site.hostTool())
                assertFalse(site.offersSearch)
                assertEquals(SiteTool.None,site.copy(fromPeer=true).hostTool())
                assertEquals(SiteTool.None,site.copy(ext="https://catalog.example/films.json").hostTool())
                assertEquals(SiteTool.None,site.copy(ext=org.json.JSONObject().put("root","own")).hostTool())
                assertEquals(SiteTool.None,site.copy(categories=listOf("片单")).hostTool())
                assertEquals(SiteTool.None,site.copy(playUrl="https://catalog.example/play=").hostTool())
            }
        }
        assertEquals(SiteTool.None,directory("PanWebShare").hostTool())
        assertEquals(SiteTool.None,directory("MyAllAmns").hostTool())
    }

    @Test fun prefixSubstringAndUrlsNeverGrantSpecialTreatment() {
        for (id in listOf("WallpaperVideo","LocalMovie","FishDriveFilms","PushCATGuard","XConfig","MovieWogg","MyAllAmns","PanSearch")) {
            val site = directory(id).copy(name="设置和网盘")
            assertEquals(id,DirectoryProtocol.Standard,site.protocol)
            assertEquals(SiteTool.None,site.hostTool())
            assertFalse(site.settingsDirectory)
        }
        val regular = directory("Push")
        assertEquals(DirectoryProtocol.Standard,regular.copy(type=1).protocol)
        assertEquals(DirectoryProtocol.Standard,regular.copy(api="https://example.org/csp_Push").protocol)
        assertEquals(SiteTool.None,regular.copy(fromPeer=true).hostTool())
        assertEquals(SiteTool.None,directory("LocalCAT").copy(ext="https://example.org/path").hostTool())
    }
}
