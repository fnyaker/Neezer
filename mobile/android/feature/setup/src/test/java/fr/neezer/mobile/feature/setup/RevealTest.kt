package fr.neezer.mobile.feature.setup

import org.junit.Assert.assertEquals
import org.junit.Test

/** The login's eye says what a tap will do, in the web's words (`lib/reveal.js`). */
class RevealTest {
    @Test
    fun theEyeNamesItsNextState() {
        assertEquals("Afficher le mot de passe", revealLabel(shown = false))
        assertEquals("Masquer le mot de passe", revealLabel(shown = true))
    }
}
