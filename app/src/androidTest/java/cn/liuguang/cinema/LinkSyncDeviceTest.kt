package cn.liuguang.cinema

import android.content.Context
import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.link.*
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Real Keystore and merge path with disposable preferences, no account or transport. */
class LinkSyncDeviceTest {
    private val peer = Peer("192.168.1.2","b".repeat(64),"同步测试","c".repeat(64))
    private fun isolated(test: suspend (Context, Vault, Catalog) -> Unit) {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.DEBUG && app.packageName.endsWith(".debug"))
        val root = File(app.cacheDir,"qa-link-sync-" + System.nanoTime())
        check(root.mkdir())
        val context = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir() = root
        }
        val store = Vault(context)
        val catalog = Catalog(context,store)
        try {
            runBlocking {
                store.put("link.peer",peer.json())
                store.put("link.enabled",true)
                catalog.load()
                test(context,store,catalog)
            }
        } finally {
            catalog.dispose()
            try { runBlocking { store.flush() } } finally { root.deleteRecursively() }
        }
    }

    private fun open(store: Vault, catalog: Catalog, direction: SyncDirection): DeviceSync {
        DeviceSync.update(store) { it.copy(direction = direction) }
        return DeviceSync(store,catalog,peer,MutableStateFlow("")).apply {
            negotiated(SyncGrant(options.scopes,direction,false))
        }
    }

    private fun request(direction: SyncDirection, vararg rows: SyncRow) =
        JSONObject().put("clock",System.currentTimeMillis()).put("syncDirection",direction.bits)
            .put("scopes",PREFERENCES).put("skipReplyRows",direction == SyncDirection.COMPUTER_TO_PHONE)
            .put("rows",JSONArray(rows.map { it.json() }))

    @Test fun nativeEntryOnlyOfferedForOriginalSharedCardAndTakenOnce() = isolated { _, store, catalog ->
        val unique = java.util.UUID.randomUUID().toString()
        val source = """{"spider":"https://example.org/qa-$unique.jar","sites":[
            {"key":"qa-$unique","name":"接力测试","type":3,"api":"csp_ScanStages"}]}"""
        val repo = catalog.import("https://example.org/qa-$unique.json",source,"接力测试").entries.single()
        val site = repo.sites.single()
        try {
            catalog.trust(site,catalog.review(site,cn.liuguang.cinema.catalog.controlledComponentArchive()))
            catalog.shareActions(site,checkNotNull(catalog.interactionScope(site)))
            val raw = """{"type":"msg","actionId":"local_only","item":42,"msg":"请在应用内操作"}"""
            var clicks = 0
            val link = LinkedInteraction(catalog,store,requestLocal = { request,valid ->
                assertTrue(valid())
                assertSame(site,request.site)
                assertEquals(raw,request.payload)
                clicks++
                LinkedLocalEntry.Receipt.Taken
            })
            val card = checkNotNull(link.card(site,Film(site.hash,raw,"工具"))).removePrefix(LinkedInteraction.MARKER)
            val notice = link.notice(site,raw).getJSONArray("list").getJSONObject(0)
                .getString("vod_id").removePrefix(LinkedInteraction.MARKER)
            suspend fun open(id: String, enabled: Boolean) = link.execute(site,id,emptyMap(),enabled)
                .also { link.validate(site,it) }.getJSONObject("interaction")
            assertFalse(open(card,false).has("phoneEntry"))
            assertFalse(open(notice,true).has("phoneEntry"))
            val rawForm = """{"type":"input","fields":[{"id":"password","label":"密码","value":"phone-local-value"}]}"""
            val form = Film(site.hash,rawForm,"本机设置")
            val action = checkNotNull(link.card(site,form)).removePrefix(LinkedInteraction.MARKER)
            val privateForm = open(action,true)
            assertTrue(privateForm.getBoolean("phone"))
            assertFalse(privateForm.has("phoneEntry"))
            assertTrue(privateForm.getJSONArray("fields").getJSONObject(0).getBoolean("private"))
            assertFalse(privateForm.toString().contains("phone-local-value"))
            val view = open(card,true)
            assertTrue(view.getBoolean("phone"))
            assertFalse(view.toString().contains("local_only"))
            val handle = view.getString("phoneEntry").removePrefix(LinkedInteraction.MARKER)
            assertTrue(link.awaitsPhone(site,handle))
            val confirmed = mapOf(LinkedInteraction.CONFIRMED to "1")
            assertEquals("phone",runCatching { link.execute(site,handle,confirmed) }.exceptionOrNull()?.message)
            assertEquals("confirmation",runCatching { link.execute(site,handle,emptyMap(),true) }.exceptionOrNull()?.message)
            assertEquals("confirmation",runCatching {
                link.execute(site,handle,confirmed + ("f0" to "unused"),true)
            }.exceptionOrNull()?.message)
            assertEquals(0,clicks)
            val reply = link.execute(site,handle,confirmed,true).getJSONObject("interaction")
            assertTrue(reply.getBoolean("terminal"))
            assertFalse(reply.toString().contains("local_only"))
            assertEquals("expired",runCatching { link.execute(site,handle,confirmed,true) }.exceptionOrNull()?.message)
            coroutineScope {
                val entries = LinkedLocalEntry()
                val session = Any()
                val waiting = LinkedInteraction(catalog,store,requestLocal = { request,valid ->
                    entries.offer(session,request,valid)
                })
                val original = checkNotNull(waiting.card(site,Film(site.hash,raw,"工具")))
                    .removePrefix(LinkedInteraction.MARKER)
                val id = waiting.execute(site,original,emptyMap(),true).getJSONObject("interaction")
                    .getString("phoneEntry").removePrefix(LinkedInteraction.MARKER)
                val pending = launch { waiting.execute(site,id,confirmed,true) }
                val item = withTimeout(5000) { checkNotNull(entries.pending.first { it != null }) }
                pending.cancelAndJoin()
                assertNull(entries.pending.value)
                assertFalse(entries.take(item,true) { error("cancelled request opened") })
                assertEquals("expired",runCatching { waiting.execute(site,id,confirmed,true) }.exceptionOrNull()?.message)
            }
            val stale = open(card,true).getString("phoneEntry").removePrefix(LinkedInteraction.MARKER)
            catalog.shareActions(site,null)
            assertEquals("interaction-permission",runCatching {
                link.execute(site,stale,confirmed,true)
            }.exceptionOrNull()?.message)
            assertEquals(1,clicks)
        } finally { catalog.remove(repo) }
    }

    @Test fun changingQrUsesOnlyItsOwnHandleAndDiscardsExpiredCodes() = isolated { _, store, catalog ->
        val unique = java.util.UUID.randomUUID().toString()
        val source = """{"spider":"https://example.org/qa-$unique.jar","sites":[
            {"key":"qa-$unique","name":"两次扫码","type":3,"api":"csp_ScanStages"}]}"""
        val repo = catalog.import("https://example.org/qa-$unique.json",source,"两次扫码").entries.single()
        val site = repo.sites.single()
        try {
            catalog.trust(site,catalog.review(site,cn.liuguang.cinema.catalog.controlledComponentArchive()))
            catalog.shareActions(site,checkNotNull(catalog.interactionScope(site)))
            val link = LinkedInteraction(catalog,store)
            fun token(view: JSONObject, index: Int = 0) = view.getJSONArray("options").getJSONObject(index)
                .getString("id").removePrefix(LinkedInteraction.MARKER)
            val confirmed = mapOf(LinkedInteraction.CONFIRMED to "1")
            suspend fun next(view: JSONObject) = link.execute(site,token(view),confirmed)
                .also { link.validate(site,it) }.getJSONObject("interaction")
            val rows = JSONArray((0..16).map { JSONObject().put("id","setting$it").put("value","local_marker_$it") })
            for (raw in listOf(
                JSONObject().put("type","input").put("actionId","save").put("fields",rows).toString(),
                """{"type":"msg","actionId":"open","msg":"请在应用内操作"}"""
            )) {
                val phone = link.presentation(site,raw).getJSONObject("interaction")
                assertTrue(phone.getBoolean("phone"))
                assertFalse(phone.toString().contains("local_marker"))
                assertEquals("",phone.getString("submit"))
                assertEquals(0,phone.getJSONArray("fields").length())
                assertEquals(0,phone.getJSONArray("options").length())
            }
            val first = link.presentation(site,"""{"type":"qr","title":"首轮","qrcode":"local_inert_first",
                "poll":"first-status","refresh":"must-not-repeat"}""").getJSONObject("interaction")
            assertFalse(first.toString().contains("first-status"))
            assertEquals(2,first.getJSONArray("options").length())
            assertEquals("confirmation",runCatching { link.execute(site,token(first),emptyMap()) }.exceptionOrNull()?.message)
            val waiting = next(first)
            assertEquals("local_inert_first",waiting.getString("qr"))
            assertFalse(waiting.getBoolean("nextScan"))
            assertEquals("expired",runCatching { next(first) }.exceptionOrNull()?.message)
            assertEquals("expired",runCatching { link.execute(site,token(first,1),confirmed) }.exceptionOrNull()?.message)
            val second = next(waiting)
            assertEquals("local_inert_second",second.getString("qr"))
            assertTrue(second.getBoolean("nextScan"))
            assertFalse(second.toString().contains("local_inert_first"))
            val end = next(second)
            assertTrue(end.getBoolean("terminal"))
            assertEquals("",end.getString("qr"))
            assertEquals(0,end.getJSONArray("options").length())
            catalog.shareActions(site,null)
            assertFalse(link.available(site))
        } finally { catalog.remove(repo) }
    }

    @Test fun oneWayPreferencesRequireConsentAndCannotEcho() = isolated { context, store, catalog ->
        val outgoing = SyncDirection.PHONE_TO_COMPUTER
        val incoming = SyncDirection.COMPUTER_TO_PHONE
        store.put("link.scopes",PREFERENCES)
        store.put("next",false)
        val at = store.preferenceSnapshot().getValue("next").at
        val edit = SyncRow(PREFERENCES,"next",at+1,value = "true")
        val originalChanges = store.syncChanges.value
        val source = open(store,catalog,outgoing)
        val sent = source.accept(request(outgoing))
        assertTrue(sent.getJSONArray("rows").objects().map(SyncRow::read).any {
            it.id == "next" && it.at == at && it.value == "false"
        })
        source.delivered()
        try { source.accept(request(outgoing,edit)); fail("A send-only phone accepted a reverse write") }
        catch (_: IllegalArgumentException) { }
        assertFalse(store.flag("next"))
        val target = open(store,catalog,incoming)
        try { target.accept(request(incoming,edit).put("skipReplyRows",false)); fail("A disabled snapshot was requested") }
        catch (_: IllegalArgumentException) { }
        assertFalse(store.flag("next"))
        val result = target.accept(request(incoming,edit))
        assertEquals(1,result.getInt("applied"))
        assertEquals(0,result.getJSONArray("rows").length())
        assertEquals(0,result.getInt("remaining"))
        target.delivered()
        assertTrue(store.flag("next"))
        assertEquals(0,target.accept(request(incoming,edit)).getInt("applied"))
        target.delivered()
        assertEquals(1L,store.syncedPreferences.value)
        assertEquals(originalChanges,store.syncChanges.value)
        store.flush()
        val restored = Vault(context)
        assertTrue(restored.flag("next"))
        assertEquals(SyncOptions(PREFERENCES,incoming),DeviceSync.selected(restored))
        assertNull(restored.string("link.scopes").toIntOrNull())
        restored.flush()
        store.put("next",false)
        assertEquals(0,target.accept(request(incoming,edit)).getInt("applied"))
        target.delivered()
        assertFalse(store.flag("next"))
        // Returning to the same choice must not revive a pre-revocation session.
        DeviceSync.update(store) { it.copy(direction = outgoing) }
        assertThrows(CancellationException::class.java) { source.checkCurrent() }
        assertThrows(CancellationException::class.java) { target.checkCurrent() }
    }

    @Test fun repositoryCommitRechecksAuthorizationAndNeverTriggersAnEcho() = isolated { _, store, catalog ->
        val direction = SyncDirection.COMPUTER_TO_PHONE
        store.put("link.scopes",REPOS or HISTORY)
        val stale = open(store,catalog,direction)
        val repo = CatalogCodec.repository("https://example.org/linked.json","同步回归",
            JSONObject("""{"sites":[{"key":"sync","name":"同步","type":1,"api":"https://example.org/catalog"}]}"""),fromPeer = true)
        store.put("private",true)
        assertEquals(REPOS,DeviceSync.scope(store))
        store.put("private",false)
        assertEquals(REPOS or HISTORY,DeviceSync.scope(store))
        try {
            catalog.appendLinked(listOf(repo),authorize = stale::checkCurrent)
            fail("Revoked synchronization wrote to the catalog")
        } catch (_: CancellationException) { }
        assertTrue(catalog.entries.value.isEmpty())
        assertEquals(0,store.array("repos").length())
        val active = open(store,catalog,direction)
        val before = store.syncChanges.value
        assertEquals(1,catalog.appendLinked(listOf(repo),authorize = active::checkCurrent))
        assertEquals(before,store.syncChanges.value)
        assertTrue(catalog.entries.value.single().sites.single().fromPeer)
        store.put("bili.session","fixture")
        assertThrows(CancellationException::class.java) { active.checkCurrent() }
    }

    @Test fun progressIsBoundedAndNeverReplaysRemoteEditsOrPrivateSessions() = isolated { _, store, catalog ->
        val repo = CatalogCodec.repository("https://example.org/progress.json","进度",
            JSONObject("""{"sites":[{"key":"series","name":"播放记录","type":1,"api":"https://example.org/catalog"}]}"""))
        catalog.appendLinked(listOf(repo))
        val site = repo.sites.single().hash
        assertEquals(0,DeviceSync.selected(store).scopes)
        store.put("link.scopes",HISTORY or FAVORITES)
        val endpoint = DeviceSync(store,catalog,peer,MutableStateFlow("")).apply {
            negotiated(SyncGrant(options.scopes,SyncDirection.BOTH,false,true))
        }
        fun recent(vararg rows: SyncRow) = request(SyncDirection.BOTH,*rows).put("progress",true).put("scopes",HISTORY)
        val film = Film(site,"movie","真实本地存储",lines=listOf(Line("主线",listOf(Episode("第一集","opaque")))))
        val play = Playback(film)
        val normal = store.syncChanges.value
        val cursor = "6:3:"+"f".repeat(64)
        store.put("link.sendCursor",cursor)
        store.record(play,2_100,12_000)
        assertTrue(withTimeout(2_000) { endpoint.progressChanges.first() } > 0L)
        assertEquals(normal,store.syncChanges.value)
        val page = endpoint.accept(recent())
        val sent = page.getJSONArray("rows")
        assertEquals(1,sent.length())
        val row = SyncRow.read(sent.getJSONObject(0))
        assertEquals(HISTORY,row.scope)
        assertEquals(2_100L,row.position)
        assertFalse(page.toString().contains("opaque"))
        assertEquals(1,endpoint.accept(recent()).getJSONArray("rows").length())
        endpoint.delivered()
        assertEquals(cursor,store.string("link.sendCursor"))
        assertEquals(0,endpoint.accept(recent()).getJSONArray("rows").length())
        endpoint.delivered()
        val before = store.historyChanges.value
        val newer = row.copy(at=row.at+10,position=7_200)
        val update = endpoint.accept(recent(newer))
        assertEquals(1,update.getInt("applied"))
        assertEquals(0,update.getJSONArray("rows").length())
        endpoint.delivered()
        assertEquals(before,store.historyChanges.value)
        assertEquals(7_200L,store.resume(film,"第一集").position)
        assertEquals(0L,play.start)
        assertEquals(0,endpoint.accept(recent(row)).getInt("applied"))
        endpoint.delivered()
        assertEquals(7_200L,store.resume(film).position)
        val receiver = DeviceSync(store,catalog,peer,MutableStateFlow("")).apply {
            negotiated(SyncGrant(HISTORY,SyncDirection.COMPUTER_TO_PHONE,false,true))
        }
        store.record(play,8_500,12_000)
        assertNull(withTimeoutOrNull(240) { receiver.progressChanges.first() })
        receiver.requestProgress()
        assertTrue(withTimeout(2_000) { receiver.progressChanges.first() } > 0L)
        val stale = recent().put("clock",System.currentTimeMillis() - 120_000)
        assertTrue(runCatching { endpoint.accept(stale) }.exceptionOrNull() is IllegalArgumentException)
        store.put("private",true)
        assertEquals(FAVORITES,DeviceSync.scope(store))
        assertTrue(runCatching { endpoint.accept(recent()) }.exceptionOrNull() is CancellationException)
        store.record(play,10_000,12_000)
        assertEquals(8_500L,store.resume(film).position)
        store.put("private",false)
        assertTrue(runCatching { endpoint.accept(recent()) }.exceptionOrNull() is CancellationException)
    }

    @Test fun fullHistoryDefersOlderRowsAndConfirmsOnlyDeliveredPages() = isolated { _, store, catalog ->
        val direction = SyncDirection.COMPUTER_TO_PHONE
        val repo = CatalogCodec.repository("https://example.org/history.json","历史回归",
            JSONObject("""{"sites":[{"key":"series","name":"历史","type":1,"api":"https://example.org/catalog"}]}"""))
        catalog.appendLinked(listOf(repo))
        val site = repo.sites.single().hash
        store.put("link.scopes",HISTORY)
        store.put("history",JSONArray((1..300).map { index ->
            val item = Film(site,"show-$index","作品$index")
            item.bookmark().put("identity",item.identity).put("updated",1000 + index)
        }))
        val target = open(store,catalog,direction)
        val old = SyncRow(HISTORY,"outside",10,site,"旧记录","主线","第一集",1000,9000)
        val result = target.accept(request(direction,old).put("scopes",HISTORY))
        assertEquals(0,result.getInt("applied"))
        assertEquals(1,result.getInt("deferred"))
        assertEquals(0,result.getJSONArray("rows").length())
        target.delivered()
        assertEquals(300,store.array("history").length())
        assertFalse(store.json("progress").has(old.filmId))
        assertFalse(store.json("link.seen").has(old.identity))
        val sender = open(store,catalog,SyncDirection.PHONE_TO_COMPUTER)
        val page = sender.accept(request(SyncDirection.PHONE_TO_COMPUTER).put("scopes",HISTORY))
        assertEquals(300,page.getJSONArray("rows").length())
        assertEquals(0,store.json("link.seen").length())
        sender.delivered()
        assertEquals(300,store.json("link.seen").length())
    }

    @Test fun visibleHistoryRetainsResumeAndSourceRestrictionsAtCapacity() = isolated { _, store, catalog ->
        val direction = SyncDirection.COMPUTER_TO_PHONE
        val repo = CatalogCodec.repository("https://example.org/library.json","播放记录",
            JSONObject("""{"sites":[{"key":"series","name":"历史","type":1,"api":"https://example.org/catalog"}]}"""),
            fromPeer = true)
        catalog.appendLinked(listOf(repo))
        val site = repo.sites.single().hash
        val row = SyncRow(HISTORY,"series-1",2000,site,"作品","主线","第31集",8000,10000)
        val progress = JSONObject()
        for (index in 1..2170) progress.put("other-$index",JSONObject().put("updated",5000 + index))
        for (index in 1..30) progress.put(row.filmId + ":" + "第${index}集".sha256(),
            JSONObject().put("updated",3000 + index))
        store.put("progress",progress)
        store.put("link.scopes",HISTORY)
        val target = open(store,catalog,direction)
        val result = target.accept(request(direction,row).put("scopes",HISTORY))
        assertEquals(1,result.getInt("applied"))
        target.delivered()
        val retained = store.json("progress")
        assertEquals(2200,retained.length())
        assertEquals(30,retained.keys().asSequence().count { it.startsWith(row.filmId + ":") })
        assertEquals(row.position,retained.getJSONObject(row.filmId).getLong("position"))
        assertEquals(row.position,retained.getJSONObject(row.filmId + ":" + row.episode.sha256()).getLong("position"))
        assertTrue(store.array("history").getJSONObject(0).getBoolean("publicOnly"))
    }
}
