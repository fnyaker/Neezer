package fr.neezer.mobile.feature.audiofx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The meter's movement is the display's, never a rate of its own. */
class FxGaugeTest {
    /** `test/audio.test.mjs` holds the web's to the same curve. */
    @Test
    fun theBarsMoveTheSameAtSixtyNinetyAndAHundredAndTwentyHertz() {
        fun run(hz: Int): List<Pair<Float, Float>> {
            val gauge = FxGauge(1)
            val at = mutableListOf<Pair<Float, Float>>()
            val stops = ArrayDeque(listOf(500L, 1000L, 1500L, 2500L))
            for (i in 0..3 * hz) {
                val t = i * 1000L / hz
                gauge.step(listOf(if (t < 100) 1f else 0.2f), 0.0, t)
                if (stops.isNotEmpty() && t >= stops.first()) {
                    stops.removeFirst()
                    at += gauge.level[0] to gauge.mark[0]
                }
            }
            return at
        }
        val reference = run(60)
        for (hz in listOf(90, 120)) {
            run(hz).zip(reference).forEach { (a, b) ->
                assertEquals("$hz Hz, the bar", b.first, a.first, 0.02f)
                assertEquals("$hz Hz, the mark", b.second, a.second, 0.02f)
            }
        }
        assertTrue(reference[0].first < 0.8f)
        assertEquals("the mark stays a second", 1f, reference[1].second, 0f)
        assertTrue(reference[3].second in 0.6f..0.85f)
    }

    @Test
    fun theLampIsLitByARealReductionOnly() {
        val gauge = FxGauge()
        gauge.step(null, 0.0, 0)
        assertFalse(gauge.lit)
        gauge.step(null, 0.05, 10)
        assertFalse("under a tenth nothing is heard", gauge.lit)
        gauge.step(null, 0.1, 20)
        assertTrue(gauge.lit)
        gauge.step(null, 0.0, 200)
        assertTrue("one frame of reduction does not flash", gauge.lit)
        gauge.step(null, 0.0, 280)
        assertFalse(gauge.lit)
    }

    @Test
    fun aFrameDrawsTheLastReadingAndAsksForTheNext() {
        val backend = FakeAudioFx()
        val model = AudioFxModel(backend)
        model.meterFrame(0)
        assertEquals("a closed card asks for nothing", 0, backend.requests)
        model.openMeter()
        backend.pushFrame(FxFixtures.measured())
        model.meterFrame(16)
        assertEquals(1, backend.requests)
        assertEquals(0.62f, model.gauge.level[0], 1e-6f)
        assertTrue(model.gauge.lit)
        model.closeMeter()
        assertEquals(0f, model.gauge.level[0], 0f)
        assertFalse(model.gauge.lit)
    }

    /** Tenths of a second; a length stored by an older version is only read. */
    @Test
    fun theTransitionsMoveByTenths() {
        assertEquals(1.3f, tenths(1.26f), 1e-6f)
        assertEquals(0.1f, tenths(0.09f), 1e-6f)
        assertEquals("1,25 s", FxFormat.skipFade(1.25f))
    }
}
