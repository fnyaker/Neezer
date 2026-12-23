package fr.neezer.mobile.feature.offline

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uniffi.nz_ffi.ListHandle
import uniffi.nz_ffi.NoHandle
import uniffi.nz_ffi.TrackRow

/**
 * « Retirer » on « Titres téléchargés »: the row goes and the ones below move up.
 * The re-read list is a new handle, so a new window: empty for one frame, it drew
 * every row as a skeleton under another key — the whole page blinked.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class DownloadsRemovalTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private class Rows(private val rows: List<TrackRow>) : ListHandle(NoHandle) {
        var windows = 0
        override fun len(): UInt = rows.size.toUInt()
        override fun window(start: UInt, count: UInt): List<TrackRow> {
            windows += 1
            return rows.drop(start.toInt()).take(count.toInt())
        }
    }

    private fun row(index: Int) = TrackRow(
        key = "k-$index",
        id = "id-$index",
        title = "Titre $index",
        artists = "Ascenseur",
        album = "Le matin",
        albumId = "501",
        durationS = 180u,
        cover = "",
        explicit = false,
        liked = false,
        disliked = false,
        unavailable = false,
        downloaded = true,
        source = "deezer",
        position = index.toUInt(),
    )

    @Test
    fun aRemovalKeepsEveryOtherRowInEveryFrame() {
        val port = FakeOfflinePort()
        val atApply = mutableMapOf<Rows, Int>()
        val all = (0 until 30).map(::row)
        port.handle = Rows(all)
        val model = DownloadsModel(
            port = port,
            scope = CoroutineScope(Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
            freeSpace = { 0L },
            toast = { _, _, _ -> },
            causeText = { it.message ?: "erreur" },
        )
        model.start()
        rule.setContent {
            // What a layout straight after the apply finds: on a device the effects
            // run only after it (here they run before, so frames alone prove nothing).
            val state by model.state.collectAsState()
            val rows = state.handle as? Rows
            SideEffect { rows?.let { atApply.getOrPut(it) { it.windows } } }
            NzTheme(motion = NzMotionLevel.Full) {
                Box(Modifier.fillMaxSize()) { DownloadedTracksPage(model = model) }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("Titre 3").assertExists()

        val after = Rows(all.filter { it.key != "k-1" })
        port.handle = after
        rule.mainClock.autoAdvance = false
        rule.runOnUiThread { model.removeDownload("k-1") }
        val blank = (1..6).filter {
            rule.mainClock.advanceTimeByFrame()
            rule.waitForIdle()
            rule.onAllNodesWithText("Titre 3").fetchSemanticsNodes().isEmpty()
        }
        assertEquals("frames without the rows that stay", emptyList<Int>(), blank)
        assertEquals("the page is read before the first layout", 1, atApply[after])
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        rule.onNodeWithText("Titre 1").assertDoesNotExist()
        assertEquals("one page read, as before", 1, after.windows)
    }
}
