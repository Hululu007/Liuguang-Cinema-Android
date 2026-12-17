package cn.liuguang.cinema

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import cn.liuguang.cinema.player.*
import cn.liuguang.cinema.data.forUser
import kotlinx.coroutines.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class CommentDeviceTest {
    private fun report(text: String) {
        InstrumentationRegistry.getInstrumentation().sendStatus(0,Bundle().apply { putString("stream","\nQA $text\n") })
    }
    @Test fun publicCatalogs() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("guestComments")=="1" && BuildConfig.DEBUG)
        check(android.os.Build.FINGERPRINT.contains("sdk"))
        val route=InstrumentationRegistry.getArguments().getString("fallbackDns").orEmpty()
        val lookup=cn.liuguang.cinema.data.Net.lookup
        val before=lookup.provider
        if (route.isNotBlank()) lookup.configure(route)
        try {
            runBlocking {
                for (source in listOf(CommentSource.Aiyifan,CommentSource.Renren,CommentSource.Bili)) {
                    val query=if (source==CommentSource.Bili) "三体" else "狂飙"
                    val api=CommentCatalog(http=CommentHttp { url,headers,body,limit ->
                        check(body==null)
                        val host=java.net.URI(url).host
                        try {
                            cn.liuguang.cinema.data.Net.read(url,headers,limit,publicOnly=true,follow=false,timeoutSeconds=7).bytes
                        } catch (e: Exception) { report("$source endpoint=$host error=${e.javaClass.simpleName}"); throw e }
                    })
                    val result=api.search(query,listOf(source))
                    report("$source shows=${result.shows.size} unavailable=${result.failures[source]}")
                    val show=result.shows.firstOrNull { it.title==query }
                        ?: result.shows.firstOrNull { it.title.contains(query) }
                        ?: continue
                    try {
                        val options=api.episodes(show,1)
                        report("$source episodes=${options.size}")
                        val entry=options.firstOrNull { it.number==1 } ?: continue
                        CommentWindow(api,CommentMatch(source,entry,query),"","").update(0,2700000) {
                            report("$source episode=1 comments=${it.size}")
                        }
                    } catch (ex: CancellationException) { throw ex }
                    catch (ex: Exception) { report("$source unavailable=${ex.javaClass.simpleName}") }
                }
            }
        } finally { if (route.isNotBlank()) lookup.configure(before) }
    }

    @Test fun publicEpisode() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("publicComments") == "1" && BuildConfig.DEBUG)
        runBlocking {
            val args = InstrumentationRegistry.getArguments()
            val route = args.getString("fallbackDns").orEmpty()
            if (route.isNotBlank()) {
                check(android.os.Build.FINGERPRINT.contains("sdk"))
                val lookup = cn.liuguang.cinema.data.Net.lookup
                lookup.configure(route)
                check(lookup.provider == route)
                report("backup DNS=$route")
            }
            val api = CommentCatalog()
            var successes = 0
            for ((source,query) in listOf(CommentSource.Tencent to "三体", CommentSource.Iqiyi to "狂飙")) {
                val result = api.search(query,listOf(source))
                if (source in result.unavailable) withContext(Dispatchers.IO) {
                    val name = if (source == CommentSource.Iqiyi) "search.video.iqiyi.com" else "pbaccess.video.qq.com"
                    val lookup = runCatching { java.net.InetAddress.getAllByName(name).toList() }.getOrDefault(emptyList())
                    report("$source resolver count=${lookup.size} public=${lookup.count(cn.liuguang.cinema.data.Net::publicAddress)}")
                }
                report("$source shows=${result.shows.size} unavailable=${result.failures[source]}")
                val show = result.shows.firstOrNull { it.title == query } ?: continue
                try {
                    val options = api.episodes(show,1)
                    report("$source episodes=${options.size}")
                    if (source == CommentSource.Tencent) {
                        val missing = (1..30).first { k -> options.none { it.number == k } }
                        val expanded = api.episodes(show,missing)
                        val numbers = expanded.mapNotNull { it.number }.toSet()
                        report("$source missing=$missing full=${expanded.size} complete=${numbers.containsAll((1..30).toList())}")
                        check(numbers.containsAll((1..30).toList())) { "Incomplete episode list" }
                    }
                    val entry = options.firstOrNull { it.number == 1 } ?: continue
                    val window = CommentWindow(api,CommentMatch(source,entry,query),"","")
                    var count = 0
                    window.update(5000,2700000) { count = it.size }
                    report("$source episode=1 comments=$count")
                    if (count > 0) successes++
                } catch (ex: CancellationException) { throw ex }
                catch (ex: IllegalStateException) { throw ex }
                catch (ex: Exception) { report("$source blocked=${ex.javaClass.simpleName} ${ex.forUser()}") }
            }
            if (route.isNotBlank()) cn.liuguang.cinema.data.Net.lookup.configure("system")
            check(successes > 0) { "No public provider returned actual matching comments" }
        }
    }
}
