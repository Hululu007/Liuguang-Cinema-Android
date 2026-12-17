package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UpdateDeliveryTest {
    @get:Rule val temp = TemporaryFolder()
    private val tag = "v3.0.2"
    private val apk = ByteArray(4 * 1024 * 1024 + 8271) { (it*17).toByte() }.also { it[0]=80;it[1]=75 }
    private val offer = UpdateOffer(tag,apk.size.toLong(),MessageDigest.getInstance("SHA-256").digest(apk).hex())
    private val verified = AtomicInteger()
    private val calls = CopyOnWriteArrayList<Request>()

    private fun client(f: (Request)->Response) = UpdateHttp(OkHttpClient.Builder().addInterceptor {
        val request=it.request()
        calls.add(request)
        f(request)
    }.build())

    private fun Request.reply(status: Int, bytes: ByteArray, contentRange: String? = null, location: String? = null) =
        Response.Builder().request(this).protocol(Protocol.HTTP_1_1).code(status).message("Test")
            .apply {
                if (contentRange!=null) header("Content-Range",contentRange)
                if (location!=null) header("Location",location)
            }.body(bytes.toResponseBody()).build()

    private fun Request.serve(data: ByteArray = apk): Response {
        val range=header("Range")?.substringAfter('=')?.split('-') ?: return reply(200,data)
        val lo=range[0].toInt()
        val hi=range[1].toInt()
        return reply(206,data.copyOfRange(lo,hi+1),"bytes $lo-$hi/${data.size}")
    }
    private fun files(http: UpdateHttp) = UpdateTransfer(temp.root,http) { file,actual ->
        assertEquals(offer.sha256,actual.sha256)
        assertArrayEquals(apk,file.readBytes())
        verified.incrementAndGet()
    }
    private fun json() = JSONObject().put("tag_name",tag).put("draft",false).put("prerelease",false)
        .put("assets",JSONArray().put(JSONObject().put("name",offer.fileName)
            .put("browser_download_url",offer.url).put("size",apk.size).put("digest","sha256:"+offer.sha256)))

    @Test fun cleanupIsLimitedToInstalledPackagesAndAbandonedWork() = runBlocking {
        val ready=temp.newFolder("release-apk")
        val work=temp.newFolder("release-work")
        val now=System.currentTimeMillis()
        fun create(dir: java.io.File, name:String, old:Boolean=false) = java.io.File(dir,name).apply {
            writeText("data")
            if (old) check(setLastModified(now-8L*24*60*60*1000))
        }
        val old=create(ready,"Liuguang-Cinema-Android-3.0.apk")
        val current=create(ready,offer.fileName)
        val newer=create(ready,"Liuguang-Cinema-Android-3.1.apk")
        val custom=create(ready,"user.apk",true)
        val expired=create(work,"a".repeat(64)+".apk",true)
        val active=create(work,"b".repeat(64)+".apk",true)
        val map=create(work,"b".repeat(64)+".map")
        val sequential=create(work,"c".repeat(64)+".full.apk")
        UpdateTransfer.prune(temp.root,30002,now)
        listOf(old,current,expired,sequential).forEach { assertFalse(it.exists()) }
        listOf(newer,custom,active,map).forEach { assertTrue(it.exists()) }
    }

    @Test fun metadataOnlyAcceptsTheExactOfficialRelease() {
        assertEquals(offer,ReleaseSource.api(json()))
        for ((key,value) in listOf("size" to 0L,"size" to ReleaseSource.MAX+1,"state" to "new",
            "browser_download_url" to offer.url+"?spoof","digest" to "sha256:123",
            "browser_download_url" to offer.url.replace("github.com","github.com.invalid"))) {
            val invalid=json()
            invalid.getJSONArray("assets").getJSONObject(0).put(key,value)
            assertThrows(UserProblem::class.java) { ReleaseSource.api(invalid) }
        }
        val row = """<li><a href="${offer.url.removePrefix("https://github.com")}"></a>"""
        assertNull(ReleaseSource.webDigest(row+"</li><li>sha256:"+offer.sha256,offer))
        assertEquals(offer.sha256,ReleaseSource.webDigest(row+"sha256:"+offer.sha256+"</li>",offer))
        assertThrows(UserProblem::class.java) { ReleaseSource.checksum(offer.sha256+"  other.apk",offer) }
        assertEquals(offer.sha256,ReleaseSource.checksum(offer.sha256+"  "+offer.fileName,offer))
    }

    @Test fun webSourceRecoversFromRateLimitAndUsesOfficialDigest() = runBlocking {
        val http = client { r ->
            assertFalse(r.url.host in ReleaseSource.mirrors)
            val url = r.url.toString()
            val data = when (url) {
                ReleaseSource.API -> return@client r.reply(403,byteArrayOf())
                ReleaseSource.WEB+"/latest" -> """{"tag_name":"$tag"}"""
                ReleaseSource.WEB+"/expanded_assets/"+tag -> "<li>missing digest</li>"
                offer.url+".sha256" -> offer.sha256+"  "+offer.fileName
                else -> error("Wrong source")
            }
            r.reply(200,data.toByteArray())
        }
        val source=ReleaseSource(http)
        assertEquals(offer.copy(size=0),source.verifiedOffer(source.latest()))
    }

    @Test fun unsafeRedirectsAreRejectedBeforeSendingAnotherRequest() {
        val targets=listOf("http://github.com","https://github.com.evil.test","https://127.0.0.1/",
            "https://user@github.com/","https://gh-proxy.com/"+offer.url,
            "https://release-assets.githubusercontent.com:444/file")
        for (destination in targets) {
            val http=client { it.reply(302,byteArrayOf(),location=destination) }
            assertThrows(UserProblem::class.java) { runBlocking { http.get(offer.url) { } } }
        }
        assertEquals(targets.size,calls.size)
        assertTrue(UpdateHttp.allowed(offer.url.toHttpUrl(),"https://release-assets.githubusercontent.com/file?signed=1".toHttpUrl()))
        assertFalse(UpdateHttp.allowed(ReleaseSource.API.toHttpUrl(),offer.url.toHttpUrl()))
    }

    @Test fun rangeRaceResumesAfterCancellationWithNoDuplicateBlock() = runBlocking {
        val block="bytes=2097152-4194303"
        val pending=CompletableDeferred<Unit>()
        val http=client { req ->
            if (req.header("Range")==block && !pending.isCompleted) {
                pending.complete(Unit)
                Thread.sleep(110)
            }
            req.serve()
        }
        val download=files(http)
        val first=launch { download.download(offer,false,1) {} }
        withTimeout(4000) { pending.await() }
        first.cancelAndJoin()
        assertEquals(0,verified.get())
        assertTrue(temp.root.resolve("release-apk").listFiles().orEmpty().isEmpty())
        val resumed=download.download(offer,false,2) {}
        assertTrue(UpdateTransfer.matches(resumed,offer))
        assertEquals(1,calls.count { it.header("Range")=="bytes=0-2097151" })
        assertTrue(calls.any { it.url.host in ReleaseSource.mirrors })
        val count=calls.size
        assertEquals(resumed,download.download(offer,false,2) {})
        assertEquals(count,calls.size)
        assertEquals(2,verified.get())
    }

    @Test fun poisonedMirrorsAreDiscardedAndOfficialRetryUsesCleanFile() = runBlocking {
        val wrong=apk.copyOf().also { it[90]=9 }
        val http=client { req ->
            if (req.url.host in ReleaseSource.mirrors) req.serve(wrong)
            else if (req.header("Range")!=null) req.reply(503,byteArrayOf()) else req.serve()
        }
        val received=files(http).download(offer.copy(size=0),false,3) {}
        assertEquals(1,verified.get())
        assertTrue(UpdateTransfer.matches(received,offer))
        assertEquals(1,calls.count { it.url.host=="github.com" && it.header("Range")==null })
        assertTrue(temp.root.resolve("release-work").listFiles().orEmpty().isEmpty())
    }

    @Test fun wrongRangesAndTimeoutsSwitchToOtherRoutes() = runBlocking {
        val http=client { req ->
            val host=req.url.host
            when {
                host == "github.com" -> req.serve()
                host==ReleaseSource.mirrors.first() -> throw IOException("timeout")
                host==ReleaseSource.mirrors[1] -> req.reply(200,"<html>OK</html>".toByteArray())
                host==ReleaseSource.mirrors[2] -> req.reply(206,apk.copyOfRange(0,128),"bytes 0-65535/${apk.size}")
                else -> req.reply(206,apk.copyOfRange(0,65536),"bytes 1-65536/${apk.size}")
            }
        }
        val received=files(http).download(offer,false,3) {}
        assertTrue(UpdateTransfer.matches(received,offer))
        assertEquals(3,calls.count { it.header("Range")!="bytes=0-65535" })
    }

    @Test fun serverIgnoringRangesCanStillDeliverAFullVerifiedFile() = runBlocking {
        val http=client { req -> req.reply(200,apk) }
        val file=files(http).download(offer,true,2) {}
        assertTrue(UpdateTransfer.matches(file,offer))
        assertTrue(calls.all { it.url.host=="github.com" })
        assertEquals(2,calls.size)
    }

    @Test fun neverPublishIfOfficialAlsoFailsOrCertificateIsNotAllowed() {
        val corrupt=apk.copyOf().also { it[82]=9 }
        val http=client { r -> r.serve(corrupt) }
        assertThrows(UserProblem::class.java) { runBlocking { files(http).download(offer,false,2) {} } }
        assertEquals(0,verified.get())
        assertTrue(temp.root.resolve("release-apk").listFiles().orEmpty().isEmpty())
        val deny=UpdateTransfer(temp.root,client { it.serve() }) { _,_ -> throw UserProblem("签名不符") }
        assertThrows(UserProblem::class.java) { runBlocking { deny.download(offer,true,1) {} } }
        assertTrue(temp.root.resolve("release-apk").listFiles().orEmpty().isEmpty())
    }
}
