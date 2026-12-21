package fr.neezer.mobile.designsystem

import org.junit.Assert.assertEquals
import org.junit.Test

/** `nzDuration` writes what `webapp/src/lib/format.js#duration` writes, case by case. */
class DurationTest {
    @Test
    fun aDurationReadsLikeTheWeb() {
        assertEquals("0:00", nzDuration(0))
        assertEquals("0:00", nzDuration(-5))
        assertEquals("3:07", nzDuration(187))
        assertEquals("59:59", nzDuration(3599))
        assertEquals("1:00:00", nzDuration(3600))
        assertEquals("1:32:05", nzDuration(5525))
        assertEquals("10:00:01", nzDuration(36001))
    }
}
