package cn.liuguang.cinema

import cn.liuguang.cinema.catalog.DirectoryOptions
import cn.liuguang.cinema.catalog.DirectoryOptionLayers
import cn.liuguang.cinema.catalog.SharedDirectoryOption
import cn.liuguang.cinema.catalog.DirectorySettings
import cn.liuguang.cinema.catalog.DirectoryScriptState
import cn.liuguang.cinema.catalog.componentId
import cn.liuguang.cinema.data.Site
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DirectorySettingsTest {
    private fun changes(values: Map<String,Any?>, clear: Boolean = false): String =
        requireNotNull(DirectoryOptions.Edits().apply { record("custom",clear,values) }.changes())

    @Test fun sharedOptionsRequireBothTechnicalNamesAndKnownPublicValues() {
        val settings = mapOf<String,Any>(
            "webdavThreadCount" to 8, "quark.parallel" to true, "cache_bytes" to 32L*1024L*1024L,
            "预读倍数" to 3.5f, "sourceOrder" to "夸克网盘,UC,阿里云盘,百度",
            "source_priority" to linkedSetOf("quark","uc","aliyun","baidu"), "playMode" to "原站",
            "bufferingEnabled" to false, "videoQuality" to "1080p", "自动缓存" to true)
        for ((name,value) in settings) assertTrue(name,SharedDirectoryOption.accepts("settings",name,value))
        val privateOptions = mapOf<String,Any>(
            "uid" to 12,"userId" to 42,"favorite" to true,"history" to 4L,"password" to "normal",
            "displayName" to "auto","cachePath" to "local","cache" to "/data/private",
            "source" to "https://sample.invalid/private","proxy" to "192.0.2.5:8080",
            "quality" to "a@b.example","album" to "自建","mode" to "我的工作区",
            "downloadTask" to 2,"sourceSort" to "quark,private-user","player" to "magnet:?xt=urn:btih:sample",
            "parallel" to 19018812345L,"cache" to 469123456,"sourceOrder" to setOf("ali","private"),
            "search" to "UC","currentTime" to 45L,"personal.enable" to true,"lastSeen" to 1,
            "cacheMode" to "http://192.0.2.1","source.order" to "我的网盘",
            "cache.limit" to Float.POSITIVE_INFINITY,"refreshToken" to "fixture")
        for ((name,value) in privateOptions) assertFalse(name,SharedDirectoryOption.accepts("settings",name,value))
        assertFalse(SharedDirectoryOption.accepts("userProfile","threads",4))
        assertFalse(SharedDirectoryOption.accepts("settings-456789","threads",4))
        assertFalse(SharedDirectoryOption.accepts("settings","futureUnknown",true))
        val record = JSONObject()
        val digest = "a".repeat(64)
        val writer = "b".repeat(64)
        val reader = "c".repeat(64)
        val first = DirectoryOptionLayers(record,digest,writer,emptySet())
        assertTrue(first.update(changes(settings + mapOf("customOther" to "本机","proxy" to "https://sample.invalid/"))))
        val second = DirectoryOptionLayers(record,digest,reader,emptySet())
        assertEquals(settings,DirectoryOptions.restore(second.read())["custom"])
        assertEquals("本机",DirectoryOptions.restore(first.read())["custom"]?.get("customOther"))
        assertEquals("{}",DirectoryOptionLayers(record,"d".repeat(64),reader,emptySet()).read())
        assertFalse(second.update(changes(settings)))
        assertFalse(record.has(reader))
        assertEquals(0,DirectoryOptions.restore(DirectoryOptionLayers(record,digest,reader,setOf("custom")).read()).size)
    }

    @Test fun legacyOverridesNeverMigrateAndOnlyChangedKeysPropagateAcrossGrants() {
        val hash = "1".repeat(64)
        val a = "a".repeat(64)
        val b = "b".repeat(64)
        val c = "c".repeat(64)
        val legacy = DirectoryOptions.merge("{}",changes(mapOf("threads" to 2,"source" to "私人")))
        val record = JSONObject().put(a,JSONObject(legacy))
        fun layer(scope: String) = DirectoryOptionLayers(record,hash,scope,emptySet())
        fun read(scope: String) = DirectoryOptions.restore(layer(scope).read())["custom"].orEmpty()
        assertEquals("{}",layer(b).read())
        // Writing a snapshot together with a real change does not promote old options.
        assertTrue(layer(a).update(changes(mapOf("threads" to 2,"source" to "私人","buffer" to 4L))))
        assertEquals(mapOf("buffer" to 4L),read(b))
        assertTrue(layer(b).update(changes(mapOf<String,Any>("threads" to 6,"buffer" to 8L))))
        assertEquals(2,read(a)["threads"])
        assertEquals(8L,read(a)["buffer"])
        assertEquals(mapOf<String,Any>("threads" to 6,"buffer" to 8L),read(c))
        assertTrue(layer(c).update(changes(mapOf("threads" to 9))))
        // Old clients still see typed mirror values, not a metadata envelope.
        assertEquals(9,DirectoryOptions.restore(record.getJSONObject(b).toString())["custom"]?.get("threads"))
        assertEquals(2,DirectoryOptions.restore(record.getJSONObject(a).toString())["custom"]?.get("threads"))
        assertTrue(layer(c).update(changes(mapOf("threads" to null))))
        assertNull(read(b)["threads"])
        assertEquals(2,read(a)["threads"])
        assertTrue(layer(c).update(changes(emptyMap(),clear=true)))
        assertTrue(read(c).isEmpty())
        assertTrue(read(b).isEmpty())
        assertEquals(mapOf("threads" to 2,"source" to "私人"),read(a))
    }

    @Test fun aDowngradedWriterOrAPrivateValueStopsFollowingTheSharedCopy() {
        val record = JSONObject()
        val digest = "e".repeat(64)
        fun layer(scope: String) = DirectoryOptionLayers(record,digest,scope,emptySet())
        val a = "1".repeat(64)
        val b = "2".repeat(64)
        val c = "3".repeat(64)
        fun mode(scope: String) = DirectoryOptions.restore(layer(scope).read())["custom"]?.get("mode")
        assertTrue(layer(a).update(changes(mapOf("mode" to "auto"))))
        assertEquals("auto",mode(b))
        assertTrue(layer(b).update(changes(mapOf("mode" to "私人模式"))))
        assertEquals("auto",mode(c))
        val altered = DirectoryOptions.merge(record.getJSONObject(a).toString(),changes(mapOf("mode" to "旧版更改")))
        record.put(a,JSONObject(altered))
        assertTrue(layer(c).update(changes(mapOf("mode" to "direct"))))
        assertEquals("旧版更改",mode(a))
        assertEquals("私人模式",mode(b))
        assertEquals("direct",mode(c))
        assertFalse(DirectoryOptionLayers(record,digest,b,setOf("direct")).update(changes(mapOf("mode" to "direct"))))
        assertTrue(layer(c).update(changes(emptyMap(),clear=true)))
        assertEquals("旧版更改",mode(a))
        assertEquals("私人模式",mode(b))
        assertNull(mode(c))
    }

    @Test fun removingOnlyAPrivateOverrideRevealsThePublicDefaultEvenWhenTheValuesMatch() {
        val legacy = DirectoryOptions.merge("{}",changes(mapOf("threads" to 2,"mode" to "auto")))
        val digest = "1".repeat(64)
        val a = "a".repeat(64)
        val b = "b".repeat(64)
        val c = "c".repeat(64)
        val all = JSONObject().put(a,JSONObject(legacy))
        fun layer(scope: String) = DirectoryOptionLayers(all,digest,scope,emptySet())
        fun values(scope: String) = DirectoryOptions.restore(layer(scope).read())["custom"].orEmpty()
        assertTrue(layer(b).update(changes(mapOf("threads" to 8,"mode" to "auto"))))
        assertEquals(2,values(a)["threads"])
        assertTrue(layer(a).update(changes(mapOf("threads" to null,"mode" to null))))
        assertFalse(all.has(a))
        for (owner in listOf(a,b,c)) assertEquals(mapOf("threads" to 8,"mode" to "auto"),values(owner))
        assertTrue(layer(b).update(changes(mapOf("mode" to "direct"))))
        assertEquals("direct",values(a)["mode"])
        assertTrue(layer(a).update(changes(mapOf("mode" to "自定义的私有值"))))
        assertEquals("direct",values(c)["mode"])
        assertTrue(layer(a).update(changes(emptyMap(),clear=true)))
        for (owner in listOf(a,b,c)) assertEquals(mapOf("mode" to "direct"),values(owner))
        assertTrue(layer(c).update(changes(mapOf("mode" to null))))
        for (owner in listOf(a,b,c)) assertTrue(values(owner).isEmpty())
    }

    @Test fun staleEditorSnapshotsNeverReplaceAnotherWorkersChangesButExplicitClearsStillApply() {
        val current = DirectoryOptions.merge("{}",changes(mapOf("threads" to 8,"fast" to true,"preload" to 4)))
        val edits = DirectoryOptions.Edits()
        edits.record("custom",false,mapOf("threads" to 2,"fast" to false),emptySet())
        assertNull(edits.changes())
        edits.record("custom",false,mapOf("threads" to 2,"fast" to false,"preload" to 6),setOf("preload"))
        edits.record("custom",false,mapOf("unrelated" to false,"fast" to null),emptySet())
        val merged = DirectoryOptions.merge(current,requireNotNull(edits.changes()))
        assertEquals(mapOf("threads" to 8,"preload" to 6),DirectoryOptions.restore(merged)["custom"])
        edits.record("custom",true,mapOf("threads" to 2),emptySet())
        val cleared = DirectoryOptions.merge(merged,requireNotNull(edits.changes()))
        assertEquals(mapOf("threads" to 2),DirectoryOptions.restore(cleared)["custom"])
    }

    @Test fun programDefinedOptionsKeepTheirTypesAndOnlyChangedKeysWin() {
        val values = mapOf<String,Any>("fast" to true, "n" to 7, "limit" to Long.MAX_VALUE,
            "ratio" to 2.5f, "title" to "分组一", "modes" to setOf("web","本地"),
            "自定义代理" to "https://example.org:3010/relay", "smallLong" to 1L)
        val initial = DirectoryOptions.merge("{}",changes(values))
        assertEquals(values,DirectoryOptions.restore(initial)["custom"])
        val one = changes(mapOf("n" to 10))
        val other = changes(mapOf("title" to null, "ratio" to 6.0f))
        val result = DirectoryOptions.merge(DirectoryOptions.merge(initial,one),other)
        assertEquals(values - "title" + mapOf("n" to 10,"ratio" to 6.0f),DirectoryOptions.restore(result)["custom"])
        assertEquals("{}",DirectoryOptions.merge(result,changes(emptyMap(),true)))
        val reset = DirectoryOptions.Edits().apply {
            record("custom",false,mapOf("a" to 1))
            record("custom",true,mapOf("b" to 2))
            record("custom",false,mapOf("c" to 3))
        }
        assertEquals(mapOf("b" to 2,"c" to 3),DirectoryOptions.restore(
            DirectoryOptions.merge(initial,requireNotNull(reset.changes())))["custom"])
    }

    @Test fun noCookieOrCredentialFieldEntersAnOptionDeltaOrRestore() {
        val edits = DirectoryOptions.Edits().apply {
            record("custom",false,mapOf("quark_cookie" to "sample", "access_token" to "sample",
                "key" to "SESSDATA=sample", "auth" to "Bearer sample",
                "code" to "lg_site=sample", "label" to "https://user:pass@example.org/",
                "quality" to 8, "mode" to setOf("sample", "BDUSS=fake"),
                "private" to "a".repeat(58), "number" to Float.NaN))
            record("baidu",false,mapOf("cookie" to "sample"))
            record("loginToken",false,mapOf("setting" to "sample"))
        }
        val wire = requireNotNull(edits.changes())
        for (secret in listOf("sample","BDUSS","lg_site","SESSDATA","quark_cookie","access_token","loginToken","user:pass"))
            assertFalse(wire.contains(secret))
        assertEquals(mapOf("custom" to mapOf("quality" to 8)),DirectoryOptions.restore(DirectoryOptions.merge("{}",wire)))
        for (bad in listOf("""{"custom":{"title":["s","SESSDATA=fake"]}}""",
            """{"custom":{"cookie":["s","fake"]}}""", """{"custom":{"title":["untyped",0]}}""",
            """{"custom":{"n":["i",true]}}""", "a".repeat(DirectoryOptions.LIMIT+1))) {
            assertTrue(runCatching { DirectoryOptions.restore(bad) }.isFailure)
        }
        assertTrue(runCatching {
            DirectoryOptions.merge("{}", """{"custom":[false,{"token":["s","fake"]}]}""")
        }.isFailure)
    }

    @Test fun preferencesAreScopedByRepositoryComponentDigestAndGrant() {
        val source = Site("https://example.org/r/1","a","A",3,"csp_One","https://example.org/catalog.jar")
        val digest = "e".repeat(64)
        val batch = "a".repeat(64)
        fun scope(site: Site,sha: String = digest,group: String = batch) =
            DirectorySettings.scope(site.componentId,sha,group)
        assertEquals(scope(source),scope(source.copy(key="b",api="csp_Two")))
        assertNotEquals(scope(source),scope(source.copy(source="https://example.org/r/2")))
        assertNotEquals(scope(source),scope(source.copy(jar="https://example.org/different.jar")))
        assertNotEquals(scope(source),scope(source,"f".repeat(64)))
        assertNotEquals(scope(source),scope(source,group=""))
        assertNotEquals(scope(source),scope(source,group="b".repeat(64)))
    }

    @Test fun unrecognisedFieldsCannotCopyHostValuesOrAccidentallyDeletePreviousSettings() {
        val known = setOf("fakeCredential")
        val initial = DirectoryOptions.merge("{}",changes(mapOf("title" to "旧值","layout" to "列表")))
        val edits = changes(mapOf("title" to "Bearer sample","layout" to "fakeCredential",
            "modes" to setOf("选项","id=fakeCredential"), "fakeCredential" to true,
            "access.pwd" to "short", "otp" to 7, "alias" to "LG_Site%3Dsample",
            "buffer" to 4, "quality" to "蓝光"))
        val result = DirectoryOptions.merge(initial,edits,known)
        assertEquals(mapOf("title" to "旧值","layout" to "列表","buffer" to 4,"quality" to "蓝光"),
            DirectoryOptions.restore(result)["custom"])
        assertFalse(DirectoryOptions.safeScriptState(JSONObject().put("id","x=fakeCredential"),known))
        assertFalse(DirectoryOptions.safeScriptState(JSONObject().put("ref","LG_SITE = demo"),known))
        assertTrue(DirectoryOptions.safeScriptState(JSONObject().put("layout","卡片"),known))
    }

    @Test fun legacyScriptMigrationOnlyKeepsOrdinaryTypedLocalKeys() {
        val previous = JSONObject().put("""["settings","quality"]""","蓝光")
            .put("""["settings","access_token"]""","short")
            .put("""["settings","misc"]""","id=fakeCredential")
            .put("""["settings","proxy"]""","https://example.org/path?sid=demo")
            .put("""["settings","collection"]""",JSONObject())
            .put("untyped","ignored")
        val result = DirectoryOptions.legacyScriptState(previous,setOf("fakeCredential"))
        assertEquals(1,result.length())
        assertEquals("蓝光",result.getString("""["settings","quality"]"""))
        assertFalse(DirectoryScriptState.fresh("a".repeat(64)).optBoolean("upgrade"))
    }
}
