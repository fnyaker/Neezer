package fr.neezer.mobile.feature.playlist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import uniffi.nz_ffi.PlaylistSharedRow

/**
 * The public page (audit 2026-12-08, MOBILEKT07-03 and -04): a relative stream path
 * is resolved against the server origin before it reaches the platform viewer, and
 * a title the owner added twice does not share a lazy-list key.
 */
class SharedPlaylistFixesTest {
    @Test
    fun aRelativeStreamPathBecomesAnAbsoluteUrl() {
        val path = "/api/shared/playlist/tok/stream/t1"
        assertEquals("https://neezer.example/api/shared/playlist/tok/stream/t1", sharedStreamUrl("https://neezer.example", path))
        assertEquals("http://10.0.0.2:5000/api/shared/playlist/tok/stream/t1", sharedStreamUrl("http://10.0.0.2:5000/", path))
        assertEquals("https://neezer.example/x", sharedStreamUrl(" https://neezer.example/ ", "x"))
    }

    @Test
    fun anAbsoluteUrlIsKeptAndNoServerMeansNoUrl() {
        assertEquals("https://cdn.example/a.mp3", sharedStreamUrl("https://neezer.example", "https://cdn.example/a.mp3"))
        assertNull(sharedStreamUrl("", "/api/shared/playlist/tok/stream/t1"))
        assertNull(sharedStreamUrl("   ", "/api/shared/playlist/tok/stream/t1"))
    }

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
