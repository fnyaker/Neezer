package fr.neezer.mobile.feature.viz

import androidx.compose.ui.graphics.Color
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
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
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

    /** The same frame of a track that says nothing. */
    private fun silent(frame: uniffi.nz_ffi.VizFrame) = level(frame, 0f).copy(
        scopeA = frame.scopeA.map { 0f },
        scopeB = frame.scopeB.map { 0f },
    )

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

    /**
     * Every animation a person can choose, in every shape it takes, leaves light
     * on the screen. « L'oscillo n'affiche rien » was one of these going dark.
     */
    @Test
    fun everyModeDrawsSomethingInEveryShape() {
        val dark = mutableListOf<String>()
        for (mode in listOf("bars", "scope")) for (light in listOf(false, true)) for (full in listOf(true, false))
            for (orientation in VizCopy.ORIENTATIONS) for (colour in VizCopy.SCOPE_COLOURS)
                for (motion in listOf(NzMotionLevel.Full, NzMotionLevel.Off)) {
                    val target = ImageBitmap(320, if (full) 200 else 40)
                    val frame = if (mode == "bars") level(VizFixtures.barsFrame(), 0.8f) else VizFixtures.scopeFrame()
                    val ground = ImageBitmap(320, if (full) 200 else 40)
                    fun draw(into: ImageBitmap, what: uniffi.nz_ffi.VizFrame) = repeat(5) {
                        paintSprite(
                            into, density, what, mode, 0.7f, orientation.id, colour.id,
                            light = light, full = full, motion = NzMotion(motion),
                            wash = VizDraw.wash(1f / 60f), alpha = 1f, beats = 0f,
                            measurer = measurer, fontScale = 1f,
                        )
                    }
                    draw(target, frame)
                    // Against the same surface with no sound: a lit face is not a trace.
                    draw(ground, silent(frame))
                    val a = target.toPixelMap()
                    val b = ground.toPixelMap()
                    var moved = 0
                    for (y in 0 until a.height) for (x in 0 until a.width) if (a[x, y] != b[x, y]) moved++
                    if (moved < 50) dark += "$mode ${orientation.id} ${colour.id} light=$light full=$full $motion: $moved px"
                }
        assertTrue("nothing drawn by: $dark", dark.isEmpty())
    }

    /** One paint of the player's strip. */
    private fun strip(
        frame: uniffi.nz_ffi.VizFrame,
        mode: String = "bars",
        solid: Color? = WHITE,
        intensity: Float = 0.7f,
        light: Boolean = false,
    ): ImageBitmap {
        val target = ImageBitmap(640, 80)
        // Twice: the second paint must not keep anything of the first.
        repeat(2) {
            paintSprite(
                target, density, frame, mode, intensity, "horizontal", "duo",
                light = light, full = false, motion = NzMotion(NzMotionLevel.Full),
                wash = VizDraw.wash(1f / 60f), alpha = 1f, beats = 0f,
                measurer = measurer, fontScale = 1f, solid = solid,
            )
        }
        return target
    }

    /** The opaque colours of a strip (an anti-aliased edge blends). */
    private fun colours(target: ImageBitmap): Set<Int> {
        val map = target.toPixelMap()
        val out = HashSet<Int>()
        for (y in 0 until map.height) for (x in 0 until map.width) {
            val c = map[x, y]
            if (c.alpha > 0.99f) out.add(Color(c.red, c.green, c.blue).toArgb())
        }
        return out
    }

    private fun litShare(target: ImageBitmap): Float {
        val map = target.toPixelMap()
        var lit = 0
        for (y in 0 until map.height) for (x in 0 until map.width) if (map[x, y].alpha > 0.33f) lit++
        return lit / (map.width * map.height).toFloat()
    }

    private fun sleeve(hue: Double, sat: Float) =
        level(VizFixtures.barsFrame(), 0.8f).copy(palette = "cover", hasZones = true, zones = VizFixtures.zones(hue, sat))

    @Test
    fun theStripTakesTheSleevesColoursNeverTheAccents() {
        // Reported 2026-12-22: « les barres sont blanches, alors que ma pochette n'a
        // absolument pas ces couleurs-là »: the strip printed the accent, near-white
        // on the Pochette theme.
        val seen = colours(strip(sleeve(hue = 4.0, sat = 0.9f)))
        assertTrue("the strip is drawn", seen.isNotEmpty())
        for (argb in seen) {
            val c = Color(argb)
            assertTrue("a red sleeve gave ${argb.toUInt().toString(16)}", c.red > c.green * 1.3f && c.red > c.blue * 1.3f)
        }
        // No sleeve: the app's accent, and a new accent is the strip's at once.
        val bare = level(VizFixtures.barsFrame(), 0.8f).copy(palette = "cover", hasZones = false)
        for (accent in listOf(WHITE, Color(0xFFD2FF3C))) {
            val got = colours(strip(bare, solid = accent))
            assertTrue("$got", got.isNotEmpty() && got.all { near(it, accent.toArgb()) })
        }
    }

    @Test
    fun theAccentGivesWayGradually() {
        val sleeved = sleeve(4.0, 0.9f)
        assertEquals(0f, VizRow.accentShare(null, sleeved, true, 0.016f), 0f)
        var share = VizRow.accentShare(1f, sleeved, true, 0.016f)
        assertTrue("popped to $share", share > 0.85f)
        repeat(120) { share = VizRow.accentShare(share, sleeved, true, 0.016f) }
        assertEquals(0f, share, 0f)
    }

    @Test
    fun theScopeShowsInTheStrip() {
        // Offered in Réglages, it drew nothing in the player.
        val target = strip(VizFixtures.scopeFrame(), mode = "scope")
        val lit = litShare(target)
        println("scope strip: ${lit * 100} % of the band lit")
        assertTrue("$lit", lit > 0.02f && lit < 0.6f)
    }

    @Test
    fun intensityIsTheHeightOfTheRow() {
        val frame = sleeve(4.0, 0.9f).let { level(it, 0.6f) }
        val (low, shipped, high) = listOf(0f, 0.7f, 1f).map { litShare(strip(frame, intensity = it)) }
        println("bars strip: lit $low at 0, $shipped at 0.7, $high at 1")
        assertTrue(shipped > low * 1.5f && high > shipped * 1.1f)
    }

    @Test
    fun theRowsNumbersAreTheWebs() {
        val table = JSONObject(File(System.getProperty("nz.repoRoot"), "webapp/test/data/viz-row.json").readText())
        val gains = table.getJSONArray("gain")
        for (i in 0 until gains.length()) {
            val row = gains.getJSONArray(i)
            assertEquals(row.getDouble(1).toFloat(), VizRow.gain(row.getDouble(0).toFloat()), 1e-5f)
        }
        val legible = table.getJSONArray("legible")
        fun rgb(a: org.json.JSONArray) = Color(a.getInt(0), a.getInt(1), a.getInt(2))
        for (i in 0 until legible.length()) {
            val row = legible.getJSONObject(i)
            val got = VizRow.legible(rgb(row.getJSONArray("from")), row.getBoolean("light")).toArgb()
            assertTrue("$row gave ${got.toUInt().toString(16)}", near(got, rgb(row.getJSONArray("to")).toArgb()))
        }
    }

    /** Two opaque colours within 2/255 per channel (the 8-bit round trip). */
    private fun near(a: Int, b: Int): Boolean =
        listOf(16, 8, 0).all { shift -> kotlin.math.abs(((a shr shift) and 0xFF) - ((b shr shift) and 0xFF)) <= 2 }

    private companion object {
        /** The Pochette theme's `--ac-text`. */
        val WHITE = Color(0xFFF4F1EC)
    }
}
