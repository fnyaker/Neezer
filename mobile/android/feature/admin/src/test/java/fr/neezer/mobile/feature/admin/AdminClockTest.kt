package fr.neezer.mobile.feature.admin

import org.junit.Assert.assertEquals
import org.junit.Test

/** The nightly run's start: any hour and minute, as a person types it on a number pad. */
class AdminClockTest {
    @Test
    fun a_free_hour_and_minute() {
        val typed = listOf("3", "03:15", "3:15", "315", "0315", "23:59", "0:00", "2217")
        assertEquals(
            listOf("03:00", "03:15", "03:15", "03:15", "03:15", "23:59", "00:00", "22:17"),
            typed.map(AdminCopy::clock),
        )
    }

    @Test
    fun what_is_not_a_time_is_refused() {
        assertEquals(List(6) { null }, listOf("", ":", "24:00", "12:60", "99", "1:234").map(AdminCopy::clock))
    }
}
