package fr.neezer.mobile.designsystem

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The ported colour algorithms give the WEB's answers. Every expected value
 * below was computed by the web's own functions (`lib/sillon.js#accentFor`,
 * `lib/color.js#levelFactor`, `lib/coverpalette.js#analyse`, the
 * `sampleOfImage` loop) run in Node on the same inputs, 2026-12-04 — not
 * guessed. A drift on either side fails here.
 */
class CoverColorTest {
    @Test
    fun theAccentIsTheWebsReadableAccent() {
        val cases = listOf(
            intArrayOf(60, 40, 90) to "#9060D8", // the unreadable-sleeve fallback
            intArrayOf(255, 107, 74) to "#FF6B4A",
            intArrayOf(10, 10, 10) to "#7C7C7C",
            intArrayOf(0, 0, 0) to "#7F7F7F",
            intArrayOf(20, 40, 120) to "#376EFF",
            intArrayOf(200, 30, 30) to "#F02424",
            intArrayOf(250, 250, 250) to "#FAFAFA",
            intArrayOf(0, 120, 0) to "#009000",
        )
        for ((rgb, hex) in cases) assertEquals(rgb.joinToString(), hex, NzCoverColor.accentFor(rgb))
    }

    @Test
    fun theLevelBandLightensDarkSleevesAndDarkensBrightOnes() {
        assertEquals(0.65f, NzCoverColor.levelFactor(intArrayOf(230, 230, 230)), 1e-6f)
        assertEquals(0.6666667f, NzCoverColor.levelFactor(intArrayOf(180, 180, 180)), 1e-6f)
        assertEquals(1f, NzCoverColor.levelFactor(intArrayOf(100, 100, 100)), 0f)
        assertEquals(1.5f, NzCoverColor.levelFactor(intArrayOf(40, 40, 40)), 0f)
        assertEquals(1.5f, NzCoverColor.levelFactor(intArrayOf(10, 10, 10)), 0f)
        assertEquals(1.5f, NzCoverColor.levelFactor(intArrayOf(0, 0, 0)), 0f)
    }

    @Test
    fun thePaletteIsTheWebsAnalyse() {
        val palette = NzCoverColor.palette(image(64, 64))!!
        assertArrayEquals(intArrayOf(232, 7, 121), palette.dominant)
        assertArrayEquals(intArrayOf(128, 95, 130), palette.average)
    }

    @Test
    fun theSampleIsTheWebsSampleOfImage() {
        val sample = NzCoverColor.sample(image(24, 24))
        assertArrayEquals(intArrayOf(104, 0, 52), sample.color)
        assertEquals(1.5f, sample.factor, 0f)
    }

    @Test
    fun aGreySleeveGivesItsAverageAndAnEmptyOneTheFallback() {
        val grey = IntArray(24 * 24) { if (it % 2 == 0) 0xFF808080.toInt() else 0xFF909090.toInt() }
        assertArrayEquals(intArrayOf(136, 136, 136), NzCoverColor.sample(grey).color)
        assertArrayEquals(NzCoverColor.FALLBACK, NzCoverColor.sample(IntArray(24 * 24)).color)
    }

    /** The generator the Node reference used, pixel for pixel. */
    private fun image(w: Int, h: Int): IntArray {
        var s = 7L
        return IntArray(w * h) { i ->
            s = (s * 48271) % 2147483647
            val x = i % w
            val y = i / w
            val r = (x * 4 + ((s shr 8) and 15).toInt()) and 255
            val g = (y * 3) and 255
            val b = ((x + y) * 2 + ((s shr 4) and 7).toInt()) and 255
            val a = if (s % 10 == 0L) 100 else 255
            (a shl 24) or (r shl 16) or (g shl 8) or b
        }
    }
}
