package cn.liuguang.cinema

import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SubtitleParityTest {
    private fun cue(start:Long,end:Long,text:String="星空")=TimedText.Cue(start,end,text,-1)
    private fun film(site:String="remote")=singleFilm("星空","https://media.example.org/sample",site)
    private val srt="1\n00:00:01,000 --> 00:00:04,000\n星河\n\n2\n00:00:02,000 --> 00:00:03,000\nGalaxy\n"

    @Test fun timingChangesOnlyTheSubtitleClockAndSrtRoundTrips() {
        val timing=SubtitleTiming(500,1.25f)
        val cues=CaptionFiles.parse(srt)
        assertEquals(1000,timing.stamp(1300))
        assertEquals(2000,timing.stamp(2100))
        assertEquals(-625,timing.stamp(0))
        val corrected=timing.corrected(cues)
        assertEquals(listOf(1300L,2100L),corrected.map { it.start })
        assertEquals(listOf(3700L,2900L),corrected.map { it.end })
        val reimported=CaptionFiles.parse(SubtitleCloud.srt(corrected))
        assertEquals(reimported.map { it.text },cues.map { it.text })
        assertEquals(1300,reimported.first().start)
        assertEquals(1000,cues.first().start)
        assertTrue(SubtitleTiming(-4500).corrected(cues).isEmpty())
        assertEquals(0,SubtitleTiming(-1200).corrected(cues).first().start)
        assertEquals(7300,timing.corrected(listOf(cue(3500,Long.MAX_VALUE))).single().end)
        assertEquals(listOf(-2000L,-500L,-100L,100L,500L,2000L),SubtitleTiming.steps)
        assertEquals(listOf(.95f,.96f,1f,1.04f,1.05f),SubtitleTiming.presets)
        for (v in listOf(.79f,1.26f,Float.NaN)) assertTrue(runCatching { SubtitleTiming(speed=v) }.isFailure)
        assertTrue(runCatching { SubtitleTiming(60001) }.isFailure)
    }

    @Test fun overlappingCuesAndSeekDoNotEraseTheLongerLine() {
        val loaded=LoadedCaptions("a","字幕",CaptionFiles.parse(srt))
        assertEquals("",loaded.active(999))
        assertEquals("星河",loaded.active(1000))
        assertEquals("星河\nGalaxy",loaded.active(2400))
        assertEquals("星河",loaded.active(3000))
        assertEquals("",loaded.active(4000))
        assertEquals("星河\nGalaxy",loaded.active(2400))
        val open=LoadedCaptions("a","歌词",listOf(cue(0,Long.MAX_VALUE),cue(100,Long.MAX_VALUE,"继续")))
        assertEquals("继续",open.active(2000))
    }

    @Test fun sameDirectoryPrefersExactStemAndRejectsAdjacentEpisodes() {
        val all=listOf("剧.第1集.简中.ssa","剧.第1集.vtt","剧.第10集.srt","剧.第1集.zh-Hans.srt",
            "剧.第1集.中英.ass","剧.第1集.下集.srt","剧.第1集.srt.zip","剧.第1集.中英.ass")
        val tracks=CaptionFiles.siblings("剧.第1集.mp4",all,{ it },{ it })
        assertEquals("剧.第1集.vtt",tracks.first())
        assertEquals(4,tracks.size)
        assertTrue(tracks.all { "剧.第1集" in CaptionFiles.stems(it) })
        assertTrue(CaptionFiles.matches("S01E01.MKV","s01e01.EN.forced.sRT"))
        assertFalse(CaptionFiles.matches("S01E01.mp4","S01E01.1080p.ass"))
        assertFalse(CaptionFiles.matches("片名.MKV","片名-1.ass"))
        assertTrue(CaptionFiles.stems("片名.mkv").isEmpty())
    }

    @Test fun codecsAndPlainTextFormats() {
        for (c in listOf(Charsets.UTF_8,Charsets.UTF_16,charset("GB18030"))) {
            assertEquals("星河",CaptionFiles.parse(CaptionFiles.decode(srt.toByteArray(c))).first().text)
        }
        val ass="[Script Info]\n[Events]\nDialogue: 0,0:00:00.80,0:00:02.00,Default,,0,0,0,,海浪\\NWaves"
        val track=CaptionSources.provided(Playback(film(),subtitle=ass)).single()
        assertEquals("海浪\nWaves",CaptionFiles.parse(track.value).single().text)
        val vtt=CaptionFiles.parse("WEBVTT\n\n00:00:03.000 --> 00:00:04.100 align:center\n岛屿\n\n")
        assertEquals(4100,vtt.single().end)
    }

    @Test fun sitesMayProvideMixedTracksButCannotReadLocalFilesOrLeakLinkLabels() {
        val tracks=CaptionSources.provided(Playback(film(),subtitle="""[
          {"lang":"简中","url":"https://sub.example.org/a?signature=test"},
          {"label":"https://example.org/private?auth=test","src":"//sub.example.org/b"},
          {"url":"https://sub.example.org/a?signature=test"},
          {"file":"content://local/test"},{"file":"http://127.0.0.1/s"},
          {"url":"https://u:p@example.org/leak"},{"url":"file:///etc/a"}]"""))
        assertEquals(2,tracks.size)
        assertEquals("简中",tracks.first().title)
        assertTrue(tracks.none { "?" in it.title || "/" in it.title })
        assertTrue(CaptionSources.provided(Playback(film(),subtitle="content://local/a")).isEmpty())
        val local=film("local").copy(localSubtitles=mapOf("中文" to "content://provider/1","英文" to "content://provider/2"))
        assertEquals("英文",CaptionSources.provided(Playback(local,subtitle="content://provider/2")).first().title)
        val tagged="中文\$https://s.example.org/a#英文\$https://s.example.org/b"
        assertEquals(listOf("中文","英文"),CaptionSources.provided(Playback(film(),subtitle=tagged)).map { it.title })
    }

    @Test fun officialSubtitleDataValidatesLanguageTimestampsAndEpisodeIdentity() {
        val tracks=CaptionSources.biliTracks(JSONObject("""{"subtitle":{"subtitles":[
            {"lan_doc":"中文","subtitle_url":"//aisubtitle.hdslb.com/a"},
            {"lan":"en","subtitle_url":"http://example.org/clear"},
            {"lan":"fr","subtitle_url":"https://127.0.0.1/b"}]}}"""))
        assertEquals("中文",tracks.single().title)
        assertTrue(tracks.single().bili)
        val rows=CaptionFiles.parse("""{"body":[{"from":2.501,"to":4.1,"content":"片尾"},
            {"from":-0.1,"to":1,"content":"早"},{"from":1,"to":1,"content":"空"},
            {"from":1.25,"to":2,"content":"字幕"},{"content":"无效"}]}""")
        assertEquals(listOf(1250L,2501L),rows.map { it.start })
        val line=Line("a",listOf(Episode("第一集","bili:12:13:0"),Episode("第一集","bili:12:14:0")))
        val first=Playback(film().copy(lines=listOf(line,line)),subtitle="S")
        assertEquals("bili:12:13:0",CaptionSources.reference(first))
        assertNotEquals(first.captionKey,first.selectEpisode(1,0).captionKey)
        assertNotEquals(first.captionKey,first.selectEpisode(0,1).captionKey)
        assertTrue(first.selectEpisode(0,1).subtitle.isBlank())
    }
}
