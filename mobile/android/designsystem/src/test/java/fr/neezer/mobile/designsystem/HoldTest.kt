package fr.neezer.mobile.designsystem

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A page's sleeve held down opens its menu; a tap does nothing, and neither does a page with no menu. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HoldTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun heldItOpensTheMenuAndATapDoesNothing() {
        var opened = 0
        rule.setContent {
            Column {
                Box(nzHold({ opened++ }, "Options").size(96.dp).testTag("sleeve"))
                Box(nzHold(null, "Options").size(96.dp).testTag("bare"))
                Box(nzHold({ opened++ }).size(96.dp).testTag("quiet"))
            }
        }
        rule.onNodeWithTag("sleeve").performTouchInput { click() }
        rule.waitForIdle()
        assertEquals("a tap", 0, opened)
        rule.onNodeWithTag("sleeve").performTouchInput { longClick() }
        rule.waitForIdle()
        assertEquals("held", 1, opened)
        rule.onNodeWithTag("quiet").performTouchInput { longClick() }
        rule.waitForIdle()
        assertEquals("held, without a label", 2, opened)
        rule.onNodeWithTag("quiet").assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnLongClick))
        rule.onNodeWithTag("bare").assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnLongClick))
    }
}
