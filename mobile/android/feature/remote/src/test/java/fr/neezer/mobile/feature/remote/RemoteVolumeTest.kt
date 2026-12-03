package fr.neezer.mobile.feature.remote

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
import uniffi.nz_ffi.RemoteCommand

/**
 * The loan's volume row (`PlayerBar.svelte`'s `.vol-ic` and `.vol` while a
 * controller drives): the owner's level, and the mute toggle that sends `mute`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class RemoteVolumeTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val service = FakeRemoteService()

    private fun host(muted: Boolean = false) {
        val model = RemoteModel(
            service = service,
            scope = CoroutineScope(Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
            toast = { _, _ -> },
        )
        val state = RemoteModel.State(control = FakeRemoteService.nowOf(playing = true).copy(muted = muted).toFi())
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                RemoteControlContent(model, state, onLeave = {})
            }
        }
        rule.waitForIdle()
    }

    @Test
    fun theOwnersLevelIsShownAndMuteIsSent() {
        host()
        rule.onNodeWithText("80 %").assertExists()
        rule.onNodeWithContentDescription("Couper le son chez le lecteur").performClick()
        rule.waitForIdle()
        assertEquals(listOf<RemoteCommand>(RemoteCommand.Mute), service.sent)
    }

    /** Muted: the bar reads 0 % and the toggle offers to bring the sound back. */
    @Test
    fun aMutedOwnerReadsZero() {
        host(muted = true)
        rule.onNodeWithText("0 %").assertExists()
        rule.onNodeWithContentDescription("Rétablir le son chez le lecteur").assertExists()
    }
}
