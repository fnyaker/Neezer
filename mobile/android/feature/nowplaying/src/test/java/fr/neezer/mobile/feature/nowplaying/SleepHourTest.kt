package fr.neezer.mobile.feature.nowplaying

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test

/** The sleep menu says the hour each choice stops at, as the web's does. */
class SleepHourTest {
    private val paris = ZoneId.of("Europe/Paris")

    private fun at(iso: String) = Instant.parse(iso).toEpochMilli()

    @Test
    fun a_choice_says_its_hour_past_midnight_too() {
        assertEquals("23:35", stopsAt(5, at("2026-12-22T22:30:00Z"), paris))
        assertEquals("01:00", stopsAt(90, at("2026-12-22T22:30:00Z"), paris))
    }

    /** The night the clocks go back, 90 minutes later is only half an hour on. */
    @Test
    fun the_clock_change_is_the_zones() {
        assertEquals("02:30", stopsAt(90, at("2026-10-25T00:00:00Z"), paris))
    }
}
