package cn.liuguang.cinema.data

import cn.liuguang.cinema.player.BlockRule
import cn.liuguang.cinema.player.CommentRules
import org.json.JSONObject

/** The link carries individually clocked, typed values. Device-only keys retain a
 * distinct name on the peer and cannot turn into a permission or a program path. */
internal object LinkedChoices {
    private val flags = setOf(
        "motion","next","resume","awake","adaptive","player.inline",
        "playback.cleanHls","playback.skipEnabled","preload","clarity","restoreColor","weak",
        "danmaku","filter","dm.outline","dm.bold","dm.scroll","dm.top",
        "dm.bottom","dm.colorful","dm.reverse","dm.special","dm.cache","dm.shadow",
        "dm.provider.tencent","dm.provider.iqiyi","dm.provider.aiyifan","dm.provider.renren","subtitlePlain","subtitleAuto",
        "subBold","douban.enabled","cloud.accel","ai.dual","aac","tilt",
        "gestureBoost","gestureLight","faceDown","tunnel","mix","tablet.sideFirst",
        "pc.hardware","pc.nativeAdvancedColor","pc.autoSwitchLine","pc.tray","updates.autoCheck"
    )
    private val choices = mapOf(
        "theme" to setOf("system","classicDark","classicLight","summerLight","summerNight"),
        "theme.light" to setOf("classicLight","summerLight"),
        "theme.dark" to setOf("classicDark","summerNight"),
        "dm.source" to setOf("auto","bilibili","aggregate","dandanplay","origin"),
        "bili.quality" to setOf("auto","127","126","125","120","116","112","80","64","32","16"),
        "bili.audio" to setOf("auto","hires","dolby","192","132","64"),
        "ai.asr" to setOf("qwen3-asr-flash-filetrans","paraformer-v2"),
        "ai.mt" to setOf("qwen-mt-flash","qwen-mt-plus"),
        "ai.target" to setOf("Chinese","Traditional Chinese","English","Japanese","Korean","French","German","Spanish","Russian"),
        "ai.source" to setOf("auto","zh","en","ja","ko"),
        "routes" to setOf("auto","retry","manual"),
        "musicOrder" to setOf("Sequence","All","One","Shuffle"),
        "color" to setOf("auto","hdr"),
        "seek" to setOf("5","10","15","30"),
        "size" to setOf("小","中","大"),
        "optics" to setOf("auto","rest","off"),
        "engine" to setOf("exo","ijk"),
        "decoder" to setOf("hardware","soft","auto"),
        "render" to setOf("surface","texture"),
        "backgroundMode" to setOf("pause","pip","audio")
    )
    private val integers = mapOf(
        "dm.density" to 0..3,
        "dm.color" to 0..4,
        "dm.advanceMs" to -15000..15000,
        "dm.tint" to 0..16777215,
        "subTone" to 0..3,
        "search.concurrency" to 1..36,
        "ui.bilibili.favoriteOrder" to 0..2,
        "ui.bilibili.followStatus" to 0..3,
        "vod.recommendations" to 0..1,
        "cloud.threads" to 1..CloudSettings.MAX_THREADS,
        "cloud.chunkMb" to 1..CloudSettings.MAX_CHUNK_MB,
        "aspect" to 0..3,
        "buffer" to 1..4,
        "downloadHeight" to 0..8640,
        "pc.networkCache" to 800..12000,
        "pc.liveCache" to 500..8000,
        "pc.quality" to 0..4,
        "pc.audioOutput" to 0..1,
        "pc.volume" to 0..100,
        "pc.closeBehavior" to 0..2
    )
    private val numbers = mapOf(
        "scale" to 0.9..1.25,
        "dm.size" to 14.0..36.0,
        "dm.opacity" to 0.15..1.0,
        "dm.coverage" to 0.1..1.0,
        "dm.speed" to 0.5..2.0,
        "dm.stroke" to 0.35..2.5,
        "dm.spacing" to 0.9..1.8,
        "subSize" to 14.0..30.0,
        "subAlpha" to 0.25..1.0,
        "subBackground" to 0.0..1.0,
        "subPosition" to 0.0..0.4,
        "tablet.side" to 0.24..0.49,
        "speed" to 0.5..3.0
    )
    private val permutations = mapOf(
        "dm.order" to setOf("bilibili","aggregate","dandanplay"),
        "dm.aggregate.order" to setOf("tencent","iqiyi","aiyifan","renren")
    )
    val keys = flags + choices.keys + integers.keys + numbers.keys + permutations.keys +
        setOf("dm.rules","timing.global")
    private val integer = Regex("-?(?:0|[1-9][0-9]{0,7})")
    private val decimal = Regex("""(?:0|[1-9][0-9]?)(?:\.[0-9]{1,8})?""")
    private val scale = Regex("""[01](?:\.[0-9]{1,4})?""")
    private val hash = Regex("[0-9a-f]{64}")
    private val millis = setOf("intro","tail","from","opening","ending")
    private val toggles = setOf("introOn","outroOn","keepOpening","keepEnding")
    private val sensitive = Regex("""(?i)(://|(?:token|password|cookie|apikey|authorization)\s*[:=]|[a-z]:\\)""")
    const val ORDER = "order."
    const val TIMING = "timing.show."
    const val RESET = "~"

    // Float.toString may produce an exponent or a ninth fractional digit at
    // the low end of a slider. Persist portable decimals at the point of entry.
    fun canonical(id:String,text:String):String {
        if (id !in numbers || text.length !in 1..24) return text
        val n=text.toDoubleOrNull()?.takeIf { it.isFinite() && it in numbers.getValue(id) } ?: return text
        val rounded=java.math.BigDecimal.valueOf(n)
            .setScale(if (id=="scale") 4 else 8,java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
        return if (id=="speed" && '.' !in rounded) rounded+".0" else rounded
    }

    fun dynamic(id: String) = (id.startsWith(ORDER) && hash.matches(id.removePrefix(ORDER))) ||
        (id.startsWith(TIMING) && hash.matches(id.removePrefix(TIMING)))

    /** Validate before touching storage. Only keys built from fixed prefixes and
     * opaque digests can address work preferences. No media title or URL is sent. */
    fun valid(id: String, value: String): Boolean {
        if (id.length>80 || value.isEmpty() || value.length>131072) return false
        if (value==RESET) return id in keys || dynamic(id)
        if (id.startsWith(ORDER)) return dynamic(id) && order(value)
        if (id=="timing.global" || id=="dm.rules" || (id.startsWith(TIMING) && dynamic(id))) {
            if (value.length > (if (id=="dm.rules") 110000 else 512) || !shallow(value)) return false
            return try {
                val row = JSONObject(value)
                if (id=="dm.rules") rules(row) else timing(row)
            } catch (_: Exception) { false }
        }
        if (value.length>64) return false
        if (id in flags) return value=="true" || value=="false"
        choices[id]?.let { return value in it }
        integers[id]?.let { return value!="-0" && integer.matches(value) && value.toIntOrNull() in it }
        numbers[id]?.let {
            return (if (id=="scale") scale else decimal).matches(value) &&
                value.toDoubleOrNull()?.let { n -> n in it }==true
        }
        permutations[id]?.let {
            val parts = value.split(',')
            return parts.size==it.size && parts.toSet()==it
        }
        return false
    }

    private fun shallow(text: String): Boolean {
        if (!text.startsWith('{') || !text.endsWith('}')) return false
        var depth=0
        var quoted=false
        var slash=false
        for ((i,c) in text.withIndex()) {
            if (quoted) {
                if (slash) slash=false else if (c=='\\') slash=true else if (c=='"') quoted=false
            } else when (c) {
                '"' -> quoted=true
                '{','[' -> if (++depth>3) return false
                '}',']' -> if (--depth<0 || depth==0 && i!=text.lastIndex) return false
                '/', '\'', '#' -> return false
            }
        }
        return !quoted && depth==0
    }

    private fun rules(row:JSONObject): Boolean {
        if (row.length()!=2 || row.opt("version")!=1) return false
        val list=row.getJSONArray("rules")
        if (list.length()>64) return false
        val items=(0 until list.length()).map { i ->
            val item=list.getJSONObject(i)
            val text=item.opt("text") as? String ?: return false
            val regex=item.opt("isRegex") as? Boolean ?: return false
            if (item.length()!=2 || sensitive.containsMatchIn(text)) return false
            BlockRule(text,regex)
        }
        CommentRules.normalize(items)
        return true
    }

    private fun timing(row: JSONObject): Boolean {
        if (row.length()!=10 || toggles.any { row.opt(it) !is Boolean }) return false
        if (!millis.all { key ->
            val n = row.opt(key)
            (n is Int || n is Long) && row.getLong(key) in 0..86_400_000L
        }) return false
        val percent=(row.opt("percent") as? Number)?.toDouble() ?: return false
        return percent>=0 && percent<100 && listOf(row.getLong("tail")>0,row.getLong("from")>0,percent>0).count { it }<=1
    }

    fun order(text:String): Boolean {
        if (text.length>131072 || !text.startsWith('{') || !text.endsWith('}') ||
            text.any { it !in "0123456789abcdef{}\":," } || '{' in text.drop(1)) return false
        return try {
            val obj=JSONObject(text)
            obj.length()<=128 && obj.keys().asSequence().all { key ->
                val code=obj.opt(key) as? String ?: return false
                val pins=code.split(',')
                hash.matches(key) && pins.size<=2000 && pins.all(hash::matches) && pins.toSet().size==pins.size
            }
        } catch (_: Exception) { false }
    }
}
