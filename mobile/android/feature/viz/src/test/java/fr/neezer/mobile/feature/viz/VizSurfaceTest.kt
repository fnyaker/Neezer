package fr.neezer.mobile.feature.viz

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import fr.neezer.mobile.designsystem.NzMotion
import fr.neezer.mobile.designsystem.NzMotionLevel
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The live surface, paint after paint, as a phone draws it into its backing
 * store. Reported 2026-12-03: « l'oscillo n'affiche rien, les barres tournent à
 * 1 fps voire moins ».
 *
 * - The bars were stacked on every earlier paint: nothing cleared the store,
 *   so a capsule that went up never came back down.
 * - The scope's face was repainted opaque, so a beam drawn at the phosphor's
 *   per-frame alpha never built up to its brightness (`scope.js`: the steady
 *   state is `alpha / wash`).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class VizSurfaceTest {
    private val density = Density(2f)
    private val measurer = TextMeasurer(
        createFontFamilyResolver(ApplicationProvider.getApplicationContext()),
        density,
        LayoutDirection.Ltr,
    )

    private fun level(frame: uniffi.nz_ffi.VizFrame, value: Float) =
        frame.copy(bars = frame.bars.map { value }, peaks = frame.peaks.map { value }, level = value)

    /** One paint at 60 i/s into [target], as the live loop makes it. */
    private fun paint(target: ImageBitmap, frame: uniffi.nz_ffi.VizFrame, mode: String) =
        paintSprite(
            target, density, frame, mode, 0.7f, "horizontal", "duo",
            light = false, full = true, motion = NzMotion(NzMotionLevel.Full),
            wash = VizDraw.wash(1f / 60f), alpha = 1f, beats = 0f,
            measurer = measurer, fontScale = 1f,
        )

    /**
     * Lit pixels (alpha over a third) in the band a loud capsule reaches and a
     * quiet one does not: the capsules grow both ways from the middle, at most
     * 31 % of the height (`bars.js#reach`).
     */
    private fun litAtTheTop(target: ImageBitmap): Int {
        val map = target.toPixelMap()
        var lit = 0
        for (y in (map.height * 22 / 100) until (map.height * 38 / 100)) {
            for (x in 0 until map.width) {
                if (map[x, y].alpha > 0.33f) lit++
            }
        }
        return lit
    }

    @Test
    fun aCapsuleThatWentUpComesBackDown() {
        val target = ImageBitmap(640, 400)
        repeat(3) { paint(target, level(VizFixtures.barsFrame(), 1f), "bars") }
        val up = litAtTheTop(target)
        repeat(3) { paint(target, level(VizFixtures.barsFrame(), 0.05f), "bars") }
        val down = litAtTheTop(target)
        // Measured: 29 312 lit pixels when loud and STILL 29 312 once quiet
        // before the store was cleared; 28 416 then 0 after.
        println("bars: $up lit pixels at the top when loud, $down once quiet")
        assertTrue("the loud frame reaches the top: $up", up > 200)
        assertTrue("the quiet frame must clear it: $down", down * 20 < up)
    }

    @Test
    fun theScopesBeamBuildsUpToItsBrightness() {
        val target = ImageBitmap(640, 400)
        repeat(30) { paint(target, VizFixtures.scopeFrame(), "scope") }
        val map = target.toPixelMap()
        // The brightest pixel: the beam at the phosphor's steady state, not
        // one paint's 0.3 of it.
        var brightest = 0f
        for (y in 0 until map.height) {
            for (x in 0 until map.width) {
                val c = map[x, y]
                val luma = (0.2126f * c.red + 0.7152f * c.green + 0.0722f * c.blue) * c.alpha
                if (luma > brightest) brightest = luma
            }
        }
        println("scope: brightest pixel luma $brightest")
        // Measured: 0.86 when the face was repainted opaque each time (one
        // paint's exposure), 1.0 at the phosphor's steady state.
        assertTrue("the beam at its full brightness: $brightest", brightest > 0.95f)
    }

    /** The colours of the lit pixels of a strip painted with [solid]. */
    private fun stripColours(solid: androidx.compose.ui.graphics.Color?): Set<Int> {
        val target = ImageBitmap(640, 80)
        paintSprite(
            target, density, level(VizFixtures.barsFrame(), 0.8f), "bars", 0.7f, "horizontal", "duo",
            light = false, full = false, motion = NzMotion(NzMotionLevel.Full),
            wash = VizDraw.wash(1f / 60f), alpha = 1f, beats = 0f,
            measurer = measurer, fontScale = 1f, solid = solid,
        )
        val map = target.toPixelMap()
        val out = HashSet<Int>()
        for (y in 0 until map.height) {
            for (x in 0 until map.width) {
                val c = map[x, y]
                // Opaque interior pixels only: an anti-aliased edge blends.
                if (c.alpha > 0.99f) out.add(androidx.compose.ui.graphics.Color(c.red, c.green, c.blue).toArgb())
            }
        }
        return out
    }

    @Test
    fun theStripIsTheAppsAccentAndFollowsIt() {
        // Reported 2026-12-08: « les couleurs des barres ne se mettent pas à jour
        // avec la pochette ou l'app ». The strip painted the Rust palette's hue
        // (the frame's 288°, whatever the theme); `bars.js` paints `opts.solid`,
        // the theme's `--ac-text`.
        val lemon = androidx.compose.ui.graphics.Color(0xFFD2FF3C)
        val ink = androidx.compose.ui.graphics.Color(0xFF14130F)
        val first = stripColours(lemon)
        val second = stripColours(ink)
        println("strip: ${first.size} colour(s) with the lemon, ${second.size} with the ink")
        assertTrue("the strip is drawn", first.isNotEmpty() && second.isNotEmpty())
        assertTrue("one flat colour, the accent: $first", first.all { near(it, lemon.toArgb()) })
        assertTrue("a new accent is the strip's at once: $second", second.all { near(it, ink.toArgb()) })
    }

    /** Two opaque colours within 2/255 per channel (the 8-bit round trip). */
    private fun near(a: Int, b: Int): Boolean =
        listOf(16, 8, 0).all { shift -> kotlin.math.abs(((a shr shift) and 0xFF) - ((b shr shift) and 0xFF)) <= 2 }
}
