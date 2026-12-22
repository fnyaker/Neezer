package fr.neezer.mobile.feature.playlist

import android.content.Context

/**
 * The order each playlist was last read in, on this device (`Playlist.svelte`'s
 * `pl:<id>` in `lib/listsort.js`): a list sorted by artist opens sorted by
 * artist. The view only: the playlist's own order is never touched, and the
 * search is never kept. The pattern of `LibraryPrefs`.
 */
interface PlaylistOrders {
    fun read(id: String): Pair<PlaylistSort, Boolean> = PlaylistSort.Position to false
    fun save(id: String, sort: PlaylistSort, descending: Boolean) = Unit
}

/** Nothing remembered: the tests' default. */
object NoPlaylistOrders : PlaylistOrders

/** SharedPreferences « playlist-orders »: one short string per list the person sorted. */
class SharedPlaylistOrders(context: Context) : PlaylistOrders {
    private val prefs = context.getSharedPreferences("playlist-orders", Context.MODE_PRIVATE)

    override fun read(id: String): Pair<PlaylistSort, Boolean> {
        val kept = prefs.getString(id, null) ?: return PlaylistSort.Position to false
        // An order this version no longer has is the playlist's own.
        val sort = PlaylistSort.entries.firstOrNull { it.name == kept.removePrefix(DESCENDING) }
            ?: return PlaylistSort.Position to false
        return sort to kept.startsWith(DESCENDING)
    }

    override fun save(id: String, sort: PlaylistSort, descending: Boolean) {
        val edit = prefs.edit()
        // The playlist's own order is what a list without a trace shows.
        if (sort == PlaylistSort.Position && !descending) edit.remove(id)
        else edit.putString(id, (if (descending) DESCENDING else "") + sort.name)
        edit.apply()
    }

    private companion object {
        const val DESCENDING = "-"
    }
}
