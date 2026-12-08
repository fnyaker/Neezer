package fr.neezer.mobile.feature.audiofx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** MOBILEKT03-F4: a floor reading (−96 dB) was shown as a measurement. */
class MeterNoteTest {
    @Test
    fun nothingMeasuredYetSaysSoInsteadOfTheFloor() {
        assertEquals(FxCopy.METER_PENDING, FxCopy.meterNote(true, true, false, "", true))
    }

    @Test
    fun aDirectOutputSaysTheSoundBypassesTheEqualizer() {
        assertEquals(FxCopy.METER_DIRECT, FxCopy.meterNote(true, false, false, "direct", true))
    }

    @Test
    fun aRealReadingShowsNoNote() {
        assertNull(FxCopy.meterNote(true, true, true, "", true))
    }

    @Test
    fun noFrameYetKeepsTheOldWords() {
        assertEquals(FxCopy.METER_IDLE, FxCopy.meterNote(false, false, false, "", false))
        assertEquals(FxCopy.METER_PENDING, FxCopy.meterNote(false, false, false, "", true))
    }
}
