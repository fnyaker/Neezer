package fr.neezer.mobile.feature.genres

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The name fields of the « Bibliothèque » tab follow `GenreTree.svelte`:
 * `maxlength="48"` on the create form, and a rename that sends nothing when the
 * name did not change (`if (!name || name.trim() === row.name) return;`), else
 * the trimmed name — one `PATCH`, or none.
 */
class GenreNameFieldTest {
    @Test
    fun aNameHoldsFortyEightCharactersOnOneLine() {
        val long = "x".repeat(60)
        assertEquals(48, GenresCopy.tagName(long).length)
        assertEquals("Lo fi", GenresCopy.tagName("Lo\nfi"))
        assertEquals("Shoegaze", GenresCopy.tagName("Shoegaze"))
    }

    @Test
    fun anUnchangedRenameAsksNothing() {
        assertFalse("the same name", GenresCopy.renamed("Shoegaze", "Shoegaze"))
        assertFalse("only spaces were added", GenresCopy.renamed("Shoegaze", "  Shoegaze "))
        assertFalse("an empty name", GenresCopy.renamed("Shoegaze", "   "))
        assertTrue("a new name", GenresCopy.renamed("Shoegaze", "Dream pop"))
        assertTrue("a change of case is a rename", GenresCopy.renamed("shoegaze", "Shoegaze"))
    }

    @Test
    fun theClearButtonSaysWhatItDoes() {
        assertEquals("Effacer la recherche", GenresCopy.CLEAR_SEARCH)
    }
}
