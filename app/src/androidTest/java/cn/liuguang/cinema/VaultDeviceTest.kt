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
        assertEquals("",gesture.access("quark_cookie",false,""))
        assertTrue(runCatching { policy.confirm(proposed,false) { true } }.isFailure)
        policy.dismiss(proposed)
        CloudCredentials.select(v,a)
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
}
