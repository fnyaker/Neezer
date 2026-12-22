package fr.neezer.mobile.feature.trackactions

import fr.neezer.mobile.bridge.NzHearts
import org.junit.Assert.assertEquals
import org.junit.Test

/** The web's words for the end of a pending heart (`actions.js`). */
class HeartToastsTest {
    private fun said(title: String, error: String?) = heartEndText(NzHearts.Ended("908", title, error))

    @Test
    fun theEndIsSaidWithItsTitleAndItsCause() {
        assertEquals("« Nuit » est dans vos favoris", said("Nuit", null))
        assertEquals("La playlist est dans vos favoris", said("", null))
        assertEquals(
            "« Nuit » n'a pas pu être ajoutée à vos favoris : Deezer est injoignable.",
            said("Nuit", "Deezer est injoignable"),
        )
        assertEquals("« Nuit » n'a pas pu être ajoutée à vos favoris.", said("Nuit", ""))
    }
}
