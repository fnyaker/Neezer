package fr.neezer.mobile.designsystem

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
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
 * A sheet with no sleeve to frost sits on the page ground: nothing of the page
 * shows through it. The SPA's sheet blurs the page 22 px, which leaves nothing
 * readable; Compose cannot sample behind a node, and the 93 % glass alone let
 * the rows under the veil show through as ghost text.
 *
 * Read in pixels with motion ON (the goldens run in eco, where the glass is the
 * opaque `--s1` and the defect cannot show): the same pixel of the sheet over a
 * white page and over a black page. Without the ground under the glass they
 * differ by 7 % of 255 (~18 levels); with it, by nothing.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-xhdpi")
class SheetGroundTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private var page by mutableStateOf(Color.White)

    private fun sheetPixel(): Color {
        rule.waitForIdle()
        val view = rule.activity.window.decorView
        val bitmap = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bitmap))
        // 40 dp above the bottom of a 200 dp sheet, a third in: the pane's own
        // fill (no content there, away from the beam and the rim).
        return bitmap.asImageBitmap().toPixelMap()[240, view.height - 80]
    }

    @Test
    fun aSheetWithNoSleeveHidesThePageUnderIt() {
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Full) {
                Box(Modifier.fillMaxSize().background(page)) {
                    NzSheet(visible = true, onDismiss = {}) { Spacer(Modifier.height(200.dp)) }
                }
            }
        }
        rule.mainClock.advanceTimeBy(2_000)
        val overWhite = sheetPixel()
        page = Color.Black
        rule.mainClock.advanceTimeBy(100)
        val overBlack = sheetPixel()
        val gap = maxOf(abs(overWhite.red - overBlack.red), abs(overWhite.green - overBlack.green), abs(overWhite.blue - overBlack.blue)) * 255f
        assertTrue("la page transparaît sous la feuille : $overWhite sur blanc, $overBlack sur noir (${gap.toInt()} niveaux)", gap <= 1.5f)
    }

    /**
     * With the shell's ground handed over (`LocalNzSheetGround`), the sheet is
     * the web's tier 3: the GROUND shows through its 78 % glass under the 60 %
     * veil — still nothing of the page (reported 2026-12-04: the native sheets
     * were opaque slabs where the web shows the sleeve through the frost).
     * A magenta ground stands in for the sleeve; its share in the pixel is
     * 22 % × 40 % ≈ 9 % of its channel, so the red channel must rise over the
     * no-ground pixel while the page still changes nothing.
     */
    @Test
    fun aSheetFrostsTheShellGroundAndStillHidesThePage() {
        val ground = NzSheetGroundSpec(onPhoto = false) {
            Box(Modifier.fillMaxSize().background(Color(0xFFFF00FF)))
        }
        var provided by mutableStateOf(true)
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Full) {
                CompositionLocalProvider(LocalNzSheetGround provides (if (provided) ground else null)) {
                    Box(Modifier.fillMaxSize().background(page)) {
                        NzSheet(visible = true, onDismiss = {}) { Spacer(Modifier.height(200.dp)) }
                    }
                }
            }
        }
        rule.mainClock.advanceTimeBy(2_000)
        val overWhite = sheetPixel()
        page = Color.Black
        rule.mainClock.advanceTimeBy(100)
        val overBlack = sheetPixel()
        val gap = maxOf(abs(overWhite.red - overBlack.red), abs(overWhite.green - overBlack.green), abs(overWhite.blue - overBlack.blue)) * 255f
        assertTrue("la page transparaît sous la feuille : $overWhite sur blanc, $overBlack sur noir (${gap.toInt()} niveaux)", gap <= 1.5f)

        provided = false
        rule.mainClock.advanceTimeBy(100)
        val opaque = sheetPixel()
        val rise = (overBlack.red - opaque.red) * 255f
        println("MEASURE sheet ground: frosted=$overBlack opaque=$opaque rise=${rise.toInt()}")
        assertTrue("le fond ne transparaît pas sous le verre : $overBlack contre $opaque (${rise.toInt()} niveaux)", rise >= 12f)
    }
}
