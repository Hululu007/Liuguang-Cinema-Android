@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema.player

import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.Player
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

/** Both engines use the same system transport. Controller commands cannot inject URLs. */
internal class SessionTransport(player: Player, private val host: PlaybackService) : ForwardingSimpleBasePlayer(player) {
    fun attach(replacement: Player) = setPlayer(replacement)
    fun refresh() = invalidateState()

    override fun getState(): State {
        val state = super.getState()
        val commands = state.availableCommands.buildUpon()
            .removeAll(Player.COMMAND_SET_MEDIA_ITEM,Player.COMMAND_CHANGE_MEDIA_ITEMS,
                Player.COMMAND_SEEK_TO_NEXT,Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS,Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
        if (host.canAdvance(1)) commands.addAll(Player.COMMAND_SEEK_TO_NEXT,Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
        if (host.canAdvance(-1)) commands.addAll(Player.COMMAND_SEEK_TO_PREVIOUS,Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
        return state.buildUpon().setAvailableCommands(commands.build()).build()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        when (seekCommand) {
            Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> host.skipFromController(1)
            Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> host.skipFromController(-1)
            else -> {
                val active = host.player
                val target = when (seekCommand) {
                    Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM -> positionMs
                    Player.COMMAND_SEEK_TO_MEDIA_ITEM -> positionMs.takeIf { mediaItemIndex == active.currentMediaItemIndex }
                    Player.COMMAND_SEEK_BACK -> (active.currentPosition - active.seekBackIncrement).coerceAtLeast(0L)
                    Player.COMMAND_SEEK_FORWARD -> active.currentPosition + active.seekForwardIncrement
                    else -> null
                }
                if (target == null || target < 0L) return super.handleSeek(mediaItemIndex,positionMs,seekCommand)
                return host.withUserSeek(target) { super.handleSeek(mediaItemIndex,positionMs,seekCommand) }
            }
        }
        return Futures.immediateVoidFuture()
    }
}
