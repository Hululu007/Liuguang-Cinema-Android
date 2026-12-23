package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.needsWindow
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.link.*
import cn.liuguang.cinema.player.*
import cn.liuguang.cinema.widgets.*
import cn.liuguang.cinema.ui.opticsFresnel
import cn.liuguang.cinema.ui.indexedEpisodes
import org.json.*
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.util.Base64

class CinemaRegressionTest {
    private val host = "https://example.org/films/list.json"
    private val key = "a".repeat(64)
    @Test fun playbackTimersUseElapsedTimeAndDoNotDoubleCountCredits() {
        val plan = ViewingPlan()
        plan.stopIn(3,1200)
        assertFalse(plan.due(4200))
        assertEquals(3,plan.minutesLeft)
        assertTrue(plan.due(181200))
        assertFalse(plan.due(181201))
        plan.stopAfter(2)
        assertFalse(plan.finishEpisode())
        assertFalse(plan.finishEpisode())
        assertEquals(1,plan.remaining)
        plan.stopAfter(1)
        assertTrue(plan.finishEpisode())
        plan.markA(1000)
        assertFalse(plan.markB(1111))
        assertTrue(plan.markB(3100))
        assertNull(plan.repeatAt(3050,2000))
        assertEquals(1000L,plan.repeatAt(3110,2050))
        assertNull(plan.repeatAt(3190,2220))
        plan.resetLoop()
        assertNull(plan.repeatAt(5000,5000))
    }
    @Test fun episodeMarkersRespectShortClipsAndRange() {
        val marks = EpisodeTiming(9500,3000)
        assertEquals(0L,marks.start(10000))
        assertEquals(9500L,marks.start(25000))
        assertEquals(22000L,marks.credits(25000))
        assertEquals(0L,marks.credits(12000))
        assertEquals(95000L,EpisodeTiming(percentage=95.0).credits(100000))
        assertEquals(0L,EpisodeTiming(from=120000).credits(100000))
        assertEquals(0L,marks.credits(-1))
    }
    @Test fun episodeNavigationDoesNotCarryTimeAcrossAmbiguousNames() {
        val line = Line("main",(1..1000).map { Episode("第${it}集","movie.mp4") })
        assertEquals(listOf(1),indexedEpisodes(line,"2",true))
        assertEquals(999,indexedEpisodes(line,"",true).first())
        assertTrue(indexedEpisodes(line,"1001",false).isEmpty())
        val alternate = Line("other",listOf(line.episodes[15],line.episodes[15]))
        val film = Film("site","1","A",lines=listOf(alternate,line))
        assertEquals(1 to 15,matchEpisode(film,"other","第16集"))
        assertNull(matchEpisode(film.copy(lines=listOf(alternate)),"other","第16集"))
        assertNull(matchEpisode(film,"main","彩蛋"))
    }
    @Test fun normalizedEpisodesAndFeatureLinesKeepTheSamePart() {
        val film = Film("site","id","灯塔",lines = listOf(
            Line("A",listOf(Episode("第 01 集","a1"),Episode("第二集","a2"))),
            Line("B",listOf(Episode("EP01","b1"),Episode("02","b2")))))
        assertEquals(1 to 0,matchEpisode(film,"B","第１集",onlyLine = 1))
        assertEquals(1 to 1,matchEpisode(film,"B","第二集",onlyLine = 1))
        assertEquals(1 to 0,matchEpisode(film,"B","[5.55MB] 第1集.mp4",onlyLine = 1))
        assertEquals("episode:1:2",episodeKey("[10.65 MiB] 第2集.mkv"))
        assertEquals("episode:2:1",episodeKey("[2.5GB] S02E01.ts"))
        assertNull(matchEpisode(film,"B","S02E01",onlyLine = 1))
        assertNull(matchEpisode(film,"B","预告",onlyLine = 1))
        assertNull(matchEpisode(film.copy(lines = listOf(Line("B",listOf(Episode("01","a"),Episode("第1集","b"))))),"B","EP01"))
        val movie = film.copy(lines = listOf(Line("A",listOf(Episode("正片","a"))),Line("B",listOf(Episode("1080P","b")))))
        assertEquals(1 to 0,matchEpisode(movie,"B","正片",onlyLine = 1))
        assertNull(matchEpisode(movie.copy(lines = listOf(Line("B",listOf(Episode("预告","b"))))),"B","正片"))
        assertNull(matchEpisode(film.copy(lines = film.lines + movie.lines),"B","正片",onlyLine = 3))
    }
    @Test fun wallpaperRejectsPrivateTargetsTraversalAndOversizedImages() {
        val public = "https://example.org/cover.jpg"
        fun card(source: String) = Film("images","content://private/id","壁纸",source,wide=public)
        for (address in listOf("file:///cache/item","//localhost/test","http://192.168.1.1/a",
            "http://127.0.0.1/b","https://user:secret@example.org/c","content://item/1",public)) {
            assertEquals(listOf(public),RoomWallpaper.candidates(card(address)))
        }
        assertEquals(1,RoomWallpaper.sample(1920,1080))
        assertEquals(2,RoomWallpaper.sample(3840,2160))
        assertEquals(4,RoomWallpaper.sample(7680,4320))
        for (pair in listOf(0 to 10,1 to -1,16384 to 16384,Int.MAX_VALUE to 1))
            assertTrue(runCatching { RoomWallpaper.sample(pair.first,pair.second) }.isFailure)
        val root = java.io.File("fixtures")
        assertNull(RoomWallpaper.file(root,"wallpaper:../outside"))
        assertEquals(root,RoomWallpaper.file(root,"wallpaper:" + "f".repeat(32))?.parentFile)
    }

    @Test fun searchExcludesActionsButKeepsRealLibrariesAndLookalikes() {
        fun site(api: String) = Site("https://example.org/r",api,"设置 · 壁纸库",3,api)
        for (name in listOf("csp_Config","csp_ConfigCAT","csp_FishConfig","csp_Push","csp_AAConfigAmns","csp_LocalFile")) {
            assertFalse(name,site(name).offersSearch)
        }
        for (name in listOf("csp_Wallpaper","csp_WPbzmAmns")) {
            assertTrue(site(name).wallpaperDirectory)
            assertFalse(site(name).offersSearch)
            assertFalse(site(name).copy(fromPeer=true).wallpaperDirectory)
            assertFalse(site(name).copy(type=1).wallpaperDirectory)
        }
        val library = site("csp_FishDrive")
        assertTrue(library.offersSearch)
        assertFalse(library.copy(searchable=false).offersSearch)
        assertTrue(site("csp_WallpaperVideo").offersSearch)
        assertTrue(site("csp_Local").copy(ext="https://example.org/library.json").offersSearch)
        assertEquals(listOf(library),searchOrder(listOf(site("csp_ConfigCAT"),library),null,emptyList(),emptyMap()))
    }

    @Test fun providerDirectoryUsesOnlyUnambiguousSettingsWithoutChangingAccountType() {
        val settings = Site("https://example.org/site","menu","设置",3,"csp_Config")
        for (name in listOf("PanXunlei","PanGuangya","PanTianyi","Pan123","Pan123CAT")) {
            val drive = settings.copy(key="drive",api="csp_$name")
            assertEquals(SiteTool.None,drive.hostTool())
            assertSame(settings,drive.driveSettings(listOf(drive,settings)))
            for (unsafe in listOf(settings.copy(source="https://other.example/site"),settings.copy(fromPeer=true),
                settings.copy(api="csp_ConfigExtra"))) assertNull(drive.driveSettings(listOf(drive,unsafe)))
            assertNull(drive.driveSettings(listOf(drive,settings,settings.copy(key="another"))))
            assertNull(drive.driveSettings(listOf(drive.copy(),settings)))
            val linked = drive.copy(fromPeer=true)
            assertNull(linked.driveSettings(listOf(linked,settings)))
        }
        val drive = settings.copy(key="drive",api="csp_Pan123")
        val folder = DirectoryFolder(settings,Film(settings.hash,"",settings.name),0,returnDrive=drive)
        val item = Film(settings.hash,"login","账号",vodTag="action")
        val rows = folder.settingsRows(CatalogPage(listOf(Category("login","登录"),
            Category("login","重复"),Category("","空项"),Category("{\"actionId\":1}","伪目录")),listOf(item)))
        assertEquals(2,rows.films.size)
        assertSame(item,rows.films.first())
        assertTrue(rows.films.last().isCatalogFolder)
        assertEquals(settings.hash,rows.films.last().site)
    }

    @Test fun directoryCardsKeepTheirOriginAcrossHomeAndSearch() {
        val normal = Site("https://example.org/site","film","壁纸",3,"csp_Video")
        val wall = normal.copy(key="wp",api="csp_Wallpaper")
        val shelf = normal.copy(key="titles",api="csp_Douban")
        val film = Film(normal.hash,"101","同名")
        val action = film.copy(vodTag="action")
        val folder = film.copy(vodTag="folder")
        assertEquals(CatalogTarget.Video,film.target(normal))
        assertEquals(CatalogTarget.Video,film.target(wall))
        assertEquals(CatalogTarget.Action,action.target(normal))
        assertEquals(CatalogTarget.Wallpaper,action.copy(site=wall.hash).target(wall))
        assertEquals(CatalogTarget.Folder,folder.copy(site=wall.hash).target(wall))
        assertEquals(CatalogTarget.Title,film.copy(site=shelf.hash).target(shelf))
        assertTrue(normal.toolPage(listOf(folder,action)))
        assertTrue(wall.toolPage(emptyList()))
        assertFalse(normal.toolPage(emptyList()))
        assertFalse(normal.toolPage(listOf(action,film)))
    }

    @Test fun hostToolsUseExactProtocolIdentityAndNeverTakeOverRemoteLibraries() {
        val source = Site("https://example.org/repo","push","普通名称",3,"csp_PushGuard")
        assertEquals(SiteTool.Push,source.hostTool())
        assertEquals(SiteTool.Cloud,source.copy(api = "csp_MyCloudCAT").hostTool())
        assertEquals(SiteTool.Cloud,source.copy(api = "csp_MyPanGuard").hostTool())
        for (name in listOf("csp_AAConfigAmns","csp_PanConfigGuard","csp_ConfigCAT","csp_FishConfig")) {
            val tool = source.copy(api=name,jar="https://repo.example.org/site.jar")
            assertTrue(name,tool.needsWindow("detail",""))
            assertFalse(tool.needsWindow("home",""))
            assertFalse(tool.copy(fromPeer=true).needsWindow("detail",""))
        }
        for (api in listOf("csp_MoggCAT","csp_WoggCAT","csp_FishCloud")) {
            val cloud = source.copy(api=api,jar="https://example.org/site.jar")
            assertTrue(api,cloud.needsWindow("player","资源1"))
            assertFalse(cloud.needsWindow("detail",""))
            assertFalse(cloud.copy(fromPeer=true).needsWindow("player","夸克"))
        }
        val status = cn.liuguang.cinema.catalog.DirectoryDetailResult
        assertEquals(status.EMPTY,status.encode("",false))
        assertEquals(status.CLOSED,status.encode(" ",true))
        assertEquals("{}",status.encode("{}",true))
        assertEquals(status.CLOSED,status.action(" ",true,""))
        assertEquals("{}",status.action("{}",true,"已提示"))
        assertEquals("请登录",org.json.JSONObject(status.action("",true,"请登录")).getString("msg"))
        assertEquals("站点未返回操作结果，请刷新核对",org.json.JSONObject(status.action("",false,"")).getString("msg"))
        assertEquals(SiteTool.Files,source.copy(api = "csp_Local").hostTool())
        assertEquals(SiteTool.None,source.copy(api = "csp_Local",ext = "https://example.org/share.json").hostTool())
        assertEquals(SiteTool.None,source.copy(api = "csp_Wogg",name = "我的云盘").hostTool())
        assertEquals(SiteTool.None,source.copy(fromPeer = true).hostTool())
        assertTrue(searchOrder(listOf(source),null,emptyList(),emptyMap()).isEmpty())
    }
    @Test fun completionAndResumePositionMatchDesktopBoundaries() {
        assertTrue(Resume(position = 97_000,duration = 100_000).finished)
        assertFalse(Resume(position = 96_999,duration = 100_000).finished)
        assertFalse(Resume(position = 0,duration = 1000).finished)
        assertFalse(Resume(position = 990,duration = 0).finished)
        assertEquals(99_000L,Resume(position = 110_000,duration = 100_000).resumePosition)
        assertEquals(500L,Resume(position = 1000,duration = 1000).resumePosition)
        assertEquals(41_412L,Resume(position = 41_412,duration = 100_000).resumePosition)
    }
    @Test fun folderIdentityUsesCanonicalContent() {
        val a = Site(host,"x","X",3,"csp_Demo",ext=JSONObject("""{"b":[1,false],"a":"星"}"""))
        val b = a.copy(ext=JSONObject("""{"a":"星","b":[1,false]}"""),name="任意")
        assertEquals(a.hash,b.hash)
        assertNotEquals(a.hash,b.copy(source="https://example.org/other.json").hash)
        assertNotEquals(a.hash,b.copy(ext="changed").hash)
        assertNotEquals(a.hash,b.copy(header=JSONObject().put("User-Agent","test")).hash)
        val config = JSONObject("""{"spider":"./service.jar","sites":[{"api":"csp_Demo","key":"a","type":3,"ext":{"url":"./init.json"}},{"key":"b","type":1,"api":"./api"}]}""")
        val parsed = CatalogCodec.repository(host,"a",config)
        assertEquals("https://example.org/films/service.jar",parsed.sites[0].jar)
        assertEquals("https://example.org/films/init.json",(parsed.sites[0].ext as JSONObject).getString("url"))
        assertEquals("https://example.org/films/api",parsed.sites[1].directApi)
        val copy = JSONObject(config.toString())
        copy.put("sites",JSONArray(config.objects("sites").reversed()))
        assertEquals(CatalogCodec.repository("file:a","a",config).sites.first().hash,
            CatalogCodec.repository("file:b","b",copy).sites.last().hash)
    }
    @Test fun cmsFiltersAndDetailDoNotExecuteScript() {
        val raw = """{"total":41,"limit":20,"class":[{"type_id":1,"type_name":"电影"}],"filters":{"1":[{"key":"year","name":"年代","value":[{"n":"本年","v":"2026"}]}]},"list":[{"vod_id":17,"vod_name":"星","vod_pic":"../cover.jpg","vod_play_from":"高清${'$'}${'$'}${'$'}备用","vod_play_url":"01${'$'}https://example.org/1.mp4#02${'$'}https://example.org/2.mp4${'$'}${'$'}${'$'}01${'$'}private:opaque"}]}"""
        val wrapped = Base64.getEncoder().encodeToString(raw.toByteArray())
        val page = CatalogCodec.parse(CatalogCodec.clean(wrapped),key,base=host)
        assertEquals(3,page.pages)
        assertEquals("2026",page.filtersFor("1").single().options.single().value)
        assertEquals("https://example.org/cover.jpg",page.films.single().picture)
        assertEquals(2,page.films.single().lines.size)
        assertFalse(page.wire(false).toString().contains("vod_play_url"))
        assertFalse(page.wire(true).toString().contains("private:opaque"))
        assertThrows(UserProblem::class.java) { CatalogCodec.parse("""{"msg":"登录"}""",key) }
    }
    @Test fun xmlCannotLoadExternalEntities() {
        val xml = """<rss><list page="1" pagecount="2"><video><id>33</id><name>星</name><dl><dd flag="a">正片${'$'}https://example.org/movie.mp4</dd></dl></video></list></rss>"""
        val page = CatalogCodec.parse(xml,key)
        assertEquals("33",page.films.single().id)
        assertEquals("正片",page.films.single().lines.single().episodes.single().name)
        assertThrows(UserProblem::class.java) { CatalogCodec.parse("<!DOCTYPE rss><rss/>",key) }
    }
    @Test fun queryParametersHaveStableBoundaries() {
        val site = Site(host,"x","X",1,"https://example.org/catalog?token=keep")
        val url = Catalog.buildUrl(site,CatalogRequest("search","中 & #",2))
        assertTrue(url.contains("token=keep"))
        assertTrue(url.contains("pg=2"))
        assertFalse(url.contains("#"))
        assertThrows(IllegalArgumentException::class.java) { CatalogRequest("player") }
        assertThrows(IllegalArgumentException::class.java) { CatalogRequest("search","x".repeat(65537)) }
    }
    @Test fun m3uAndTxtPreserveIndependentGroups() {
        val text = """#EXTM3U x-tvg-url="./guide.xml"
#EXTINF:-1 tvg-id="c" group-title="新闻",同名
channel.m3u8
#EXTINF:-1 tvg-id="c" group-title="新闻",同名
alt.m3u8
体育,#genre#
同名,https://example.org/sports.m3u8
危险,file:///private/file"""
        val data = LiveCodec.parse(text,host)
        assertEquals("https://example.org/films/guide.xml",data.guide)
        assertEquals(2,data.channels.size)
        assertEquals(2,data.channels[0].urls.size)
        assertEquals("体育",data.channels[1].group)
    }
    @Test fun captionAndLyricClocks() {
        val cues = TimedText.captions("1\n00:00:01,500 --> 00:00:03,000\n<b>星</b>\n\n2\n00:00:05.000 --> 00:00:06.000\nLine 2")
        assertEquals("",TimedText.active(cues,1499))
        assertEquals("星",TimedText.active(cues,1500))
        assertEquals("",TimedText.active(cues,3000))
        assertEquals("Line 2",TimedText.active(cues,5050))
        val lyrics = TimedText.captions("[00:05.22][00:08.7]重复\n[00:10.50]下一句")
        assertEquals(3,lyrics.size)
        assertEquals(8700L,lyrics[1].start)
        assertEquals("下一句",TimedText.active(lyrics,10500L))
    }
    @Test fun filterMalformedAndBlockedComments() {
        val xml = """<i><d p="2,1,25,16777215">OK</d><d p="1.2,1,25,16777215">剧透</d></i>"""
        assertEquals(2000L,TimedText.comments(xml,"剧透","").single().start)
        val json = """{"comments":[{"p":"4,1,65280","m":"正常"},{"time":-1,"text":"x"},{"time":1,"text":"跳过1"}]}"""
        assertEquals("正常",TimedText.comments(json,"","跳过[0-9]").single().text)
    }
    @Test fun bufferLimitsHoldAcrossProfiles() {
        for (memory in listOf(32,64,128,256,512))
            for (m in -1..6) for (live in listOf(true,false)) for (weak in listOf(true,false)) {
                val b = BufferPlan.plan(m,live,weak,memory<=128,memory)
                assertTrue(b.start in 1..b.min && b.resume in b.start..b.min && b.min<=b.max)
                assertTrue(b.bytes in 8*1024*1024..128*1024*1024)
                if (live || memory<=128) assertEquals(0,b.back)
            }
        val normal = BufferPlan.plan(2,false,false,false,256)
        val weak = BufferPlan.plan(2,false,true,false,256)
        assertTrue(weak.fraction<normal.fraction && weak.resume>normal.resume && weak.max>normal.max)
        assertTrue(PlaybackOptions(rendering="texture",color="hdr").surface)
        assertFalse(PlaybackOptions(rendering="texture",tunnel=true,decoder="soft").surface)
    }
    @Test fun cacheNeverWarmsTemporaryMedia() {
        val plain = Playback(singleFilm("test","https://example.org/film.mp4",key))
        assertTrue(WarmCache.eligible(plain))
        assertTrue(WarmCache.eligible(plain.copy(film=singleFilm("t","https://example.org/film.mp4?v=1",key))))
        assertTrue(WarmCache.eligible(plain.copy(headers=mapOf("Referer" to "https://example.org/"))))
        val playlist = requireNotNull(PreparedManifest.detect(plain.episode.url,"#EXTM3U\n".toByteArray()))
        assertFalse(WarmCache.eligible(plain.copy(manifest=playlist)))
        assertFalse(WarmCache.eligible(plain.copy(headers=mapOf("Cookie" to "sample"))))
        assertFalse(WarmCache.eligible(plain.copy(live=true)))
        assertFalse(WarmCache.eligible(plain.copy(cacheId="offline")))
        assertFalse(WarmCache.eligible(plain.copy(film=singleFilm("t","https://example.org/film.mp4?access_token=one",key))))
        assertFalse(WarmCache.eligible(plain.copy(film=singleFilm("t","https://example.org/film.mp4?cookie=a",key))))
    }
    @Test fun syncScopeIsAnAllowlist() {
        val item = SyncRow(HISTORY,"film_9",100,site=key,title="新片",position=3100,duration=5000)
        assertTrue(item.valid(HISTORY,101))
        assertFalse(item.valid(PREFERENCES,101))
        assertFalse(item.copy(position=5100).valid(ALL,100))
        assertFalse(item.copy(id="https://example.org/private").valid(ALL,100))
        assertEquals(item,SyncRow.read(item.json()))
        assertTrue(SyncRow(PREFERENCES,"theme",1,value="summerNight").valid(ALL,2))
        for (value in listOf("0.90","1.1259","1.25","1")) assertTrue(SyncRow(PREFERENCES,"scale",1,value=value).valid(ALL,2))
        for (value in listOf("0.89","1.251","1.00003","NaN","1e0")) assertFalse(SyncRow(PREFERENCES,"scale",1,value=value).valid(ALL,2))
        assertFalse(SyncRow(PREFERENCES,"ua",1,value="sensitive").valid(ALL,2))
        assertFalse(SyncRow(PREFERENCES,"link.peer",1,value="true").valid(ALL,2))
        assertFalse(SyncRow(PREFERENCES,"next",90000,value="false").valid(ALL,1))
    }
    @Test fun publicSubscriptionHasNoPrivateOrLocalRoute() {
        assertTrue(SyncRow.publicRepository(host))
        for (u in listOf("file:///data/local","https://localhost/a","https://[::1]/file","http://127.0.0.1/","http://10.0.2.2/api",
            "https://100.64.0.1/a","https://169.254.169.254/a","https://a.example.org:444/b","https://u:p@example.org/a",
            "https://example.org/a?access_token=x","https://example.org/token/value","https://example.org/a#123"))
            assertFalse(u,SyncRow.publicRepository(u))
        assertFalse(Net.publicAddress(InetAddress.getByName("::ffff:192.168.0.1")))
    }
    @Test fun independentShelfBindingsAndConstrainedOptions() {
        val a = Shelf("最新","films",widget="widgetA",digest="hashA",style=0,size=1,params=mapOf("year" to "2025"))
        val b = Shelf("热门","films",widget="widgetB",digest="hashB",style=7,size=2,params=mapOf("year" to "2026"))
        assertNotEquals(a.id,b.id)
        assertEquals(8,Shelf.styles.size)
        assertEquals("2025",a.json().getJSONObject("params").getString("year"))
        val options = listOf(WidgetParam("sort","Sort",listOf(Choice("推荐","hot")),"hot","select","",emptyList()),
            WidgetParam("genre","Genre",emptyList(),"all","constant","sort",listOf("hot")))
        val values = Module("films","Films","load","list",options).form(mapOf("sort" to "invalid","genre" to "hack"),true)
        assertEquals(mapOf("sort" to "hot","genre" to "all"),values)
    }
    @Test fun reflectionRisesAtGrazingAngles() {
        assertEquals(.04258f,opticsFresnel(1f),.00001f)
        assertEquals(1f,opticsFresnel(0f),.00001f)
        assertTrue(opticsFresnel(.12f)>opticsFresnel(.56f))
    }
    @Test fun decoderRecoveryRequiresRepeatedStallsWithData() {
        val meter = DecoderHealth()
        assertFalse(meter.observe(1000,1000,24,12000,1f))
        assertFalse(meter.observe(2000,2000,48,12000,1f))
        assertFalse(meter.observe(6000,2900,69,12000,1f))
        assertTrue(meter.observe(8800,3350,80,12000,1f))
        meter.reset()
        for (step in 1..8) assertFalse(meter.observe(2000L*step,450L*step,11*step,1000,1f))
        for (step in 1..8) assertFalse(meter.observe(20000L+1000L*step,70000L+500L*step,12*step,21000,.5f))
        meter.reset()
        for (step in 1..4) assertFalse(meter.observe(1000L*step,1000L*step,240,30000,1f))
        assertTrue(meter.observe(5000,5000,240,30000,1f))
        assertFalse(meter.observe(6000,45000,240,30000,1f))
    }
    @Test fun changingLinesInvalidatesResolvedStreamAndSubtitles() {
        val a = Line("A", listOf(Episode("一","https://example.org/line-a")))
        val b = Line("B", listOf(Episode("一","https://example.org/line-b")))
        val before = Playback(Film(key,"id","name",lines=listOf(a,b)),resolvedIndex = 0, stream = "https://example.org/resolved",
            subtitle = "old",danmaku = "old",cacheId = "abc")
        val after = before.selectEpisode(1,0,4000)
        assertEquals("https://example.org/line-b",after.episode.url)
        assertEquals(4000L,after.start)
        assertTrue(after.subtitle.isEmpty() && after.danmaku.isEmpty() && after.cacheId.isEmpty())
    }
}
