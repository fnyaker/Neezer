package fr.neezer.mobile.playback.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoCopiesTest {
    /** G11: the next account browses its own nodes, and a read of the last one is dropped. */
    @Test
    fun another_account_never_sees_the_last_ones_rows() {
        var who: String? = "lea"
        val copies = AutoCopies<String>({ who })
        val first = copies.leave("playlists", 0)!!
        assertTrue(first.landed(listOf("Route")))
        first.over()
        assertFalse("read a moment ago", copies.due("playlists", 1))
        val late = copies.leave("favorites", 1)!!
        assertNull("one read per node", copies.leave("favorites", 1))

        who = "nadia"
        assertNull(copies["playlists"])
        assertTrue(copies.all().isEmpty())
        assertTrue("read at once for the new account", copies.due("playlists", 2))
        assertNotNull("not held by the last account's read", copies.leave("favorites", 2))
        assertFalse(late.landed(listOf("Le titre de Léa")))
        late.over()
        assertNull(copies["favorites"])
        assertNull("the new account's read still runs", copies.leave("favorites", 3))
        assertEquals(0, copies.all().size)
    }
}
