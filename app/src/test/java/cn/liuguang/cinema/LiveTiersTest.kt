package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import org.junit.Assert.*
import org.junit.Test

class LiveTiersTest {
    private fun room(vararg titles: String, mirrors: List<String> = listOf("线路5","线路14")): Playback {
        val lines = titles.mapIndexed { i,name ->
            Line(name,mirrors.mapIndexed { j,mirror -> Episode(mirror,"room-$i-$j") })
        }
        return Playback(Film("example","42","房间",lines=lines),index=mirrors.lastIndex,start=900,
            headers=mapOf("Authorization" to "fixture"),stream="https://stream.example/first",resolvedIndex=mirrors.lastIndex)
    }

    @Test fun rowsAreQualitiesButOnlyWithinTheSameMirror() {
        val play = room("蓝光8M","流畅","超清","蓝光4M").withLiveTiers()
        assertTrue(play.live)
        assertEquals(0L,play.start)
        assertEquals(listOf(0,3,2,1),play.liveTiers.map { it.line })
        assertEquals(listOf(8_000_000L,4_000_000L,0L,0L),play.liveTiers.map { it.bps })
        assertTrue(play.liveTiers.all { it.index==1 })
        val lower = play.selectEpisode(3,1)
        assertFalse(lower.live)
        assertTrue(lower.liveTiers.isEmpty())
        assertEquals("room-3-1",lower.episode.url)
        assertTrue(lower.headers.isEmpty())
        assertTrue(lower.stream.isEmpty())
        assertEquals(-1,lower.resolvedIndex)
        assertTrue(play.copy(film=play.film.copy(site="live"),liveTiers=emptyList()).selectEpisode(1,0).live)
    }

    @Test fun columnsAreQualitiesNeverMixRoomsOrProviders() {
        val raw = room("源 1","源 2",mirrors=listOf("原画1080P60","蓝光4M","超清","高清"))
        val play = raw.copy(line=1,index=1,resolvedIndex=1).withLiveTiers()
        assertTrue(play.live)
        assertEquals(listOf(0,1,2,3),play.liveTiers.map { it.index })
        assertTrue(play.liveTiers.all { it.line==1 })
        assertEquals("蓝光4M",play.liveTiers.single { it.selected(play) }.name)
        assertTrue(play.selectEpisode(1,2).liveTiers.isEmpty())
    }

    @Test fun neverTreatSeriesMirrorsOrUnidentifiedRowsAsQuality() {
        val a = room("蓝光8M","超清")
        val second = a.film.lines.last()
        val changed = a.copy(film=a.film.copy(lines=listOf(a.currentLine,second.copy(episodes=second.episodes.reversed()))))
        for (play in listOf(changed,a.copy(audio=true),a.copy(cacheId="download"),
            a.copy(streams=listOf(StreamChoice("4K","a"),StreamChoice("720P","b"))),
            room("超清","高清",mirrors=listOf("第1集","第2集")),
            room("蓝光8M","蓝光8M"),room("超清","超清版导演剪辑"),room("4K资源","1080P线路"),
            room("原画","备用"),room("高清"),room("高清","超清",mirrors=listOf("线路1","线路1")),
            room("电影","电视剧",mirrors=listOf("第1集","超清","第3集")))) {
            assertSame(play,play.withLiveTiers())
        }
    }

    @Test fun repeatedLabelsNeedComparableDistinctRatesOrResolutions() {
        val play = room("超清720P60","超清1080P60","超清720P30","高清").withLiveTiers()
        assertEquals(listOf(1,0,2,3),play.liveTiers.map { it.line })
        assertTrue(play.liveTiers.all { it.index == 1 && it.bps == 0L })
        for (unclear in listOf(room("超清","超清720P"),room("蓝光4M","蓝光1080P60"),
            room("超清720P","超清720P60"),room("蓝光0M","超清"),
            room("原画1080P60","原画1080p60"))) {
            assertSame(unclear,unclear.withLiveTiers())
        }
    }

    @Test fun weakerNetworkCannotRaiseExplicitBitrateOrPixelLoad() {
        fun down(vararg names: String): String? {
            val item = room(*names).withLiveTiers()
            check(item.liveTiers.isNotEmpty())
            return LivePressure().apply { stall(1000) }.lower(item,4000,true,0)?.name
        }
        assertEquals("高清1M",down("原画4M","蓝光8M","超清4M","高清1M"))
        assertNull(down("原画2M","蓝光4M"))
        assertEquals("高清480P30",down("原画720P30","蓝光1080P30","超清720P60","高清480P30"))
        assertEquals("超清720P30",down("原画1080P30","超清720P30"))
        assertEquals("超清",down("蓝光4M","超清","高清"))
    }

    @Test fun sustainedStallOrTwoNearbyStallsMoveOneStepAndBriefDipsDoNot() {
        val play = room("蓝光8M","蓝光4M","超清","流畅").withLiveTiers()
        val pressure = LivePressure()
        assertNull(pressure.lower(play,12000,true,0))
        pressure.stall(13000)
        assertNull(pressure.lower(play,13500,true,0))
        assertNull(pressure.lower(play,14000,false,1200))
        pressure.stall(17000)
        assertEquals(1,pressure.lower(play,17200,true,150)?.line)
        assertNull(pressure.lower(play,18000,true,0))
        pressure.reset()
        pressure.stall(32000)
        assertNull(pressure.lower(play,32600,true,0))
        assertNull(pressure.lower(play,34500,true,4500))
        assertEquals(1,pressure.lower(play,35500,true,220)?.line)
        pressure.reset()
        assertNull(pressure.lower(play,80000,true,0))
        pressure.stall(85000)
        pressure.stall(110000)
        assertNull(pressure.lower(play,110100,true,0))
        assertNull(pressure.lower(play.copy(line=3),118000,true,0))
    }
}
