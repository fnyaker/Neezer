package fr.neezer.mobile.feature.podcasts

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import fr.neezer.mobile.bridge.NzNavigator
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

/**
 * The full-screen player's « À propos » for an episode (`PodcastEpisodePanel`
 * under `MobileNowPlaying.svelte`): the show's copy then ONE request finds the
 * episode's card, the panel opens on its chapters, and a chapter tapped while
 * this episode plays SEEKS — it never restarts the queue.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class PlayerEpisodePanelTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val navigator = object : NzNavigator {
        override fun go(link: uniffi.nz_ffi.AppLink) = Unit
        override fun back() = Unit
        override fun openPlayer() = Unit
        override fun openQueue() = Unit
    }

    @Test
    fun theEpisodeThatPlaysOpensOnItsChaptersAndAChapterSeeks() {
        val service = FakePodcastService()
        service.pages = mutableListOf(page("show-1", loaded = 3, next = null))
        (0 until 3).forEach { index ->
            service.cardsByIndex[index] = episode("ep-$index", title = "Récit $index", chapters = 3)
        }
        service.chapters["ep-1"] = chaptersOf("ep-1")
        val player = FakePodcastsPlayer()
        player.snapshotAnswer = playingSnapshotOf("ep-1")
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                PlayerEpisodePanel(
                    episodeId = "ep-1",
                    channelId = "show-1",
                    nav = navigator,
                    onDismiss = {},
                    service = service,
                    player = player,
                    isAdmin = false,
                )
            }
        }
        rule.waitUntil(5_000) {
            runCatching { rule.onNodeWithText("Récit 1").assertExists() }.isSuccess
        }
        assertEquals("one read of the show", 1, service.calls.count { it == "show:show-1" })
        rule.onNodeWithText("Chapitre 2 · Le village").assertExists().performClick()
        rule.waitForIdle()
        assertTrue("a chapter of the playing episode seeks (${player.commands})", player.seeks.isNotEmpty())
        assertTrue("and never restarts the queue (${player.commands})", player.commands.none { it.startsWith("play:") })
    }

    @Test
    fun aShowThatCannotBeReadSaysWhy() {
        val service = FakePodcastService()
        service.pages = mutableListOf(page("show-1", loaded = 3, next = null))
        val player = FakePodcastsPlayer()
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                PlayerEpisodePanel(
                    episodeId = "ep-9",
                    channelId = "show-1",
                    nav = navigator,
                    onDismiss = {},
                    service = service,
                    player = player,
                    isAdmin = false,
                )
            }
        }
        rule.waitUntil(5_000) {
            runCatching { rule.onNodeWithText("Épisode absent des épisodes chargés").assertExists() }.isSuccess
        }
    }
}

private fun playingSnapshotOf(key: String) = uniffi.nz_ffi.PlayerSnapshot(
    state = uniffi.nz_ffi.PlayState.PLAYING,
    current = uniffi.nz_ffi.NowPlaying(
        key = key,
        id = key,
        title = "Épisode $key",
        artists = "Les Histoires",
        album = "Les Histoires",
        albumId = "show-1",
        artistId = null,
        cover = null,
        durationS = 3_600.0,
        isEpisode = true,
        quality = "320",
        source = "local",
        liked = false,
    ),
    index = 0u,
    len = 3u,
    shuffle = false,
    repeat = uniffi.nz_ffi.Repeat.OFF,
    volume = 1.0f,
    muted = false,
    streaming = false,
    sleep = null,
    error = null,
    fault = null,
    version = 1uL,
)
