package cn.liuguang.cinema.data

import java.util.UUID
import kotlin.random.Random

enum class QueueOrder(val title: String) { Sequence("顺序播放"), All("列表循环"), One("单曲循环"), Shuffle("随机播放") }

/** The list derives only from the current, user-authorized selection. It never enters history or sync. */
class MusicQueue private constructor(
    private val original: List<Film>, val songs: List<Film>, val order: QueueOrder, val session: String
) {
    private val indices = songs.mapIndexed { i, song -> song.id to i }.toMap()
    fun indexOf(song: Film) = indices[song.id] ?: -1

    fun withOrder(next: QueueOrder, current: Film, random: Random = Random.Default): MusicQueue {
        if (order == next) return this
        val shuffled = if (next == QueueOrder.Shuffle) {
            val rest = original.filter { it.id != current.id }.shuffled(random)
            original.firstOrNull { it.id == current.id }?.let { listOf(it) + rest } ?: rest
        } else original
        return MusicQueue(original,shuffled,next,session)
    }

    fun neighbor(current: Film, delta: Int, automatic: Boolean = false): Int? {
        val index = indexOf(current)
        if (index < 0) return null
        if (automatic && order == QueueOrder.One) return index
        val target = index + delta
        if (target in songs.indices) return target
        return if (order == QueueOrder.Sequence) null else Math.floorMod(target, songs.size)
    }

    fun track(index: Int, start: Long = 0): Playback? {
        val track = songs.getOrNull(index) ?: return null
        // Use the selected document id, never a remote entry's play list or headers.
        val film = track.copy(lines = listOf(Line("音乐",listOf(Episode(track.name, track.id)))))
        return Playback(film, start = start.coerceAtLeast(0), audio = true, queue = this)
    }

    companion object {
        fun create(items: List<Film>, current: Film, order: QueueOrder = QueueOrder.Sequence): MusicQueue? {
            val songs = items.filter { it.site == "local" && it.remark == "音乐" &&
                (it.id.startsWith("content://") || it.id.startsWith("file://")) }.distinctBy { it.id }
            if (songs.none { it.id == current.id }) return null
            return MusicQueue(songs,songs,QueueOrder.Sequence,UUID.randomUUID().toString()).withOrder(order,current)
        }
    }
}
