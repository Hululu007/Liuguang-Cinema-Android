package cn.liuguang.cinema.player

import cn.liuguang.cinema.data.Playback
import cn.liuguang.cinema.link.HISTORY
import cn.liuguang.cinema.link.SyncDirection
import cn.liuguang.cinema.link.SyncOptions
import cn.liuguang.cinema.link.SyncRow
import cn.liuguang.cinema.link.isKey
import com.google.common.util.concurrent.Futures
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future

/** Sample in elapsed time while linked. Playback speed and repeated seeks
 * must not turn a rapid clock into a stream of storage writes. */
internal object ProgressSchedule {
    fun due(linked: Boolean,position: Long,last: Long,elapsed: Long): Boolean {
        if (position <= 0L || position == last) return false
        return if (linked) last < 0L || elapsed >= 2_000L else position / 10_000L != last / 10_000L
    }

    fun positionToSave(position: Long, last: Long, ended: Boolean, target: Long?): Long? {
        val value = target ?: position.coerceAtLeast(0L)
        return value.takeUnless { it == last || it == 0L && !ended && target == null }
    }
}

/** Only an explicit seek gets a ticket. A position discontinuity alone can
 * also be caused by prepare(), an intro skip, a loop or a decoder adjustment. */
internal class UserSeekProgress {
    class Ticket internal constructor(
        val selection: Long, val position: Long, val grant: Long, val account: Long,
        private val command: Future<*>?
    ) {
        fun targetFor(selection: Long, grant: Long, account: Long): Long? = position.takeIf {
            this.selection == selection && this.grant == grant && this.account == account && accepted()
        }

        // Direct UI seeks return synchronously. A MediaSession controller may
        // instead report cancellation or failure. Never wait on the player thread.
        private fun accepted(): Boolean {
            val result = command ?: return true
            if (!result.isDone || result.isCancelled) return false
            return try { Futures.getDone(result); true } catch (_: ExecutionException) { false }
        }
    }

    var current: Ticket? = null
        private set

    fun begin(selection: Long, position: Long, grant: Long, account: Long, command: Future<*>? = null): Ticket =
        Ticket(selection, position, grant, account, command).also { current = it }

    fun clear() { current = null }

    // A normal disconnect changes transport availability, not the user's
    // consent. Only save locally; the active sync session decides what to send.
    fun take(ticket: Ticket, selection: Long, grant: Long, account: Long): Long? {
        if (ticket !== current) return null
        clear()
        return ticket.targetFor(selection, grant, account)
    }

    companion object {
        fun eligible(item: Playback, sending: Boolean, options: SyncOptions, privateMode: Boolean) =
            sending && !privateMode && options.scopes and HISTORY != 0 &&
                options.direction.bits and SyncDirection.PHONE_TO_COMPUTER.bits != 0 &&
                !item.live && item.cast == null && item.film.site.isKey() && SyncRow.portableId(item.film.id)
    }
}
