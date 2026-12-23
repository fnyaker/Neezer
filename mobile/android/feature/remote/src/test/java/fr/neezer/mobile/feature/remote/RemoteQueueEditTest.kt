package fr.neezer.mobile.feature.remote

import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzRowSource
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import fr.neezer.mobile.testkit.ScreenGoldenRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import uniffi.nz_ffi.RemoteCommand
import uniffi.nz_ffi.RemotePhase
import uniffi.nz_ffi.TrackRow

/**
 * The owner's queue on the loan screen is the SAME editor as the phone's own
 * (`QueueList.svelte` in both places): an editing link removes, moves and clears
 * the owner's upcoming titles, one command each; a `queue` link only jumps.
 * Rendered and VERIFIED at 360 dp.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
class RemoteQueueEditTest {

    @get:Rule
    val rule = ScreenGoldenRule()

    private val service = FakeRemoteService()

    private val titles = listOf("Alpha", "Bravo", "Charlie", "Delta", "Echo")

    private val undos = mutableListOf<Pair<String, () -> Unit>>()

    private fun host(level: String) {
        val model = RemoteModel(
            service = service,
            scope = CoroutineScope(Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
            toast = { _, _ -> },
            writes = CoroutineScope(Dispatchers.Unconfined),
            undoable = { text, undo -> undos += text to undo },
        )
        val rows = titles.mapIndexed { i, t ->
            FakeRemoteService.nowOf(title = t).track!!.copy(key = "k$i", id = "k$i", position = i.toUInt())
        }
        val source = object : NzRowSource {
            override fun len() = rows.size
            override fun window(start: Int, count: Int): List<TrackRow> =
                rows.drop(start).take(count)
        }
        val grant = FakeRemoteService.grant(level, owner = "Léa")
        val state = RemoteModel.State(
            status = FakeRemoteService.statusOf(role = "controller", grant = grant, phase = RemotePhase.LIVE, online = true).toFi(),
            grant = grant.toFi(),
            control = FakeRemoteService.nowOf(playing = true, index = 1, title = "Bravo").copy(len = 5u).toFi(),
            rows = RemoteRows(source),
        )
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                RemoteControlContent(model, state, onLeave = {})
            }
        }
        rule.composeRule.waitForIdle()
    }

    @Test
    fun anEditingLinkRemovesAndClearsTheOwnersUpcomingTitles() {
        host("full")
        val c = rule.composeRule
        // The playing title and what was before it are not edited, as at home.
        c.onNodeWithContentDescription("Retirer « Bravo » de la file").assertDoesNotExist()
        c.onNodeWithContentDescription("Déplacer « Delta »").assertExists()
        rule.capture("remote-file-modifiable-360dp-f1.0.png")
        c.onNodeWithContentDescription("Retirer « Delta » de la file").performClick()
        c.onNodeWithContentDescription("Vider la file").performClick()
        c.waitForIdle()
        assertEquals(listOf(RemoteCommand.Remove(3u), RemoteCommand.Clear), service.sent)
        // « Annuler »: the owner's player gets its upcoming titles back.
        val (said, undo) = undos.single()
        assertEquals("File vidée", said)
        undo()
        assertEquals(listOf("k2", "k3", "k4"), (service.sent.last() as RemoteCommand.Add).tracks.map { it.key })
    }

    @Test
    fun aQueueLinkOnlyJumps() {
        host("queue")
        val c = rule.composeRule
        c.onNodeWithContentDescription("Retirer « Delta » de la file").assertDoesNotExist()
        c.onNodeWithContentDescription("Vider la file").assertDoesNotExist()
        assertEquals(emptyList<RemoteCommand>(), service.sent)
    }
}
