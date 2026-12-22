package fr.neezer.mobile.bridge

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Whether the app is on screen (`!document.hidden`), as [ForegroundWatcher] tells
 * the core: the same observer, readable from Kotlin. `true` until it starts, so a
 * JVM test or a preview polls normally.
 */
object NzForeground {
    private val _visible = MutableStateFlow(true)
    val visible: StateFlow<Boolean> = _visible.asStateFlow()

    /** The watcher's word; a JVM test gives its own. */
    fun report(visible: Boolean) {
        _visible.value = visible
    }
}

/**
 * One beat of a poll that only feeds the screen: waits [ms] while the app is seen.
 * In the background there is no timer and no request (the web skips a hidden tab);
 * back on screen it returns at once, so the caller reads now and not a beat later.
 * Never for playback, a party or a remote session, which live in the background.
 */
suspend fun pollBeat(ms: Long) {
    val visible = NzForeground.visible
    if (visible.value) {
        // Null: the whole wait passed on screen.
        withTimeoutOrNull(ms) { visible.first { !it } } ?: return
    }
    visible.first { it }
}
