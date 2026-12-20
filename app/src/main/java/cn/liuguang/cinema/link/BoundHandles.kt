package cn.liuguang.cinema.link

import cn.liuguang.cinema.data.UserProblem
import java.util.UUID

/** Owned by a single authenticated connection. Drop expired items in insertion order,
 * and bound large menus separately from their count. No wall clock dependence. */
internal class BoundHandles<T>(
    private val capacity: Int, private val budget: Int,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 }
) {
    private data class Record<T>(val site: String, val value: T, val at: Long, val weight: Int)
    private val items = linkedMapOf<String,Record<T>>()
    private var used = 0

    @Synchronized fun issue(site: String, value: T, weight: Int = 1): String {
        if (weight !in 1..budget) throw UserProblem("large")
        val time = now()
        while (items.isNotEmpty()) {
            val oldest = items.entries.first()
            if (items.size < capacity && weight <= budget - used &&
                time - oldest.value.at in 0 until LinkedPlayback.LIFETIME) break
            used -= oldest.value.weight
            items.remove(oldest.key)
        }
        val key = UUID.randomUUID().toString().replace("-", "")
        items[key] = Record(site,value,time,weight)
        used += weight
        return key
    }

    @Synchronized fun read(site: String, key: String, consume: Boolean = false): T {
        if (key.length != 32) throw UserProblem("expired")
        val record = items[key] ?: throw UserProblem("expired")
        if (record.site != site || now() - record.at !in 0 until LinkedPlayback.LIFETIME)
            throw UserProblem("expired")
        if (consume) {
            items.remove(key)
            used -= record.weight
        }
        return record.value
    }
}
