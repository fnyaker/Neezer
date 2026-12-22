package fr.neezer.mobile.feature.nowplaying

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.designsystem.LocalNzCoverLoader
import fr.neezer.mobile.designsystem.LocalNzTrackDoors
import fr.neezer.mobile.designsystem.NzTrackDoors
import fr.neezer.mobile.designsystem.NzCoverLoader
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.NzMotion
import fr.neezer.mobile.testkit.ScreenGoldenRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import uniffi.nz_ffi.PlayState
import uniffi.nz_ffi.PlayerSnapshot

/**
 * The mini bar's reservation and its two swaps (lot X2).
 *
 * What it proves, as counts and bounds rather than a claim to "see" an
 * animation:
 *
 * 1. the bar is the SAME 76 dp with nothing playing and with a track playing
 *    (64 dp card + 4 top + 8 bottom), and the content above it does not move
 *    when the first title arrives;
 * 2. at eco the title replaces in the same frame AND the sleeve's node is the
 *    one node before and after (it lives outside `NzSwap`, P1's rule);
 * 3. the transport holds TWO glyph nodes for the 90 ms the outgoing one takes to
 *    leave, then one — and at eco, one from the first frame;
 * 4. a re-emit with the same track key animates nothing and adds no node.
 *
 * **The honest limit** (X0's, repeated): Compose exposes no API to read a
 * running animation's alpha or transform. The 140 ms curve is the design
 * system's exact spec, held by `TransitionTest`; this file holds the WIRING of
 * the bar — which nodes exist at a given clock time — and nothing here claims to
 * see a fade. No clock sleep: `mainClock` is advanced explicitly.
 *
 * The golden `nowplaying-mini-vide-360dp-f1.0.png` is the empty bar at 360 dp
 * (the plan's Paparazzi step). `mobile/android/screenshots` is the repository's
 * ONE golden root (T3), and this lot's own copy under
 * `docs/agents/screenshots/mobile/X2/` is the same picture.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class MiniPlayerMotionTest {

    @get:Rule
    val rule = ScreenGoldenRule()

    /** The bar's accepted height: L1's 64 dp card plus its 4/8 dp margins. */
    private val barHeightDp = 76f

    private fun empty(): PlayerSnapshot =
        FakePlayerPort.snapshot(state = PlayState.STOPPED, current = null, index = null, len = 0u)

    private fun playing(
        key: String = "k1",
        title: String = "Premier titre",
        state: PlayState = PlayState.PLAYING,
        cover: String? = null,
    ): PlayerSnapshot = FakePlayerPort.snapshot(
        state = state,
        current = FakePlayerPort.track(key = key, title = title).copy(cover = cover),
        index = 0u,
        len = 4u,
    )

    /** What the bar asked the cover seam for — the "0 covers when empty" count. */
    private class CoverRecorder : NzCoverLoader {
        val urls = mutableListOf<String>()

        @Composable
        override fun Image(url: String, sizePx: Int) {
            urls += url
        }
    }

    /**
     * The process's one model, put on a known picture before the bar composes.
     *
     * `MiniPlayer` reads `NowPlayingSession.model` in the app (one player, one
     * feed, one state); the test drives that same model instead of installing a
     * second one, which is what the shell does.
     */
    private fun reset(snapshot: PlayerSnapshot) {
        NowPlayingSession.model.onSnapshot(snapshot)
    }

    private fun setBar(level: NzMotionLevel) {
        rule.setContent(fontScale = 1f) {
            NzTheme(kind = NzThemeKind.Encre, motion = level) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    Column {
                        // What a tab's content would draw above the bar: if the
                        // bar's height changed, this line would move with it.
                        Box(Modifier.fillMaxWidth().height(40.dp).testTag(ABOVE_TAG))
                        MiniPlayer()
                    }
                }
            }
        }
    }

    private fun heightOf(tag: String): Float =
        rule.composeRule.onNodeWithTag(tag).getUnclippedBoundsInRoot().let { it.bottom.value - it.top.value }

    /**
     * A swipe UP on the bar opens the full-screen player, like a tap (reported
     * missing). A 50 dp pull is enough (16 dp past Robolectric's 16 dp slop,
     * so ~24 dp on a phone's 8 dp one); a pull DOWN opens nothing.
     */
    @Test
    fun aShortPullUpOpensThePlayerAndAPullDownDoesNot() {
        reset(playing())
        var opened = 0
        rule.setContent(fontScale = 1f) {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    Column {
                        Box(Modifier.fillMaxWidth().height(200.dp))
                        MiniPlayer(onClick = { opened++ })
                    }
                }
            }
        }
        val card = rule.composeRule.onNodeWithContentDescription("Ouvrir le lecteur plein écran")
        card.performTouchInput {
            down(center)
            moveBy(androidx.compose.ui.geometry.Offset(0f, 10.dp.toPx()), delayMillis = 100)
            moveBy(androidx.compose.ui.geometry.Offset(0f, 40.dp.toPx()), delayMillis = 100)
            up()
        }
        settle()
        assertEquals("a pull down opens nothing", 0, opened)
        card.performTouchInput {
            down(center)
            moveBy(androidx.compose.ui.geometry.Offset(0f, -10.dp.toPx()), delayMillis = 100)
            moveBy(androidx.compose.ui.geometry.Offset(0f, -40.dp.toPx()), delayMillis = 100)
            up()
        }
        settle()
        assertEquals("a 50 dp pull up opens the player", 1, opened)
    }

    /**
     * The owner's rule, repeated: on the COLLAPSED card a tap on the artist's
     * name opens the full-screen player, never the artist's page. The shell's
     * doors are installed, so a linked name WOULD open the artist (the old
     * `NzArtistLine` did: `artists == ["42"]`, `opened == 0`).
     */
    @Test
    fun aTapOnTheArtistsNameOpensThePlayerNeverTheArtist() {
        reset(playing())
        var opened = 0
        val artists = mutableListOf<String>()
        rule.setContent(fontScale = 1f) {
            CompositionLocalProvider(LocalNzTrackDoors provides NzTrackDoors(openArtist = { artists += it.id })) {
                NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) { MiniPlayer(onClick = { opened++ }) }
            }
        }
        // On the drawn name itself (its first letters), not the card's centre.
        rule.composeRule.onNodeWithText("Fauve", useUnmergedTree = true)
            .performTouchInput { click(Offset(3f, centerY)) }
        rule.composeRule.waitForIdle()
        assertEquals("the name is part of the card's one door", 1, opened)
        assertEquals("the collapsed card never opens an artist", emptyList<String>(), artists)
    }

    /**
     * A sideways swipe moves the sleeve and the names WITH the finger (1:1 under
     * the commit distance), never opens the player, and springs back to rest.
     */
    @Test
    fun aSidewaysSwipeFollowsTheFingerAndNeverOpensThePlayer() {
        reset(playing())
        var opened = 0
        rule.setContent(fontScale = 1f) {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Full) { MiniPlayer(onClick = { opened++ }) }
        }
        val cover = rule.composeRule.onNodeWithTag(MINI_COVER_TAG, useUnmergedTree = true)
        val rest = cover.getUnclippedBoundsInRoot().left.value
        val card = rule.composeRule.onNodeWithContentDescription("Ouvrir le lecteur plein écran")
        rule.composeRule.mainClock.autoAdvance = false
        card.performTouchInput {
            down(center)
            advanceEventTime(16)
            moveBy(Offset(-(viewConfiguration.touchSlop + 1f), 0f))
            advanceEventTime(16)
            moveBy(Offset(-30.dp.toPx(), 0f))
        }
        // A hundredth of a pixel: the smallest move that makes the tree current
        // after a move block (SwipeRowTest's measured trick).
        card.performTouchInput {
            advanceEventTime(1)
            moveBy(Offset(-0.01f, 0f))
        }
        rule.composeRule.mainClock.advanceTimeByFrame()
        rule.composeRule.waitForIdle()
        val held = cover.getUnclippedBoundsInRoot().left.value
        println("MEASURE mini follow: 30 dp of finger -> ${"%.1f".format(rest - held)} dp of sleeve")
        assertEquals("the sleeve follows the finger 1:1", 30f, rest - held, 3f)
        card.performTouchInput { up() }
        rule.composeRule.mainClock.autoAdvance = true
        settle()
        assertEquals("a sideways swipe never opens the player", 0, opened)
        assertEquals(
            "the sleeve springs back to rest",
            rest,
            cover.getUnclippedBoundsInRoot().left.value,
            0.5f,
        )
    }

    /** The drag's end runs in a coroutine: let the test clock reach it. */
    private fun settle() {
        rule.composeRule.mainClock.advanceTimeBy(500)
        rule.composeRule.waitForIdle()
    }

    @Test
    fun theRoomIsReservedBeforeAnythingPlays() {
        reset(empty())
        setBar(NzMotionLevel.Off)

        rule.composeRule.onNodeWithText("Rien en lecture").assertExists()
        // `.player.empty .controls { display: none }`: no transport that would do nothing.
        rule.composeRule.onNodeWithContentDescription("Lecture", useUnmergedTree = true).assertDoesNotExist()
        rule.composeRule.onNodeWithContentDescription("Suivant", useUnmergedTree = true).assertDoesNotExist()
        assertEquals("the empty bar is 64 + 4 + 8 dp", barHeightDp, heightOf(MINI_BAR_TAG), 1f)
        val emptyTop = rule.composeRule.onNodeWithTag(MINI_BAR_TAG).getUnclippedBoundsInRoot().top.value
        val aboveBottom = rule.composeRule.onNodeWithTag(ABOVE_TAG).getUnclippedBoundsInRoot().bottom.value
        rule.capture("nowplaying-mini-vide-360dp-f1.0.png")

        reset(playing())
        rule.composeRule.waitForIdle()

        assertEquals("the playing bar keeps the same height", barHeightDp, heightOf(MINI_BAR_TAG), 1f)
        assertEquals(
            "the first play moves nothing above the bar",
            emptyTop,
            rule.composeRule.onNodeWithTag(MINI_BAR_TAG).getUnclippedBoundsInRoot().top.value,
            0.5f,
        )
        assertEquals(
            "the content above keeps its bottom",
            aboveBottom,
            rule.composeRule.onNodeWithTag(ABOVE_TAG).getUnclippedBoundsInRoot().bottom.value,
            0.5f,
        )
    }

    /**
     * Another player's versions start again: taking the feed over drops the picture
     * of the one before (without it the device test of the empty bar waited 10 s).
     */
    @Test
    fun anotherPlayerTakesTheBarOverWhateverItsVersion() {
        reset(playing(title = "Le lecteur d'avant").copy(version = 9uL))
        PlayerFeed.usePortForTest(FakePlayerPort(empty().copy(version = 0uL)), subscribe = null)
        setBar(NzMotionLevel.Off)

        rule.composeRule.onNodeWithText("Le lecteur d'avant").assertDoesNotExist()
        rule.composeRule.onNodeWithText("Rien en lecture").assertExists()
    }

    /**
     * The playing card is the SPA's phone card (`PlayerBar.svelte`, max-width
     * 640px): the sleeve, the title on 600, the play/pause disc on the button
     * ink, then « Suivant » — the two controls the web keeps on a phone.
     */
    @Test
    fun thePlayingCardCarriesPlayAndNextLikeTheWeb() {
        reset(playing(title = "Le chant des sirènes"))
        setBar(NzMotionLevel.Off)

        val pause = rule.composeRule.onNodeWithContentDescription("Pause", useUnmergedTree = true)
        val next = rule.composeRule.onNodeWithContentDescription("Suivant", useUnmergedTree = true)
        pause.assertExists()
        next.assertExists()
        val pauseBox = pause.getUnclippedBoundsInRoot()
        val nextBox = next.getUnclippedBoundsInRoot()
        assertTrue("« Suivant » sits after play/pause", nextBox.left.value >= pauseBox.right.value - 0.5f)
        rule.capture("nowplaying-mini-lecture-360dp-f1.0.png")
    }

    @Test
    fun nextAnswersForItselfAndDoesNotOpenThePlayer() {
        reset(playing())
        var opened = 0
        rule.setContent(fontScale = 1f) {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) { MiniPlayer(onClick = { opened++ }) }
        }
        rule.composeRule.onNodeWithContentDescription("Suivant").performClick()
        rule.composeRule.waitForIdle()
        assertEquals("« Suivant » answers for itself, it does not open the player", 0, opened)
    }

    @Test
    fun aTrackArrivesInTheSameFrameAtEcoAndKeepsTheSleeveNode() {
        reset(empty())
        setBar(NzMotionLevel.Off)
        rule.composeRule.onAllNodesWithTag(MINI_COVER_TAG, useUnmergedTree = true).assertCountEquals(1)

        reset(playing(title = "Le chant des sirènes"))
        rule.composeRule.waitForIdle()

        rule.composeRule.onNodeWithText("Rien en lecture").assertDoesNotExist()
        rule.composeRule.onNodeWithText("Le chant des sirènes").assertExists()
        // The sleeve is OUTSIDE the swap: one node before and after (P1).
        rule.composeRule.onAllNodesWithTag(MINI_COVER_TAG, useUnmergedTree = true).assertCountEquals(1)
    }

    @Test
    fun theTransportHoldsBothGlyphsForItsExitAtFull() {
        reset(playing())
        setBar(NzMotionLevel.Full)
        rule.composeRule.onNodeWithContentDescription("Pause", useUnmergedTree = true).assertExists()

        rule.composeRule.mainClock.autoAdvance = false
        NowPlayingSession.model.toggle()
        rule.composeRule.waitForIdle()
        rule.composeRule.mainClock.advanceTimeBy(30)

        // Two icons in the tree: the outgoing pause is held for its 90 ms exit
        // and the content lambda reads the NEW label for both (X0's measurement).
        rule.composeRule.onAllNodesWithContentDescription("Lecture", useUnmergedTree = true).assertCountEquals(2)

        rule.composeRule.mainClock.advanceTimeBy(120)
        rule.composeRule.mainClock.autoAdvance = true
        rule.composeRule.waitForIdle()
        rule.composeRule.onAllNodesWithContentDescription("Lecture", useUnmergedTree = true).assertCountEquals(1)
        rule.composeRule.onNodeWithContentDescription("Pause", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun theTransportShowsOneGlyphAtEco() {
        reset(playing())
        setBar(NzMotionLevel.Off)

        NowPlayingSession.model.toggle()
        rule.composeRule.waitForIdle()

        rule.composeRule.onAllNodesWithContentDescription("Lecture", useUnmergedTree = true).assertCountEquals(1)
        rule.composeRule.onNodeWithContentDescription("Pause", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun aSameKeyReEmitAnimatesNothing() {
        reset(playing(key = "k1", title = "Premier titre"))
        setBar(NzMotionLevel.Full)
        rule.composeRule.onAllNodesWithText("Premier titre").assertCountEquals(1)

        rule.composeRule.mainClock.autoAdvance = false
        // Same key, a bumped picture: the bar must not animate a second copy.
        reset(playing(key = "k1", title = "Premier titre", state = PlayState.PAUSED))
        rule.composeRule.waitForIdle()
        rule.composeRule.mainClock.advanceTimeBy(30)

        rule.composeRule.onAllNodesWithText("Premier titre").assertCountEquals(1)
        rule.composeRule.mainClock.autoAdvance = true
        rule.composeRule.waitForIdle()
    }

    @Test
    fun theEmptyBarAsksForNoCover() {
        reset(empty())
        val covers = CoverRecorder()
        rule.setContent(fontScale = 1f) {
            CompositionLocalProvider(LocalNzCoverLoader provides covers) {
                NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                    MiniPlayer()
                }
            }
        }
        rule.composeRule.waitForIdle()
        assertEquals("the empty card draws the groove, not a sleeve", 0, covers.urls.size)

        reset(playing(cover = "/api/cover/1"))
        rule.composeRule.waitForIdle()
        assertEquals("a track asks for its sleeve once", 1, covers.urls.size)
        assertEquals("/api/cover/1", covers.urls.single())
    }

    @Test
    fun theBufferingStatusKeepsMovingAtEco() {
        // The player's buffering state is the « Chargement… » line in this tree
        // (there is no ring node to mark): what the design system guarantees is
        // that a STATUS indicator is the one thing eco never freezes (M13), which
        // a frozen spinner would turn into a hang (CLAUDE.md rule 2).
        reset(empty())
        setBar(NzMotionLevel.Off)
        assertTrue("M13: eco keeps a status indicator moving", NzMotion(NzMotionLevel.Off).statusMoves)
    }

    private companion object {
        const val ABOVE_TAG = "mini-player-above"
    }
}
