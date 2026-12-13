package fr.neezer.mobile.designsystem

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * [nzGlass], read in pixels (never by eye): the SPA's `.card` is a tinted fill
 * with a light along its top, a darker rim along its bottom and a shadow that is
 * painted OUTSIDE the box only (CSS `box-shadow`).
 *
 * The defect each case holds: a shadow drawn under a 64 % fill darkens the
 * glass itself (Compose's elevation does this); a finish that ignores eco keeps
 * a lit translucent pane where the web collapses to the opaque `--s1`.
 *
 * Ground: a mid grey (the cover ground's scrim is a dark grey on Encre), card
 * 200 × 100 dp at (40, 40) dp, xhdpi (2 px per dp).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h300dp-xhdpi")
class GlassTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val ground = Color(0xFF6E7378)

    private fun capture(motion: NzMotionLevel, tier: NzGlassTier = NzGlassTier.Card): Pair<GroundPixels, NzColors> {
        var colors: NzColors? = null
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = motion) {
                colors = Sillon.colors
                Box(Modifier.size(360.dp, 300.dp).background(ground).testTag("ground")) {
                    Box(
                        Modifier
                            .offset(40.dp, 40.dp)
                            .size(200.dp, 100.dp)
                            .nzGlass(RoundedCornerShape(NzRadius.card), tier),
                    )
                }
            }
        }
        return groundPixels() to colors!!
    }

    /**
     * The ground node's pixels. `captureToImage()` waits for a window redraw
     * Robolectric never makes (« Condition still not satisfied after 2000 ms »,
     * measured), so the Activity's tree is drawn into a bitmap — NATIVE
     * graphics, real pixels — and the node's window offset is subtracted.
     */
    private fun groundPixels(): GroundPixels {
        rule.waitForIdle()
        val view = rule.activity.window.decorView
        val bitmap = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bitmap))
        val at = rule.onNodeWithTag("ground").fetchSemanticsNode().positionInWindow
        return GroundPixels(bitmap.asImageBitmap().toPixelMap(), at.x.toInt(), at.y.toInt())
    }

    private class GroundPixels(private val map: PixelMap, private val dx: Int, private val dy: Int) {
        operator fun get(x: Int, y: Int): Color = map[x + dx, y + dy]
    }

    private fun Color.luma() = 0.2126f * red + 0.7152f * green + 0.0722f * blue

    private fun near(a: Color, b: Color, tolerance: Float = 2.5f / 255f) =
        abs(a.red - b.red) <= tolerance && abs(a.green - b.green) <= tolerance && abs(a.blue - b.blue) <= tolerance

    @Test
    fun theShadowFallsOutsideTheGlassNeverUnderIt() {
        val (px, colors) = capture(NzMotionLevel.Full)
        // Centre of the card (dp 140, 90 → px 280, 180): exactly the fill over
        // the ground — the ambient shadow (offset 10, blur 26) would sit here.
        val centre = px[280, 180]
        val expected = nzOver(colors.glassBg, ground)
        assertTrue("le centre du verre vaut le remplissage sur le fond ($centre vs $expected)", near(centre, expected))
        // 10 dp under the card's bottom edge (dp 150 → px 300): the shadow.
        val under = px[280, 300]
        assertTrue(
            "l'ombre assombrit sous la carte (${under.luma()} < ${ground.luma()})",
            under.luma() < ground.luma() - 0.02f,
        )
        // Far from the card (dp 350, 290), the ground is untouched.
        assertTrue("le fond loin de la carte est intact", near(px[700, 580], ground, 1.5f / 255f))
    }

    @Test
    fun theBeamLightsTheTopLeftAndTheRimDarkensTheBottom() {
        val (px, _) = capture(NzMotionLevel.Full)
        // Row 1 px inside the top edge (px 81): brightest at 12 % of the width
        // (px 80 + 48 = 128), gone at 62 % (px 80 + 248 = 328).
        val beam = px[128, 81]
        val past = px[328, 81]
        assertTrue("le liseré éclaire le haut à gauche (${beam.luma()} > ${past.luma()})", beam.luma() > past.luma() + 0.02f)
        // Row 1 px inside the bottom edge (px 278): darkest in the middle.
        val rim = px[280, 278]
        val centre = px[280, 180]
        assertTrue("le rebord assombrit le bas (${rim.luma()} < ${centre.luma()})", rim.luma() < centre.luma() - 0.02f)
    }

    @Test
    fun ecoCollapsesTheGlassOntoTheOpaqueSurfaceWithNoShadow() {
        val (px, colors) = capture(NzMotionLevel.Off)
        assertTrue("en éco le verre est le s1 opaque", near(px[280, 180], colors.s1))
        assertTrue("en éco aucun liseré", near(px[128, 81], colors.s1))
        assertTrue("en éco aucune ombre", near(px[280, 300], ground, 1.5f / 255f))
    }

    @Test
    fun theFloatingStepCastsTheDeeperShadow() {
        // Both steps side by side, 140 × 100 dp at (20, 40) and (200, 40).
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Full) {
                Box(Modifier.size(360.dp, 300.dp).background(ground).testTag("ground")) {
                    Box(Modifier.offset(20.dp, 40.dp).size(140.dp, 100.dp).nzGlass(RoundedCornerShape(NzRadius.card)))
                    Box(
                        Modifier.offset(200.dp, 40.dp).size(140.dp, 100.dp)
                            .nzGlass(RoundedCornerShape(NzRadius.card), NzGlassTier.Float),
                    )
                }
            }
        }
        val px = groundPixels()
        // 30 dp under each bottom edge (dp 170 → px 340), at each centre.
        val cardUnder = px[180, 340].luma()
        val floatUnder = px[540, 340].luma()
        assertTrue("le palier flottant porte plus loin ($floatUnder < $cardUnder)", floatUnder < cardUnder - 0.01f)
    }

    /**
     * The shadow is analytic: building it for a phone-wide card at xxhdpi
     * (412 × 120 dp, 2.625 px/dp) is a handful of gradient stops and one path
     * operation, no bitmap. Measured, never asserted on time (a loaded machine
     * would turn it red without a defect).
     */
    @Test
    fun aPhoneWideCardShadowCostsNoBitmap() {
        val density = androidx.compose.ui.unit.Density(2.625f)
        val size = androidx.compose.ui.geometry.Size(412f * 2.625f, 120f * 2.625f)
        val outline = RoundedCornerShape(NzRadius.card)
            .createOutline(size, androidx.compose.ui.unit.LayoutDirection.Ltr, density)
        val ink = Color(0x57000000)
        val layers = nzGlassShadow(outline, size, density, ink, heavy = false)
        val started = System.nanoTime()
        repeat(200) { nzGlassShadow(outline, size, density, ink, heavy = false) }
        val ms = (System.nanoTime() - started) / 200.0 / 1_000_000.0
        println("glass shadow 412x120dp@2.625: ${layers.size} layers, ${"%.3f".format(ms)} ms")
        assertTrue("deux couches : le contact et l'ambiance", layers.size == 2)
        layers.forEach { layer ->
            layer.strips.forEach { strip ->
                val inside = strip.left >= 0f && strip.right <= size.width && strip.top >= 0f && strip.bottom <= size.height
                assertTrue("aucune bande sous le verre ($strip)", !inside)
            }
        }
    }

    /**
     * The owner's bug: « une ombre aux coins non arrondis dépasse ». The contact
     * line's σ (0.5–1 dp) is far under the 20 dp radius, yet the layer used to be
     * a separable RECTANGLE, so the slivers between the bounds and the rounded
     * outline were painted dark: a square-cornered dot at each corner. Painted
     * alone on a transparent bitmap, the contact layer must leave the pixels
     * outside the rounded corner (but inside the bounds) clear, and still draw
     * its line under the bottom edge.
     */
    @Test
    fun theContactShadowFollowsTheRoundedCornerNotTheBounds() {
        val density = androidx.compose.ui.unit.Density(2f)
        // 40 dp of margin on every side so nothing of the shadow is cut.
        val margin = 80f
        val size = androidx.compose.ui.geometry.Size(200f * 2f, 100f * 2f)
        val outline = RoundedCornerShape(NzRadius.card)
            .createOutline(size, androidx.compose.ui.unit.LayoutDirection.Ltr, density)
        val layers = nzGlassShadow(outline, size, density, Color(0xFF000000), heavy = false)
        val contact = layers.first()
        val bitmap = androidx.compose.ui.graphics.ImageBitmap(
            (size.width + 2 * margin).toInt(), (size.height + 2 * margin).toInt(),
        )
        val canvas = androidx.compose.ui.graphics.Canvas(bitmap)
        androidx.compose.ui.graphics.drawscope.CanvasDrawScope().draw(
            density, androidx.compose.ui.unit.LayoutDirection.Ltr, canvas,
            androidx.compose.ui.geometry.Size(bitmap.width.toFloat(), bitmap.height.toFloat()),
        ) {
            translate(margin, margin) {
                contact.strips.forEach { strip -> drawRect(contact.brush, strip.topLeft, strip.size) }
                drawPath(contact.corners, contact.brush)
            }
        }
        val map = bitmap.toPixelMap()
        val left = margin.toInt()
        val bottom = (margin + size.height).toInt()
        val right = (margin + size.width).toInt()
        val top = margin.toInt()
        // One px inside the bounds' corners, in the sliver the arc leaves.
        listOf(
            map[left + 1, bottom - 2], map[right - 2, bottom - 2],
            map[left + 1, top + 1], map[right - 2, top + 1],
        ).forEachIndexed { i, c ->
            assertTrue("le coin $i hors de l'arrondi n'est pas ombré (alpha ${c.alpha})", c.alpha < 0.02f)
        }
        // The line itself is still there under the middle of the bottom edge.
        val line = map[(left + right) / 2, bottom + 1]
        assertTrue("le trait de contact existe sous le bord bas (alpha ${line.alpha})", line.alpha > 0.1f)
        // And nothing under the surface.
        assertTrue("rien sous le verre", map[(left + right) / 2, bottom - 10].alpha < 0.02f)
    }
}
