@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema.player

import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.*
import androidx.media3.common.C
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks

/** A lock inside an already selected adaptive group. No player rebuild,
 * playback discontinuity, audio reset or additional decoder is needed. */
internal class VideoSwitch {
    val control = AdaptiveVideo.Control()
    private val main = Handler(Looper.getMainLooper())
    private var locked by mutableStateOf<AdaptiveVideo.Request?>(null)
    val manual get() = locked != null
    private var fallback: ((Boolean) -> Unit)? = null

    fun clear() {
        control.request = null
        locked = null
        fallback = null
    }

    fun open(rejected: (automatic: Boolean) -> Unit) {
        fallback = rejected
        automatic()
    }

    private fun select(group: TrackGroup?, track: Int, representation: String? = null) {
        lateinit var command: AdaptiveVideo.Request
        command = AdaptiveVideo.Request(group,track,representation) {
            main.post {
                if (control.request === command) {
                    // Retire this request even in automatic mode. A later,
                    // unrelated exclusion must be able to report its own error.
                    automatic()
                    fallback?.invoke(command.automatic())
                }
            }
        }
        locked = command.takeUnless { it.automatic() }
        control.request = command
    }

    fun automatic() = select(null,C.INDEX_UNSET)
    fun pinIndexed(id: String) = select(null,C.INDEX_UNSET,id)
    fun selected(group: TrackGroup, index: Int) = locked?.let {
        if (it.representation != null) it.matches(group.getFormat(index).id)
        else it.group == group && it.track == index
    } == true

    fun pin(group: Tracks.Group, track: Int): Boolean {
        if (group.type != C.TRACK_TYPE_VIDEO || !group.isAdaptiveSupported ||
            track !in 0 until group.length || !group.isTrackSupported(track) || !group.isTrackSelected(track) ||
            (0 until group.length).count { group.isTrackSelected(it) } < 2) return false
        select(group.mediaTrackGroup,track)
        return true
    }
}
