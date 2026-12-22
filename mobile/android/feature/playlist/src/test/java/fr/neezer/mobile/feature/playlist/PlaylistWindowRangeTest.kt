package fr.neezer.mobile.feature.playlist

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * MOBILEKT07-02: the window is told ROW indices, not lazy-list ones. A fling that
 * lands with row 64 on top has lazy index 65 (the band above): the rows asked for
 * must start at 64, or the top one stays a skeleton.
 */
class PlaylistWindowRangeTest {
    @Test
    fun theHeaderItemsAreSubtracted() {
        assertEquals(64, visibleRowRange(firstLazy = 65, shownItems = 8).first)
        assertEquals(0, visibleRowRange(firstLazy = 0, shownItems = 8).first)
    }

    @Test
    fun aTallScreenAsksForAsManyRowsAsItShows() {
        assertEquals(64 to 76, visibleRowRange(65, 8))
        assertEquals(64 to 84, visibleRowRange(65, 20))
    }
}
