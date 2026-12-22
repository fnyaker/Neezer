package fr.neezer.mobile.feature.search

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzRowSource
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.Sillon
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uniffi.nz_ffi.TrackRow

/**
 * A new answer replaces the titles: they are there in the first frame, never a
 * skeleton that crossfades into the row it stood for.
 *
 * On a device the first layout comes BEFORE the effects run (here they run
 * before it, so frames alone prove nothing): the host notes which pages the new
 * list had been read for when the composition was applied. Old: none, so every
 * row was a skeleton under another key for one frame and the page blinked.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class SearchWindowTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun aNewAnswerIsReadBeforeTheLayout() {
        var shown by mutableStateOf(Rows(SearchFixtures.rows(4)))
        var atApply = emptyList<Int>()
        rule.setContent {
            val rows = shown
            SideEffect { atApply = rows.starts.toList() }
            NzTheme(motion = NzMotionLevel.Off) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    SearchScreen(
                        state = SearchModel.State(
                            query = "daft punk",
                            answer = SearchFixtures.answer(trackCount = 4).copy(tracks = rows),
                        ),
                        actions = SearchActions(),
                    )
                }
            }
        }
        rule.waitForIdle()
        assertEquals("the answer opens on its titles", listOf(0), atApply)
        shown = Rows(SearchFixtures.rows(4))
        rule.waitForIdle()
        assertEquals(listOf(0), atApply)
        rule.onNodeWithText("Titre 0").assertExists()
    }
}

/** Rows that note where each page was read from. */
private class Rows(private val rows: List<TrackRow>) : NzRowSource {
    val starts = mutableListOf<Int>()
    override fun len(): Int = rows.size
    override fun window(start: Int, count: Int): List<TrackRow> {
        starts += start
        return rows.drop(start).take(count)
    }
}
