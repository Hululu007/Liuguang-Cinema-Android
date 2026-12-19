package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.*
import java.io.IOException
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CommentArchiveTest {
    @get:Rule val temp=TemporaryFolder()
    private val playback=Playback(Film("catalog","id","风车",year="2026",lines=listOf(
        Line("原站",listOf(Episode("第1集","https://example.invalid/one"), Episode("第2集","https://example.invalid/two"))))))
    private val sources=listOf(listOf(CommentSource.Bili))
    private val xml="""<i><d p="1,7,25,16777215,0">[0,0,"1-0",4,"文字",10,0,1,1,2000,500]</d></i>"""
    private val snapshot=CommentArchive.Record(TimedText.comments(xml,"",""),CommentSource.Bili,"101")

    @Test fun corruptionPrivacyBoundariesClockAndClearingOutstandingWrites() = runBlocking {
        var now=1_800_000_000_000L
        val folder=temp.newFolder()
        val cache=CommentArchive(folder,{ now })
        val session=cache.session("credentials")
        val key="https://example.invalid/secret"
        session.write(key,snapshot)
        val file=folder.listFiles()!!.single()
        assertFalse(file.name.contains("secret"))
        assertFalse(file.readText().contains("credentials"))
        assertFalse(file.readText().contains("example.invalid"))
        assertNull(cache.session("other").read(key))
        assertNull(cache.session("credentials",refresh=true).read(key))
        val cue=session.read(key)!!.cues.single()
        assertEquals("文字",cue.text)
        assertEquals(0.5f,cue.motion.fraction(1500),0f)
        assertEquals(0.75f,cue.motion.alpha(1000,4000),0f)
        file.writeBytes(file.readBytes().apply { this[lastIndex]=(this[lastIndex].toInt() xor 1).toByte() })
        assertNull(session.read(key))
        assertFalse(file.exists())
        session.write(key,snapshot)
        file.writeBytes(file.readBytes().copyOf(18))
        assertNull(session.read(key))
        session.write(key,snapshot)
        session.write("none",CommentArchive.Record())
        now+=15*60_000L-1
        assertTrue(session.read("none")!!.miss)
        now++
        assertNull(session.read("none"))
        assertNotNull(session.read(key))
        now+=48*3600_000L-15*60_000L
        assertNull(session.read(key))
        session.write(key,snapshot)
        assertTrue(cache.size()>0L)
        assertEquals(0L,cache.clear())
        session.write(key,snapshot)
        assertEquals(0L,cache.size())
        val older=cache.session("credentials")
        cache.invalidate()
        older.write(key,snapshot)
        assertEquals(0L,cache.size())
    }

    @Test fun boundedByCountBytesAndCueCount() = runBlocking {
        var now=1_800_000_000_000L
        val folder=temp.newFolder()
        val cache=CommentArchive(folder,{ now })
        val session=cache.session("s")
        session.write("bad",snapshot.copy(cues=List(30_001) { snapshot.cues.first() }))
        assertEquals(0L,cache.size())
        repeat(161) { i -> session.write(i.toString(),snapshot); now+=1000 }
        assertEquals(160,folder.listFiles()!!.size)
        assertNull(session.read("0"))
        assertNotNull(session.read("160"))
        val small=CommentArchive(temp.newFolder(),{ now },budget=cache.size()/160)
        val s=small.session("s")
        s.write("first",snapshot)
        s.write("second",snapshot)
        assertNull(s.read("first"))
        assertNotNull(s.read("second"))
        s.write("big",snapshot.copy(cues=snapshot.cues+snapshot.cues))
        assertNull(s.read("big"))
        assertNotNull(s.read("second"))
    }

    @Test fun episodeCacheDoesNotRepeatCallsAndManualRefreshBypassesBothKinds() = runBlocking {
        val cache=CommentArchive(temp.newFolder())
        var calls=0
        var empty=false
        val http=CommentHttp { url,_,_,_ ->
            calls++
            when {
                empty -> """{"code":0,"data":{"result":[]}}"""
                "search/all" in url -> """{"code":0,"data":{"result":[{"result_type":"media_bangumi","data":[{"season_id":10,"title":"风车","pubtime":"2026"}]}]}}"""
                "/season?" in url -> """{"result":{"title":"风车","episodes":[{"title":"1","cid":101},{"title":"2","cid":102}]}}"""
                "list.so?oid=" in url -> xml.replace("文字",url.substringAfterLast('='))
                else -> error("Unexpected provider")
            }.toByteArray()
        }
        suspend fun match(idx:Int=0,refresh:Boolean=false): ReadyComments? {
            val api=CommentCatalog(http=http).apply { archive=cache.session("public",refresh) }
            return CommentMatcher.match(api,playback.copy(index=idx),sources,0L,100000L) {}
        }
        assertEquals("101",match()!!.cues.single().text)
        val hit=match()!!
        assertEquals(3,calls)
        hit.window.update(10000L,100000L) { fail("duplicate render") }
        assertEquals(3,calls)
        assertEquals("102",match(1)!!.cues.single().text)
        assertEquals(6,calls)
        empty=true
        assertNull(match(refresh=true))
        assertNull(match())
        assertEquals(7,calls)
        empty=false
        assertEquals("101",match(refresh=true)!!.cues.single().text)
        assertEquals("101",match()!!.cues.single().text)
        assertEquals(10,calls)
    }

    @Test fun networkFailuresAndCancellationAreNotNegativeHits() = runBlocking {
        var now=0L
        val health=CommentHealth { now }
        val cache=CommentArchive(temp.newFolder())
        var calls=0
        val api=CommentCatalog(http=CommentHttp { _,_,_,_ -> calls++; throw IOException() }).also {
            it.archive=cache.session("test")
            it.health=health
        }
        repeat(4) {
            val error=runCatching { CommentMatcher.match(api,playback,sources,0L,100000L) {} }.exceptionOrNull()
            assertTrue(error is UserProblem)
        }
        assertEquals(3,calls)
        assertTrue(health.cooling(CommentSource.Bili))
        now+=180000L
        assertFalse(health.cooling(CommentSource.Bili))
        val entered=CompletableDeferred<Unit>()
        val waiting=CommentCatalog(http=CommentHttp { _,_,_,_ -> entered.complete(Unit); awaitCancellation() })
            .apply { archive=cache.session("test") }
        val request=launch { CommentMatcher.match(waiting,playback,sources,0L,100000L) {} }
        withTimeout(3000) { entered.await() }
        request.cancelAndJoin()
        assertEquals(0L,cache.size())
    }

    @Test fun chineseEpisodeMarkersSeasonAndNonEpisodes() {
        fun number(label:String) = CommentMatcher.episodeNumber(playback.copy(film=playback.film.copy(
            lines=listOf(Line("播放",listOf(Episode(label,"test")))))))
        assertEquals(32,number("风车 第三十二集"))
        assertEquals(12,number("风车.S02E012.2160p.mkv"))
        assertEquals(2,number("第０２話"))
        for (label in listOf("年份 2025","2026","2160","1080p","第1集 花絮","第3-4集","风车 03-04")) assertNull(label,number(label))
    }
}
