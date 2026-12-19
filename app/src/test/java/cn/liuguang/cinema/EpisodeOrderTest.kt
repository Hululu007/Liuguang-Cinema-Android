package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.ui.episodeDisplayName
import cn.liuguang.cinema.ui.episodeRows
import cn.liuguang.cinema.ui.indexedEpisodes
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class EpisodeOrderTest {
    private fun line(vararg names: String) = Line("云盘",names.mapIndexed { i,name -> Episode(name,"https://example.org/$i?t=temp") })

    @Test fun providerDirectorySuffixDoesNotHideEpisodeOrChangeSeason() {
        val sample = "[774.4MB]1.mkv【测试/测试 第1季】"
        assertEquals("episode:1:1",episodeKey(sample))
        assertEquals("第 1 集\n774.4MB",episodeDisplayName(sample))
        assertEquals("episode:2:27",episodeKey("27.mp4 [作品/第2季]"))
        assertEquals("episode:2:4",episodeKey("04.MKV【剧名\\S02】"))
        for (label in listOf("1.mkv【剧/花絮】","2026.mkv【剧/第一季】","S02E04.mkv【剧/第一季】",
            "1.mkv【剧/第一季/第二季】","2.ts【剧/第1集】","1.mkv【剧/番外】","1.mkv【剧/预告】"))
            assertFalse(label,episodeKey(label).startsWith("episode:"))
    }

    @Test fun stableSeasonOrderWithUnnumberedExtrasAndDuplicates() {
        val source = line("第二季第十集","2026","S01E10","花絮 E04","S02E3",
            "第2集 国语","第2集 粤语","剧名_01.1080p.mkv","2160p","番外 01")
        val order = source.episodeIndex.arrange("")
        assertEquals(listOf(7,5,6,2,4,0,1,3,8,9),order.indices)
        assertEquals(source.episodes.indices.toList(),source.episodeIndex.arrange(null).indices)
        assertEquals(5,order.neighbor(7,1))
        assertEquals(6,order.neighbor(2,-1))
        assertNull(order.neighbor(7,-1))
        assertNull(order.neighbor(9,1))
        assertEquals(listOf(6,5),indexedEpisodes(source,"002",true,order))
        assertEquals(listOf(2,0),indexedEpisodes(source,"10",false,order))
        assertEquals(listOf(7),indexedEpisodes(source,"1080p",false,order))
        assertTrue(indexedEpisodes(source,"4",false,order).isEmpty())
    }

    @Test fun pinsSurviveFreshLinksRenamesAndAdditionsWithoutTakingAnotherFile() {
        val first = line("第 9 集","第 4 集","第 2 集","番外","预告")
        val code = first.episodeIndex.encode(listOf(3,0,3,1,77,-1))
        assertEquals(listOf(3,0,1,2,4),first.episodeIndex.arrange(code).indices)
        val updated = line("预告","新剧.S01E09.1080p.mkv","第2集","第1集","番外")
        assertEquals(listOf(4,1,3,2,0),updated.episodeIndex.arrange(code).indices)
        assertFalse(code.contains("番外"))
        assertFalse(code.contains("temp"))
        assertFalse(code.contains("https"))
        assertEquals(listOf(3,2,1,0,4),updated.episodeIndex.arrange("broken").indices)
        assertTrue(indexedEpisodes(line("E02","E07"),"1",false).isEmpty())
        assertEquals(listOf(0),indexedEpisodes(line("正片","彩蛋"),"1",false))
    }

    @Test fun explicitPreferencesAreWorkScopedAndLineSpecificAndReversible() {
        val source = line("第2集 国语","第2集 粤语","第1集")
        val film = Film("repo","id","剧名",lines=listOf(source,source.copy()))
        val current = Playback(film,index=1,stream="resolved",resolvedIndex=1,start=83100L)
        val code = source.episodeIndex.encode(listOf(1))
        val json = JSONObject().apply { recordOrder(film,0,code) }
        val restored = JSONObject(json.toString())
        val work = restored.getJSONObject(film.identity)
        assertEquals(code,work.getString(film.lineKey(0)))
        assertFalse(work.has(film.lineKey(1)))
        assertFalse(restored.has(film.copy(site="different").identity))
        assertEquals(listOf(1,2,0),source.episodeIndex.arrange(code).indices)
        assertEquals("resolved",current.episode.url)
        assertEquals(83100L,current.start)
        assertEquals("第2集 粤语",current.episode.name)
        assertEquals(1,current.index)
        val fresh = line("第1集","第2集 粤语","第2集 国语")
        assertEquals(listOf(1,0,2),fresh.episodeIndex.arrange(code).indices)
        restored.recordOrder(film,0,"")
        assertEquals(0,work.length())
        restored.recordOrder(film,0,null)
        assertFalse(restored.has(film.identity))
    }

    @Test fun longCellsExpandWithoutChangingOriginalIndexesOrKeyboardOrder() {
        val labels=listOf(7 to "1",6 to "第 2 集\n810MB",4 to "特别篇 · 特别长的幕后访谈与拍摄现场记录",
            13 to "完整访谈片段".repeat(12),1 to "4")
        for (cols in 1..9) for (em in listOf(12f,18f,25f)) {
            val rows=episodeRows(labels,cols,72f,em)
            assertEquals(labels.map { it.first },rows.flatten().map { it.index })
            for (row in rows) {
                assertTrue(row.all { it.columns in 1..cols })
                assertTrue(row.sumOf { it.columns } <= cols)
            }
        }
        val row=episodeRows(labels,4,72f,12f).flatten()
        assertEquals(1,row[0].columns)
        assertTrue(row[2].columns > 1)
        assertEquals(4,row[3].columns)
    }

    @Test fun episodeLabelsKeepVariantAndTailAndStayBounded() {
        val label = episodeDisplayName("剧名".repeat(90) + ".S03E07.粤语.2160p.HDR.mkv")
        assertTrue(label.contains("第 3 季 · 第 7 集"))
        assertTrue(label.contains("粤语") && label.contains("2160p"))
        val other = episodeDisplayName("🌊".repeat(35) + "幕后特辑-导演访谈.mkv")
        assertTrue(other.endsWith("导演访谈"))
        assertTrue(other.contains('…'))
        assertEquals(other,other.toByteArray().toString(Charsets.UTF_8))
        assertTrue(other.codePointCount(0,other.length) <= 20)
        assertEquals("特别篇",episodeDisplayName("特别篇"))
    }
}
