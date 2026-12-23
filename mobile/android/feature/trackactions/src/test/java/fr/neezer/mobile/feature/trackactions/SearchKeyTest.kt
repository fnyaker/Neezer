package fr.neezer.mobile.feature.trackactions

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** « Remplacer le titre »: the keyboard's magnifier is the button « Chercher ». */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class SearchKeyTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val asked = mutableListOf<String>()

    private fun host(loading: Boolean) = rule.setContent {
        NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
            ReplaceSheet(
                state = TrackActionsModel.State(
                    row = TrackActionsFixtures.row(title = "Sinnerman"),
                    replace = TrackActionsModel.Replace(loading = loading, searched = "nina"),
                ),
                onSearch = { asked += it },
                onFallbacks = {},
                onCommit = {},
                onDelete = {},
                onRetry = {},
                onDismiss = {},
            )
        }
    }

    @Test
    fun theKeySearches() {
        host(loading = false)
        val field = rule.onNode(hasSetTextAction())
        field.performClick()
        field.assertIsFocused()
        field.performImeAction()
        field.assertIsNotFocused()
        rule.runOnIdle { assertEquals(listOf("nina"), asked) }
    }

    /** The button is disabled while a search runs, and so is Enter on the web. */
    @Test
    fun theKeyWaitsForTheSearchInHand() {
        host(loading = true)
        val field = rule.onNode(hasSetTextAction())
        field.performClick()
        field.assertIsFocused()
        field.performImeAction()
        field.assertIsNotFocused()
        rule.runOnIdle { assertEquals(emptyList<String>(), asked) }
    }

    /** W7: any title is replaceable from its menu, one being heard included. */
    @Test
    fun theSheetNamesTheTitleAndNeverCallsItUnreadable() {
        host(loading = false)
        rule.onNodeWithText("n'est plus lisible", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Sinnerman · ", substring = true).assertExists()
    }
}
