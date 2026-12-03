package fr.neezer.mobile.feature.podcasts

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.performClick
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import fr.neezer.mobile.designsystem.Sillon
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Each episode row's « ⋯ » (`Show.svelte`'s `.emenu`): one per row, and a tap
 * asks for THAT episode's menu.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class EpisodeMenuTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val opened = mutableListOf<String>()

    private fun host() {
        val state = ShowModel.State(
            id = "show-1",
            show = show("show-1", "Les Histoires", episodes = 3),
            loaded = 3,
            cards = (0 until 3).associateWith { episode("ep$it", title = "Épisode $it") },
        )
        val actions = ShowActions(
            retry = {}, onVisible = { _, _, _ -> }, loadMore = {}, play = {}, playAll = {},
            playAt = { _, _ -> }, toggleAuto = {}, retryTranscribe = {}, toggleTranscribe = {},
            setLanguage = {}, setBacklog = {}, setBatchCount = {}, startBatch = {}, startOne = {},
            stopOne = {}, setSearchQuery = {}, retrySearch = {}, clearSearch = {}, toggleChapters = {},
            openSheet = {}, addMarker = { _, _ -> }, removeMarker = {}, openEpisode = {},
            consumeMessage = {},
            openMenu = { opened += it.id },
        )
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    ShowScreen(state, actions, isAdmin = false, currentKey = null, playing = false, positionS = 0.0)
                }
            }
        }
        rule.waitForIdle()
    }

    @Test
    fun eachRowOpensItsOwnMenu() {
        host()
        val buttons = rule.onAllNodesWithContentDescription("Options de l'épisode")
        buttons.assertCountEquals(3)
        buttons[1].performClick()
        assertEquals(listOf("ep1"), opened)
    }
}
