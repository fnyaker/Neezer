package fr.neezer.mobile.feature.nowplaying

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The words' sheet says its state ONCE, and « Créer une carte » is there only
 * when there is something to put on a card (`Lyrics.svelte`). It used to stand
 * greyed out with « Chargement des paroles… » repeated beside it.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class LyricsSheetTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private fun open(service: FakeService) {
        val words = LyricsModel(service, CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined)
        words.open("9001", "Fauve", "Le chant des sirènes")
        rule.setContent {
            NzTheme(motion = NzMotionLevel.Off) {
                LyricsSheet(words, NowPlayingModel.State(), onClose = {}, onCard = {})
            }
        }
        rule.waitForIdle()
    }

    @Test
    fun loadingIsSaidOnceAndTheCardComesWithTheWords() {
        val gate = CompletableDeferred<Unit>()
        open(FakeService().also { it.lyricGates["9001"] = gate })
        rule.onAllNodesWithText("Chargement des paroles…").assertCountEquals(1)
        rule.onNodeWithText("Créer une carte").assertDoesNotExist()
        gate.complete(Unit)
        rule.waitForIdle()
        rule.onNodeWithText("Créer une carte").assertExists()
    }

    @Test
    fun noWordsMeansOneSentenceAndNoButton() {
        open(FakeService(fresh = FakeService.emptyLyrics()))
        rule.onAllNodesWithText("Paroles indisponibles pour ce titre.").assertCountEquals(1)
        rule.onNodeWithText("Créer une carte").assertDoesNotExist()
    }
}
