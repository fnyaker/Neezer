package fr.neezer.mobile.feature.trackactions

import org.junit.Assert.assertEquals
import org.junit.Test

/** Audit mobilekt08-14: runs in CI only (no Android SDK in the audit container). */
class PickerCopyTest {
    @Test
    fun aPersonWithoutAnyPlaylistReadsPourLInstant() {
        assertEquals("Aucune playlist pour l'instant.", pickerEmptyText(hasAnyList = false))
    }

    @Test
    fun aPersonWithOnlyReadOnlyPlaylistsReadsQueVousPouvezModifier() {
        assertEquals(
            "Aucune playlist que vous pouvez modifier.",
            pickerEmptyText(hasAnyList = true),
        )
    }
}
