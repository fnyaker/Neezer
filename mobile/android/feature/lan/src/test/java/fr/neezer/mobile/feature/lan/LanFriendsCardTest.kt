package fr.neezer.mobile.feature.lan

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.testkit.ScreenGoldenRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A friend's row: the removal's second tap is red, back folds the list picker first. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
class LanFriendsCardTest {

    @get:Rule
    val rule = ScreenGoldenRule()

    @Test
    fun theRemovalIsRedAndBackFoldsTheListPicker() {
        val friend = sampleFriend().copy(all = false)
        val model = LanModel(
            port = FakeLanPort(friendsValue = sampleFriends(sharesTo = listOf(friend), trustedBy = emptyList())),
            scope = CoroutineScope(Dispatchers.Unconfined),
            playlists = FakePlaylists(),
            io = Dispatchers.Unconfined,
        )
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                Column(
                    Modifier
                        .fillMaxSize()
                        .background(Sillon.colors.bg)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = NzSpacing.pageX, vertical = NzSpacing.l),
                ) {
                    LanSettingsSection(model = model)
                }
            }
        }
        val c = rule.composeRule
        c.waitForIdle()
        c.onNodeWithText("Choisir des listes").performScrollTo().performClick()
        c.waitForIdle()
        c.onNodeWithText("Fermer les listes").assertExists()
        c.runOnUiThread { c.activity.onBackPressedDispatcher.onBackPressed() }
        c.waitForIdle()
        c.onNodeWithText("Choisir des listes").assertExists()
        assertFalse(c.activity.isFinishing)

        c.onNodeWithText("Retirer").performScrollTo().performClick()
        c.onNodeWithText("Confirmer le retrait").performScrollTo()
        c.waitForIdle()
        rule.capture("lan-ami-retrait-360dp-f1.0.png")
    }
}
