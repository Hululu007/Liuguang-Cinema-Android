package cn.liuguang.cinema.data

import java.text.Normalizer
import java.util.Locale

/** Normalize only definite episode markers. Years, resolutions, extras and alternate
 * parts must never become episode numbers just because they contain digits. */
private val sizeTag = Regex("""[\[【(]\s*\d+(?:\.\d+)?\s*[KMGT]I?B\s*[\]】)]""")
private val extension = Regex("""\.(?:MP4|MKV|TS|M2TS|WEBM|MOV|AVI|FLV|WMV|RMVB|M4V|M3U8|MPG|MPEG)$""")
// Some file pickers append the full parent path to a filename. Keep the
// original for history and long presses, and use only unambiguous path hints.
private val folderLabel = Regex("""(?:【([^【】\r\n]{1,512})】|\[([^\[\]\r\n]{1,512})])$""")
private val folderSeason = Regex("""(?<![A-Z0-9])S([0-9]{1,3})(?![A-Z0-9])""")
internal fun cloudFileParts(name: String): Pair<String,String>? {
    if (name.length !in 7..2048) return null
    val value = name.trim()
    if (!value.endsWith('】') && !value.endsWith(']')) return null
    val match = folderLabel.find(value) ?: return null
    val path = match.groupValues[1].ifEmpty { match.groupValues[2] }
    val file = value.substring(0,match.range.first).trimEnd()
    if ('/' !in path && '\\' !in path || !extension.containsMatchIn(file.uppercase(Locale.ROOT))) return null
    return file to path
}

internal fun cloudFileSize(name: String): String? =
    sizeTag.find(name.uppercase(Locale.ROOT))?.value?.let { it.substring(1,it.lastIndex).trim() }

private val extra = Regex("""预告|預告|花絮|彩蛋|幕后|番外|特典|特别篇|特别版|先导|解说|删减片段|完整版合集|剧场版|上集|下集|上篇|下篇|(?:^|[ ._\[(【-])(?:SP\d*|OVA|TRAILER|PART\s*\d+|上|中|下)(?:$|[ ._\])】-])""")
private const val numeral = "[0-9零〇一二三四五六七八九十百千两]"
private val seasonEpisode = Regex("""(?<![A-Z0-9])S([0-9]{1,3})[ ._-]*E(?:P(?:ISODE)?)?[ ._-]*([0-9]{1,5})(?![0-9])""")
private val explicitEpisode = Regex("""(?<![A-Z0-9])E(?:P(?:ISODE)?)?[ ._-]*([0-9]{1,5})(?![0-9])""")
private val localEpisode = Regex("""第\s*($numeral{1,8})\s*[集话話回期]""")
private val localSeason = Regex("""第\s*($numeral{1,6})\s*季""")
private val crossEpisode = Regex("""(?<![A-Z0-9])([0-9]{1,2})X([0-9]{2,3})(?![A-Z0-9])""")
private val ranges = Regex("""(?:[0-9]{1,5}\s*(?:[-~至&+]|和)\s*(?:第|E|EP)?\s*[0-9]{1,5})(?=$|[ ._集话])|(?:合辑|合集|连播|联播)""")
private val fileEpisode = Regex("""(?:^|[ _.\[(【-])([0-9]{1,3})(?=$|[ _.\])】\-])""")
private val nonEpisodeNumber = setOf(240,360,480,540,576,720)
private val plainNumber = Regex("""^(?:第\s*)?([0-9]{1,5})(?:\s*[集话話回期])?$""")
private val quality = Regex("""(?:蓝光|原画|正片|正篇|[高标超]清|中字|国语|粤语|双语|中英|完整版|UHD|FHD|HD|BD|4K|8K|DVD|WEB[ ._-]?DL|(?:480|720|1080|2160)P|HDR10?|\d{2}FPS|[HX]\.?26[45]|HEVC|AVC)""")
private val decorations = Regex("""[\s_.\[\]()【】\-·]+""")

private fun cleanEpisode(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC).uppercase(Locale.ROOT)
    .replace(sizeTag," ").trim().replace(extension,"").trim()

private fun number(raw: String): Int? {
    raw.toIntOrNull()?.let { return it }
    val digits = "零一二三四五六七八九"
    var total = 0
    var digit = 0
    var priorUnit = 10000
    for (char in raw) {
        val unit = when (char) { '十' -> 10; '百' -> 100; '千' -> 1000; else -> 0 }
        if (unit != 0) {
            if (unit >= priorUnit || digit > 9) return null
            total += (if (digit == 0) 1 else digit) * unit
            digit = 0
            priorUnit = unit
        } else {
            val value = when (char) { '〇' -> 0; '两' -> 2; else -> digits.indexOf(char) }
            if (value < 0) return null
            digit = digit * 10 + value
            if (digit > 99999) return null
        }
    }
    return total + digit
}

internal fun episodeKey(name: String): String {
    val fileRow = cloudFileParts(name)
    if (fileRow != null) {
        val (file,path) = fileRow
        val hint = Normalizer.normalize(path,Normalizer.Form.NFKC).uppercase(Locale.ROOT).replace('/',' ').replace('\\',' ')
        val label = "name:" + cleanEpisode(name)
        if (extra.containsMatchIn(hint) || ranges.containsMatchIn(hint) || localEpisode.containsMatchIn(hint) ||
            seasonEpisode.containsMatchIn(hint) || explicitEpisode.containsMatchIn(hint)) return label
        val seasons = localSeason.findAll(hint).map { number(it.groupValues[1]) }.plus(
            folderSeason.findAll(hint).map { it.groupValues[1].toInt() }).toSet()
        if (null in seasons || seasons.size > 1) return label
        val key = episodeKey(file)
        if (!key.startsWith("episode:")) return label
        val season = seasons.singleOrNull() ?: return key
        val base = cleanEpisode(file)
        if ((seasonEpisode.containsMatchIn(base) || localSeason.containsMatchIn(base) || crossEpisode.containsMatchIn(base)) &&
            !key.startsWith("episode:$season:")) return label
        return "episode:$season:" + key.substringAfterLast(':')
    }
    val normalized = cleanEpisode(name)
    val literal = "name:$normalized"
    if (normalized.isEmpty() || extra.containsMatchIn(normalized)) return literal
    val simple = plainNumber.matchEntire(normalized)
    if (simple != null) {
        val index = simple.groupValues[1].toInt()
        if (normalized.all(Char::isDigit) && (index in 1900..2099 || index in setOf(1080,1440,2160,4320))) return literal
        return "episode:1:$index"
    }

    val seasons = localSeason.findAll(normalized).map { number(it.groupValues[1]) }.toList()
    if (seasons.size > 1 || seasons.any { it == null }) return literal
    val explicitSeason = seasons.firstOrNull()
    val markers = seasonEpisode.findAll(normalized).map {
        it.groupValues[1].toInt() to it.groupValues[2].toInt()
    }.toMutableSet()
    val rest = seasonEpisode.replace(normalized," ")
    for (match in localEpisode.findAll(rest)) {
        val episode = number(match.groupValues[1]) ?: return literal
        markers += (explicitSeason ?: 1) to episode
    }
    for (match in explicitEpisode.findAll(rest)) markers += (explicitSeason ?: 1) to match.groupValues[1].toInt()
    if (markers.isEmpty()) for (match in crossEpisode.findAll(normalized))
        markers += match.groupValues[1].toInt() to match.groupValues[2].toInt()
    if (markers.isEmpty() && !ranges.containsMatchIn(normalized)) {
        // File labels such as "[700 MB] 剧名_03.1080p.mkv". Only infer a
        // separated number followed by the end of a filename or technical tags.
        val file = extension.containsMatchIn(name.trim().uppercase(Locale.ROOT))
        val candidates = fileEpisode.findAll(normalized).filter { token ->
            val tail = normalized.substring(token.range.last + 1)
            val head = normalized.substring(0,token.range.first)
            val tagged = quality.containsMatchIn(tail) || quality.containsMatchIn(head)
            (file || tagged) && (head.isNotBlank() || tail.isNotBlank()) &&
                token.groupValues[1].toInt() !in nonEpisodeNumber &&
                tail.replace(quality,"").replace(decorations,"").isEmpty() &&
                !head.endsWith("PART") && !head.endsWith("CD") && !head.endsWith("DISC")
        }.toList()
        candidates.singleOrNull()?.let { markers += (explicitSeason ?: 1) to it.groupValues[1].toInt() }
    }
    val (season, part) = markers.singleOrNull() ?: return literal
    if (explicitSeason != null && explicitSeason != season) return literal
    return "episode:$season:$part"
}

private fun featureEpisode(name: String, title: String): Boolean {
    val clean = cleanEpisode(name)
    if (clean.isEmpty() || extra.containsMatchIn(clean)) return false
    if (workTitle(clean) == workTitle(title)) return true
    val stripped = clean.replace(quality, "").replace(decorations, "")
    return (stripped.isEmpty() && quality.containsMatchIn(clean)) ||
        (stripped.isNotBlank() && workTitle(stripped) == workTitle(title))
}

fun matchEpisode(film: Film, preferredLine: String, episode: String, onlyLine: Int? = null): Pair<Int,Int>? {
    if (episode.isBlank()) return null
    val candidates = if (onlyLine != null) {
        if (onlyLine !in film.lines.indices) return null
        listOf(onlyLine)
    } else film.lines.indices.sortedByDescending { film.lines[it].name == preferredLine }
    val key = episodeKey(episode)
    for (i in candidates) film.lines[i].uniqueEpisode(key)?.let { return i to it }
    if (film.lines.all { it.episodes.size <= 1 } && featureEpisode(episode,film.name)) {
        for (i in candidates) if (film.lines[i].episodes.singleOrNull()?.let { featureEpisode(it.name,film.name) } == true)
            return i to 0
    }
    return null
}

/** A selection in a different source may inherit the clock only for a unique part on both sides. */
internal fun Playback.samePart(target: Film, targetLine: Int, targetIndex: Int): Boolean =
    (film.identity == target.identity || film.sameWorkAs(target)) &&
        currentLine.uniqueEpisode(episodeKey(episode.name)) == index &&
        matchEpisode(target, currentLine.name, episode.name, onlyLine = targetLine) == (targetLine to targetIndex)
