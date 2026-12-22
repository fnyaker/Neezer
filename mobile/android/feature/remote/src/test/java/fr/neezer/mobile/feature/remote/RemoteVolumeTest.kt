package fr.neezer.mobile.feature.remote

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import fr.neezer.mobile.bridge.NzForeground
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
            writes = CoroutineScope(Dispatchers.Unconfined),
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

    private fun model() = RemoteModel(
        service = service,
        scope = CoroutineScope(Dispatchers.Unconfined),
        io = Dispatchers.Unconfined,
        writes = CoroutineScope(Dispatchers.Unconfined),
        toast = { _, _ -> },
    )

    /** MOBILEKT07-17: the seek bar follows a drag, not only a tap. */
    @Test
    fun draggingTheSeekBarSendsSeeks() {
        val model = model()
        val state = RemoteModel.State(control = FakeRemoteService.nowOf(playing = true).toFi())
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                RemoteControlContent(model, state, onLeave = {})
            }
        }
        rule.waitForIdle()
        rule.onNode(hasContentDescription("Position", substring = true)).performTouchInput { swipeRight() }
        rule.waitForIdle()
        assertTrue(service.sent.toString(), service.sent.any { it is RemoteCommand.Seek })
    }

    /**
     * MOBILEKT07-16: after the owner's volume changed (a new `shown` state object), a
     * drag still reaches the model — the handler used to write the first one.
     */
    @Test
    fun aDragAfterTheOwnersVolumeChangedStillSendsVolumes() {
        val model = model()
        var state by mutableStateOf(RemoteModel.State(control = FakeRemoteService.nowOf(playing = true).toFi()))
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                RemoteControlContent(model, state, onLeave = {})
            }
        }
        rule.waitForIdle()
        state = state.copy(control = state.control!!.copy(volume = 0.3))
        rule.waitForIdle()
        service.sent.clear()
        rule.onNode(hasContentDescription("Volume du lecteur", substring = true)).performTouchInput { swipeRight() }
        rule.waitForIdle()
        assertTrue(service.sent.toString(), service.sent.any { it is RemoteCommand.Volume })
    }

    /** The control screen's 250 ms read is for the eye: none in the background, one at once on return. */
    @Test
    fun theControlScreenReadsNothingInTheBackground() {
        val model = model()
        rule.mainClock.autoAdvance = false
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                RemoteControl(model, onLeave = {})
            }
        }
        rule.mainClock.advanceTimeBy(1_000)
        assertTrue("it reads while seen: ${service.nowReads}", service.nowReads >= 3)
        try {
            NzForeground.report(false)
            rule.mainClock.advanceTimeByFrame()
            val before = service.nowReads
            rule.mainClock.advanceTimeBy(60_000)
            assertEquals("a minute away (old: 240 more)", before, service.nowReads)
            NzForeground.report(true)
            rule.mainClock.advanceTimeBy(100)
            assertEquals("one read at once", before + 1, service.nowReads)
        } finally {
            NzForeground.report(true)
        }
    }
}
