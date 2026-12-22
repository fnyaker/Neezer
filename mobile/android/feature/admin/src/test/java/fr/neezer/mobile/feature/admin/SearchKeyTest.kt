package fr.neezer.mobile.feature.admin

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextReplacement
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** « Comptes »: the keyboard's magnifier searches and leaves the results in view. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class SearchKeyTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun theKeySearches() {
        val service = FakeAdminService()
        val model = AdminModel(
            service = service,
            scope = CoroutineScope(Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
            toast = {},
            clock = { 0L },
        )
        model.open(AdminModel.SECTION_USERS)
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                AdminPage(section = AdminModel.SECTION_USERS, model = model)
            }
        }
        val field = rule.onNodeWithContentDescription("Rechercher un compte")
        field.performClick()
        field.performTextReplacement("nadia")
        field.assertIsFocused()
        field.performImeAction()
        field.assertIsNotFocused()
        rule.runOnIdle { assertEquals("nadia", model.state.term) }
    }
}
