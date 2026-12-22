package cn.liuguang.cinema

import android.content.Context
import android.content.ContextWrapper
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.catalog.componentId
import cn.liuguang.cinema.catalog.SiteCookieCall
import org.json.JSONObject
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** Use the platform Keystore in a fresh debug-only directory. No repository or network needed. */
class VaultDeviceTest {
    private fun withVault(test: suspend (Context,File) -> Unit) {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.DEBUG && app.packageName.endsWith(".debug"))
        val dir = File(app.cacheDir,"qa-vault-" + System.nanoTime())
        val context = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir() = dir
        }
        try { runBlocking { test(context,File(dir,"vault")) } }
        finally { dir.deleteRecursively() }
    }

    @Test fun testPlaybackSettingsPreserveThePreviousClockAndAbsence() = withVault { context, _ ->
        val vault = Vault(context)
        vault.put("weak",false)
        val before = vault.preferenceSnapshot()
        val settings = PlaybackTestSettings()
        settings.set(vault,"weak" to true,"clarity" to true)
        assertNotEquals(before,vault.preferenceSnapshot())
        settings.restore()
        vault.flush()
        assertEquals(before,vault.preferenceSnapshot())
        assertEquals(before,Vault(context).preferenceSnapshot())
    }

    @Test fun logoutDetachesOnlyTheRemovedOwnerEvenAfterSigningInAgain() = withVault { context, _ ->
        val v = Vault(context)
        val site = Site("repo","test","示例",3,"csp_Demo","https://test.example/components.jar")
        val jar = "e".repeat(64)
        val policy = SiteAccounts(v)
        val a = Account(Provider.QUARK,"fixture",secret="__puus=unit",userId="first")
        val profile = JSONObject().put("id",123L)
        val bili = LoginSite.BILI
        val drive = LoginSite.QUARK
        v.put(site.componentId,jar)
        v.put("bili.profile",profile)
        v.put("bili.session","test")
        CloudCredentials.replace(v,a)
        fun link(login: LoginSite) = policy.configure(site,login,SiteAccess.LINKED,v.loginRevision(login),jar)
        link(bili)
        link(drive)
        val old = policy.bindings(site,jar).first { it.login == bili }
        v.put("bili.session",null)
        v.put("bili.session","next")
        assertEquals(SiteAccess.CHANGED,policy.live(old))
        assertEquals(SiteAccess.DETACHED,policy.status(site,bili))
        assertEquals(SiteAccess.LINKED,policy.status(site,drive))
        link(bili)
        Account.save(v,emptyList())
        CloudCredentials.replace(v,a)
        assertEquals(SiteAccess.LINKED,policy.status(site,bili))
        assertEquals(SiteAccess.DETACHED,policy.status(site,drive))
        v.flush()
        assertEquals(SiteAccess.DETACHED,SiteAccounts(Vault(context)).status(site,drive))
    }

    @Test fun removingOneAccountNeverReplaysAnOldListOrClearsAnotherDefault() = withVault { context, _ ->
        val v = Vault(context)
        val type = Provider.QUARK
        val old = Account(type,"A",secret="__puus=one",userId="first")
        val selected = Account(type,"B",secret="__puus=two",userId="second")
        val retired = Account(Provider.UC,"C",secret="__puus=three",userId="removed")
        Account.save(v,listOf(old,selected,retired))
        CloudCredentials.select(v,selected)
        val site = Site("repo","demo","示例",3,"csp_Demo","https://test.example/component.jar")
        val jar = "c".repeat(64)
        val policy = SiteAccounts(v)
        val login = LoginSite.QUARK
        v.put(site.componentId,jar)
        policy.configure(site,login,SiteAccess.LINKED,v.loginRevision(login),jar)

        // Keep the old dialog open while a credential rotates and a different
        // provider is removed and replaced. A shortcut must still use B, not A.
        val renewed = selected.copy(secret="__puus=renewed")
        val added = Account(Provider.UC,"D",secret="__puus=four",userId="added")
        Account.save(v,listOf(old,renewed,added))
        CloudCredentials.select(v,added)
        assertTrue(CloudCredentials.preferred(v,type,Account.read(v)) == renewed)
        assertTrue(LocalAuthorization.removeAccount(v,old))
        assertTrue(Account.read(v) == listOf(renewed,added))
        assertTrue(v.json("account.defaults").optString(type.name) == renewed.id)
        assertEquals(SiteAccess.LINKED,policy.status(site,login))

        val different = renewed.copy(userId="another",secret="__puus=new")
        Account.save(v,listOf(different,added))
        assertFalse(LocalAuthorization.removeAccount(v,renewed))
        assertTrue(CloudCredentials.preferred(v,type) == different)
        assertTrue(LocalAuthorization.removeAccount(v,different))
        v.flush()
        val restored = Vault(context)
        assertTrue(Account.read(restored) == listOf(added))
        assertFalse(restored.json("account.defaults").has(type.name))
        assertTrue(restored.json("account.defaults").optString(added.type.name) == added.id)
        assertEquals(SiteAccess.DETACHED,SiteAccounts(restored).status(site,login))
    }

    @Test fun biliIdentityCorrectionRetiresOldProofWithoutRestartingOnCosmeticChanges() = withVault { context, _ ->
        val v = Vault(context)
        val login = LoginSite.BILI
        val site = Site("repo","demo","示例",3,"csp_Demo","https://test.example/component.jar")
        val jar = "b".repeat(64)
        val profile = BiliClient.Profile(123L,"first")
        val session = "fixtureValue"
        val visitor = BiliDirectory.Credentials("SESSDATA=$session; buvid3=fixtureVisitor",
            "fixtureVisitor","","fixtureKey","test-browser")
        val signIn = LoginStep.Bili(profile,session,"a".repeat(32),visitor)
        val initial = v.loginRevision(login)
        v.put(site.componentId,jar)
        v.put("bili.profile",BiliClient.profileJson(profile))
        assertEquals(initial,v.loginRevision(login))
        assertNull(BiliClient.profile(v))
        LocalAuthorization.commit(v,login,signIn,initial)
        val policy = SiteAccounts(v)
        policy.configure(site,login,SiteAccess.SHARED,v.loginRevision(login),jar)
        val binding = policy.bindings(site,jar).single()
        val revision = v.loginRevision(login)
        val access = v.siteAccountRevision.value
        val proof = v.biliDirectory.proofRevision()
        assertTrue(revision > initial && proof > 0)
        assertTrue(policy.credential(binding).contains("buvid3="))
        assertTrue(v.string("bili.sync").isNotEmpty())
        v.put("bili.profile",BiliClient.profileJson(profile.copy(name="new",avatar="https://example.invalid/a")))
        assertEquals(revision,v.loginRevision(login))
        assertEquals(access,v.siteAccountRevision.value)
        assertEquals(proof,v.biliDirectory.proofRevision())
        assertEquals(SiteAccess.SHARED,policy.live(binding))
        v.put("bili.profile",BiliClient.profileJson(profile.copy(id=456L)))
        assertTrue(v.loginRevision(login) > revision && v.siteAccountRevision.value > access)
        assertNull(v.biliDirectory.verifiedCredentials(session))
        assertTrue(v.string("bili.sync").isEmpty())
        assertEquals(SiteAccess.CHANGED,policy.live(binding))
        assertTrue(policy.credential(binding).isEmpty())
        assertTrue(runCatching {
            policy.configureSelected(listOf(SiteAccounts.Selection(listOf(site),jar)),login,revision,access)
        }.isFailure)
        v.flush()
        val restored = Vault(context)
        val cold = restored.loginRevision(login)
        restored.put("bili.profile",BiliClient.profileJson(profile.copy(id=456L,name="changed")))
        assertEquals(cold,restored.loginRevision(login))
        val reopened = SiteAccounts(restored)
        reopened.configure(site,login,SiteAccess.SHARED,cold,jar)
        restored.put("bili.session",null)
        val signedOut = restored.loginRevision(login)
        assertTrue(signedOut > cold)
        restored.put("bili.profile",null)
        assertEquals(signedOut,restored.loginRevision(login))
        assertEquals(SiteAccess.DETACHED,reopened.status(site,login))
        restored.flush()
        assertNull(BiliClient.profile(Vault(context)))
    }

    @Test fun biliAccountSwitchPublishesOneDurableRecordAndLogoutWinsAfterRestart() = withVault { context, folder ->
        val login = LoginSite.BILI
        val site = Site("repo","owner","测试",3,"csp_Owner","https://example.invalid/component.jar")
        val digest = "a".repeat(64)
        val first = LoginStep.Bili(BiliClient.Profile(11L,"fixture"),"one","a".repeat(32))
        val second = LoginStep.Bili(BiliClient.Profile(22L,"fixture"),"two","b".repeat(32))
        val v = Vault(context)
        v.put(site.componentId,digest)
        LocalAuthorization.commit(v,login,first,v.loginRevision(login))
        val accounts = SiteAccounts(v)
        accounts.configure(site,login,SiteAccess.SHARED,v.loginRevision(login),digest)
        val old = accounts.bindings(site,digest).single()
        v.flush()
        val record = File(folder,BiliVaultRecord.KEY.sha256())
        assertTrue(record.isFile)
        assertTrue(BiliVaultRecord.fields.none { File(folder,it.sha256()).exists() })
        assertTrue(v.string(BiliVaultRecord.KEY).isEmpty())

        // A torn staging file must not pair a partial new owner with the previous ticket.
        File(folder,record.name+".new").writeText("unfinished")
        val recovered = Vault(context)
        assertTrue(BiliClient.profile(recovered)?.id == 11L)
        assertTrue(recovered.string("bili.session")==first.session)
        assertEquals(SiteAccess.SHARED,SiteAccounts(recovered).status(site,login))

        val previous = v.loginRevision(login)
        LocalAuthorization.commit(v,login,second,previous)
        assertTrue(accounts.credential(old).isEmpty())
        assertTrue(runCatching { LocalAuthorization.commit(v,login,first,previous) }.isFailure)
        v.flush("bili.profile")
        val active = Vault(context)
        assertTrue(BiliClient.profile(active)?.id == 22L)
        assertTrue(active.string("bili.session")==second.session)
        assertTrue(active.json("bili.sync").optString("proof")==second.syncProof)
        assertEquals(SiteAccess.CHANGED,SiteAccounts(active).status(site,login))
        active.signOutBili()
        active.flush("bili.session")
        val cleared = Vault(context)
        assertTrue(record.isFile && BiliVaultRecord.fields.all { cleared.string(it).isEmpty() })
        assertEquals(SiteAccess.DETACHED,SiteAccounts(cleared).status(site,login))
    }

    @Test fun scalarReadsCannotDiscardLoginOrReplayARequestAfterAnAccountSwitch() = withVault { context, _ ->
        val v = Vault(context)
        val policy = SiteAccounts(v)
        val site = Site("repo","demo","示例",3,"csp_Demo","https://test.example/component.jar")
        val jar = "d".repeat(64)
        val login = LoginSite.QUARK
        val first = Account(Provider.QUARK,"first",secret="__puus=one; __pus=two",userId="first")
        val second = Account(Provider.QUARK,"second",secret="__puus=other",userId="second")
        v.put(site.componentId,jar)
        CloudCredentials.replace(v,second)
        CloudCredentials.replace(v,first)
        policy.configure(site,login,SiteAccess.SHARED,v.loginRevision(login),jar)
        fun call() = SiteCookieCall(policy,v,policy.bindings(site,jar),true,false,"")
        val old = call()
        val scalar = requireNotNull(SiteAccounts.preferenceKey("pan.quark.cn","__puus"))
        assertEquals("one",old.access(scalar,false,""))
        assertEquals("two",old.access("quark.__pus",false,""))
        assertEquals("-",old.access("uc.__puus",false,""))
        old.access(scalar,true,"")
        old.access("quark_cookie",true,"Cookie: __pus=two; __puus=one;")
        old.finish()
        assertNull(policy.pending.value)
        old.access("quark_cookie",true,"__puus=new")
        old.finish()
        val pending = requireNotNull(policy.pending.value)
        assertTrue(policy.current(pending,android.os.SystemClock.elapsedRealtime()))
        CloudCredentials.select(v,second)
        assertFalse(policy.current(pending,android.os.SystemClock.elapsedRealtime()))
        assertTrue(old.access(scalar,false,"").isEmpty())
        assertTrue(call().access(scalar,false,"").isEmpty())
        CloudCredentials.select(v,first)
        assertTrue(old.access(scalar,false,"").isEmpty())
        val fresh = call()
        assertEquals("one",fresh.access(scalar,false,""))
        fresh.access("quark_cookie",true,"")
        fresh.finish()
        val current = requireNotNull(policy.pending.value)
        assertTrue(current !== pending && current.clear)
        policy.dismiss(pending)
        assertSame(current,policy.pending.value)
        policy.dismiss(current)
        assertEquals(first,CloudCredentials.preferred(v,Provider.QUARK))
        v.flush()
    }

    @Test fun approvedScriptsCanOnlyUseIndividuallySelectedReadOnlyScopes() = withVault { context, _ ->
        val v = Vault(context)
        val policy = SiteAccounts(v)
        val script = Site("local","js","示例",3,"https://test.example/catalog.js")
        val sibling = script.copy(key="future")
        val peer = script.copy(fromPeer=true)
        val native = Site("local","native","示例",3,"csp_Demo","https://test.example/component.jar")
        val jar = "a".repeat(64)
        val login = LoginSite.BILI
        v.put("bili.profile",JSONObject().put("id",100L))
        v.put("bili.session","fixtureBili")
        CloudCredentials.replace(v,Account(Provider.UC,"fixture",secret="__pus=fixtureUC",userId="user"))
        fun allow(site: Site = script, service: LoginSite = login, search: Boolean = false,
                  playback: Boolean = false, revision: Long = v.siteAccountRevision.value) =
            policy.configureScript(site,service,v.loginRevision(service),revision,jar,search,playback)
        assertTrue(runCatching { allow() }.isFailure)
        v.put(script.componentId,jar)
        v.put(native.componentId,jar)
        assertNull(policy.biliConsent(script))
        assertTrue(runCatching { allow(site=peer) }.isFailure)
        assertTrue(runCatching { allow(site=native) }.isFailure)
        assertTrue(runCatching { allow(service=LoginSite.ALI) }.isFailure)
        assertTrue(runCatching { allow(service=LoginSite.UC,search=true) }.isFailure)
        for (mode in listOf(SiteAccess.SHARED, SiteAccess.RECEIVE))
            assertTrue(runCatching { policy.configure(script,login,mode,v.loginRevision(login),jar) }.isFailure)
        assertTrue(runCatching {
            policy.configureShared(listOf(native,script),login,v.loginRevision(login),jar)
        }.isFailure)
        assertEquals(SiteAccess.NATIVE,policy.status(native,login))
        val before = v.siteAccountRevision.value
        allow()
        val first = policy.bindings(script,jar).single()
        assertTrue(first.marker.isEmpty() && policy.credential(first).isEmpty())
        assertFalse(policy.allowsPublicSearch(script))
        assertNull(policy.biliConsent(script))
        assertTrue(policy.bindings(sibling,jar).isEmpty() && policy.bindings(peer,jar).isEmpty())
        val read = SiteCookieCall(policy,v,listOf(first),true,false,"")
        assertEquals("-",read.access("bili_cookie",true,"SESSDATA=fixture"))
        read.finish()
        policy.propose(first,"",android.os.SystemClock.elapsedRealtime())
        assertNull(policy.pending.value)
        assertTrue(runCatching { allow(search=true,revision=before) }.isFailure)
        val player = SiteCookieCall(policy,v,listOf(first),false,true,"")
        assertTrue(runCatching { player.exchangeSelected("GET","https://test.invalid/",null,first,"") }
            .exceptionOrNull() is IllegalArgumentException)
        allow(search=true)
        assertEquals(SiteAccess.CHANGED,policy.live(first))
        assertTrue(policy.allowsPublicSearch(script))
        assertNull(policy.biliConsent(script))
        allow(playback=true)
        assertFalse(policy.allowsPublicSearch(script))
        val playback = requireNotNull(policy.biliConsent(script))
        allow(search=true,playback=true)
        assertTrue(policy.allowsPublicSearch(script))
        assertNotEquals(playback,policy.biliConsent(script))
        allow(service=LoginSite.UC)
        val uc = policy.bindings(script,jar).single { it.login == LoginSite.UC }
        assertEquals(SiteAccess.LINKED,policy.live(uc))
        assertNull(policy.mediaHeaders(uc,"https://media.uc.cn/fixture.mp4"))
        assertTrue(uc.marker.isEmpty() && policy.credential(uc).isEmpty())
        v.flush()
        val restored = SiteAccounts(Vault(context))
        assertTrue(restored.allowsPublicSearch(script))
        assertNotNull(restored.biliConsent(script))
        v.put("private",true)
        assertTrue(policy.bindings(script,jar).isEmpty())
        assertNull(policy.biliConsent(script))
        v.put("private",false)
        assertEquals(SiteAccess.CHANGED,policy.live(uc))
        policy.configure(script,login,SiteAccess.DETACHED,v.loginRevision(login),jar)
        assertFalse(policy.allowsPublicSearch(script))
        assertNull(policy.biliConsent(script))
        assertEquals(SiteAccess.LINKED,policy.status(script,LoginSite.UC))
        v.put(script.componentId,"b".repeat(64))
        assertTrue(policy.bindings(script,jar).isEmpty() && policy.bindings(script,"b".repeat(64)).isEmpty())
        v.flush()
    }

    @Test fun onlyHostRequestsReceiveALargeVerifiedBiliVisitor() = withVault { context, _ ->
        val v = Vault(context)
        val login = LoginSite.BILI
        val site = Site("owner","demo","示例",3,"csp_Demo","https://test.example/component.jar")
        val jar = "e".repeat(64)
        val session = "fixtureValue"
        val first = "a".repeat(2048)
        val second = "b".repeat(2048)
        val cookie = "SESSDATA=$session; buvid3=$first; buvid4=$second"
        val visitor = BiliDirectory.Credentials(cookie,first,second,"fixtureKey","test-browser")
        v.put(site.componentId,jar)
        LocalAuthorization.commit(v,login,LoginStep.Bili(BiliClient.Profile(42L,"test"),session,visitor=visitor),
            v.loginRevision(login))
        val policy = SiteAccounts(v)
        for (access in listOf(SiteAccess.LINKED,SiteAccess.SHARED)) {
            policy.configure(site,login,access,v.loginRevision(login),jar)
            val binding = policy.bindings(site,jar).single()
            val official = policy.biliRequestHeaders(binding)
            assertTrue(official["Cookie"] == cookie && official["User-Agent"] == "test-browser")
            val expected = if (access == SiteAccess.SHARED) "SESSDATA=$session" else ""
            assertTrue(policy.credential(binding) == expected)
            assertNull(SiteAccounts.candidate(login,cookie,""))
            policy.configure(site,login,SiteAccess.DETACHED,v.loginRevision(login),jar)
            assertTrue(runCatching { policy.biliRequestHeaders(binding) }.isFailure)
        }
        v.flush()
    }

    @Test fun delegatedBiliSearchRequiresNewConsentAndNeverSurvivesRevocation() = withVault { context, _ ->
        val v = Vault(context)
        val policy = SiteAccounts(v)
        val site = Site("first","demo","示例",3,"csp_Example","https://test.example/component.jar")
        val jar = "c".repeat(64)
        val service = LoginSite.BILI
        v.put(site.componentId,jar)
        v.put("bili.profile",JSONObject().put("id",123L))
        v.put("bili.session","testSessionValue")
        fun delegate() = policy.configure(site,service,SiteAccess.LINKED,v.loginRevision(service),jar)
        delegate()
        assertTrue(policy.allowsPublicSearch(site))
        assertFalse(policy.allowsPublicSearch(site.copy(source="second")))
        assertFalse(policy.allowsPublicSearch(site.copy(fromPeer=true)))
        val old = v.json(SiteAccounts.KEY)
        old.getJSONObject(old.keys().next()).remove("publicSearch")
        v.put(SiteAccounts.KEY,old)
        assertFalse(policy.allowsPublicSearch(site))
        assertEquals(SiteAccess.LINKED,policy.status(site,service))
        delegate()
        val binding = policy.bindings(site,jar).single()
        assertTrue(policy.allowsPublicSearch(site))
        assertTrue(policy.credential(binding).isEmpty())
        v.put("private",true)
        assertFalse(policy.allowsPublicSearch(site))
        v.put("private",false)
        assertEquals(SiteAccess.CHANGED,policy.live(binding))
        policy.configure(site,service,SiteAccess.DETACHED,v.loginRevision(service),jar)
        assertFalse(policy.allowsPublicSearch(site))
        assertFalse(v.string(SiteAccounts.KEY).contains("testSessionValue"))
        v.flush()
        assertFalse(SiteAccounts(Vault(context)).allowsPublicSearch(site))
    }

    @Test fun detachedBiliCannotRefreshAnOldCatalogReceiptEvenAfterRelinking() = withVault { context, _ ->
        val v = Vault(context)
        val policy = SiteAccounts(v)
        val site = Site("repo","mixed","示例",3,"csp_Demo","https://test.example/components.jar")
        val jar = "c".repeat(64)
        v.put(site.componentId,jar)
        v.put("bili.profile",JSONObject().put("id",123L))
        v.put("bili.session","fixtureBili")
        val login = LoginSite.BILI
        fun set(access: SiteAccess) = policy.configure(site,login,access,v.loginRevision(login),jar)
        assertEquals("",policy.biliConsent(site))
        set(SiteAccess.LINKED)
        val receipt = BiliAccess("bili:1:2:0",v.biliRevision.value,true,true,"",site,
            requireNotNull(policy.biliConsent(site)))
        assertTrue(receipt.usable(v))
        assertNull(policy.biliConsent(site.copy(fromPeer=true)))
        set(SiteAccess.DETACHED)
        assertNull(policy.biliConsent(site))
        assertFalse(receipt.usable(v))
        set(SiteAccess.LINKED)
        assertFalse(receipt.usable(v))
        v.flush()
    }

    @Test fun componentSharingRequiresExplicitConsentAndNeverCrossesRepositoryOrAccount() = withVault { context, _ ->
        val v = Vault(context)
        val policy = SiteAccounts(v)
        val site = Site("repo","pan","示例",3,"csp_Demo","https://test.example/components.jar")
        val second = site.copy(key="second")
        val other = site.copy(source="other")
        val jar = "a".repeat(64)
        listOf(site,second,other).forEach { v.put(it.componentId,jar) }
        val account = Account(Provider.QUARK,"fixture",secret="__puus=fixtureUnit",userId="first")
        CloudCredentials.replace(v,account)
        policy.configure(site,LoginSite.QUARK,SiteAccess.LINKED,v.loginRevision(LoginSite.QUARK),jar)
        val old = policy.bindings(site,jar).single()
        assertEquals("",policy.credential(old))
        assertTrue(runCatching { policy.configureShared(listOf(site,other),LoginSite.QUARK,v.loginRevision(LoginSite.QUARK),jar) }.isFailure)
        assertEquals(SiteAccess.LINKED,policy.status(site,LoginSite.QUARK))
        policy.configureShared(listOf(site,second),LoginSite.QUARK,v.loginRevision(LoginSite.QUARK),jar)
        val binding = policy.bindings(site,jar).single()
        assertEquals(SiteAccess.SHARED,policy.live(binding))
        assertEquals(SiteAccess.SHARED,policy.status(second,LoginSite.QUARK))
        assertEquals(SiteAccess.NATIVE,policy.status(other,LoginSite.QUARK))
        assertEquals(account.secret,policy.credential(binding))
        assertEquals("",policy.credential(old))
        assertFalse(v.string(SiteAccounts.KEY).contains("fixtureUnit"))
        v.put("private",true)
        assertEquals("",policy.credential(binding))
        v.put("private",false)
        CloudCredentials.replace(v,account.copy(userId="second",id="second"))
        assertEquals("",policy.credential(binding))
        v.flush()
    }

    @Test fun selectedComponentsAreTransactionalAcrossRepositoriesAndRevocableAsOneBatch() = withVault { context, _ ->
        val v = Vault(context)
        val policy = SiteAccounts(v)
        val site = Site("repo","first","示例",3,"csp_Demo","https://test.example/component.jar")
        val sibling = site.copy(key="same")
        val another = site.copy(source="other")
        val unselected = site.copy(source="unselected")
        val jar = "a".repeat(64)
        val otherJar = "b".repeat(64)
        v.put(site.componentId,jar)
        v.put(another.componentId,otherJar)
        v.put(unselected.componentId,jar)
        val user = Account(Provider.BAIDU,"first",secret="BDUSS=fixtureOne; STOKEN=anotherKey",userId="one")
        CloudCredentials.replace(v,user)
        val service = LoginSite.BAIDU
        val batch = listOf(SiteAccounts.Selection(listOf(site,sibling),jar), SiteAccounts.Selection(listOf(another),otherJar))
        fun grant(groups: List<SiteAccounts.Selection>, revision: Long = v.siteAccountRevision.value) =
            policy.configureSelected(groups,service,v.loginRevision(service),revision)
        for (invalid in listOf(SiteAccounts.Selection(listOf(another),jar),
            SiteAccounts.Selection(listOf(another.copy(fromPeer=true)),otherJar),
            SiteAccounts.Selection(listOf(site,another),jar))) {
            assertTrue(runCatching { grant(listOf(batch.first(),invalid)) }.isFailure)
            assertEquals(SiteAccess.NATIVE,policy.status(site,service))
        }
        val before = v.siteAccountRevision.value
        grant(batch)
        assertTrue(runCatching { grant(batch,before) }.isFailure)
        assertEquals(3,policy.batchSize(site,service))
        assertEquals(SiteAccess.NATIVE,policy.status(unselected,service))
        assertEquals(SiteAccess.NATIVE,policy.status(site.copy(key="future"),service))
        assertEquals(SiteAccess.SHARED,policy.status(another,service))
        val bound = policy.bindings(site,jar)
        val call = SiteCookieCall(policy,v,bound,true,false,"")
        assertEquals(policy.scope(bound),policy.scope(policy.bindings(sibling,jar)))
        assertTrue(policy.scope(bound).matches(Regex("[a-f0-9]{64}")))
        assertEquals("fixtureOne",call.access("baidu.bduss",false,""))
        call.access("baiducookie",true,user.secret)
        call.finish()
        assertNull(policy.pending.value)
        v.put("private",true)
        v.put("private",false)
        assertEquals("",call.access("baiducookie",false,""))
        assertEquals(SiteAccess.SHARED,policy.status(site,service))
        policy.configure(sibling,service,SiteAccess.LINKED,v.loginRevision(service),jar)
        assertNotEquals(policy.scope(policy.bindings(site,jar)),policy.scope(policy.bindings(sibling,jar)))
        assertEquals(2,policy.batchSize(site,service))
        policy.detachBatch(site,service,v.siteAccountRevision.value)
        assertEquals(SiteAccess.DETACHED,policy.status(site,service))
        assertEquals(SiteAccess.DETACHED,policy.status(another,service))
        assertEquals(SiteAccess.LINKED,policy.status(sibling,service))
        assertEquals(user,CloudCredentials.preferred(v,Provider.BAIDU))
        assertFalse(v.string(SiteAccounts.KEY).contains("fixtureOne"))
        v.flush()
    }

    @Test fun aliAccessRefreshStaysLocalAndInvalidatesThePreviousComponentCall() = withVault { context, _ ->
        val v = Vault(context)
        val policy = SiteAccounts(v)
        val site = Site("repo","first","示例",3,"csp_Demo","https://test.example/component.jar")
        val jar = "c".repeat(64)
        val login = LoginSite.ALI
        v.put(site.componentId,jar)
        val initial = Account(Provider.ALI,"demo",secret="fixtureOld",userId="drive",refreshToken="fixtureRefresh",expiresAt=1L)
        CloudCredentials.replace(v,initial)
        var calls = 0
        val transport = LoginTransport { request ->
            calls++
            assertEquals("https://auth.alipan.com/v2/account/token",request.url.toString())
            val answer = """{"access_token":"fixtureCurrent","default_drive_id":"drive","expires_in":7200,"refresh_token":"fixtureRotated"}"""
            false to WebResult(answer.toByteArray(),okhttp3.Headers.Builder().build(),request.url.toString())
        }
        policy.refreshAccess(site,transport)
        assertEquals(0,calls)
        assertTrue(runCatching { policy.configure(site,login,SiteAccess.LINKED,v.loginRevision(login),jar) }.isFailure)
        policy.configureShared(listOf(site),login,v.loginRevision(login),jar)
        val old = policy.bindings(site,jar).single()
        assertEquals("",policy.credential(old))
        repeat(2) { policy.refreshAccess(site,transport) }
        assertEquals(1,calls)
        assertEquals("",policy.credential(old))
        val call = SiteCookieCall(policy,v,policy.bindings(site,jar),true,false,"")
        assertEquals("fixtureCurrent",call.access("alipan.access_token",false,""))
        assertEquals("-",call.access("ali_refresh_token",false,""))
        assertEquals("-",call.access("ali_token",false,""))
        call.access("ali_access_token",true,"fixtureNew")
        call.finish()
        assertNull(policy.pending.value)
        assertFalse(v.string(SiteAccounts.KEY).contains("fixture"))
        v.flush()
        val restored = SiteAccounts(Vault(context))
        assertEquals("fixtureCurrent",restored.credential(restored.bindings(site,jar).single()))
    }

    @Test fun linkRedactionIncludesEveryLocalAccountAndIndividualCookieValues() = withVault { context, _ ->
        val v = Vault(context)
        v.put("bili.session","bili-session")
        Account.save(v,listOf(Account(Provider.QUARK,"a",secret="__puus=quarkOne; test=left=right",userId="one"),
            Account(Provider.QUARK,"b",secret="__puus=quarkTwo",userId="two"),
            Account(Provider.ALI,"c",secret="accessOne",userId="third",refreshToken="restoreOne"),
            Account(Provider.DAV,"d",secret="davPassword")))
        assertTrue(v.linkSensitiveValues().containsAll(listOf("bili-session","quarkOne","quarkTwo","left=right",
            "__puus=quarkOne; test=left=right","accessOne","restoreOne","davPassword")))
        v.flush()
    }

    @Test fun accountMappingIsOpaqueRevocableAndScopedToOneSiteJarAndIdentity() = withVault { context, _ ->
        val v = Vault(context)
        assertTrue(cn.liuguang.cinema.player.PlaybackOptions.read(v).weakNetwork)
        v.put("weak",false)
        val policy = SiteAccounts(v)
        val site = Site("repo","pan","示例",3,"csp_Demo","https://test.example/components.jar")
        val login = LoginSite.QUARK
        val jar = "a".repeat(64)
        v.put(site.componentId,jar)
        fun connect() = policy.configure(site,login,SiteAccess.LINKED,v.loginRevision(login),jar)
        val other = Account(Provider.QUARK,"other",secret="__puus=otherUnit",userId="other")
        val a = Account(Provider.QUARK,"test",secret="__puus=fixtureUnit",userId="first")
        CloudCredentials.replace(v,other)
        CloudCredentials.replace(v,a)
        assertTrue(policy.bindings(site,jar).isEmpty())
        connect()
        val grant = policy.bindings(site,jar).single()
        assertEquals(SiteAccess.LINKED,policy.live(grant))
        val media = "https://media.quark.cn/file.mp4"
        assertEquals(a.secret,policy.mediaHeaders(grant,media)?.get("Cookie"))
        val reply = WebResult(byteArrayOf(),okhttp3.Headers.Builder().add("Set-Cookie",
            "sample=local; Secure; Path=/; Domain=.quark.cn").build(),
            "https://drive-pc.quark.cn/1/clouddrive/file/download")
        val ticket = requireNotNull(policy.mediaTicket(grant,media,reply))
        assertEquals(a.secret+"; sample=local",policy.mediaHeaders(grant,media,ticket)?.get("Cookie"))
        assertEquals(a.secret,policy.mediaHeaders(grant,media+"?changed",ticket)?.get("Cookie"))
        assertEquals(a.secret,policy.mediaHeaders(grant,media)?.get("Cookie"))
        assertEquals(a.secret,CloudCredentials.preferred(v,Provider.QUARK)?.secret)
        assertNull(policy.mediaHeaders(grant,media.replace("https:","http:")))
        assertNull(policy.mediaHeaders(grant,media.replace("quark.cn","uc.cn")))
        assertTrue(policy.bindings(site.copy(key="another"),jar).isEmpty())
        assertTrue(policy.bindings(site.copy(fromPeer=true),jar).isEmpty())
        assertTrue(policy.bindings(site,"b".repeat(64)).isEmpty())
        assertFalse(v.string(SiteAccounts.KEY).contains("fixtureUnit"))
        v.flush()
        val restored = Vault(context)
        assertFalse(cn.liuguang.cinema.player.PlaybackOptions.read(restored).weakNetwork)
        assertEquals(SiteAccess.LINKED,SiteAccounts(restored).status(site,login))
        val noGesture = SiteCookieCall(policy,v,listOf(grant),false,false,"")
        assertEquals(grant.marker,noGesture.access("quark_cookie",false,""))
        assertEquals("-",noGesture.access("uc_cookie",false,""))
        noGesture.access("quark_cookie",true,"__puus=ignored")
        noGesture.finish()
        assertNull(policy.pending.value)
        val gesture = SiteCookieCall(policy,v,listOf(grant),true,false,"")
        gesture.access("quark_cookie",true,"__puus=newCandidate")
        assertNull(policy.pending.value)
        gesture.finish()
        val proposed = requireNotNull(policy.pending.value)
        assertFalse(proposed.toString().contains("newCandidate"))
        assertEquals(a.secret,CloudCredentials.secret(v,a.type))
        CloudCredentials.select(v,other)
        assertNull(policy.mediaHeaders(grant,media))
        assertNull(policy.mediaHeaders(grant,media,ticket))
        assertEquals("",gesture.access("quark_cookie",false,""))
        assertTrue(runCatching { policy.confirm(proposed,false) { true } }.isFailure)
        policy.dismiss(proposed)
        CloudCredentials.select(v,a)
        assertNull(policy.mediaHeaders(grant,media))
        assertEquals(SiteAccess.CHANGED,policy.live(grant))
        fun offerClear(): SiteAccounts.Change {
            val g = policy.bindings(site,jar).single()
            policy.propose(g,"",android.os.SystemClock.elapsedRealtime())
            return requireNotNull(policy.pending.value)
        }
        val local = offerClear()
        policy.confirm(local,false) { it === site }
        policy.dismiss(local)
        assertEquals(SiteAccess.DETACHED,policy.status(site,login))
        assertEquals(2,Account.read(v).size)
        connect()
        v.put("private",true)
        assertTrue(policy.bindings(site,jar).isEmpty())
        v.put("private",false)
        val global = offerClear()
        policy.confirm(global,true) { it === site }
        policy.dismiss(global)
        assertEquals(other.id,Account.read(v).single().id)
        policy.prune(emptyList())
        assertTrue(policy.bindings(site,jar).isEmpty())
        v.flush()
    }

    @Test fun episodeHistoryRetainsThirtyNewestAndReadsNormalizedLegacyNames() = withVault { context, _ ->
        val writer = Vault(context)
        val film = Film("test","series","合成剧集",lines = listOf(Line("原画",(1..36).map { Episode("第${it}集","https://example.org/$it.mp4") })))
        val progress = JSONObject()
        for (i in 1..35) progress.put(film.identity + ":" + "第${i}集".sha256(),
            Resume("原画","第${i}集",i * 1000L,100_000).json().put("updated",i.toLong()))
        writer.put("progress",progress)
        writer.record(Playback(film,index = 35),41_412,100_000)
        assertEquals(30,writer.json("progress").keys().asSequence().count { it.startsWith(film.identity + ":") })
        assertEquals(0L,writer.resume(film,"第6集").position)
        assertEquals(7000L,writer.resume(film,"EP07").position)
        assertEquals(41_412L,writer.resume(film).position)
        writer.flush()
        val restored = Vault(context)
        assertEquals(41_412L,restored.resume(film,"第３６集").position)
        assertEquals(film.identity,restored.bookmarked("history").single().identity)
        val before = restored.string("progress")
        restored.put("private",true)
        restored.record(Playback(film,index = 1),90_000,100_000)
        assertEquals(before,restored.string("progress"))
    }

    @Test fun authenticatedRecordsCrossKeystoreBoundaries() = withVault { context, directory ->
        val writer = Vault(context)
        val name = "size-check"
        val file = File(directory,name.sha256())
        for (size in listOf(8,16,60,64,128,450,800,2048)) {
            // Distinct 1 KiB blocks catch repeated, missing and out-of-order segments.
            val value = (0 until size).joinToString("") { i -> i.toString().padStart(8,'0') + "数据AB".repeat(127) }
            writer.put(name,value)
            writer.flush()
            assertEquals(size * 1024L + 12 + 16,file.length())
            val reader = Vault(context)
            assertTrue("Mismatch at $size KiB",reader.string(name) == value)
            assertTrue(reader.errors.value.isEmpty())
            InstrumentationRegistry.getInstrumentation().sendStatus(0,Bundle().apply {
                putString("stream","\nQA authenticated record $size KiB round trip\n")
            })
        }
    }

    @Test fun corruptedTruncatedOrMisplacedCiphertextNeverYieldsPartialData() = withVault { context, directory ->
        val name = "integrity-check"
        val value = "旧版格式与完整性".repeat(8401)
        val writer = Vault(context)
        writer.put(name,value)
        writer.flush()
        val file = File(directory,name.sha256())
        val original = file.readBytes()
        fun reject(key: String, bytes: ByteArray) {
            File(directory,key.sha256()).writeBytes(bytes)
            val reader = Vault(context)
            assertTrue(reader.string(key).isEmpty())
            assertTrue(reader.errors.value.isNotEmpty())
        }
        reject("wrong-record",original)
        reject(name,original.copyOf(11))
        reject(name,original.copyOf(original.size-1))
        reject(name,original.clone().apply { this[65536] = (this[65536].toInt() xor 1).toByte() })
        file.writeBytes(original)
        assertTrue(Vault(context).string(name) == value)
    }

    @Test fun repositoryUnifiedAuthAppliesAcrossWholeRepoAndIsolatesOtherRepos() = withVault { context, _ ->
        val store = Vault(context)
        val accounts = SiteAccounts(store)
        val digestA = "a".repeat(64)
        val digestB = "b".repeat(64)
        val digestScript = "c".repeat(64)
        CloudCredentials.replace(store, Account(Provider.QUARK, "测试夸克", secret = "__puus=test_quark_cookie", userId = "u-1001"))

        val repoA = "https://repo-a.example.org/config.json"
        val repoB = "https://repo-b.example.org/config.json"
        val spider1 = Site(repoA, "pan1", "夸克盘搜", 3, "csp_QuarkPan", jar = "https://repo-a.example.org/spider.jar")
        val spider2 = Site(repoA, "pan2", "聚合云盘", 3, "csp_CloudHub", jar = "https://repo-a.example.org/spider.jar")
        val futureSite = Site(repoA, "pan3", "新增站点", 3, "csp_FuturePan", jar = "https://repo-a.example.org/spider.jar")
        val scriptSite = Site(repoA, "uz1", "脚本站", 3, "https://repo-a.example.org/site.js")
        val otherRepoSite = Site(repoB, "pan1", "他仓盘搜", 3, "csp_QuarkPan", jar = "https://repo-b.example.org/spider.jar")

        store.put(spider1.componentId, digestA)
        store.put(scriptSite.componentId, digestScript)
        store.put(otherRepoSite.componentId, digestB)

        val loginRev = store.loginRevision(LoginSite.QUARK)
        val accessRev = store.siteAccountRevision.value
        val digests = mapOf(spider1.hash to digestA, spider2.hash to digestA, scriptSite.hash to digestScript)
        val count = accounts.configureRepository(repoA, listOf(spider1, spider2, scriptSite), digests,
            LoginSite.QUARK, shared = true, expectedLogin = loginRev, expectedAccess = accessRev)
        assertEquals(3, count)

        assertEquals(SiteAccess.SHARED, accounts.status(spider1, LoginSite.QUARK))
        assertEquals(SiteAccess.SHARED, accounts.status(spider2, LoginSite.QUARK))
        assertEquals(SiteAccess.SHARED, accounts.status(futureSite, LoginSite.QUARK))
        assertEquals(SiteAccess.LINKED, accounts.status(scriptSite, LoginSite.QUARK))
        assertEquals(SiteAccess.NATIVE, accounts.status(otherRepoSite, LoginSite.QUARK))
        assertEquals(SiteAccess.SHARED, accounts.repoStatus(repoA, listOf(spider1, spider2, scriptSite), LoginSite.QUARK))
        assertEquals(SiteAccess.NATIVE, accounts.repoStatus(repoB, listOf(otherRepoSite), LoginSite.QUARK))

        // Original implementation toggle works per repo + service and resets upon re-authorizing.
        assertFalse(accounts.isUsingOriginalImpl(repoA, LoginSite.QUARK))
        accounts.setUseOriginalImpl(repoA, LoginSite.QUARK, true)
        assertTrue(accounts.isUsingOriginalImpl(repoA, LoginSite.QUARK))
        assertFalse(accounts.isUsingOriginalImpl(repoB, LoginSite.QUARK))

        val nextRev = store.siteAccountRevision.value
        accounts.configureRepository(repoA, listOf(spider1, spider2), digests,
            LoginSite.QUARK, shared = true, expectedLogin = loginRev, expectedAccess = nextRev)
        assertFalse(accounts.isUsingOriginalImpl(repoA, LoginSite.QUARK))

        // Private mode disables bindings.
        store.put("private", true)
        assertTrue(accounts.bindings(spider1, digestA).isEmpty())
        assertEquals(SiteAccess.NATIVE, accounts.repoStatus(repoA, listOf(spider1), LoginSite.QUARK))
        store.put("private", false)

        // Detaching repository revokes all sites in repoA cleanly.
        val detachRev = store.siteAccountRevision.value
        accounts.detachRepository(repoA, listOf(spider1, spider2, scriptSite), LoginSite.QUARK, detachRev)
        assertEquals(SiteAccess.DETACHED, accounts.status(spider1, LoginSite.QUARK))
        assertEquals(SiteAccess.DETACHED, accounts.status(spider2, LoginSite.QUARK))
        assertEquals(SiteAccess.NATIVE, accounts.status(futureSite, LoginSite.QUARK))
        assertEquals(SiteAccess.DETACHED, accounts.repoStatus(repoA, listOf(spider1, spider2), LoginSite.QUARK))
        store.flush()
    }
}
