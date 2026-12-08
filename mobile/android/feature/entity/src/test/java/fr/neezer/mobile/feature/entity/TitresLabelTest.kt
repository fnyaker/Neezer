package fr.neezer.mobile.feature.entity

import org.junit.Assert.assertEquals
import org.junit.Test

/** MOBILEKT03-E3: « 1 titres » was drawn on the Titres tab and read by TalkBack. */
class TitresLabelTest {
    @Test
    fun theLabelAgreesInNumber() {
        assertEquals("1 titre", titresLabel(1))
        assertEquals("2 titres", titresLabel(2))
        assertEquals("0 titre", titresLabel(0))
    }
}
