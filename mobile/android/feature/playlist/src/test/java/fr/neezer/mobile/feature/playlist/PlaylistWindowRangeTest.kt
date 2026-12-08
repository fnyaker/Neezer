package fr.neezer.mobile.feature.playlist

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * MOBILEKT07-02: the window is told ROW indices, not lazy-list ones. A fling that
 * lands with row 64 on top has lazy index 66 (band + heads above): the rows asked
 * for must start at 64, or the top two stay skeletons.
 */
class PlaylistWindowRangeTest {
    @Test
    fun theHeaderItemsAreSubtracted() {
        assertEquals(2, playlistHeadItems(trackCount = 4_000, editing = false))
        assertEquals(1, playlistHeadItems(trackCount = 4_000, editing = true))
        assertEquals(1, playlistHeadItems(trackCount = 0, editing = false))
        assertEquals(64, visibleRowRange(firstLazy = 66, shownItems = 8, headItems = 2).first)
        assertEquals(0, visibleRowRange(firstLazy = 1, shownItems = 8, headItems = 2).first)
    }

    @Test
    fun aTallScreenAsksForAsManyRowsAsItShows() {
        assertEquals(64 to 76, visibleRowRange(66, 8, 2))
        assertEquals(64 to 84, visibleRowRange(66, 20, 2))
    }
}
