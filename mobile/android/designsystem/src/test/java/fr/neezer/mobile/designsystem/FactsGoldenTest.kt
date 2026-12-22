package fr.neezer.mobile.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import fr.neezer.mobile.testkit.ScreenGoldenRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.roundToInt

/** The facts over a title: whole on one line, or broken BETWEEN two facts with no dot left behind. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h160dp-xhdpi")
class FactsGoldenTest {

    @get:Rule
    val rule = ScreenGoldenRule()

    @Test
    fun aWrapLeavesNoDotBehind() {
        val facts = "Playlist · Nina · 15 titres · 1\u00A0h\u00A006"
        rule.setContent {
            NzTheme(motion = NzMotionLevel.Off) {
                Column(
                    Modifier.background(Sillon.colors.s2).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    NzFacts(facts, Modifier.testTag("wide"))
                    NzFacts(facts, Modifier.width(212.dp).testTag("narrow"))
                    // Longer than the line on its own: cut, never pushed out.
                    NzFacts("Playlist · Un pseudo beaucoup trop long pour un téléphone", Modifier.width(212.dp).testTag("long"))
                }
            }
        }
        val c = rule.composeRule
        fun lines(tag: String) = c.onNodeWithTag(tag).getUnclippedBoundsInRoot().height.value.div(18f).roundToInt()
        assertEquals("one line", 1, lines("wide"))
        assertEquals("two lines", 2, lines("narrow"))
        assertEquals("the name alone, cut", 2, lines("long"))
        c.onNodeWithText("Playlist · Un pseudo", substring = true).assertExists()
        rule.capture("designsystem-faits-360dp-f1.0.png")
    }
}
