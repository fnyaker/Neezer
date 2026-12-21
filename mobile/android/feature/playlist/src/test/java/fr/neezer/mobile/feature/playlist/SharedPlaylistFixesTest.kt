package fr.neezer.mobile.feature.playlist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import uniffi.nz_ffi.PlaylistSharedRow

/**
 * The public page (audit 2026-12-08, MOBILEKT07-04): a title the owner added twice
 * does not share a lazy-list key. (MOBILEKT07-03, the stream URL handed to the
 * platform viewer, is gone with the viewer: the page plays in the app's player.)
 */
class SharedPlaylistFixesTest {
    @Test
    fun theSameTitleTwiceGetsTwoKeys() {
        val first = PlaylistFixtures.shared().rows[0]
        val again = PlaylistSharedRow(
            row = PlaylistFixtures.track(0).copy(position = 7u),
            mid = first.mid,
            streamable = first.streamable,
            streamPath = first.streamPath,
        )
        assertEquals(first.row.key, again.row.key)
        assertNotEquals(sharedRowKey(first), sharedRowKey(again))
    }
}
