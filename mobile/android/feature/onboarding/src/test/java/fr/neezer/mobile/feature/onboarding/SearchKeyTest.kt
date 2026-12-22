package fr.neezer.mobile.feature.onboarding

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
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
import uniffi.nz_ffi.OnboardingStep

/** The artist search: the keyboard's magnifier searches and leaves the results in view. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class SearchKeyTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun theKeySearches() {
        var searched = 0
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                OnboardingScreen(
                    state = OnboardingModel.State(loading = false, step = OnboardingStep.ARTISTS, query = "nina"),
                    actions = OnboardingActions(submitSearch = { searched++ }),
                )
            }
        }
        val field = rule.onNodeWithContentDescription("Chercher un artiste")
        field.performClick()
        field.assertIsFocused()
        field.performImeAction()
        field.assertIsNotFocused()
        rule.runOnIdle { assertEquals(1, searched) }
    }
}
