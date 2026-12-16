package fr.neezer.mobile.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which deaths « Dernier incident » keeps, and what it says. The 2026-12-16
 * case: a process killed mid-download while its transfer job ran (importance
 * 125) left no trace at all; it must now name its cause.
 */
class ExitReasonsTest {
    @Test
    fun a_kill_of_a_working_process_is_an_incident_with_its_cause() {
        val text = ExitReasons.describe(
            reason = 3, // LOW_MEMORY
            status = 9,
            importance = 125,
            pssKb = 512 * 1024,
            rssKb = 640 * 1024,
            description = "lmkd",
            timestamp = 0,
        )
        assertNotNull(text)
        assertTrue(text!!, text.startsWith("Arrêté par Android : mémoire insuffisante"))
        assertTrue(text, text.contains("service au premier plan (125)"))
        assertTrue(text, text.contains("512 Mo (PSS), 640 Mo (RSS)"))
        assertTrue(text, text.contains("lmkd"))
    }

    @Test
    fun crashes_anrs_and_resource_kills_are_always_incidents() {
        for (reason in listOf(4, 5, 6, 7, 9, 14)) {
            assertTrue("raison $reason", ExitReasons.isIncident(reason, status = 0, importance = 400))
        }
    }

    @Test
    fun androids_ordinary_life_is_not_an_incident() {
        // A cached app reclaimed, a force stop, an update, a clean exit.
        assertFalse(ExitReasons.isIncident(3, status = 9, importance = 400))
        assertFalse(ExitReasons.isIncident(13, status = 0, importance = 400))
        assertFalse(ExitReasons.isIncident(10, status = 0, importance = 100))
        assertFalse(ExitReasons.isIncident(16, status = 0, importance = 100))
        assertFalse(ExitReasons.isIncident(1, status = 0, importance = 100))
        assertNull(ExitReasons.describe(13, 0, 400, 0, 0, null, 0))
    }

    @Test
    fun an_anr_carries_its_trace() {
        val text = ExitReasons.describe(6, 0, 100, 0, 0, "Input dispatching timed out", 0, trace = "\"main\" prio=5")
        assertEquals(true, text?.contains("\"main\" prio=5"))
        assertEquals(true, text?.contains("ne répondait plus"))
    }
}
