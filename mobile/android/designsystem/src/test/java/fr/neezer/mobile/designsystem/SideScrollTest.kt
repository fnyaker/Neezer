package fr.neezer.mobile.designsystem

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.Box

/** A row scrolled sideways starts at the page's margin and leaves by the screen's edge (N33). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class SideScrollTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun theRowRunsToTheEdgeAndTakesNoMoreRoom() {
        rule.setContent {
            NzTheme(motion = NzMotionLevel.Off) {
                Column(Modifier.fillMaxSize().background(Sillon.colors.bg).padding(horizontal = NzSpacing.pageX)) {
                    Row(Modifier.testTag("row").nzSideScroll(rememberScrollState())) {
                        repeat(8) { Box(Modifier.size(100.dp).testTag("c$it")) }
                    }
                }
            }
        }
        val row = rule.onNodeWithTag("row").getUnclippedBoundsInRoot()
        assertEquals("the page's own width", 360f - 2 * NzSpacing.pageX.value, (row.right - row.left).value, 0.6f)
        assertEquals(NzSpacing.pageX.value, rule.onNodeWithTag("c0").getUnclippedBoundsInRoot().left.value, 0.6f)
        // The fourth card is drawn up to the edge: its clipped box ends at 360 dp.
        val fourth = rule.onNodeWithTag("c3").fetchSemanticsNode().boundsInRoot
        assertTrue("$fourth", fourth.right / rule.density.density > 359f)
    }
}
