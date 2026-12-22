package fr.neezer.mobile.designsystem

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The keyboard's own key always does something: it was dead on every filter of the app. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KeyboardsTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun theMagnifierLeavesTheFieldAndDoneRunsTheSheetsButton() {
        var created = 0
        rule.setContent {
            NzTheme {
                Column {
                    BasicTextField("a", {}, Modifier.testTag("bare"), keyboardOptions = NzSearchKeyboard)
                    BasicTextField(
                        "a",
                        {},
                        Modifier.testTag("filter"),
                        keyboardOptions = NzSearchKeyboard,
                        keyboardActions = nzKeyboardActions(),
                    )
                    BasicTextField(
                        "a",
                        {},
                        Modifier.testTag("name"),
                        keyboardOptions = NzNameKeyboard,
                        keyboardActions = nzKeyboardActions { created++ },
                    )
                }
            }
        }
        // What Compose does on its own: nothing.
        rule.onNodeWithTag("bare").performClick()
        rule.onNodeWithTag("bare").performImeAction()
        rule.onNodeWithTag("bare").assertIsFocused()

        rule.onNodeWithTag("filter").performClick()
        rule.onNodeWithTag("filter").assertIsFocused()
        rule.onNodeWithTag("filter").performImeAction()
        rule.onNodeWithTag("filter").assertIsNotFocused()

        rule.onNodeWithTag("name").performClick()
        rule.onNodeWithTag("name").performImeAction()
        rule.runOnIdle { assertEquals(1, created) }
    }

    @Test
    fun aSearchThatAsksRunsAndLeavesTheField() {
        var searched = 0
        rule.setContent {
            NzTheme {
                Column {
                    // A cleared focus goes to the first focusable outside touch mode.
                    BasicTextField("a", {}, Modifier.testTag("first"))
                    BasicTextField(
                        "a",
                        {},
                        Modifier.testTag("search"),
                        keyboardOptions = NzSearchKeyboard,
                        keyboardActions = nzSearchActions { searched++ },
                    )
                }
            }
        }
        rule.onNodeWithTag("search").performClick()
        rule.onNodeWithTag("search").performImeAction()
        rule.onNodeWithTag("search").assertIsNotFocused()
        rule.runOnIdle { assertEquals(1, searched) }
    }
}
