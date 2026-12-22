package fr.neezer.mobile.feature.podcasts

import androidx.activity.ComponentActivity
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.unit.dp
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

/** The keyboard's magnifier searches at once and gives the screen back to the results. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class SearchKeyTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun theShowSearch() {
        var searched = 0
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                Column {
                    Elsewhere()
                    TranscriptSearchField(
                        state = ShowModel.State(id = "show-1", searchQuery = "bonjour"),
                        actions = noShowActions().copy(retrySearch = { searched++ }),
                    )
                }
            }
        }
        val field = rule.onNodeWithContentDescription("Rechercher dans les épisodes")
        field.performClick()
        field.assertIsFocused()
        field.performImeAction()
        field.assertIsNotFocused()
        rule.runOnIdle { assertEquals(1, searched) }
    }

    @Test
    fun theTranscriptPanel() {
        val service = FakePodcastService()
        val model = TranscriptModel(service, CoroutineScope(Dispatchers.Unconfined), searchDelayMs = 600_000)
        model.open("ep-0", "ready")
        model.search("bonjour")
        rule.setContent {
            val state by model.state.collectAsState()
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                Column {
                    Elsewhere()
                    TranscriptSearchField(state, model)
                }
            }
        }
        val field = rule.onNodeWithContentDescription("Rechercher dans la transcription")
        field.performClick()
        field.assertIsFocused()
        field.performImeAction()
        field.assertIsNotFocused()
        rule.runOnIdle { assertEquals(1, service.count("transcript:ep-0:-1:bonjour")) }
    }

    @Test
    fun thePodcastsPage() {
        var submitted = 0
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                Column {
                    Elsewhere()
                    PodcastsScreen(
                        state = PodcastsModel.State(query = "histoires", loading = false),
                        actions = PodcastsActions({}, {}, {}, { submitted++ }, {}, {}, {}),
                        isAdmin = true,
                    )
                }
            }
        }
        val field = rule.onNode(hasSetTextAction())
        field.performClick()
        field.assertIsFocused()
        field.performImeAction()
        field.assertIsNotFocused()
        rule.runOnIdle { assertEquals(1, submitted) }
    }

    /** Outside touch mode Android gives a cleared focus to the FIRST focusable: not the field. */
    @androidx.compose.runtime.Composable
    private fun Elsewhere() = Box(Modifier.size(1.dp).focusable())

    private fun noShowActions() = ShowActions(
        retry = {},
        onVisible = { _, _, _ -> },
        loadMore = {},
        play = {},
        playAll = {},
        playAt = { _, _ -> },
        toggleAuto = {},
        retryTranscribe = {},
        toggleTranscribe = {},
        setLanguage = {},
        setBacklog = {},
        setBatchCount = {},
        startBatch = {},
        startOne = {},
        stopOne = {},
        setSearchQuery = {},
        retrySearch = {},
        clearSearch = {},
        toggleChapters = {},
        openSheet = {},
        addMarker = { _, _ -> },
        removeMarker = {},
        openEpisode = {},
        consumeMessage = {},
    )
}
