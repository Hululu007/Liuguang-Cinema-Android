package cn.liuguang.cinema.data

import org.json.JSONObject
import java.math.BigDecimal
import java.math.RoundingMode

/** Same logical record in SQLite, Android's encrypted vault and the link.
 * The storage key is pref.v2.<id>. The value and its revision are atomic. */
internal data class ChoiceRecord(val value: String, val at: Long) {
    fun json() = JSONObject().put("value",value).put("at",at)

    companion object {
        const val PREFIX = "pref.v2."
        const val ORDERS = "episodeOrders.v1"
        const val SERIES = "seriesTiming"
        val groups = mapOf(ORDERS to LinkedChoices.ORDER, SERIES to LinkedChoices.TIMING)
        private val legacy = mapOf("dm.size" to "danmakuSize","dm.opacity" to "danmakuAlpha",
            "dm.coverage" to "dm.area","dm.advanceMs" to "dm.advance")
        fun oldName(id: String) = legacy[id] ?: id
        fun key(name: String) = legacy.entries.firstOrNull { it.value==name }?.key ?: name
        fun fromLegacy(name:String, value:String):String = when (name) {
            "danmakuAlpha" -> value.toIntOrNull()?.takeIf { it in 38..255 }
                ?.let { BigDecimal(it).divide(BigDecimal(255),8,RoundingMode.HALF_UP).stripTrailingZeros().toPlainString() } ?: ""
            "dm.area" -> value.toIntOrNull()?.takeIf { it in 10..100 }
                ?.let { BigDecimal.valueOf(it.toLong(),2).stripTrailingZeros().toPlainString() } ?: ""
            else -> value
        }
        fun forLegacy(name:String, value:String):String {
            val factor = when (name) { "danmakuAlpha" -> 255; "dm.area" -> 100; else -> return value }
            return value.toBigDecimalOrNull()?.multiply(BigDecimal(factor))?.setScale(0,RoundingMode.HALF_UP)?.toPlainString().orEmpty()
        }
        fun next(previous:Long, now:Long = System.currentTimeMillis()) =
            if (previous in now until now+60_000L) previous + 1 else now
        fun decode(row: JSONObject): ChoiceRecord {
            val at = row.getLong("at")
            require(at>0 && row.length()==2)
            return ChoiceRecord(row.getString("value"),at)
        }
    }
}

/** Work-specific choices are sharded by kind so a drag never rewrites orders.
 * Each entry retains its own clock, including an explicit return to site order. */
internal class WorkChoices(val name:String) {
    private val order = name==ChoiceRecord.ORDERS
    private val prefix = ChoiceRecord.groups.getValue(name)
    private val records = linkedMapOf<String,ChoiceRecord>()
    private val local = JSONObject()
    fun id(key:String) = when {
        order -> prefix+key
        key.startsWith("show.") -> prefix+key.removePrefix("show.")
        else -> ""
    }

    private fun key(id:String) = (if (order) "" else "show.") + id.removePrefix(prefix)
    fun load(saved:String, old:()->String):String {
        if (saved.isEmpty()) {
            val legacy=JSONObject(old().ifEmpty { "{}" })
            legacy.keys().forEach { k ->
                val value = legacy.getJSONObject(k)
                local.put(k,value)
                if (LinkedChoices.dynamic(id(k))) records[id(k)] = ChoiceRecord(value.toString(),1)
            }
        } else {
            val data=JSONObject(saved)
            val rows=data.getJSONObject("fields")
            rows.keys().forEach { id ->
                require(id.startsWith(prefix) && LinkedChoices.dynamic(id))
                val record=ChoiceRecord.decode(rows.getJSONObject(id))
                records[id]=record
                if (record.value!=LinkedChoices.RESET) local.put(key(id),JSONObject(record.value))
            }
            data.optJSONObject("local")?.let { personal ->
                personal.keys().forEach { k -> if (!LinkedChoices.dynamic(id(k))) local.put(k,personal.getJSONObject(k)) }
            }
        }
        return local.toString()
    }
    fun encode():String {
        val fields = JSONObject()
        records.forEach { (id,record) -> fields.put(id,record.json()) }
        val extra=JSONObject()
        local.keys().forEach { k -> if (!LinkedChoices.dynamic(id(k))) extra.put(k,local.get(k)) }
        return JSONObject().put("fields",fields).put("local",extra).toString()
    }

    fun replace(text:String, now:Long=System.currentTimeMillis()) {
        val values=JSONObject(text.ifEmpty { "{}" })
        val keys=local.keys().asSequence().toSet()+values.keys().asSequence()
        for (k in keys) {
            val v=values.optJSONObject(k)
            val id=id(k)
            if (LinkedChoices.dynamic(id) && local.optJSONObject(k)?.toString()!=v?.toString()) {
                records[id]=ChoiceRecord(v?.toString() ?: LinkedChoices.RESET,ChoiceRecord.next(records[id]?.at ?: 0,now))
            }
            if (v==null) local.remove(k) else local.put(k,v)
        }
        trim()
    }
    fun snapshot():Map<String,ChoiceRecord> = records
    fun apply(id:String, record:ChoiceRecord):Boolean {
        if (!id.startsWith(prefix) || !LinkedChoices.dynamic(id) || !LinkedChoices.valid(id,record.value)) return false
        val existing=records[id]
        if (existing!=null && (existing.at>record.at || existing==record)) return false
        val k=key(id)
        if (record.value==LinkedChoices.RESET) local.remove(k)
        else {
            if (!local.has(k) && local.length()>=(if (order) 1000 else 400)) return false
            local.put(k,JSONObject(record.value))
        }
        records[id]=record
        trim()
        return true
    }
    fun localValue() = local.toString()
    private fun trim() {
        if (records.size<=2048) return
        records.entries.filter { it.value.value==LinkedChoices.RESET }.sortedBy { it.value.at }
            .take(records.size-2048).forEach { records.remove(it.key) }
    }
}
