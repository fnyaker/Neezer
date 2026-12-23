package fr.neezer.mobile.bridge

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.nz_ffi.NzException

class NzErrorsTest {
    /** A deleted playlist said « Le serveur a répondu 404 » and offered « Réessayer ». */
    @Test
    fun onlyTheServersOwnNotFoundIsAMissingPage() {
        assertTrue(NzErrors.missing(NzException.Server(404u, "")))
        assertFalse(NzErrors.missing(NzException.Server(503u, "")))
        assertFalse(NzErrors.missing(NzException.Offline()))
        assertFalse(NzErrors.missing(IllegalStateException("404")))
    }
}
