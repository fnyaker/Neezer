package fr.neezer.mobile.feature.nowplaying

import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableIntStateOf
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The rail's right end: a tap swaps the length for what is left, and it is remembered. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class TimeEndTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @After
    fun reset() {
        if (TimeLeft.on) TimeLeft.toggle(rule.activity)
        TimeLeft.forget()
    }

    @Test
    fun aTapShowsWhatIsLeftAndTheDeviceKeepsIt() {
        TimeLeft.forget()
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                Row(Modifier.height(48.dp)) { TimeEnd(second = remember { mutableIntStateOf(60) }, durationS = 234.0) }
            }
        }
        rule.onNodeWithText("3:54").performClick()
        rule.onNodeWithText("-2:54").assertIsDisplayed()

        TimeLeft.forget()
        TimeLeft.load(rule.activity)
        assertTrue("the next start opens on what is left", TimeLeft.on)

        rule.onNodeWithText("-2:54").performClick()
        rule.onNodeWithText("3:54").assertIsDisplayed()
    }

    /** The two ends always add up: 1:00 played of 3:54 leaves 2:54, never 2:53. */
    @Test
    fun theTwoEndsAddUp() {
        assertEquals("-2:54", timeEnd(60.9, 234.6, left = true))
        assertEquals("-0:00", timeEnd(234.9, 234.6, left = true))
        assertEquals("3:54", timeEnd(60.9, 234.6, left = false))
        assertEquals("an unknown length has nothing left to say", "0:00", timeEnd(3.0, 0.0, left = true))
    }
}
