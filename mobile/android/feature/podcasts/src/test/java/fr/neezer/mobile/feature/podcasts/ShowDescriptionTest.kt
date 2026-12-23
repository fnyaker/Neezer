package fr.neezer.mobile.feature.podcasts

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The show's description: three lines (`Show.svelte`'s `.desc`), unfolded by a tap on its own words. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ShowDescriptionTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private var state by mutableStateOf(
        ShowModel.State(
            id = "show-1",
            show = show("show-1", "Les Histoires", episodes = 3),
            loaded = 1,
            cards = mapOf(0 to episode("ep0", title = "Épisode 0")),
        ),
    )

    /** Every gesture the screen can ask for, none of them used by this test. */
    private fun actions() = ShowActions(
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

    /** A description of one line offers nothing to unfold; a long one unfolds on its own words. */
    @Test
    fun onlyALongDescriptionUnfolds() {
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                ShowScreen(
                    state = state,
                    actions = actions(),
                    isAdmin = false,
                    currentKey = null,
                    playing = false,
                    position = { 0.0 },
                )
            }
        }
        rule.waitForIdle()
        val short = rule.onNodeWithText("Une heure de récits").getUnclippedBoundsInRoot().bottom
        println("MEASURE show: ${rule.onNodeWithText("Lire").getUnclippedBoundsInRoot().top - short} entre la description et « Lire »")
        rule.onNodeWithText("Lire la suite").assertDoesNotExist()
        rule.onNodeWithText("Une heure de récits").assertHasNoClickAction()

        val long = "Une heure de récits, chaque semaine, racontés par celles et ceux qui les ont vécus. ".repeat(5)
        state = state.copy(show = state.show!!.copy(description = long))
        rule.waitForIdle()
        fun height() = rule.onNodeWithText(long).getUnclippedBoundsInRoot().let { it.bottom - it.top }
        val folded = height()
        rule.onNodeWithText(long).performClick()
        rule.waitForIdle()
        assertTrue("$folded -> ${height()}", height() > folded * 2)
        rule.onNodeWithText(long).performClick()
        rule.waitForIdle()
        assertEquals(folded, height())
    }
}
