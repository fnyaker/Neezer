package fr.neezer.mobile.bridge

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import java.util.concurrent.ConcurrentHashMap

/** A part of the person's library that a screen shows and another screen can change. */
enum class NzShelf {
    Playlists,
    Favorites,
    Albums,
    Artists,
    Dislikes,
    Podcasts,
    Discovery,
}

/**
 * « Something in the library changed », one counter per shelf.
 *
 * The three tab roots stay composed for the whole process (the pager's
 * `beyondViewportPageCount`, lot SB2) and read each list ONCE. So a playlist
 * renamed or deleted on its page, an album hearted on its page, a show left,
 * a title « je n'aime pas » from the player all left the tab behind showing the
 * old list until the app was killed (reported 2026-12-03: « plein de trucs qui
 * ne se mettent pas bien à jour »).
 *
 * A writer calls [changed] once its write is accepted (or optimistically, with
 * the tap). A tab compares [version] with what it read when it becomes visible
 * again ([rememberShelfStamp]) and re-reads only the shelves that moved. It
 * never re-reads while the person is looking at it: a list that reshuffles
 * under the finger is worse than one that is a step behind (rule 4), and the
 * tab's own taps already patch what it shows.
 *
 * The web needs none of this: its stores are the screens' state.
 */
object NzLibrary {
    private val counters = ConcurrentHashMap<NzShelf, Long>()
    private val _total = MutableStateFlow(0L)

    /** Moves on every change of any shelf. */
    val total: StateFlow<Long> = _total.asStateFlow()

    /** These shelves changed. */
    fun changed(vararg shelves: NzShelf) {
        if (shelves.isEmpty()) return
        for (shelf in shelves) counters.merge(shelf, 1L, Long::plus)
        synchronized(this) { _total.value = _total.value + 1 }
    }

    /** A favourite of [kind] (`track`, `album`, `artist`, `playlist`) was set or cleared. */
    fun favoriteChanged(kind: String) {
        when (kind) {
            "album" -> changed(NzShelf.Albums)
            "artist" -> changed(NzShelf.Artists)
            "playlist" -> changed(NzShelf.Playlists)
            else -> changed(NzShelf.Favorites)
        }
    }

    /** Runs [write] and, once it is accepted, says that [shelves] changed. */
    inline fun <T> after(vararg shelves: NzShelf, write: () -> T): T = write().also { changed(*shelves) }

    /** How many times [shelf] changed in this process. */
    fun version(shelf: NzShelf): Long = counters[shelf] ?: 0L

    /** Each later change of [shelf], for a screen of the app's own picks that drops a row at once. */
    fun changes(shelf: NzShelf): Flow<Long> = _total.map { version(shelf) }.distinctUntilChanged().drop(1)

    private val playlists = ConcurrentHashMap<String, Long>()

    /**
     * The playlist [id]'s titles changed from ANOTHER surface (the player's
     * « + », a track menu): an open page of it re-reads on resume instead of
     * writing over a version it no longer has (a 409, then the edit undone).
     * Also moves the Playlists shelf.
     */
    fun playlistChanged(id: String) {
        if (id.isEmpty()) return
        playlists.merge(id, 1L, Long::plus)
        changed(NzShelf.Playlists)
    }

    /** How many times the playlist [id] changed from another surface in this process. */
    fun playlistVersion(id: String): Long = playlists[id] ?: 0L

    /** Signed out: the next account's tabs start clean. */
    fun reset() {
        NzShelf.entries.forEach { changed(it) }
    }
}

/**
 * The library's [NzLibrary.total] as it was when [visible] last turned true:
 * an effect keyed on it runs once per return to the screen, and only when
 * something changed while the screen was away.
 */
@Composable
fun rememberShelfStamp(visible: Boolean): Long = remember(visible) { NzLibrary.total.value }
