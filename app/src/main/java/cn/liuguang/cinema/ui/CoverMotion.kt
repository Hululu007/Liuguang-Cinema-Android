package cn.liuguang.cinema.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import cn.liuguang.cinema.Screen
import cn.liuguang.cinema.data.Film

/** Scope each poster to its page. A result with the same id on a different site,
 * an outgoing tab and an incoming tab can coexist during a transition. */
internal data class CoverRoute(val page: Screen,val origin: Screen?,val transition: SharedTransitionScope,
                               val visibility: AnimatedVisibilityScope)
internal val LocalCoverRoute = compositionLocalOf<CoverRoute?> { null }

@Composable internal fun Modifier.coverFlight(film: Film, destination: Boolean = false): Modifier {
    val route = LocalCoverRoute.current ?: return this
    val origin = (if (destination) route.origin else route.page) ?: return this
    val layout = LocalLayout.current
    if (layout.reduce || layout.rail || origin !in listOf(Screen.Home,Screen.Search,Screen.Library)) return this
    return with(route.transition) {
        val key = rememberSharedContentState(origin to film.identity)
        this@coverFlight.sharedBounds(key,route.visibility,
            boundsTransform = { _,_ -> tween(320,easing = glide) },
            enter = fadeIn(tween(185,easing = glide)),exit = fadeOut(tween(155,easing = releaseLight)),
            resizeMode = SharedTransitionScope.ResizeMode.RemeasureToBounds)
    }
}
