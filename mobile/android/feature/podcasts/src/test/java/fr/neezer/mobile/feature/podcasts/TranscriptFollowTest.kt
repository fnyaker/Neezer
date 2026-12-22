package fr.neezer.mobile.feature.podcasts

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The transcript of the episode playing, on screen (`TranscriptPanel.svelte`'s
 * `follow`): the lines keep the voice in view until the person browses, and
 * « Revenir à la lecture » brings them back to it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h1200dp-xhdpi")
class TranscriptFollowTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val service = FakePodcastService()
    private val position = mutableDoubleStateOf(1_500.0)

    private fun host(level: NzMotionLevel) {
        rule.setContent {
            NzTheme(motion = level) {
                Box(Modifier.fillMaxSize()) {
                    EpisodePanelSheet(
                        episode = episode("ep-0", transcript = transcriptInfo("ready")),
                        service = service,
                        chapters = null,
                        chaptersBusy = false,
                        chaptersFailure = null,
                        markers = emptyList(),
                        isCurrent = true,
                        positionS = position.doubleValue,
                        admin = false,
                        onLoadChapters = {},
                        onSeek = { position.doubleValue = it },
                        onResume = {},
                        onAddMarker = {},
                        onRemoveMarker = {},
                        onStartTranscript = {},
                        onStopTranscript = {},
                        onRestartTranscript = {},
                        onDeleteTranscript = {},
                        onOpenShow = {},
                        onDismiss = {},
                    )
                }
            }
        }
        rule.waitForIdle()
    }

    @Test
    fun theLinesFollowTheVoiceUntilAFingerThenComeBack() {
        host(NzMotionLevel.Full)
        rule.onNodeWithText("Ligne 100").assertIsDisplayed()
        rule.onNodeWithText("Revenir à la lecture").assertDoesNotExist()

        rule.onNodeWithTag(TRANSCRIPT_LINES_TAG).performTouchInput { swipeUp() }
        rule.waitForIdle()
        rule.onNodeWithText("Ligne 100").assertIsNotDisplayed()
        position.doubleValue = 1_515.0
        rule.waitForIdle()
        rule.onNodeWithText("Ligne 101").assertIsNotDisplayed()

        rule.onNodeWithText("Revenir à la lecture").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Ligne 101").assertIsDisplayed()
        rule.onNodeWithText("Revenir à la lecture").assertDoesNotExist()
    }

    @Test
    fun aPageBrowsedStaysAndThePagerDoesNotMove() {
        host(NzMotionLevel.Off)
        val pager = rule.onNodeWithText("Suivant").getUnclippedBoundsInRoot()
        rule.onNodeWithText("Suivant").performClick()
        rule.waitForIdle()
        position.doubleValue = 1_501.0
        rule.waitForIdle()
        rule.onNodeWithText("page 2 sur 2").assertExists()
        rule.onNodeWithText("Ligne 200").assertIsDisplayed()
        assertEquals("nothing moves under the thumb", pager.top.value, rule.onNodeWithText("Suivant").getUnclippedBoundsInRoot().top.value, 0.5f)

        rule.onNodeWithText("Revenir à la lecture").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("page 1 sur 2").assertExists()
        rule.onNodeWithText("Ligne 100").assertIsDisplayed()
    }
}
