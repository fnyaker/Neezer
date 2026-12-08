package org.nsupysonic.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DispositionNameTest {
    @Test
    fun theServersTwoFormHeaderNamesTheFile() {
        assertEquals(
            "playlist.zip",
            DispositionName.parse("attachment; filename=\"playlist.zip\"; filename*=UTF-8''playlist.zip"),
        )
    }

    @Test
    fun anExtendedNameIsPercentDecodedAndCleaned() {
        assertEquals(
            "Caf__mix.zip",
            DispositionName.parse("attachment; filename=\"x.zip\"; filename*=UTF-8''Caf%C3%A9_mix.zip"),
        )
        assertEquals("passwd", DispositionName.parse("attachment; filename=\"../../etc/passwd\""))
    }

    @Test
    fun aHeaderWithNoNameGivesNull() {
        assertNull(DispositionName.parse(null))
        assertNull(DispositionName.parse("inline"))
    }
}
