package cn.liuguang.cinema.player

import cn.liuguang.cinema.data.Playback
import cn.liuguang.cinema.data.text
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneOffset
import kotlin.math.abs

/** A source category is stronger evidence than keywords in an episode title.
 * Do not classify by synopsis, character names, cast, or provider priority. */
internal enum class CommentKind(val label: String) {
    Unknown(""), Animation("动画"), Series("电视剧"), Movie("电影"), Documentary("纪录片"), Variety("综艺");

    companion object {
        private val animation = Regex("动画|動畫|动漫|動漫|番剧|番劇|国创|国漫|日漫|卡通|动画片|anime",RegexOption.IGNORE_CASE)
        private val series = Regex("电视剧|電視劇|连续剧|剧集|真人剧|真人版|国产剧|大陆剧|内地剧|欧美剧|港剧|美剧|日剧|韩剧|台剧|网剧|短剧")
        fun read(value:String):CommentKind = when {
            animation.containsMatchIn(value) -> Animation
            "纪录片" in value || "紀錄片" in value -> Documentary
            "综艺" in value || "綜藝" in value -> Variety
            series.containsMatchIn(value) -> Series
            "电影" in value || "電影" in value -> Movie
            else -> Unknown
        }
    }
}

internal object CommentMetadata {
    private val date = Regex("""^((?:19|20)\d{2})(?:$|[-./年 ]|\d{4}$)""")
    private val total = Regex("""(?:全|共)\s*(\d{1,4})\s*[集话期]""")
    private val seasonTag = Regex("""(?:第\s*([一二三四五六七八九十两\d]{1,3})\s*季|(?i)(?:^|[^a-z])s(?:eason\s*)?(\d{1,2})(?:\b|e\d))""")

    fun year(value:String):String {
        val input=value.trim()
        date.find(input)?.let { return it.groupValues[1] }
        if (input.length!=10 && input.length!=13) return ""
        val epoch=input.toLongOrNull()?.takeIf { it>0L } ?: return ""
        val instant=if (input.length==13) Instant.ofEpochMilli(epoch) else Instant.ofEpochSecond(epoch)
        return instant.atOffset(ZoneOffset.ofHours(8)).year.takeIf { it in 1900..2099 }?.toString().orEmpty()
    }
    fun total(value:String):Int = total.find(value)?.groupValues?.get(1)?.toIntOrNull() ?: 0
    fun season(value:String):Int? {
        val m=seasonTag.find(value) ?: return null
        val spec=m.groupValues[1].ifEmpty { m.groupValues[2] }.replace('两','二')
        spec.toIntOrNull()?.let { return it }
        fun digit(s:String, fallback:Int) = if (s.isEmpty()) fallback else "零一二三四五六七八九".indexOf(s)
        return if ('十' in spec) digit(spec.substringBefore('十'),1)*10 + digit(spec.substringAfter('十'),0)
            else digit(spec,0).takeIf { it>0 }
    }
    fun biliYear(row:JSONObject):String = sequenceOf(row.optJSONObject("publish")?.text("pub_time").orEmpty(),
        row.text("year"),row.text("pubtime"),row.text("pub_time"),row.text("release_date_show"))
        .map(::year).firstOrNull { it.isNotEmpty() }.orEmpty()
    fun biliKind(row:JSONObject,section:String=""):CommentKind {
        val kind=CommentKind.read(row.text("season_type_name")+" "+row.text("type_name")+" "+row.text("typeName"))
        return if (kind!=CommentKind.Unknown) kind else if (section=="media_bangumi") CommentKind.Animation
        else CommentKind.Unknown
    }
}

internal class CommentEdition(item:Playback) {
    private val film=item.film
    private val lineSize=item.currentLine.episodes.size
    private val declared=CommentMetadata.total(film.remark)
    private val count=declared.takeIf { it>0 } ?: lineSize
    private val season=CommentMetadata.season(film.name) ?: CommentMetadata.season(item.episode.name)
    val year=CommentMetadata.year(film.year)
    val kind=CommentKind.read(film.genre+" "+film.remark+" "+film.name.takeLast(16))
    val cacheKey="v3|$year|$kind|$count|$season"

    fun accepts(show:CommentSeries):Boolean {
        val other=show.kind
        if (kind!=CommentKind.Unknown && other!=CommentKind.Unknown && kind!=other) return false
        if (year.isNotEmpty() && show.year.isNotBlank() && CommentMetadata.year(show.year).let { it.isNotEmpty() && it!=year }) return false
        val candidate=CommentMetadata.season(show.title)
        if (season!=null && candidate!=null && season!=candidate) return false
        if ((season ?: 1)>1 && candidate==null || season==null && (candidate ?: 1)>1) return false
        val target=show.total
        if (target>0 && declared>0 && declared!=target) return false
        // Truncated site listings and currently airing shows may not contain
        // every episode. A shorter, completed season cannot explain a longer cut.
        if (target>0 && count>=6 && target+1<count && target*5<count*4) return false
        if (count>=6 && target>0 && target!=count && ("完结" in film.remark || "全集" in film.remark)) return false
        if (kind==CommentKind.Unknown && other==CommentKind.Animation && count>=6 &&
            year.isEmpty() && target!=count) return false
        return true
    }

    fun compatibleLength(episode:CommentEpisode, duration:Long):Boolean {
        if (duration !in 180_000L..43_200_000L || episode.durationMs !in 60_000L..43_200_000L) return true
        return abs(duration-episode.durationMs)<=maxOf(120_000L,duration/5)
    }
}
