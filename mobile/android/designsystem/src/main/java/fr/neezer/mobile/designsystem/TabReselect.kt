package fr.neezer.mobile.designsystem

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter

/**
 * Re-tapping the tab already shown brings its page back to the top.
 *
 * iOS's tab bar, Android's bottom navigation, Spotify, YouTube Music and Deezer
 * all do it: the person's thumb is already on the tab, and the long fling back
 * up was the only way before. The web does the same (`lib/retap.js`). The shell
 * says which tab was tapped again ([reselect]); each tab page listens for its
 * own name with [NzScrollTopOnReselect] next to the state of its list. No new
 * control, no request.
 */
object NzTabReselect {
    /** The tab pages' names (the shell's `Tab`, in words a feature module can hold). */
    const val HOME = "home"
    const val EXPLORE = "explore"
    const val LIBRARY = "library"

    private val taps = MutableSharedFlow<String>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** The re-taps, each the name of the tab tapped again. */
    val reselections: SharedFlow<String> get() = taps

    /** The tab [tab] was tapped while it was already the page shown. */
    fun reselect(tab: String) {
        taps.tryEmit(tab)
    }
}

/**
 * [state] goes back to its first item when [tab] is tapped again: a glide at
 * full motion, a jump in eco and reduced motion (M14: no displacement).
 *
 * `collectLatest`, not `collect`: a finger on the list cancels the glide with a
 * `CancellationException`, which would leave `collect` and end the listening for
 * good. Each glide is its own child here, and a new re-tap replaces a running one.
 */
@Composable
fun NzScrollTopOnReselect(tab: String, state: LazyListState) {
    val moves = Sillon.motion.moves
    LaunchedEffect(tab, state, moves) {
        NzTabReselect.reselections.filter { it == tab }.collectLatest {
            if (moves) state.animateScrollToItem(0) else state.scrollToItem(0)
        }
    }
}

/** [NzScrollTopOnReselect] for a page that scrolls a plain column. */
@Composable
fun NzScrollTopOnReselect(tab: String, state: ScrollState) {
    val moves = Sillon.motion.moves
    LaunchedEffect(tab, state, moves) {
        NzTabReselect.reselections.filter { it == tab }.collectLatest {
            if (moves) state.animateScrollTo(0) else state.scrollTo(0)
        }
    }
}
