package fr.neezer.mobile.feature.podcasts

import org.junit.Assert.assertEquals
import org.junit.Test

/** MOBILEKT07-11: the model is told EPISODE indices, not lazy-list ones. */
class ShowVisibleRangeTest {
    @Test
    fun theHeaderItemsAreCounted() {
        assertEquals(1, showHeadItems(archive = false, transcribe = false, search = false))
        assertEquals(4, showHeadItems(archive = true, transcribe = true, search = true))
    }

    @Test
    fun anAdminsTopRowsAreAskedFor() {
        // Episode 40 on top, behind 4 header items: lazy index 44.
        val (from, to) = visibleEpisodes(firstLazy = 44, shownItems = 6, headItems = 4, len = 2_000, minRows = 12)
        assertEquals(40, from)
        assertEquals(51, to) // 12 rows, inclusive
        assertEquals(0 to 11, visibleEpisodes(2, 6, 4, 2_000, 12))
        assertEquals(40 to 44, visibleEpisodes(44, 6, 4, len = 45, minRows = 12))
    }
}
