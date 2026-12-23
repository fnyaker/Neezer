package fr.neezer.mobile.designsystem

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The ported colour algorithms give the WEB's answers. Every expected value
 * below was computed by the web's own functions (`lib/sillon.js#accentFor`,
 * `lib/color.js#levelFactor`, `lib/coverpalette.js#analyse`, the
 * `sampleOfImage` loop) run in Node on the same inputs, 2026-12-04 — not
 * guessed. A drift on either side fails here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CoverColorTest {
    @Test
    fun theAccentIsTheWebsReadableAccent() {
        val cases = listOf(
            intArrayOf(60, 40, 90) to "#9060D8", // the unreadable-sleeve fallback
            intArrayOf(255, 107, 74) to "#FF6B4A",
            intArrayOf(10, 10, 10) to "#D8D8D8" /* no colour of its own: silver */,
            intArrayOf(0, 0, 0) to "#D8D8D8",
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

    /** The web's own table (`webapp/test/data/vibrance.json`), number for number. */
    @Test
    fun dullColoursAreStrengthenedAsOnTheWeb() {
        val file = java.io.File(System.getProperty("nz.repoRoot"), "webapp/test/data/vibrance.json")
        val table = org.json.JSONObject(file.readText())
        fun rgb(a: org.json.JSONArray) = IntArray(3) { a.getInt(it) }
        val boosts = table.getJSONArray("boosts")
        for (i in 0 until boosts.length()) {
            val (c, k) = boosts.getJSONArray(i).let { it.getDouble(0) to it.getDouble(1) }
            assertEquals("$c", k, NzCoverColor.boostFor(c), 1e-5)
        }
        val colours = table.getJSONArray("colours")
        for (i in 0 until colours.length()) {
            val o = colours.getJSONObject(i)
            val from = rgb(o.getJSONArray("rgb"))
            val out = NzCoverColor.vivify(from)
            assertArrayEquals(from.joinToString(), rgb(o.getJSONArray("out")), out)
            assertEquals(from.joinToString(), o.getString("accent"), NzCoverColor.accentFor(out))
        }
        val pictures = table.getJSONArray("pictures")
        for (i in 0 until pictures.length()) {
            val o = pictures.getJSONObject(i)
            val pixels = o.getJSONArray("pixels")
            val chromas = DoubleArray(pixels.length()) {
                val p = rgb(pixels.getJSONArray(it))
                NzCoverColor.litChroma(p[0], p[1], p[2])
            }
            assertEquals("picture $i", o.getDouble("boost").toFloat(), NzCoverColor.pictureBoost(chromas, chromas.size), 1e-5f)
        }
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
