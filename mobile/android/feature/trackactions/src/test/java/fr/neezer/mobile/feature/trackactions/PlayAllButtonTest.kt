package fr.neezer.mobile.feature.trackactions

import androidx.activity.ComponentActivity
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import fr.neezer.mobile.bridge.NzLoan
import fr.neezer.mobile.designsystem.NzTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uniffi.nz_ffi.PlayState
import uniffi.nz_ffi.PlayerSnapshot
import uniffi.nz_ffi.Repeat

/**
 * A list's « Lire » pauses the list it is already playing (`PlayAllButton.svelte`,
 * 2026-12-21): same context + playing → « Pause » and a toggle; same context +
 * paused → its label and a toggle; any other context → its label and the list
 * from its top. Counted calls, never a clock.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class PlayAllButtonTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val album = ListContext("album", "al-7")

    private fun now(kind: String?, id: String?, playing: Boolean, current: Boolean = true) =
        ListPlayback(kind = kind, id = id, hasCurrent = current, playing = playing)

    // --- the decision, on the JVM ---------------------------------------------

    @Test
    fun theSameListPlayingIsPaused() {
        assertEquals(PlayAllMode.Pause, playAllMode(now("album", "al-7", playing = true), album))
    }

    @Test
    fun theSameListPausedIsResumed() {
        assertEquals(PlayAllMode.Resume, playAllMode(now("album", "al-7", playing = false), album))
    }

    @Test
    fun anyOtherListStartsThisOne() {
        assertEquals(PlayAllMode.Start, playAllMode(now("album", "al-8", playing = true), album))
        assertEquals(PlayAllMode.Start, playAllMode(now("playlist", "al-7", playing = true), album))
        assertEquals(PlayAllMode.Start, playAllMode(now(null, null, playing = true), album))
        assertEquals("an emptied queue is no list", PlayAllMode.Start, playAllMode(now("album", "al-7", true, current = false), album))
        assertEquals("no player", PlayAllMode.Start, playAllMode(null, album))
        assertEquals("no context", PlayAllMode.Start, playAllMode(now("album", "al-7", true), null))
    }

    /** `String(a.id ?? "")`: « Nouveautés » plays under `releases` with no id. */
    @Test
    fun aMissingIdMatchesAnEmptyOne() {
        assertEquals(PlayAllMode.Pause, playAllMode(now("releases", null, true), ListContext("releases", "")))
        assertEquals(PlayAllMode.Pause, playAllMode(now("releases", "", true), ListContext("releases", "")))
    }

    @Test
    fun aTapTogglesOrStartsNeverBoth() {
        var toggles = 0
        var plays = 0
        playAllTap(PlayAllMode.Pause, { toggles++ }, { plays++ })
        playAllTap(PlayAllMode.Resume, { toggles++ }, { plays++ })
        assertEquals(2 to 0, toggles to plays)
        playAllTap(PlayAllMode.Start, { toggles++ }, { plays++ })
        assertEquals(2 to 1, toggles to plays)
    }

    /** The intent, as the mini bar reads it: buffering towards sound is « playing ». */
    @Test
    fun theSnapshotIsReadAsTheMiniBarReadsIt() {
        val playing = listPlaybackOf(snapshot(PlayState.BUFFERING, index = 0u, kind = "album", id = "al-7"))
        assertEquals(ListPlayback("album", "al-7", hasCurrent = true, playing = true), playing)
        assertEquals(false, listPlaybackOf(snapshot(PlayState.PAUSED, 0u, "album", "al-7")).playing)
        assertEquals(false, listPlaybackOf(snapshot(PlayState.PLAYING, null, "album", "al-7")).hasCurrent)
        val old = listPlaybackOf(snapshot(PlayState.PLAYING, 0u, null, null))
        assertNull("a snapshot from before the field: no context", old.kind)
    }

    // --- the button, composed ---------------------------------------------------

    @Test
    fun theButtonReadsPauseOnItsOwnListAndKeepsItsWidth() {
        val feed = MutableStateFlow<ListPlayback?>(now("album", "other", playing = true))
        var toggles = 0
        var plays = 0
        rule.setContent {
            NzTheme {
                NzPlayAllButton(
                    context = album,
                    onPlay = { plays++ },
                    modifier = Modifier.testTag("play-all"),
                    feed = feed,
                    toggle = { toggles++ },
                )
            }
        }
        // Another album plays: « Lire », and a tap starts this one.
        rule.onNodeWithText("Lire").assertExists()
        rule.onNodeWithText("Pause").assertDoesNotExist()
        val idle = rule.onNodeWithTag("play-all").getUnclippedBoundsInRoot()
        rule.onNodeWithTag("play-all").performClick()
        assertEquals(0 to 1, toggles to plays)

        // This album plays: « Pause », and a tap pauses it.
        feed.value = now("album", "al-7", playing = true)
        rule.waitForIdle()
        rule.onNodeWithText("Pause").assertExists()
        rule.onNodeWithText("Lire").assertDoesNotExist()
        val pausing = rule.onNodeWithTag("play-all").getUnclippedBoundsInRoot()
        rule.onNodeWithTag("play-all").performClick()
        assertEquals(1 to 1, toggles to plays)

        // Paused: « Lire » again, and a tap resumes (a toggle, not a restart).
        feed.value = now("album", "al-7", playing = false)
        rule.waitForIdle()
        rule.onNodeWithText("Lire").assertExists()
        rule.onNodeWithTag("play-all").performClick()
        assertEquals(2 to 1, toggles to plays)

        // `DpRect` has no `width` member here: the repo reads `right - left`.
        val after = rule.onNodeWithTag("play-all").getUnclippedBoundsInRoot()
        assertEquals("the row never shifts", idle.right - idle.left, pausing.right - pausing.left)
        assertEquals(idle.right - idle.left, after.right - after.left)
    }

    /** « Tout lire · 12 » ↔ « Pause · 12 »: the count stays while it plays. */
    @Test
    fun theSuffixStaysWhileItPlays() {
        val feed = MutableStateFlow<ListPlayback?>(now("releases", null, playing = true))
        rule.setContent {
            NzTheme {
                NzPlayAllButton(
                    context = ListContext("releases", ""),
                    onPlay = {},
                    label = "Tout lire",
                    suffix = " · 12",
                    feed = feed,
                    toggle = {},
                )
            }
        }
        rule.onNodeWithText("Pause · 12").assertExists()
        feed.value = now("releases", null, playing = false)
        rule.waitForIdle()
        rule.onNodeWithText("Tout lire · 12").assertExists()
    }

    /**
     * Another device is driven, and the page's own list waits here, paused: the
     * button is the DRIVEN player's. It read this phone's, so « Lire » sent a
     * bare « play » to the other one, which went on with its own title.
     */
    @Test
    fun whileAnotherDeviceIsDrivenItsListDecides() {
        val mode = { playAllMode(PlayingList.now.value, album) }
        try {
            PlayingList.publish(snapshot(PlayState.PAUSED, 0u, album.kind, album.id))
            assertEquals(PlayAllMode.Resume, mode())
            NzLoan.drive(true)
            assertEquals("not read yet: nothing to resume", PlayAllMode.Start, mode())
            NzLoan.hear(NzLoan.Driven("t1", playing = true, contextKind = "radio", contextId = "9"))
            assertEquals(PlayAllMode.Start, mode())
            NzLoan.hear(NzLoan.Driven("t1", playing = true, contextKind = album.kind, contextId = album.id))
            assertEquals(PlayAllMode.Pause, mode())
            // This phone's own pushes say nothing about it.
            PlayingList.publish(snapshot(PlayState.PAUSED, 0u, "radio", "1"))
            assertEquals(PlayAllMode.Pause, mode())
            NzLoan.drive(false)
            assertEquals(PlayAllMode.Start, mode())
            NzLoan.hear(NzLoan.Driven("t1", playing = true, contextKind = album.kind, contextId = album.id))
            assertEquals("a late read, once back here", PlayAllMode.Start, mode())
        } finally {
            NzLoan.drive(false)
            PlayingList.publish(null)
        }
    }

    /** No player (a golden, a process without a core): the plain button, a tap plays. */
    @Test
    fun withoutAPlayerItIsThePlainButton() {
        val feed = MutableStateFlow<ListPlayback?>(null)
        var plays = 0
        rule.setContent {
            NzTheme {
                NzPlayAllButton(context = album, onPlay = { plays++ }, feed = feed, toggle = { error("no player") })
            }
        }
        rule.onNodeWithText("Lire").performClick()
        assertEquals(1, plays)
    }

    private fun snapshot(state: PlayState, index: UInt?, kind: String?, id: String?) = PlayerSnapshot(
        state = state,
        current = null,
        index = index,
        len = 1u,
        shuffle = false,
        repeat = Repeat.OFF,
        volume = 1f,
        muted = false,
        streaming = false,
        sleep = null,
        error = null,
        fault = null,
        version = 1uL,
        contextKind = kind,
        contextId = id,
    )
}
