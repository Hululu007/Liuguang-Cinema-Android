package cn.liuguang.cinema

import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.data.*
import java.io.File
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in only. Exercise the public artifact, including the installed Android package parser.
 * This test never invokes the installer or changes a real app's configuration. */
class OfficialUpdateDeviceTest {
    @Test fun signedDownload() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("releaseDownload")=="1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.DEBUG && context.packageName.endsWith(".debug"))
        val expected = args.getString("releaseTag")?.let { "v"+it }
        val net = Net.lookup.provider
        val directory = File(context.cacheDir,"release-apk")
        val routes = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        var output: File? = null
        try {
            args.getString("releaseDns")?.let { Net.lookup.configure(it) }
            runBlocking {
                withTimeout(330_000) {
                    val http = UpdateHttp(Net.publicClient.newBuilder().addInterceptor { chain ->
                        val request = chain.request()
                        check(request.header("Cookie") == null && request.header("Authorization")==null)
                        if (request.url.host in ReleaseSource.mirrors && request.header("Range")=="bytes=0-65535")
                            routes.add(request.url.host)
                        chain.proceed(request)
                    }.build())
                    val source = ReleaseSource(http)
                    val current = source.latest()
                    if (expected!=null) assertEquals(expected,current.tag)
                    val offer=source.verifiedOffer(current)
                    val web=source.verifiedOffer(UpdateOffer(offer.tag))
                    assertEquals(web.sha256,offer.sha256)
                    val from=linkedSetOf<String>()
                    val obtained=UpdateTransfer(context.cacheDir,http) { file,metadata ->
                        UpdateInstaller.verifyArchive(context.packageManager,file,metadata)
                    }.download(offer,false,3) { synchronized(from) { from.add(it.route) } }
                    output=obtained
                    assertTrue(UpdateTransfer.matches(obtained,offer))
                    assertEquals(directory.canonicalPath,obtained.canonicalFile.parent)
                    val open = UpdateInstaller.intent(context,obtained)
                    assertEquals("application/vnd.android.package-archive",open.type)
                    assertEquals(context.packageName+".updates",open.data?.authority)
                    assertTrue((open.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)!=0)
                    assertEquals(0,open.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                    assertEquals(80,context.contentResolver.openInputStream(open.data!!)!!.use { it.read() })
                    assertThrows(UserProblem::class.java) { UpdateInstaller.verifyUpgrade(context,obtained,offer) }
                    assertThrows(UserProblem::class.java) { UpdateInstaller.verifyArchive(context.packageManager,obtained,UpdateOffer("v1.0")) }
                    assertThrows(IllegalArgumentException::class.java) {
                        UpdateInstaller.intent(context,File(context.cacheDir,"release-work/partial.apk"))
                    }
                    println("QA update ${offer.tag} ${obtained.length()} bytes verified · ${routes.size} mirror probes · $from")
                    assertTrue(routes.isNotEmpty())
                }
            }
        } finally {
            Net.lookup.configure(net)
            output?.delete()
        }
    }
}
